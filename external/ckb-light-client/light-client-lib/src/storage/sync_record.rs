//! One sync record per registered script (`SYNC_V1`), kept next to the older
//! per-script keys (FILTER_SCRIPTS, HISTORY_REGISTRATION_V1, SCAN_STATE_V2).
//!
//! Shadow mode: nothing reads this record to decide what to filter yet. It is
//! written in the same batch as every write that registers a script or moves
//! its settled cursor, so the apps can compare it with the old keys in the
//! field before they switch to it.
//!
//! Cursor convention (the same as `SCAN_STATE_V2` and the FILTER_SCRIPTS value
//! that `get_scripts` returns as `block_number`):
//! - `synced_to`: the last block filtered for this script, inclusive. The next
//!   filter range starts at `synced_to + 1` (see `begin_scan_range`).
//! - `floor`: the registration start, as in `SCAN_STATE_V2.floor` and the first
//!   8 bytes of `HISTORY_REGISTRATION_V1`. Coverage is the blocks above `floor`
//!   through `synced_to`; a floor of 0 also covers genesis. History at or below
//!   a non-zero floor is unknown.
//!
//! The record states honestly what the stored data covers. Both values only
//! move forward, with two exceptions:
//! - `rescan_sync_record` (explicit user action);
//! - a write that deletes a script's rows above block X (rows found by
//!   `rollback_script_to_block`), or a reorg rollback to X+1 (blocks above X are
//!   no longer canonical, whether or not rows were found): `synced_to` drops to
//!   at most X in the same batch, and a drop below `floor` leaves (X, X), or
//!   (0, 0) for a scoped rollback that restarts the script from genesis.
//!   Counted as `data_removed`.
//!
//! A rewind of the old cursor that deletes nothing (no rows above the new
//! start) leaves the record and is counted as `rewind_kept`. A registration
//! above the record is counted as `registration_gap`; the record stays behind
//! because the blocks in between are never filtered.
//!
//! The value is versioned: byte 0 is the version (1), then `floor` and
//! `synced_to` as big-endian u64. Older builds never read the key, so a
//! downgrade simply ignores it.
use super::{BatchWriter, Key, LightClientStorage, ScriptType};
use ckb_types::{packed::Script, prelude::*};
use std::sync::atomic::{AtomicU64, Ordering};

pub(crate) const SYNC_RECORD: &str = "SYNC_V1";
const VERSION: u8 = 1;

/// Why the record and the old keys disagree after a write.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Divergence {
    /// Rows deleted (or a reorg) below the record: the record was lowered.
    DataRemoved,
    /// The old cursor went back without deleting rows: the record was kept.
    RewindKept,
    /// The old code registered above the record: the record stays behind.
    RegistrationGap,
}

impl Divergence {
    pub const ALL: [Divergence; 3] = [
        Divergence::DataRemoved,
        Divergence::RewindKept,
        Divergence::RegistrationGap,
    ];

    pub fn name(self) -> &'static str {
        match self {
            Divergence::DataRemoved => "data_removed",
            Divergence::RewindKept => "rewind_kept",
            Divergence::RegistrationGap => "registration_gap",
        }
    }

    fn index(self) -> usize {
        self as usize
    }
}

/// Divergences since this process started, by kind. Diagnostic only.
static DIVERGENCES: [AtomicU64; 3] = [AtomicU64::new(0), AtomicU64::new(0), AtomicU64::new(0)];

