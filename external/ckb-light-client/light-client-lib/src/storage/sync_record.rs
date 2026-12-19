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
//!   `rollback_script_to_block`), or a reorg rollback (blocks above the fork are
//!   no longer canonical, whether or not rows were found): `synced_to` drops to
//!   at most X in the same batch, and a drop below `floor` leaves (X, X), or
//!   (0, 0) for a scoped rollback that restarts the script from genesis.
//!   Counted as `data_removed`.
//!
//! A rewind of the old cursor that deletes nothing (no rows above the new
//! start) leaves the record and is counted as `rewind_kept`. A registration
//! above the record is counted as `registration_gap`; the record stays behind
//! because the blocks in between are never filtered, unless the script has no
//! rows at all, in which case it is reseeded from the registration.
//!
//! Every write also stores the anchor it was derived from: the FILTER_SCRIPTS
//! cursor and the HISTORY_REGISTRATION_V1 value the same batch leaves behind.
//! A build without this record (a downgrade) changes those keys without
//! touching the record; at the next open the anchor no longer matches and the
//! record is rebuilt from the old keys (`stale_rebuilt`).
//!
//! Value: byte 0 is the version (2), then `floor`, `synced_to`, a cursor flag
//! byte and the anchor cursor (u64, big-endian), then the anchor registration
//! length (one byte, 0 for none) and its bytes. Older builds never read the
//! key, so a downgrade simply ignores it.
use super::{BatchWriter, Key, KeyPrefix, LightClientStorage, ScriptType};
use ckb_types::{packed::Script, prelude::*};
use std::sync::atomic::{AtomicU64, Ordering};

pub(crate) const SYNC_RECORD: &str = "SYNC_V1";
const VERSION: u8 = 2;

/// Why the record and the old keys disagree after a write.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Divergence {
    /// Rows deleted (or a reorg) below the record: the record was lowered.
    DataRemoved,
    /// The old cursor went back without deleting rows: the record was kept.
    RewindKept,
    /// The old code registered above the record.
    RegistrationGap,
    /// At open, the old keys had moved without the record (a downgrade wrote
    /// them): the record was rebuilt from the old keys.
    StaleRebuilt,
}

impl Divergence {
    pub const ALL: [Divergence; 4] = [
        Divergence::DataRemoved,
        Divergence::RewindKept,
        Divergence::RegistrationGap,
        Divergence::StaleRebuilt,
    ];

    pub fn name(self) -> &'static str {
        match self {
            Divergence::DataRemoved => "data_removed",
            Divergence::RewindKept => "rewind_kept",
            Divergence::RegistrationGap => "registration_gap",
            Divergence::StaleRebuilt => "stale_rebuilt",
        }
    }

    fn index(self) -> usize {
        self as usize
    }
}

/// Divergences since this process started, by kind. Diagnostic only.
static DIVERGENCES: [AtomicU64; 4] = [
    AtomicU64::new(0),
    AtomicU64::new(0),
    AtomicU64::new(0),
    AtomicU64::new(0),
];

/// Divergence counts since this process started.
pub fn divergence_counts() -> Vec<(Divergence, u64)> {
    Divergence::ALL
        .iter()
        .map(|kind| (*kind, DIVERGENCES[kind.index()].load(Ordering::Relaxed)))
        .collect()
}

/// The old keys a record was derived from.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Anchor {
    pub cursor: Option<u64>,
    pub registration: Option<Vec<u8>>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SyncRecord {
    pub floor: u64,
    pub synced_to: u64,
    pub anchor: Anchor,
    /// Set only by the legacy reorg rollback, which leaves the old cursor one
    /// above `synced_to` (on the removed fork block). The next progress write
    /// may then start from `synced_to + 1`. Every other write clears it, so a
    /// registration one above the record never counts as contiguous.
    pub resume_gap: bool,
}

impl SyncRecord {
    fn encode(&self) -> Vec<u8> {
        let registration = self.anchor.registration.as_deref().unwrap_or(&[]);
        [
            vec![VERSION],
            self.floor.to_be_bytes().to_vec(),
            self.synced_to.to_be_bytes().to_vec(),
            // Bit 0: anchor cursor present. Bit 1: `resume_gap`.
            vec![u8::from(self.anchor.cursor.is_some()) | (u8::from(self.resume_gap) << 1)],
            self.anchor.cursor.unwrap_or(0).to_be_bytes().to_vec(),
            vec![registration.len().min(255) as u8],
            registration[..registration.len().min(255)].to_vec(),
        ]
        .concat()
    }

