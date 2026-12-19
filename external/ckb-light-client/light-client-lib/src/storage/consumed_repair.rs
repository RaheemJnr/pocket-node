//! One-off repair of live-cell rows whose spend is already stored.
//!
//! Stores written by the legacy all-scripts lane (<= 1.8.7.1) could re-insert a
//! cell whose spend was indexed earlier (a replay for another script, or a
//! creation indexed after its spend). The consuming transaction is still in the
//! script's own history, which is the independent proof: history rows are only
//! written by block indexing and removed by rollback, so a history transaction
//! is on the indexed chain and every outpoint it consumes is spent.
//!
//! Pending sends and fetched transactions add no history rows, so they can never
//! delete anything here. The markers only skip work; deleting an absent key is a
//! no-op, so a partial or repeated run is safe.
//!
//! Every launch checks each registered script's own marker (one read), so a
//! wallet registered later is repaired the launch it first appears. Work is
//! bounded per launch by a wall-clock budget checked per chunk; deletes commit
//! per chunk together with a resume key, and a script that runs out of budget
//! continues next launch. Reads never panic: unreadable transactions are skipped.
use super::{
    BatchWriter, IteratorDirection, IteratorStart, Key, KeyPrefix, LightClientStorage,
    ScriptStatus, ScriptType,
};
use crate::error::Result;
use ckb_types::{
    core::BlockNumber,
    packed::{Byte32, Transaction},
    prelude::*,
};
use std::{
    collections::HashSet,
    sync::{
        atomic::{AtomicUsize, Ordering},
        Arc,
    },
    time::Duration,
};

const REPAIR_SCRIPT_DONE: &str = "CONSUMED_REPAIR_SCRIPT_V1";
const REPAIR_SCRIPT_RESUME: &str = "CONSUMED_REPAIR_RESUME_V1";
/// History rows read per chunk (one commit per chunk).
const CHUNK_ROWS: usize = 2_000;
/// Wall-clock budget per launch.
const LAUNCH_BUDGET: Duration = Duration::from_secs(2);

#[derive(Debug, Default, PartialEq, Eq)]
pub struct ConsumedRepairStats {
    /// Scripts finished this run.
    pub scripts: usize,
    pub history_txs: usize,
    pub cells_removed: usize,
    /// Scripts whose history read failed this run. Each keeps its resume key,
    /// is not marked done, and is retried next launch.
    pub failed_scripts: usize,
    /// Every registered script is done.
    pub complete: bool,
}

/// Wall-clock budget; on wasm there is no clock and only the chunking bounds work.
pub(crate) struct Budget {
    #[cfg(not(target_arch = "wasm32"))]
    deadline: std::time::Instant,
}

impl Budget {
    fn new(_limit: Duration) -> Self {
        Self {
            #[cfg(not(target_arch = "wasm32"))]
            deadline: std::time::Instant::now() + _limit,
        }
    }

    fn exhausted(&self) -> bool {
        #[cfg(not(target_arch = "wasm32"))]
        {
            std::time::Instant::now() >= self.deadline
        }
        #[cfg(target_arch = "wasm32")]
        {
            false
        }
    }
}

/// Whether the script's repair is not finished yet. True when the done marker
/// is absent or cannot be read: the app keeps its own spent filter then.
pub(crate) fn repair_pending<S: LightClientStorage>(
    storage: &S,
    script: &[u8],
    script_type: &ScriptType,
) -> bool {
    let suffix = [
        script,
        match script_type {
            ScriptType::Lock => &[0],
            ScriptType::Type => &[1],
        },
    ]
    .concat();
    let done_key = [Key::Meta(REPAIR_SCRIPT_DONE).into_vec(), suffix].concat();
    !matches!(storage.get(done_key), Ok(Some(_)))
}

/// Whether no row exists under `prefix`. The scan stops at the first row (the
/// counter bounds it at the source, so a large history is never read);
/// `visited` counts the keys the scan looked at.
pub(crate) fn prefix_is_empty<S: LightClientStorage + ?Sized>(
    storage: &S,
    prefix: Vec<u8>,
    visited: &Arc<AtomicUsize>,
) -> Result<bool> {
    let starts = prefix.clone();
    let counter = Arc::clone(visited);
    let rows = storage.try_collect_iterator(
        IteratorStart::From(prefix),
        IteratorDirection::Forward,
        Box::new(move |key| key.starts_with(&starts) && counter.fetch_add(1, Ordering::Relaxed) < 1),
        Box::new(|_, _| Some(Vec::new())),
        1,
    )?;
    Ok(rows.is_empty())
}

