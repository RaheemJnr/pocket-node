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
//! - `rescan_sync_record` (explicit user action: `set_scripts` with a script
//!   flagged `rescan`): `synced_to` drops to the new start and the floor to at
//!   most it; nothing is ever raised;
//! - a write that deletes a script's rows above block X (rows found by
//!   `rollback_script_to_block`), or a reorg rollback (blocks above the fork are
//!   no longer canonical, whether or not rows were found): `synced_to` drops to
//!   at most X in the same batch. A drop below a non-zero `floor` leaves
//!   nothing the record covered: a registration rewind reseeds it from the
//!   registration it writes, and every other path withholds it (reads as
//!   unknown), so it never claims a start it never had, such as genesis. A
//!   scoped rollback that restarts the script from genesis withholds the
//!   record until genesis is indexed again, then (0, 0). Counted as
//!   `data_removed`.
//!
//! A rewind of the old cursor that deletes nothing (no rows above the new
//! start) leaves the record and is counted as `rewind_kept`. A registration
//! above the record is counted as `registration_gap`; the record stays behind
//! because the blocks in between are never filtered, unless the script has no
//! rows at all, in which case it is reseeded from the registration.
//!
//! Every write also stores the anchor it was derived from: the FILTER_SCRIPTS
//! cursor and the HISTORY_REGISTRATION_V1 value the same batch leaves behind,
//! and the scan epoch (`SCAN_EPOCH_V2`, absent on a store without scoped
//! scans). Every scoped reorg rollback writes a new epoch, so the epoch
//! changes even when a rollback leaves a script's cursor and registration
//! alone. A write in this build that changes the epoch restamps every record,
//! registered or not, in the same batch (`stage_sync_epoch`). A build without
//! this record (a downgrade) changes those keys without touching the record;
//! at the next open the anchor no longer matches and the record is rebuilt
//! from the old keys (`stale_rebuilt`).
//!
//! A record of a script that is no longer registered has no old keys to
//! rebuild from. It is kept only if this build unregistered the script: the
//! unregister checks the record against the full anchor while the old keys
//! still exist and marks it `unregistered` in the same batch. After that only
//! the epoch can be checked, so it is kept while its epoch matches and
//! otherwise deleted (reads as unknown): a rollback an older build made never
//! leaves it claiming removed blocks. An unregistered record without the mark
//! was left by an older build that unregistered the script without touching
//! the record, possibly after rewinding it and removing rows without changing
//! the epoch, so nothing proves it and it is withheld. A registered script
//! whose record still carries the mark was registered again by an older
//! build: its record is not proven either.
//!
//! A record is reported (`get_sync_state`) only while `SyncRecord::proven_by`
//! holds against the old keys committed at the same moment; otherwise it is
//! reported as unknown, even before the next open repairs it (for example
//! when the open's commit failed).
//!
//! When the code cannot prove what a record covers, it withholds the record
//! (reads as unknown) instead of carrying it forward: a cursor write whose
//! committed record no longer matches the committed old keys, a reorg that
//! meets an unregistered record of an older epoch, and a record whose read
//! fails while a batch stages it (that batch's epoch restamp never reloads
//! it). A registered script left without a record is rebuilt from its
//! validated scan state at the next open.
//!
//! A script waiting for genesis indexing (HISTORY_GENESIS_PENDING_V1) claims
//! nothing it has not indexed: a registration at block 0 withholds the record
//! unless it already covered genesis (floor 0), a reset to genesis withholds
//! it, and the batch that clears the marker after genesis is indexed writes
//! (0, 0) for a script left without one.
//!
//! Divergences are staged with the batch (`SyncStage`) and counted only after
//! it commits; a failed commit counts nothing.
//!
//! Value: byte 0 is the version (3), then `floor`, `synced_to`, a flag byte
//! (bit 0: anchor cursor present, bit 1: `resume_gap`, bit 2: anchor epoch
//! present, bit 3: `unregistered`), the anchor cursor (u64, big-endian), the anchor epoch (16 bytes,
//! zero when absent), then the anchor registration length (one byte, 0 for
//! none) and its bytes. A value of another version reads as no record and is
//! rebuilt at the next open. Older builds never read the key, so a downgrade
//! simply ignores it.
use super::{
    BatchWriter, IteratorDirection, IteratorStart, Key, KeyPrefix, LightClientStorage, ScriptType,
};
use ckb_types::{packed::Script, prelude::*};
use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicU64, Ordering};

