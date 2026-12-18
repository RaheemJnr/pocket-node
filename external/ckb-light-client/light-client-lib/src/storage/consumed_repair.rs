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
//! delete anything here. The marker only skips re-running; deleting an absent
//! key is a no-op, so a partial or repeated run is safe.
use super::{
    BatchWriter, IteratorDirection, IteratorStart, Key, KeyPrefix, LightClientStorage,
    ScriptStatus, ScriptType,
};
use crate::error::Result;
use ckb_types::{packed::Byte32, prelude::*};
use std::collections::HashSet;

const REPAIR_DONE: &str = "CONSUMED_REPAIR_DONE_V1";
const REPAIR_SCRIPT_DONE: &str = "CONSUMED_REPAIR_SCRIPT_V1";
/// History transactions read per launch. A script is always finished once
/// started; scripts left over resume on the next launch.
const HISTORY_TX_BUDGET: usize = 200_000;

#[derive(Debug, Default, PartialEq, Eq)]
pub struct ConsumedRepairStats {
    pub scripts: usize,
    pub history_txs: usize,
    pub cells_removed: usize,
    /// All scripts done and the marker written.
    pub complete: bool,
}

pub(crate) trait ConsumedRepair: LightClientStorage {
    fn repair_consumed_cells(&self) -> Result<ConsumedRepairStats> {
        let mut stats = ConsumedRepairStats::default();
        let done_key = Key::Meta(REPAIR_DONE).into_vec();
        if self.get(done_key.clone())?.is_some() {
            stats.complete = true;
            return Ok(stats);
        }
        let mut finished_all = true;
        for status in self.get_filter_scripts() {
            let suffix = [
                status.script.as_slice(),
                match status.script_type {
                    ScriptType::Lock => &[0],
                    ScriptType::Type => &[1],
                },
            ]
            .concat();
            let script_key = [Key::Meta(REPAIR_SCRIPT_DONE).into_vec(), suffix].concat();
            if self.get(script_key.clone())?.is_some() {
                continue;
            }
            if stats.history_txs >= HISTORY_TX_BUDGET {
                finished_all = false;
                break;
            }
            let (txs, removed) = self.repair_script_consumed_cells(&status, &script_key)?;
            stats.scripts += 1;
            stats.history_txs += txs;
            stats.cells_removed += removed;
        }
        if finished_all {
            let mut batch = self.batch();
            batch.put(&done_key, &[1]);
            batch.commit()?;
            stats.complete = true;
        }
        Ok(stats)
    }

    /// Returns (history transactions read, cell rows removed). The deletes and
    /// the per-script marker commit together.
    fn repair_script_consumed_cells(
        &self,
        status: &ScriptStatus,
        script_key: &[u8],
    ) -> Result<(usize, usize)> {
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
        let starts = prefix.clone();
        let hashes: HashSet<Vec<u8>> = self
            .collect_iterator(
                IteratorStart::From(prefix.clone()),
                IteratorDirection::Forward,
                Box::new(move |key| key.starts_with(&starts)),
                // Longer neighbouring scripts share the raw prefix: skip them.
                Box::new(move |key, value| (key.len() == row_len).then(|| value.to_vec())),
                usize::MAX,
            )
            .into_iter()
            .map(|kv| kv.value)
            .collect();
        let mut batch = self.batch();
        let mut removed = 0;
        for hash in &hashes {
            let Ok(hash) = Byte32::from_slice(hash) else {
                continue;
            };
            let Some((_, _, tx)) = self.get_transaction(&hash) else {
                continue;
            };
            for input in tx.raw().inputs() {
                let previous = input.previous_output();
                let index: u32 = previous.index().unpack();
                let Some((block, tx_index, previous_tx)) =
                    self.get_transaction(&previous.tx_hash())
                else {
                    continue;
                };
                let Some(output) = previous_tx.raw().outputs().get(index as usize) else {
                    continue;
                };
                let owned = match status.script_type {
                    ScriptType::Lock => output.lock() == status.script,
                    ScriptType::Type => output.type_().to_opt().as_ref() == Some(&status.script),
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
        batch.put(script_key, &[1]);
        batch.commit()?;
        Ok((hashes.len(), removed))
    }
}

impl<S: LightClientStorage + ?Sized> ConsumedRepair for S {}