    fn decode(raw: &[u8]) -> Option<Self> {
        if raw.len() < 27 || raw[0] != VERSION || raw[17] > 3 {
            return None;
        }
        let floor = u64::from_be_bytes(raw[1..9].try_into().ok()?);
        let synced_to = u64::from_be_bytes(raw[9..17].try_into().ok()?);
        let cursor = u64::from_be_bytes(raw[18..26].try_into().ok()?);
        let length = raw[26] as usize;
        if raw.len() != 27 + length || floor > synced_to {
            return None;
        }
        Some(Self {
            floor,
            synced_to,
            anchor: Anchor {
                cursor: (raw[17] & 1 == 1).then_some(cursor),
                registration: (length > 0).then(|| raw[27..].to_vec()),
            },
            resume_gap: raw[17] & 2 == 2,
        })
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

fn split_suffix(suffix: &[u8]) -> Option<(Script, ScriptType)> {
    let (&kind, script) = suffix.split_last()?;
    let kind = match kind {
        0 => ScriptType::Lock,
        1 => ScriptType::Type,
        _ => return None,
    };
    Some((Script::from_slice(script).ok()?, kind))
}

/// Script hash prefix for logs; never the script itself.
fn hash_prefix(suffix: &[u8]) -> String {
    split_suffix(suffix)
        .map(|(s, _)| {
            s.calc_script_hash().as_slice()[..4]
                .iter()
                .map(|b| format!("{b:02x}"))
                .collect()
        })
        .unwrap_or_else(|| "?".into())
}

#[cfg(test)]
thread_local! {
    // Per test thread, so parallel tests do not see each other's counts.
    static TEST_DIVERGENCES: std::cell::Cell<[u64; 4]> = const { std::cell::Cell::new([0; 4]) };
}

fn diverged(kind: Divergence, suffix: &[u8], reason: &str, legacy: u64, record: &SyncRecord) {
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

/// `record` lowered so it claims at most `kept_through`.
fn lowered(record: &SyncRecord, kept_through: u64) -> (u64, u64) {
    (record.floor.min(kept_through), kept_through)
}

pub(crate) trait SyncRecordStorage: LightClientStorage {
    /// The record for a key suffix (script bytes + kind byte). An unreadable
    /// value or a read error reads as no record.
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

    /// The old keys as committed now.
    fn sync_anchor(&self, suffix: &[u8]) -> crate::error::Result<Anchor> {
        let cursor = super::StorageBackend::get(self, meta("FILTER_SCRIPTS", suffix))?
            .and_then(|raw| raw.as_slice().try_into().ok().map(u64::from_be_bytes));
        let registration =
            super::StorageBackend::get(self, meta("HISTORY_REGISTRATION_V1", suffix))?;
        Ok(Anchor {
            cursor,
            registration,
        })
    }

    /// Whether the script keeps any exact cell or history row.
    fn script_has_any_rows(&self, script: &Script, kind: &ScriptType) -> bool {
        if self.script_has_cell_rows(script, kind) {
            return true;
        }
        let prefix = [
            vec![match kind {
                ScriptType::Lock => KeyPrefix::TxLockScript as u8,
                ScriptType::Type => KeyPrefix::TxTypeScript as u8,
            }],
            super::extract_raw_data(script),
        ]
        .concat();
        // height(8) + tx index(4) + io index(4) + io type(1)
        let row_len = prefix.len() + 17;
        let starts = prefix.clone();
        !self
            .collect_iterator(
                super::IteratorStart::From(prefix),
                super::IteratorDirection::Forward,
                Box::new(move |key| key.starts_with(&starts)),
                Box::new(move |key, _| (key.len() == row_len).then(|| key.to_vec())),
                1,
            )
            .is_empty()
    }

    fn put_sync_record(
        &self,
        batch: &mut Self::Batch,
        suffix: &[u8],
        values: (u64, u64),
        anchor: Anchor,
    ) {
        self.put_sync_record_gap(batch, suffix, values, anchor, false);
    }

    fn put_sync_record_gap(
        &self,
        batch: &mut Self::Batch,
        suffix: &[u8],
        (floor, synced_to): (u64, u64),
        anchor: Anchor,
        resume_gap: bool,
    ) {
        let record = SyncRecord {
            floor,
            synced_to,
            anchor,
            resume_gap,
        };
        batch.put(&sync_record_key(suffix), &record.encode());
    }

    /// Registration (`register(script, start_hint)`). `cursor` and
    /// `registration` are what the old code writes in this batch; `removed`:
    /// its rewind deleted rows above `cursor`.
    /// - No record: seeded at `floor` = registration floor, `synced_to` =
    ///   cursor (the effective start after the old code's clamps, so the record
    ///   never claims more than the old keys do).
    /// - A record is otherwise kept: lowered to `cursor` if rows were deleted;
    ///   counted (kept) if the cursor went back without deleting; above it
    ///   (a gap), kept unless the script has no rows at all, then reseeded.
    #[allow(clippy::too_many_arguments)]
    fn stage_sync_register(
        &self,
        batch: &mut Self::Batch,
        suffix: &[u8],
        previous_cursor: Option<u64>,
        floor: u64,
        cursor: u64,
        registration: &[u8],
        removed: bool,
    ) {
        let anchor = Anchor {
            cursor: Some(cursor),
            registration: Some(registration.to_vec()),
        };
        let seeded = (floor.min(cursor), cursor);
        let Some(record) = self.sync_record_by_suffix(suffix) else {
            self.put_sync_record(batch, suffix, seeded, anchor);
            return;
        };
        let mut values = (record.floor, record.synced_to);
        if removed && cursor < record.synced_to {
            values = lowered(&record, cursor);
            diverged(
                Divergence::DataRemoved,
                suffix,
                "rows deleted by a registration rewind",
                cursor,
                &record,
            );
        } else if cursor < record.synced_to && previous_cursor.map_or(true, |p| cursor < p) {
            diverged(
                Divergence::RewindKept,
                suffix,
                "registration below the record",
                cursor,
                &record,
            );
        } else if cursor > record.synced_to {
            // The blocks between are never filtered. With no rows at all there
            // is nothing the record could misdescribe: start again from here.
            let empty = split_suffix(suffix)
                .is_some_and(|(script, kind)| !self.script_has_any_rows(&script, &kind));
            if empty {
                values = seeded;
            }
            diverged(
                Divergence::RegistrationGap,
                suffix,
                if empty {
                    "registration above the record, reseeded (no rows)"
                } else {
                    "registration above the record"
                },
                cursor,
                &record,
            );
        }
        self.put_sync_record(batch, suffix, values, anchor);
    }

    /// A write of the old cursor in this batch. `previous_cursor`: the old
    /// cursor before it; `cursor`: the value written. `kept_through`: rows
    /// above this block were deleted (or the reorg made them non-canonical),
    /// so the record drops to at most it. Otherwise `synced_to` moves forward
    /// only, and only over a contiguous range (the old cursor was at most one
    /// above `synced_to` before this write: the legacy rollback leaves its
    /// cursor on the removed fork block, marked `resume_gap`; a registration one
    /// above the record is not); a lower cursor that deleted nothing
    /// keeps the record and is counted. `registration`: the value the batch
    /// writes, or `None` when it keeps the committed one. A script without a
    /// record (unseeded, or not yet backfilled) gets none here.
    #[allow(clippy::too_many_arguments)]
    fn stage_sync_cursor(
        &self,
        batch: &mut Self::Batch,
        suffix: &[u8],
        previous_cursor: Option<u64>,
        cursor: u64,
        kept_through: Option<u64>,
        registration: Option<&[u8]>,
        reason: &str,
    ) {
        let Some(record) = self.sync_record_by_suffix(suffix) else {
            return;
        };
        let registration = match registration {
            Some(value) => Some(value.to_vec()),
            None => match self.sync_anchor(suffix) {
                Ok(anchor) => anchor.registration,
                // Keep the old anchor: the next open rebuilds if it is wrong.
                Err(_) => record.anchor.registration.clone(),
            },
        };
        let mut values = (record.floor, record.synced_to);
        let mut resume_gap = false;
        match kept_through {
            Some(kept) if kept < record.synced_to => {
                values = lowered(&record, kept);
                resume_gap = cursor == kept.saturating_add(1);
                diverged(Divergence::DataRemoved, suffix, reason, cursor, &record);
            }
            Some(kept) => {
                // Nothing to lower, but the old cursor may still sit one above
                // the record on the removed block: progress may resume from it.
                resume_gap = cursor == kept.saturating_add(1) && kept == record.synced_to;
            }
            None if cursor > record.synced_to => {
                let contiguous = previous_cursor.is_some_and(|p| {
                    p <= record.synced_to
                        || (record.resume_gap && p == record.synced_to.saturating_add(1))
                });
                if contiguous {
                    values.1 = cursor;
                }
            }
            None if cursor < record.synced_to && previous_cursor.map_or(true, |p| cursor < p) => {
                diverged(Divergence::RewindKept, suffix, reason, cursor, &record);
            }
            None => {}
        }
        self.put_sync_record_gap(
            batch,
            suffix,
            values,
            Anchor {
                cursor: Some(cursor),
                registration,
            },
            resume_gap,
        );
    }

    /// Settled progress: [`Self::stage_sync_cursor`] with nothing deleted.
    fn stage_sync_progress(
        &self,
        batch: &mut Self::Batch,
        suffix: &[u8],
        previous_cursor: Option<u64>,
        cursor: u64,
        reason: &str,
    ) {
        self.stage_sync_cursor(batch, suffix, previous_cursor, cursor, None, None, reason);
    }

    /// A script that is not registered (no old cursor) lost blocks above
    /// `kept_through` to a reorg. Its anchor is unchanged.
    fn stage_sync_unregistered_removed(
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
        diverged(
            Divergence::DataRemoved,
            suffix,
            reason,
            kept_through,
            &record,
        );
        let values = lowered(&record, kept_through);
        self.put_sync_record(batch, suffix, values, record.anchor);
    }

    /// The old code reset this script to (floor, synced_to) with `registration`
    /// and deleted every row above it (a scoped rollback that restarts from
    /// genesis): the record matches what the old keys now say.
    fn stage_sync_reset(
        &self,
        batch: &mut Self::Batch,
        suffix: &[u8],
        (floor, synced_to): (u64, u64),
        registration: &[u8],
        reason: &str,
    ) {
        let Some(record) = self.sync_record_by_suffix(suffix) else {
            return;
        };
        if (record.floor, record.synced_to) != (floor, synced_to) {
            diverged(Divergence::DataRemoved, suffix, reason, synced_to, &record);
        }
        self.put_sync_record(
            batch,
            suffix,
            (floor, synced_to),
            Anchor {
                cursor: Some(synced_to),
                registration: Some(registration.to_vec()),
            },
        );
    }

    /// `rescan(script, from)`: the only call that lowers a record without a
    /// deletion. Sets floor = synced_to = `from` (cursor convention). Reserved
    /// for an explicit user action; nothing calls it yet.
    #[allow(dead_code)]
    fn rescan_sync_record(
        &self,
        script: &Script,
        kind: &ScriptType,
        from: u64,
    ) -> crate::error::Result<()> {
        let suffix = script_suffix(script, kind);
        let anchor = self.sync_anchor(&suffix)?;
        let mut batch = self.batch();
        self.put_sync_record(&mut batch, &suffix, (from, from), anchor);
        batch.commit()
    }

    /// Store-open backfill and stale check, best effort: errors are logged and
    /// never fail startup. For each registered script:
    /// - a record whose anchor matches the old keys is left alone;
    /// - otherwise (missing, unreadable, or stale because a build without the
    ///   record moved the old keys) it is rebuilt from SCAN_STATE_V2: floor =
    ///   its floor, synced_to = its settled cursor;
    /// - scripts flagged HISTORY_UNSEEDED or awaiting genesis get none (a stale
    ///   one is deleted; the app seeds them by registering), as do scripts
    ///   whose keys cannot be read or whose scan state is invalid.
    ///
    /// Runs after `prepare_scoped_scans`; idempotent. Returns records written.
    fn backfill_sync_records(&self) -> usize {
        use super::scan::{ScanIdentity, ScanStorage, HISTORY_UNSEEDED};
        let mut batch = self.batch();
        let mut written = 0;
        for status in self.get_filter_scripts() {
            let suffix = script_suffix(&status.script, &status.script_type);
            let read = |key: Vec<u8>| super::StorageBackend::get(self, key);
            let (raw, unseeded, genesis, anchor) = match (
                read(sync_record_key(&suffix)),
                read(meta(HISTORY_UNSEEDED, &suffix)),
                read(meta("HISTORY_GENESIS_PENDING_V1", &suffix)),
                self.sync_anchor(&suffix),
            ) {
                (Ok(raw), Ok(unseeded), Ok(genesis), Ok(anchor)) => {
                    (raw, unseeded.is_some(), genesis.is_some(), anchor)
                }
                _ => {
                    log::warn!(
                        "sync record check skipped script {}: read error",
                        hash_prefix(&suffix)
                    );
                    continue;
                }
            };
            let existing = raw.as_deref().and_then(SyncRecord::decode);
            if existing.as_ref().is_some_and(|r| r.anchor == anchor) {
                continue;
            }
            if unseeded || genesis {
                if raw.is_some() {
                    batch.delete(&sync_record_key(&suffix));
                    written += 1;
                }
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
                    "sync record check skipped script {}: no valid scan state",
                    hash_prefix(&suffix)
                );
                if raw.is_some() {
                    batch.delete(&sync_record_key(&suffix));
                    written += 1;
                }
                continue;
            };
            if let Some(stale) = &existing {
                diverged(
                    Divergence::StaleRebuilt,
                    &suffix,
                    "old keys moved without the record",
                    state.settled,
                    stale,
                );
            }
            self.put_sync_record(&mut batch, &suffix, (state.floor, state.settled), anchor);
            written += 1;
        }
        if written == 0 {
            return 0;
        }
        match batch.commit() {
            Ok(()) => {
                log::info!("sync records backfilled or rebuilt: {written}");
                written
            }
            Err(error) => {
                log::warn!("sync record backfill deferred: {error}");
                0
            }
        }
    }
}

impl<S: LightClientStorage + ?Sized> SyncRecordStorage for S {}