pub(crate) const SYNC_RECORD: &str = "SYNC_V1";
const VERSION: u8 = 3;
/// Version, floor, synced_to, flags, cursor, epoch, registration length.
const HEADER: usize = 1 + 8 + 8 + 1 + 8 + 16 + 1;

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
    /// them): the record was rebuilt from the old keys, or deleted when the
    /// script is not registered.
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
    /// The scan epoch when the record was written; `None` on a store without
    /// scoped scans.
    pub epoch: Option<[u8; 16]>,
}

impl Anchor {
    /// The anchor the committed old keys give, from their raw values: the
    /// FILTER_SCRIPTS cursor, HISTORY_REGISTRATION_V1 and SCAN_EPOCH_V2.
    /// A malformed cursor or epoch reads as absent.
    pub(crate) fn from_raw(
        cursor: Option<Vec<u8>>,
        registration: Option<Vec<u8>>,
        epoch: Option<Vec<u8>>,
    ) -> Self {
        Self {
            cursor: cursor.and_then(|raw| raw.as_slice().try_into().ok().map(u64::from_be_bytes)),
            registration,
            epoch: epoch.and_then(|raw| raw.as_slice().try_into().ok()),
        }
    }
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
    /// This build unregistered the script, with the record proven by its full
    /// anchor in that batch (`stage_sync_unregister`). Cleared by every write
    /// of a registered script. Without it an unregistered record is never
    /// proven.
    pub unregistered: bool,
}

impl SyncRecord {
    /// The one rule for whether the committed old keys (`committed`) still
    /// prove this record. A registered script: the whole anchor (cursor,
    /// registration, epoch) must match and the record must not be marked
    /// `unregistered`, or something moved the old keys without the record.
    /// A script that is not registered has no old keys left: the record must
    /// be marked `unregistered` (this build checked the full anchor when it
    /// unregistered the script), and only a matching epoch shows that no
    /// rollback happened since. A record that is not proven reads as unknown.
    pub(crate) fn proven_by(&self, committed: &Anchor, registered: bool) -> bool {
        if registered {
            !self.unregistered && self.anchor == *committed
        } else {
            self.unregistered && self.anchor.epoch == committed.epoch
        }
    }

    fn encode(&self) -> Vec<u8> {
        let registration = self.anchor.registration.as_deref().unwrap_or(&[]);
        let flags = u8::from(self.anchor.cursor.is_some())
            | (u8::from(self.resume_gap) << 1)
            | (u8::from(self.anchor.epoch.is_some()) << 2)
            | (u8::from(self.unregistered) << 3);
        [
            vec![VERSION],
            self.floor.to_be_bytes().to_vec(),
            self.synced_to.to_be_bytes().to_vec(),
            vec![flags],
            self.anchor.cursor.unwrap_or(0).to_be_bytes().to_vec(),
            self.anchor.epoch.unwrap_or([0; 16]).to_vec(),
            vec![registration.len().min(255) as u8],
            registration[..registration.len().min(255)].to_vec(),
        ]
        .concat()
    }