/// Stages the done marker for a script registered with no stored rows at all.
///
/// The repair only targets rows the legacy all-scripts lane wrote. That lane is
/// retired and every block commits its cell and history rows together, so a
/// script that holds no cell row and no history row at registration cannot
/// hold a stale-spent row, and every later row comes from the current code.
/// Call it before the registration batch commits, while the matched-blocks write
/// lock is held, so no indexing can land between the probe and the commit.
///
/// Conservative on purpose: any row under either prefix blocks it, including a
/// longer neighbouring script's row, and so does a retained dormant record (a
/// previously unregistered script must wait for the real repair). The marker is
/// written only when absent. A failed read stages nothing.
pub(crate) fn stage_done_for_fresh_script<S: LightClientStorage + ?Sized>(
    storage: &S,
    batch: &mut S::Batch,
    script: &ckb_types::packed::Script,
    script_type: &ScriptType,
    dormant_key: &[u8],
) {
    let (cell_prefix, history_prefix) = match script_type {
        ScriptType::Lock => (KeyPrefix::CellLockScript, KeyPrefix::TxLockScript),
        ScriptType::Type => (KeyPrefix::CellTypeScript, KeyPrefix::TxTypeScript),
    };
    let raw = super::extract_raw_data(script);
    let suffix = [
        script.as_slice(),
        match script_type {
            ScriptType::Lock => &[0],
            ScriptType::Type => &[1],
        },
    ]
    .concat();
    let done_key = [Key::Meta(REPAIR_SCRIPT_DONE).into_vec(), suffix].concat();
    match (storage.get(done_key.clone()), storage.get(dormant_key.to_vec())) {
        (Ok(None), Ok(None)) => {}
        _ => return,
    }
    for kind in [cell_prefix, history_prefix] {
        let prefix = [vec![kind as u8], raw.clone()].concat();
        if !matches!(prefix_is_empty(storage, prefix, &Arc::new(AtomicUsize::new(0))), Ok(true)) {
            return;
        }
    }
    batch.put(&done_key, &[1]);
}

pub(crate) trait ConsumedRepair: LightClientStorage {
    fn repair_consumed_cells(&self) -> Result<ConsumedRepairStats> {
        self.repair_consumed_cells_bounded(LAUNCH_BUDGET, CHUNK_ROWS)
    }

    fn repair_consumed_cells_bounded(
        &self,
        limit: Duration,
        chunk_rows: usize,
    ) -> Result<ConsumedRepairStats> {
        // A zero chunk would never read a row, so it could never finish.
        let chunk_rows = chunk_rows.max(1);
        let budget = Budget::new(limit);
        let mut stats = ConsumedRepairStats {
            complete: true,
            ..Default::default()
        };
        for status in self.get_filter_scripts() {
            let suffix = [
                status.script.as_slice(),
                match status.script_type {
                    ScriptType::Lock => &[0],
                    ScriptType::Type => &[1],
                },
            ]
            .concat();
            let done_key = [Key::Meta(REPAIR_SCRIPT_DONE).into_vec(), suffix.clone()].concat();
            if self.get(done_key.clone())?.is_some() {
                continue;
            }
            let resume_key = [Key::Meta(REPAIR_SCRIPT_RESUME).into_vec(), suffix].concat();
            // At least one chunk per launch, so a tiny budget still progresses.
            let progressed = stats.scripts > 0 || stats.history_txs > 0 || stats.failed_scripts > 0;
            if progressed && budget.exhausted() {
                stats.complete = false;
                break;
            }
            // A read failure is isolated to its script: later scripts still run.
            match self.repair_script_consumed_cells(
                &status,
                &done_key,
                &resume_key,
                chunk_rows,
                &budget,
                &mut stats,
            ) {
                Ok(true) => stats.scripts += 1,
                Ok(false) => {
                    stats.complete = false;
                    break;
                }
                Err(_) => {
                    stats.failed_scripts += 1;
                    stats.complete = false;
                    log::warn!(
                        "consumed-cell repair: a history read failed, retrying next launch (failed scripts so far: {})",
                        stats.failed_scripts
                    );
                }
            }
        }
        Ok(stats)
    }