/// Divergence counts since this process started.
pub fn divergence_counts() -> Vec<(Divergence, u64)> {
    Divergence::ALL
        .iter()
        .map(|kind| (*kind, DIVERGENCES[kind.index()].load(Ordering::Relaxed)))
        .collect()
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct SyncRecord {
    pub floor: u64,
    pub synced_to: u64,
}

impl SyncRecord {
    fn encode(self) -> Vec<u8> {
        [
            vec![VERSION],
            self.floor.to_be_bytes().to_vec(),
            self.synced_to.to_be_bytes().to_vec(),
        ]
        .concat()
    }

    fn decode(raw: &[u8]) -> Option<Self> {
        if raw.len() != 17 || raw[0] != VERSION {
            return None;
        }
        let floor = u64::from_be_bytes(raw[1..9].try_into().ok()?);
        let synced_to = u64::from_be_bytes(raw[9..17].try_into().ok()?);
        (floor <= synced_to).then_some(Self { floor, synced_to })
    }
}

/// Divergences of `kind` counted on the calling test thread.
#[cfg(test)]
pub(crate) fn sync_divergences(kind: Divergence) -> u64 {
    TEST_DIVERGENCES.with(|count| count.get()[kind.index()])
}

/// The per-script key suffix used by every per-script meta key.
pub(crate) fn script_suffix(script: &Script, kind: &ScriptType) -> Vec<u8> {
    [
        script.as_slice(),
        &[match kind {
            ScriptType::Lock => 0,
            ScriptType::Type => 1,
        }],
    ]
    .concat()
}

pub(crate) fn sync_record_key(suffix: &[u8]) -> Vec<u8> {
    [Key::Meta(SYNC_RECORD).into_vec(), suffix.to_vec()].concat()
}

fn meta(name: &str, suffix: &[u8]) -> Vec<u8> {
    [Key::Meta(name).into_vec(), suffix.to_vec()].concat()
}

/// Script hash prefix for logs; never the script itself.
fn hash_prefix(suffix: &[u8]) -> String {
    let Some((_, script)) = suffix.split_last() else {
        return "?".into();
    };
    Script::from_slice(script)
        .map(|s| {
            s.calc_script_hash().as_slice()[..4]
                .iter()
                .map(|b| format!("{b:02x}"))
                .collect()
        })
        .unwrap_or_else(|_| "?".into())
}

#[cfg(test)]
thread_local! {
    // Per test thread, so parallel tests do not see each other's counts.
    static TEST_DIVERGENCES: std::cell::Cell<[u64; 3]> = const { std::cell::Cell::new([0; 3]) };
}

fn diverged(kind: Divergence, suffix: &[u8], reason: &str, legacy: u64, record: SyncRecord) {
    let total = DIVERGENCES[kind.index()].fetch_add(1, Ordering::Relaxed) + 1;
    #[cfg(test)]
    TEST_DIVERGENCES.with(|count| {
        let mut counts = count.get();
        counts[kind.index()] += 1;
        count.set(counts);
    });
    log::info!(
        "sync record {} ({reason}): script {} legacy {legacy} record synced_to {} floor {} ({total} this run)",
        kind.name(),
        hash_prefix(suffix),
        record.synced_to,
        record.floor,
    );
}

pub(crate) trait SyncRecordStorage: LightClientStorage {
    /// The record for a key suffix (script bytes + kind byte). An unreadable
    /// value reads as no record.
    fn sync_record_by_suffix(&self, suffix: &[u8]) -> Option<SyncRecord> {
        let raw = super::StorageBackend::get(self, sync_record_key(suffix))
            .ok()
            .flatten()?;
        let record = SyncRecord::decode(&raw);
        if record.is_none() {
            log::warn!(
                "unreadable sync record for script {}; ignored",
                hash_prefix(suffix)
            );
        }
        record
    }

    #[allow(dead_code)] // read by the shared core in sync diet step 2
    fn sync_record(&self, script: &Script, kind: &ScriptType) -> Option<SyncRecord> {
        self.sync_record_by_suffix(&script_suffix(script, kind))
    }

    /// Registration (`register(script, start_hint)`): an existing record is
    /// not changed by the registration itself (only by any deletion it made,
    /// staged earlier in this batch by `stage_sync_data_removed`). Without one,
    /// the record starts at the registration the old code is writing in this
    /// batch: `floor` = its registration floor, `synced_to` = its cursor (the
    /// effective start after the old code's clamps, so the record never claims
    /// more than the old keys do). `removed`: this registration deleted rows.
    fn stage_sync_register(
        &self,
        batch: &mut Self::Batch,
        suffix: &[u8],
        previous_cursor: Option<u64>,
        floor: u64,
        cursor: u64,
        removed: bool,
    ) {
        match self.sync_record_by_suffix(suffix) {
            Some(record) => {
                if cursor < record.synced_to
                    && !removed
                    && previous_cursor.map_or(true, |p| cursor < p)
                {
                    diverged(
                        Divergence::RewindKept,
                        suffix,
                        "registration below the record",
                        cursor,
                        record,
                    );
                } else if cursor > record.synced_to {
                    // The old code starts above the record: the blocks between
                    // are never filtered, so the record stays behind (see
                    // stage_sync_progress) until the old cursor comes back.
                    diverged(
                        Divergence::RegistrationGap,
                        suffix,
                        "registration above the record",
                        cursor,
                        record,
                    );
                }
            }
            None => batch.put(
                &sync_record_key(suffix),
                &SyncRecord {
                    floor: floor.min(cursor),
                    synced_to: cursor,
                }
                .encode(),
            ),
        }
    }

    /// A settled-cursor write by the old code, in the same batch. Moves
    /// `synced_to` forward only, and only over a contiguous range: the old
    /// cursor must have been at or below `synced_to` before this write, or
    /// the blocks in between were never filtered. A lower cursor (a rewind)
    /// that deleted nothing leaves the record as is and is counted (deleting
    /// rewinds go through `stage_sync_data_removed` instead). A script without
    /// a record (unseeded, or not yet backfilled) gets none here.
    fn stage_sync_progress(
        &self,
        batch: &mut Self::Batch,
        suffix: &[u8],
        previous_cursor: Option<u64>,
        cursor: u64,
        reason: &str,
    ) {
        let Some(record) = self.sync_record_by_suffix(suffix) else {
            return;
        };
        if cursor > record.synced_to {
            if previous_cursor.map_or(true, |p| p > record.synced_to) {
                return;
            }
            batch.put(
                &sync_record_key(suffix),
                &SyncRecord {
                    floor: record.floor,
                    synced_to: cursor,
                }
                .encode(),
            );
        } else if cursor < record.synced_to && previous_cursor.map_or(true, |p| cursor < p) {
            diverged(Divergence::RewindKept, suffix, reason, cursor, record);
        }
    }

    /// The script's rows above `kept_through` were deleted (or are no longer
    /// canonical) in this batch: the record may claim at most `kept_through`.
    /// A drop below the floor leaves nothing covered: (kept_through, kept_through).
    fn stage_sync_data_removed(
        &self,
        batch: &mut Self::Batch,
        suffix: &[u8],
        kept_through: u64,
        reason: &str,
    ) {
        let Some(record) = self.sync_record_by_suffix(suffix) else {
            return;
        };
        if kept_through >= record.synced_to {
            return;
        }
        let lowered = SyncRecord {
            floor: record.floor.min(kept_through),
            synced_to: kept_through,
        };
        batch.put(&sync_record_key(suffix), &lowered.encode());
        diverged(
            Divergence::DataRemoved,
            suffix,
            reason,
            kept_through,
            record,
        );
    }

    /// The old code reset this script to (floor, synced_to) and deleted every
    /// row above it (a scoped rollback that restarts from genesis): the record
    /// matches what the old keys now say.
    fn stage_sync_reset(
        &self,
        batch: &mut Self::Batch,
        suffix: &[u8],
        floor: u64,
        synced_to: u64,
        reason: &str,
    ) {
        let Some(record) = self.sync_record_by_suffix(suffix) else {
            return;
        };
        let reset = SyncRecord { floor, synced_to };
        if reset == record {
            return;
        }
        batch.put(&sync_record_key(suffix), &reset.encode());
        diverged(Divergence::DataRemoved, suffix, reason, synced_to, record);
    }

    /// `rescan(script, from)`: the only call that lowers a record without a
    /// deletion. Sets
    /// floor = synced_to = `from` (cursor convention). Reserved for an
    /// explicit user action; nothing calls it yet.
    #[allow(dead_code)]
    fn rescan_sync_record(
        &self,
        script: &Script,
        kind: &ScriptType,
        from: u64,
    ) -> crate::error::Result<()> {
        let mut batch = self.batch();
        batch.put(
            &sync_record_key(&script_suffix(script, kind)),
            &SyncRecord {
                floor: from,
                synced_to: from,
            }
            .encode(),
        );
        batch.commit()
    }

    /// Store-open backfill. For each registered script without a record:
    /// floor = its SCAN_STATE_V2 floor (the authoritative registration floor
    /// in a scoped store), synced_to = its settled cursor. Scripts flagged
    /// HISTORY_UNSEEDED get none (the app seeds them by registering), as do
    /// scripts whose scan state is unreadable or still awaiting genesis.
    /// Runs after `prepare_scoped_scans`; idempotent.
    fn backfill_sync_records(&self) -> crate::error::Result<usize> {
        use super::scan::{ScanIdentity, ScanStorage, HISTORY_UNSEEDED};
        let mut batch = self.batch();
        let mut written = 0;
        for status in self.get_filter_scripts() {
            let suffix = script_suffix(&status.script, &status.script_type);
            // An unreadable record is rewritten from the scan state.
            if self.sync_record_by_suffix(&suffix).is_some()
                || super::StorageBackend::get(self, meta(HISTORY_UNSEEDED, &suffix))?.is_some()
                || super::StorageBackend::get(self, meta("HISTORY_GENESIS_PENDING_V1", &suffix))?
                    .is_some()
            {
                continue;
            }
            let kind = match status.script_type {
                ScriptType::Lock => ScriptType::Lock,
                ScriptType::Type => ScriptType::Type,
            };
            let state = ScanIdentity::registered(self, &status.script, kind)
                .and_then(|identity| self.scan_state(&identity));
            let Ok(Some(state)) = state else {
                log::warn!(
                    "sync record backfill skipped script {}: no valid scan state",
                    hash_prefix(&suffix)
                );
                continue;
            };
            batch.put(
                &sync_record_key(&suffix),
                &SyncRecord {
                    floor: state.floor,
                    synced_to: state.settled,
                }
                .encode(),
            );
            written += 1;
        }
        if written > 0 {
            batch.commit()?;
            log::info!("sync records backfilled: {written}");
        }
        Ok(written)
    }
}

impl<S: LightClientStorage + ?Sized> SyncRecordStorage for S {}