    pub(crate) fn decode(raw: &[u8]) -> Option<Self> {
        if raw.len() < HEADER || raw[0] != VERSION || raw[17] > 15 {
            return None;
        }
        let floor = u64::from_be_bytes(raw[1..9].try_into().ok()?);
        let synced_to = u64::from_be_bytes(raw[9..17].try_into().ok()?);
        let cursor = u64::from_be_bytes(raw[18..26].try_into().ok()?);
        let epoch: [u8; 16] = raw[26..42].try_into().ok()?;
        let length = raw[42] as usize;
        if raw.len() != HEADER + length || floor > synced_to {
            return None;
        }
        Some(Self {
            floor,
            synced_to,
            anchor: Anchor {
                cursor: (raw[17] & 1 == 1).then_some(cursor),
                registration: (length > 0).then(|| raw[HEADER..].to_vec()),
                epoch: (raw[17] & 4 == 4).then_some(epoch),
            },
            resume_gap: raw[17] & 2 == 2,
            unregistered: raw[17] & 8 == 8,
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

/// Record writes and divergences staged for one batch. Staging reads go
/// through it first, so two writes to one record in a batch compose. The
/// divergences are counted and logged only once the batch commits.
#[derive(Default)]
pub(crate) struct SyncStage {
    records: HashMap<Vec<u8>, Option<SyncRecord>>,
    events: Vec<(Divergence, String)>,
}

impl SyncStage {
    pub(crate) fn put(&mut self, suffix: &[u8], record: SyncRecord) {
        self.records.insert(suffix.to_vec(), Some(record));
    }

    /// Withhold the record: the script reads as unknown.
    pub(crate) fn withhold(&mut self, suffix: &[u8]) {
        self.records.insert(suffix.to_vec(), None);
    }

    fn diverged(
        &mut self,
        kind: Divergence,
        suffix: &[u8],
        reason: &str,
        legacy: u64,
        record: &SyncRecord,
    ) {
        self.events.push((
            kind,
            format!(
                "({reason}): script {} legacy {legacy} record synced_to {} floor {}",
                hash_prefix(suffix),
                record.synced_to,
                record.floor,
            ),
        ));
    }

    /// Write the staged records into `batch` without committing it. The
    /// returned divergences must be published only after the commit succeeds.
    #[must_use]
    pub(crate) fn write<B: BatchWriter>(self, batch: &mut B) -> StagedDivergences {
        for (suffix, record) in self.records {
            match record {
                Some(record) => batch.put(&sync_record_key(&suffix), &record.encode()),
                None => batch.delete(&sync_record_key(&suffix)),
            }
        }
        StagedDivergences(self.events)
    }

    /// Write the staged records into `batch`, commit it, and only then count
    /// the divergences. A failed commit drops them.
    pub(crate) fn commit<B: BatchWriter>(self, mut batch: B) -> crate::error::Result<()> {
        let events = self.write(&mut batch);
        batch.commit()?;
        events.publish();
        Ok(())
    }
}

/// Divergences of a batch, published after it commits.
#[must_use]
pub(crate) struct StagedDivergences(Vec<(Divergence, String)>);

impl StagedDivergences {
    pub(crate) fn publish(self) {
        for (kind, line) in self.0 {
            let total = DIVERGENCES[kind.index()].fetch_add(1, Ordering::Relaxed) + 1;
            #[cfg(test)]
            TEST_DIVERGENCES.with(|count| {
                let mut counts = count.get();
                counts[kind.index()] += 1;
                count.set(counts);
            });
            log::info!("sync record {} {line} ({total} this run)", kind.name());
        }
    }
}

/// `record` lowered so it claims at most `kept_through`, or `None` when that
/// is below its floor: nothing it covered is left, and (X, X) would claim a
/// start it never had (at X = 0, genesis, which was never indexed). The
/// caller then withholds the record or reseeds it from the old keys.
fn lowered(record: &SyncRecord, kept_through: u64) -> Option<(u64, u64)> {
    (kept_through >= record.floor).then_some((record.floor, kept_through))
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

    /// The record as `stage` leaves it, else as committed.
    fn staged_sync_record(&self, stage: &SyncStage, suffix: &[u8]) -> Option<SyncRecord> {
        match stage.records.get(suffix) {
            Some(staged) => staged.clone(),
            None => self.sync_record_by_suffix(suffix),
        }
    }

    /// Like [`Self::staged_sync_record`], but a read error of the committed
    /// record withholds it in `stage` (so no later pass of this batch, such
    /// as the epoch restamp, reloads it) and reads as `None`. The bool is
    /// whether the record came from `stage` rather than from the store.
    fn staged_sync_record_or_withhold(
        &self,
        stage: &mut SyncStage,
        suffix: &[u8],
    ) -> (Option<SyncRecord>, bool) {
        if let Some(staged) = stage.records.get(suffix) {
            return (staged.clone(), true);
        }
        match super::StorageBackend::get(self, sync_record_key(suffix)) {
            Ok(raw) => (raw.as_deref().and_then(SyncRecord::decode), false),
            Err(error) => {
                log::warn!(
                    "sync record for script {} unreadable ({error}); withheld",
                    hash_prefix(suffix)
                );
                stage.withhold(suffix);
                (None, false)
            }
        }
    }

    /// Whether the record (as staged) already covers genesis (floor 0), so
    /// genesis was indexed for this script before. A registration at block 0
    /// of a script without such a record withholds the record until genesis
    /// is indexed.
    fn sync_covers_genesis(&self, stage: &SyncStage, suffix: &[u8]) -> bool {
        self.proven_sync_record(stage, suffix)
            .is_some_and(|record| record.floor == 0)
    }

    /// The record as `stage` leaves it (staged in this batch: trusted), else
    /// the committed one only while the committed old keys prove it
    /// ([`SyncRecord::proven_by`]). An unproven or unreadable record reads
    /// as `None`, so nothing carries its coverage forward.
    fn proven_sync_record(&self, stage: &SyncStage, suffix: &[u8]) -> Option<SyncRecord> {
        if let Some(staged) = stage.records.get(suffix) {
            return staged.clone();
        }
        let record =
            SyncRecord::decode(&super::StorageBackend::get(self, sync_record_key(suffix)).ok()??)?;
        let committed = self.sync_anchor(suffix).ok()?;
        let registered = committed.cursor.is_some();
        record.proven_by(&committed, registered).then_some(record)
    }

    /// A script about to lose its old keys (unregistered by `Delete`, or left
    /// out of an `All` registration): its record is checked against the full
    /// anchor while those keys still exist, in the same batch. A proven
    /// record is kept across an ordinary unregister and marked
    /// `unregistered`, the only proof an unregistered record can carry; an
    /// unproven one is withheld, since afterwards only its epoch could be
    /// checked. A record staged earlier in this batch is trusted and marked.
    fn stage_sync_unregister(&self, stage: &mut SyncStage, suffix: &[u8]) {
        if let Some(staged) = stage.records.get_mut(suffix) {
            if let Some(record) = staged {
                record.unregistered = true;
            }
            return;
        }
        let stored = super::StorageBackend::get(self, sync_record_key(suffix));
        if matches!(stored, Ok(None)) {
            return;
        }
        match self.proven_sync_record(stage, suffix) {
            Some(record) => stage.put(
                suffix,
                SyncRecord {
                    unregistered: true,
                    ..record
                },
            ),
            None => {
                log::warn!(
                    "sync record for script {} not proven by its old keys at unregister; withheld",
                    hash_prefix(suffix)
                );
                stage.withhold(suffix);
            }
        }
    }

    #[allow(dead_code)] // read by the shared core in sync diet step 2
    fn sync_record(&self, script: &Script, kind: &ScriptType) -> Option<SyncRecord> {
        self.sync_record_by_suffix(&script_suffix(script, kind))
    }

    /// The committed scan epoch; `None` on a store without scoped scans.
    fn sync_epoch(&self) -> crate::error::Result<Option<[u8; 16]>> {
        Ok(
            super::StorageBackend::get(self, Key::Meta(super::scan::SCAN_EPOCH).into_vec())?
                .and_then(|raw| raw.as_slice().try_into().ok()),
        )
    }

    /// The old keys as committed now.
    fn sync_anchor(&self, suffix: &[u8]) -> crate::error::Result<Anchor> {
        Ok(Anchor::from_raw(
            super::StorageBackend::get(self, meta("FILTER_SCRIPTS", suffix))?,
            super::StorageBackend::get(self, meta("HISTORY_REGISTRATION_V1", suffix))?,
            super::StorageBackend::get(self, Key::Meta(super::scan::SCAN_EPOCH).into_vec())?,
        ))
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
        // height(8) + tx index(4) + io index(4) + io type(1); a longer key is
        // a row of a script whose args extend these. Stops at the first
        // exact row. A read error counts as rows (keeps the record behind).
        let row_len = prefix.len() + 17;
        self.has_key_with_len(&prefix, row_len).unwrap_or(true)
    }

    /// Every key under the meta `name` prefix, as (suffix, value), or the read
    /// error. Never panics on a read error.
    fn try_meta_rows(&self, name: &str) -> crate::error::Result<Vec<(Vec<u8>, Vec<u8>)>> {
        let prefix = Key::Meta(name).into_vec();
        let starts = prefix.clone();
        Ok(self
            .try_collect_iterator(
                IteratorStart::From(prefix.clone()),
                IteratorDirection::Forward,
                Box::new(move |key| key.starts_with(&starts)),
                Box::new(|_, value| Some(value.to_vec())),
                usize::MAX,
            )?
            .into_iter()
            .map(|kv| (kv.key[prefix.len()..].to_vec(), kv.value))
            .collect())
    }

    fn put_sync_record(
        &self,
        stage: &mut SyncStage,
        suffix: &[u8],
        values: (u64, u64),
        anchor: Anchor,
    ) {
        self.put_sync_record_gap(stage, suffix, values, anchor, false);
    }

    fn put_sync_record_gap(
        &self,
        stage: &mut SyncStage,
        suffix: &[u8],
        (floor, synced_to): (u64, u64),
        anchor: Anchor,
        resume_gap: bool,
    ) {
        stage.put(
            suffix,
            SyncRecord {
                floor,
                synced_to,
                anchor,
                resume_gap,
                unregistered: false,
            },
        );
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
    ///
    /// A registration at block 0 waits for genesis indexing: unless the record
    /// already covered genesis, the caller withholds it
    /// (`SyncStage::withhold`) after this call.
    #[allow(clippy::too_many_arguments)]
    fn stage_sync_register(
        &self,
        stage: &mut SyncStage,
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
            // Restamped by `stage_sync_epoch` if this batch changes the epoch.
            epoch: self.sync_epoch().ok().flatten(),
        };
        let seeded = (floor.min(cursor), cursor);
        // Only a record the committed old keys prove (or one staged in this
        // batch) is carried forward; an unproven one is replaced by what this
        // registration writes, as if there were none.
        let Some(record) = self.proven_sync_record(stage, suffix) else {
            self.put_sync_record(stage, suffix, seeded, anchor);
            return;
        };
        let mut values = (record.floor, record.synced_to);
        if removed && cursor < record.synced_to {
            // Below the floor: what the old keys now say (the registration).
            values = lowered(&record, cursor).unwrap_or(seeded);
            stage.diverged(
                Divergence::DataRemoved,
                suffix,
                "rows deleted by a registration rewind",
                cursor,
                &record,
            );
        } else if cursor < record.synced_to && previous_cursor.map_or(true, |p| cursor < p) {
            stage.diverged(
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
            stage.diverged(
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
        self.put_sync_record(stage, suffix, values, anchor);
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
    /// record (unseeded, awaiting genesis, or not yet backfilled) gets none
    /// here.
    #[allow(clippy::too_many_arguments)]
    fn stage_sync_cursor(
        &self,
        stage: &mut SyncStage,
        suffix: &[u8],
        previous_cursor: Option<u64>,
        cursor: u64,
        kept_through: Option<u64>,
        registration: Option<&[u8]>,
        reason: &str,
    ) {
        let (Some(record), from_stage) = self.staged_sync_record_or_withhold(stage, suffix) else {
            return;
        };
        // The committed old keys this write starts from. A committed record
        // is carried forward only if it was derived from exactly them: a
        // write that moved them without the record (a downgrade, not yet
        // rechecked by an open) leaves it proving nothing, so it is withheld
        // and the next open rebuilds it. A record staged earlier in this
        // batch already describes the batch's own writes.
        let committed = match self.sync_anchor(suffix) {
            Ok(anchor) if from_stage || record.proven_by(&anchor, true) => anchor,
            Ok(_) => {
                log::warn!(
                    "sync record for script {} no longer matches the old keys; withheld",
                    hash_prefix(suffix)
                );
                stage.withhold(suffix);
                return;
            }
            Err(_) => {
                stage.withhold(suffix);
                return;
            }
        };
        let registration = registration.map(<[u8]>::to_vec).or(committed.registration);
        let epoch = committed.epoch;
        let mut values = (record.floor, record.synced_to);
        let mut resume_gap = false;
        match kept_through {
            Some(kept) if kept < record.synced_to => {
                stage.diverged(Divergence::DataRemoved, suffix, reason, cursor, &record);
                let Some(kept_values) = lowered(&record, kept) else {
                    stage.withhold(suffix);
                    return;
                };
                values = kept_values;
                resume_gap = cursor == kept.saturating_add(1);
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
                stage.diverged(Divergence::RewindKept, suffix, reason, cursor, &record);
            }
            None => {}
        }
        self.put_sync_record_gap(
            stage,
            suffix,
            values,
            Anchor {
                cursor: Some(cursor),
                registration,
                epoch,
            },
            resume_gap,
        );
    }

    /// Settled progress: [`Self::stage_sync_cursor`] with nothing deleted.
    fn stage_sync_progress(
        &self,
        stage: &mut SyncStage,
        suffix: &[u8],
        previous_cursor: Option<u64>,
        cursor: u64,
        reason: &str,
    ) {
        self.stage_sync_cursor(stage, suffix, previous_cursor, cursor, None, None, reason);
    }

    /// A script that is not registered (no old cursor) lost blocks above
    /// `kept_through` to a reorg. Its anchor is unchanged.
    fn stage_sync_unregistered_removed(
        &self,
        stage: &mut SyncStage,
        suffix: &[u8],
        kept_through: u64,
        reason: &str,
    ) {
        let (Some(record), from_stage) = self.staged_sync_record_or_withhold(stage, suffix) else {
            return;
        };
        // Written before a rollback this build never saw (its epoch is not
        // the committed one): nothing proves what it covers, so it is
        // withheld rather than lowered and restamped.
        let unregistered = |epoch| Anchor {
            cursor: None,
            registration: None,
            epoch,
        };
        match self.sync_epoch() {
            Ok(epoch) if from_stage || record.proven_by(&unregistered(epoch), false) => {}
            _ => {
                stage.diverged(
                    Divergence::StaleRebuilt,
                    suffix,
                    "unregistered record from before a rollback, withheld",
                    kept_through,
                    &record,
                );
                stage.withhold(suffix);
                return;
            }
        }
        if kept_through >= record.synced_to {
            return;
        }
        stage.diverged(
            Divergence::DataRemoved,
            suffix,
            reason,
            kept_through,
            &record,
        );
        // Still unregistered: the mark and the anchor are kept.
        match lowered(&record, kept_through) {
            Some((floor, synced_to)) => stage.put(
                suffix,
                SyncRecord {
                    floor,
                    synced_to,
                    resume_gap: false,
                    ..record
                },
            ),
            None => stage.withhold(suffix),
        }
    }

    /// The old code reset this script to genesis (floor 0, cursor 0) with
    /// `registration`, deleted every row above it and marked it pending
    /// genesis indexing (a scoped rollback that restarts from genesis). The
    /// record is withheld until genesis is indexed
    /// ([`Self::stage_sync_genesis_indexed`]).
    fn stage_sync_genesis_reset(&self, stage: &mut SyncStage, suffix: &[u8], reason: &str) {
        let (record, _) = self.staged_sync_record_or_withhold(stage, suffix);
        if let Some(record) = record.filter(|r| r.synced_to > 0) {
            stage.diverged(Divergence::DataRemoved, suffix, reason, 0, &record);
        }
        stage.withhold(suffix);
    }

    /// The batch that clears the HISTORY_GENESIS_PENDING_V1 marker of a
    /// registered script after genesis was indexed: a script without a record
    /// gets (0, 0). Only for a script at cursor 0 with a registration floor
    /// of 0 that is not flagged unseeded (the app seeds that one); anything
    /// else, or a read error, leaves no record (claims nothing). A record
    /// that already covered genesis is kept.
    fn stage_sync_genesis_indexed(&self, stage: &mut SyncStage, suffix: &[u8]) {
        if self.proven_sync_record(stage, suffix).is_some() {
            return;
        }
        let unseeded =
            super::StorageBackend::get(self, meta(super::scan::HISTORY_UNSEEDED, suffix));
        let (Ok(anchor), Ok(None)) = (self.sync_anchor(suffix), unseeded) else {
            return;
        };
        let floor = anchor.registration.as_deref().and_then(|r| r.get(..8));
        if anchor.cursor != Some(0) || floor != Some(&[0u8; 8][..]) {
            return;
        }
        self.put_sync_record(stage, suffix, (0, 0), anchor);
    }

    /// This batch writes a new scan epoch: every record, registered or not,
    /// staged or committed, is restamped with it in the same batch. Call after
    /// every other record write of the batch. On a read error the committed
    /// records keep their old epoch; the next open then rebuilds or deletes
    /// them, which claims less, never more.
    fn stage_sync_epoch(&self, stage: &mut SyncStage, epoch: [u8; 16]) {
        // A record this batch did not stage is restamped only if it carries
        // the epoch being replaced; one from an older epoch is left as is
        // (the next open withholds or rebuilds it). A record withheld in
        // this batch (a read error, or proven stale) is never reloaded.
        match (self.try_meta_rows(SYNC_RECORD), self.sync_epoch()) {
            (Ok(rows), Ok(previous)) => {
                for (suffix, raw) in rows {
                    if stage.records.contains_key(&suffix) {
                        continue;
                    }
                    match SyncRecord::decode(&raw) {
                        Some(record) if record.anchor.epoch == previous => {
                            stage.put(&suffix, record)
                        }
                        _ => {}
                    }
                }
            }
            (Err(error), _) | (_, Err(error)) => {
                log::warn!("sync records not restamped ({error}); the next open rechecks them")
            }
        }
        for record in stage.records.values_mut().flatten() {
            record.anchor.epoch = Some(epoch);
        }
    }

    /// `rescan(scripts)`: the only call that lowers a record without a
    /// deletion. Sets synced_to = `from` and floor = min(floor, `from`) (cursor
    /// convention, the same number a registration of the script carries as
    /// `block_number`), and returns how many records it changed. Called from
    /// `set_scripts` for a script the app flags `rescan` (the user chose an
    /// earlier start). The floor never rises: the coverage from the old floor
    /// up to `from` was real and stays claimed.
    ///
    /// It only lowers, and only a PROVEN record (the same check readers use:
    /// the old keys prove it, or this build unregistered the script and the
    /// epoch matches). With no record, an unproven one, or `from` at or above
    /// `synced_to`, it does nothing for that script (the registration reseeds
    /// as before): raising a record, or vouching for an unproven one, would
    /// claim blocks nobody scanned. A lowered unregistered record keeps its
    /// `unregistered` mark and anchor, so it stays proven until the
    /// registration lands and then registers from it.
    ///
    /// All scripts are staged and committed in ONE batch after every check
    /// succeeds: a storage error on any script leaves every record as it was.
    ///
    /// A rescan to block 0 of a record that does not cover genesis withholds
    /// the record instead (it reads as unknown): genesis is indexed by the
    /// registration at block 0 and may still be pending, and a record claiming
    /// (0, 0) would make that registration skip its genesis-pending rule.
    /// The registration reseeds the record as for a script with none.
    ///
    /// Why it exists: a registration below the record that deletes no rows is
    /// `Divergence::RewindKept` and keeps the old record. If that rescan is then
    /// interrupted (wallet switch, the script unregistered) before the cursor
    /// climbs back, the next registration would resume from the old `synced_to`
    /// and the blocks between `from` and the old floor would never be scanned.
    /// Lowering first closes that gap. It runs before the registration, so the
    /// registration at `from` finds cursor == `synced_to` and keeps the record.
    /// If the registration then fails, the record stays low: that only causes
    /// extra scanning, never skipped blocks.
    fn rescan_sync_records(
        &self,
        scripts: &[(&Script, &ScriptType, u64)],
    ) -> crate::error::Result<usize> {
        let mut stage = SyncStage::default();
        let mut lowered = 0;
        for (script, kind, from) in scripts {
            let suffix = script_suffix(script, kind);
            let record = match stage.records.get(&suffix) {
                // Staged earlier in this batch (a duplicate entry): trusted.
                Some(staged) => staged.clone(),
                None => {
                    let Some(raw) = super::StorageBackend::get(self, sync_record_key(&suffix))?
                    else {
                        continue;
                    };
                    let committed = self.sync_anchor(&suffix)?;
                    let registered = committed.cursor.is_some();
                    SyncRecord::decode(&raw)
                        .filter(|record| record.proven_by(&committed, registered))
                }
            };
            let Some(record) = record else { continue };
            if *from >= record.synced_to {
                continue;
            }
            if *from == 0 && record.floor != 0 {
                stage.withhold(&suffix);
            } else {
                stage.put(
                    &suffix,
                    SyncRecord {
                        floor: record.floor.min(*from),
                        synced_to: *from,
                        resume_gap: false,
                        ..record
                    },
                );
            }
            lowered += 1;
        }
        stage.commit(self.batch())?;
        Ok(lowered)
    }

    /// Store-open backfill and stale check, best effort: errors are logged and
    /// never fail startup. For each registered script:
    /// - a record whose anchor matches the old keys (and the scan epoch) is
    ///   left alone;
    /// - otherwise (missing, unreadable, or stale because a build without the
    ///   record moved the old keys or rolled back the chain) it is rebuilt
    ///   from SCAN_STATE_V2: floor = its floor, synced_to = its settled cursor;
    /// - scripts flagged HISTORY_UNSEEDED or awaiting genesis get none (a stale
    ///   one is deleted; the app seeds them by registering), as do scripts
    ///   whose keys cannot be read or whose scan state is invalid.
    ///
    /// For each record of a script that is not registered: kept while it is
    /// marked `unregistered` (this build unregistered the script) and its
    /// epoch matches the current one (no rollback since it was written);
    /// otherwise deleted, since nothing left proves what it covers. An
    /// unreadable one is deleted too.
    ///
    /// If the scripts, the records or the epoch cannot be listed, nothing is
    /// written. Runs after `prepare_scoped_scans`; idempotent. Returns records
    /// written.
    fn backfill_sync_records(&self) -> usize {
        use super::scan::{ScanIdentity, ScanStorage, HISTORY_UNSEEDED};
        let (scripts, records, epoch) = match (
            self.try_meta_rows("FILTER_SCRIPTS"),
            self.try_meta_rows(SYNC_RECORD),
            self.sync_epoch(),
        ) {
            (Ok(scripts), Ok(records), Ok(epoch)) => (scripts, records, epoch),
            _ => {
                log::warn!("sync record check skipped: scripts or records unreadable");
                return 0;
            }
        };
        let mut stage = SyncStage::default();
        let mut registered = HashSet::new();
        for (suffix, _) in scripts {
            let Some((script, kind)) = split_suffix(&suffix) else {
                log::warn!("sync record check skipped an unreadable script key");
                continue;
            };
            registered.insert(suffix.clone());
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
            if existing
                .as_ref()
                .is_some_and(|r| r.proven_by(&anchor, true))
            {
                continue;
            }
            if unseeded || genesis {
                if raw.is_some() {
                    stage.withhold(&suffix);
                }
                continue;
            }
            let state = ScanIdentity::registered(self, &script, kind)
                .and_then(|identity| self.scan_state(&identity));
            let Ok(Some(state)) = state else {
                log::warn!(
                    "sync record check skipped script {}: no valid scan state",
                    hash_prefix(&suffix)
                );
                if raw.is_some() {
                    stage.withhold(&suffix);
                }
                continue;
            };
            if let Some(stale) = &existing {
                stage.diverged(
                    Divergence::StaleRebuilt,
                    &suffix,
                    "old keys moved without the record",
                    state.settled,
                    stale,
                );
            }
            self.put_sync_record(&mut stage, &suffix, (state.floor, state.settled), anchor);
        }
        // Not registered: no old keys to rebuild from. Only the mark shows
        // that this build unregistered the script with the record proven,
        // and only the epoch that no rollback happened since.
        let unregistered = Anchor {
            cursor: None,
            registration: None,
            epoch,
        };
        for (suffix, raw) in records {
            if registered.contains(&suffix) {
                continue;
            }
            match SyncRecord::decode(&raw) {
                Some(record) if record.proven_by(&unregistered, false) => {}
                Some(record) => {
                    stage.diverged(
                        Divergence::StaleRebuilt,
                        &suffix,
                        if record.unregistered {
                            "unregistered record from before a rollback, withheld"
                        } else {
                            "record of a script an older build unregistered, withheld"
                        },
                        0,
                        &record,
                    );
                    stage.withhold(&suffix);
                }
                None => stage.withhold(&suffix),
            }
        }
        let written = stage.records.len();
        if written == 0 {
            return 0;
        }
        match stage.commit(self.batch()) {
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