    /// Reads a stored transaction without ever panicking: a truncated or
    /// unreadable value is skipped, never fatal to startup.
    fn read_transaction_lenient(
        &self,
        hash: &Byte32,
    ) -> Result<Option<(BlockNumber, u32, Transaction)>> {
        let Some(value) = self.get(Key::TxHash(hash).into_vec())? else {
            return Ok(None);
        };
        let (Some(block), Some(index), Some(body)) = (
            value.get(0..8).and_then(|b| <[u8; 8]>::try_from(b).ok()),
            value.get(8..12).and_then(|b| <[u8; 4]>::try_from(b).ok()),
            value.get(12..),
        ) else {
            return Ok(None);
        };
        Ok(Transaction::from_slice(body).ok().map(|tx| {
            (
                BlockNumber::from_be_bytes(block),
                u32::from_be_bytes(index),
                tx,
            )
        }))
    }

    /// Walks the script's history in chunks. Returns true once the whole history
    /// has been read and the done marker written; false if the budget ran out
    /// (the resume key keeps the progress).
    fn repair_script_consumed_cells(
        &self,
        status: &ScriptStatus,
        done_key: &[u8],
        resume_key: &[u8],
        chunk_rows: usize,
        budget: &Budget,
        stats: &mut ConsumedRepairStats,
    ) -> Result<bool> {
        let (history_prefix, cell_kind) = match status.script_type {
            ScriptType::Lock => (KeyPrefix::TxLockScript, KeyPrefix::CellLockScript),
            ScriptType::Type => (KeyPrefix::TxTypeScript, KeyPrefix::CellTypeScript),
        };
        let prefix = [
            vec![history_prefix as u8],
            super::extract_raw_data(&status.script),
        ]
        .concat();
        // height(8) + tx index(4) + cell index(4) + cell type(1)
        let row_len = prefix.len() + 17;
        let mut start = match self.get(resume_key.to_vec())? {
            Some(last) => IteratorStart::After(last),
            None => IteratorStart::From(prefix.clone()),
        };
        loop {
            let starts = prefix.clone();
            let counter = Arc::new(AtomicUsize::new(0));
            // Fallible read: a failure must never look like the end of history.
            // Nothing is committed for this chunk, the resume key stays, and the
            // done marker is only written after a successful exhaustion.
            let rows = self.try_collect_iterator(
                start,
                IteratorDirection::Forward,
                // Bound the rows read per chunk: the backend stops at the first false.
                Box::new(move |key| {
                    key.starts_with(&starts) && counter.fetch_add(1, Ordering::Relaxed) < chunk_rows
                }),
                Box::new(|_, value| Some(value.to_vec())),
                usize::MAX,
            )?;
            let exhausted = rows.len() < chunk_rows;
            let last_key = rows.last().map(|kv| kv.key.clone());
            let hashes: HashSet<Vec<u8>> = rows
                .into_iter()
                // Longer neighbouring scripts share the raw prefix: skip their rows.
                .filter(|kv| kv.key.len() == row_len)
                .map(|kv| kv.value)
                .collect();
            let mut batch = self.batch();
            let mut removed = 0;
            for hash in &hashes {
                let Ok(hash) = Byte32::from_slice(hash) else {
                    continue;
                };
                let Some((_, _, tx)) = self.read_transaction_lenient(&hash)? else {
                    continue;
                };
                for input in tx.raw().inputs() {
                    let previous = input.previous_output();
                    let index: u32 = previous.index().unpack();
                    let Some((block, tx_index, previous_tx)) =
                        self.read_transaction_lenient(&previous.tx_hash())?
                    else {
                        continue;
                    };
                    let Some(output) = previous_tx.raw().outputs().get(index as usize) else {
                        continue;
                    };
                    let owned = match status.script_type {
                        ScriptType::Lock => output.lock() == status.script,
                        ScriptType::Type => {
                            output.type_().to_opt().as_ref() == Some(&status.script)
                        }
                    };
                    if !owned {
                        continue;
                    }
                    let key = match cell_kind {
                        KeyPrefix::CellLockScript => {
                            Key::CellLockScript(&status.script, block, tx_index, index)
                        }
                        _ => Key::CellTypeScript(&status.script, block, tx_index, index),
                    }
                    .into_vec();
                    if self.get(key.clone())?.is_some() {
                        batch.delete(&key);
                        removed += 1;
                    }
                }
            }
            if exhausted {
                batch.put(done_key, &[1]);
                batch.delete(resume_key);
                batch.commit()?;
                stats.cells_removed += removed;
                stats.history_txs += hashes.len();
                return Ok(true);
            }
            let last_key = last_key.expect("a full chunk has rows");
            batch.put(resume_key, &last_key);
            batch.commit()?;
            stats.cells_removed += removed;
            stats.history_txs += hashes.len();
            if budget.exhausted() {
                return Ok(false);
            }
            start = IteratorStart::After(last_key);
        }
    }
}

impl<S: LightClientStorage + ?Sized> ConsumedRepair for S {}
