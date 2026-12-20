// Storage trait - unified interface for all storage backends (RocksDB, SQLite, IndexedDB)
//
// This trait builds on top of StorageBackend to provide business logic with default
// implementations. Storage backends only need to implement StorageBackend.

use super::scan::{ScanIdentity, ScanStorage, SCAN_EPOCH, SCAN_STATE};
use super::sync_record::{script_suffix, SyncRecordStorage, SyncStage};
use std::collections::{HashMap, HashSet};

use super::{
    backend::{BatchWriter, StorageBackend},
    db::{IteratorDirection, IteratorStart},
    parse_matched_blocks, BlockNumber, Byte32, CellIndex, CellType, CpIndex, HeaderWithExtension,
    Key, KeyPrefix, MatchedBlock, MatchedBlocks, OutputIndex, Script, ScriptStatus, ScriptType,
    SetScriptsCommand, TxIndex, Value, WrappedBlockView, FILTER_SCRIPTS_KEY, GENESIS_BLOCK_KEY,
    LAST_N_HEADERS_KEY, LAST_STATE_KEY, MATCHED_FILTER_BLOCKS_KEY, MAX_CHECK_POINT_INDEX,
    MIN_FILTERED_BLOCK_NUMBER,
};
use ckb_types::{
    core::HeaderView,
    packed::{self, Block, Header, Transaction},
    prelude::*,
    utilities::{build_filter_data, calc_filter_hash},
    U256,
};

/// Kept when a script is unregistered while its cells remain: the block those
/// cells were scanned through.
fn dormant_coverage_key(suffix: &[u8]) -> Vec<u8> {
    [Key::Meta("HISTORY_DORMANT_V1").into_vec(), suffix.to_vec()].concat()
}

/// High-level storage trait that provides business logic
///
/// This trait extends `StorageBackend` with higher-level operations.
/// All methods have default implementations that use the low-level
/// `StorageBackend` methods, so backends only need to implement `StorageBackend`.
pub trait LightClientStorage: StorageBackend {
    // ========== Filter scripts management ==========

    /// Check if filter scripts are empty
    fn is_filter_scripts_empty(&self) -> bool {
        let key_prefix = Key::Meta(FILTER_SCRIPTS_KEY).into_vec();
        let results = self.collect_iterator(
            IteratorStart::From(key_prefix.clone()),
            IteratorDirection::Forward,
            Box::new(move |key| key.starts_with(&key_prefix)),
            Box::new(|_key, value| Some(value.to_vec())),
            1,
        );
        results.is_empty()
    }

    /// Get all filter scripts
    fn get_filter_scripts(&self) -> Vec<ScriptStatus> {
        let key_prefix = Key::Meta(FILTER_SCRIPTS_KEY).into_vec();
        let key_prefix_clone = key_prefix.clone();
        let results = self.collect_iterator(
            IteratorStart::From(key_prefix.clone()),
            IteratorDirection::Forward,
            Box::new(move |key| key.starts_with(&key_prefix_clone)),
            Box::new(|_key, value| Some(value.to_vec())),
            usize::MAX,
        );

        results
            .into_iter()
            .map(|kv| {
                let key = &kv.key;
                let value = &kv.value;
                let script = Script::from_slice(&key[key_prefix.len()..key.len() - 1])
                    .expect("stored Script");
                let script_type = match key[key.len() - 1] {
                    0 => ScriptType::Lock,
                    1 => ScriptType::Type,
                    _ => panic!("invalid script type"),
                };
                let block_number = BlockNumber::from_be_bytes(
                    value.as_slice().try_into().expect("stored BlockNumber"),
                );
                ScriptStatus {
                    script,
                    script_type,
                    block_number,
                }
            })
            .collect()
    }

    /// Update filter scripts
    fn update_filter_scripts(&self, scripts: Vec<ScriptStatus>, command: SetScriptsCommand) {
        // Collapse duplicates before staging any state. The lowest requested
        // floor preserves every caller's requested coverage, independent of order,
        // and prevents a later duplicate from stranding a genesis marker.
        let mut positions: HashMap<(Vec<u8>, u8), usize> = HashMap::new();
        let mut effective = Vec::<ScriptStatus>::new();
        for status in scripts {
            let key = (
                status.script.as_slice().to_vec(),
                match status.script_type {
                    ScriptType::Lock => 0,
                    ScriptType::Type => 1,
                },
            );
            if let Some(&index) = positions.get(&key) {
                effective[index].block_number =
                    effective[index].block_number.min(status.block_number);
            } else {
                positions.insert(key, effective.len());
                effective.push(status);
            }
        }
        let mut scripts = effective;
        // A start above what a script has really scanned would open an unscanned
        // gap over the cells it already keeps: a spend inside the gap is never
        // seen and the cell is served as live. Clamp it to the scanned point.
        // A balance the user had is never hidden to honour a later start, so
        // the start never moves above what the script has scanned.
        if !matches!(command, SetScriptsCommand::Delete) {
            for status in scripts.iter_mut() {
                // No cursor and no dormant record (a wallet removed before dormant
                // records existed) but cells kept: coverage cannot be proved, so
                // rewind to the lowest retained cell. Nothing retained: keep the
                // request.
                let Some(point) = self
                    .script_scanned_point(&status.script, &status.script_type)
                    .or_else(|| self.script_lowest_cell_block(&status.script, &status.script_type))
                else {
                    continue;
                };
                if status.block_number > point
                    && self.script_has_cell_rows(&status.script, &status.script_type)
                {
                    log::warn!(
                        "registration start {} is above the scanned point {}; clamped",
                        status.block_number,
                        point
                    );
                    status.block_number = point;
                }
            }
        }
        // Track the resulting set, including PARTIAL's untouched scripts and
        // any conservative clamp applied while rewinding each new registration.
        let mut resulting: HashMap<Vec<u8>, u64> = self
            .get_filter_scripts()
            .into_iter()
            .map(|ss| {
                let key = [
                    Key::Meta(FILTER_SCRIPTS_KEY).into_vec(),
                    ss.script.as_slice().to_vec(),
                    vec![match ss.script_type {
                        ScriptType::Lock => 0,
                        ScriptType::Type => 1,
                    }],
                ]
                .concat();
                (key, ss.block_number)
            })
            .collect();
        // Legacy cursors before this registration, for the sync record (SYNC_V1).
        let previous_cursors = resulting.clone();
        let mut should_filter_genesis_block = false;
        let mut genesis_pending = Vec::new();
        let mut batch = self.batch();
        let mut stage = SyncStage::default();
        let key_prefix = Key::Meta(FILTER_SCRIPTS_KEY).into_vec();

        let registration_nonce: [u8; 16] = rand::random();
        let registration_prefix = Key::Meta("HISTORY_REGISTRATION_V1").into_vec();
        match command {
            SetScriptsCommand::All => {
                resulting.clear();
                should_filter_genesis_block = scripts.iter().any(|ss| ss.block_number == 0);

                // Delete all existing filter scripts
                let key_prefix_clone = key_prefix.clone();
                let existing_keys = self.collect_iterator(
                    IteratorStart::From(key_prefix.clone()),
                    IteratorDirection::Forward,
                    Box::new(move |key| key.starts_with(&key_prefix_clone)),
                    Box::new(|_key, value| Some(value.to_vec())),
                    usize::MAX,
                );

                for kv in existing_keys {
                    self.stage_sync_unregister(&mut stage, &kv.key[key_prefix.len()..]);
                    batch.delete(&kv.key);
                    self.stage_dormant_coverage(&mut batch, &kv.key[key_prefix.len()..]);
                    let mut registration_key = registration_prefix.clone();
                    registration_key.extend_from_slice(&kv.key[key_prefix.len()..]);
                    batch.delete(&registration_key);
                    batch.delete(
                        &[
                            Key::Meta(SCAN_STATE).into_vec(),
                            registration_key[registration_prefix.len()..].to_vec(),
                        ]
                        .concat(),
                    );
                    batch.delete(
                        &[
                            Key::Meta("HISTORY_GENESIS_PENDING_V1").into_vec(),
                            registration_key[registration_prefix.len()..].to_vec(),
                        ]
                        .concat(),
                    );
                    let segment_key = [
                        Key::Meta("HISTORY_SEGMENT_V1").into_vec(),
                        registration_key[registration_prefix.len()..].to_vec(),
                    ]
                    .concat();
                    batch.delete(&segment_key);
                }

                // Insert new scripts
                for mut ss in scripts {
                    let removed = self.rewind_after_registration(&mut ss, &mut batch, None);
                    should_filter_genesis_block |= ss.block_number == 0;
                    let key = [
                        key_prefix.as_ref(),
                        ss.script.as_slice(),
                        match ss.script_type {
                            ScriptType::Lock => &[0],
                            ScriptType::Type => &[1],
                        },
                    ]
                    .concat();
                    resulting.insert(key.clone(), ss.block_number);
                    batch.put(&key, &ss.block_number.to_be_bytes());
                    let mut registration_key = registration_prefix.clone();
                    registration_key.extend_from_slice(&key[key_prefix.len()..]);
                    let registration_floor = self.history_registration_start(&ss, &key);
                    let mut registration = registration_floor.to_be_bytes().to_vec();
                    registration.extend_from_slice(&registration_nonce);
                    batch.put(&registration_key, &registration);
                    let covered_genesis =
                        self.sync_covers_genesis(&stage, &key[key_prefix.len()..]);
                    self.stage_sync_register(
                        &mut stage,
                        &key[key_prefix.len()..],
                        previous_cursors.get(&key).copied(),
                        registration_floor,
                        ss.block_number,
                        &registration,
                        removed,
                    );
                    self.stage_scoped_registration(
                        &mut batch,
                        &key[key_prefix.len()..],
                        &registration,
                        ss.block_number,
                    )
                    .expect("stage scoped registration");
                    let segment_key = [
                        Key::Meta("HISTORY_SEGMENT_V1").into_vec(),
                        key[key_prefix.len()..].to_vec(),
                    ]
                    .concat();
                    batch.put(&segment_key, &registration);
                    // A registration seeds this script; it is no longer unseeded.
                    batch.delete(
                        &[
                            Key::Meta(super::scan::HISTORY_UNSEEDED).into_vec(),
                            key[key_prefix.len()..].to_vec(),
                        ]
                        .concat(),
                    );
                    batch.delete(&dormant_coverage_key(&key[key_prefix.len()..]));
                    super::consumed_repair::stage_done_for_fresh_script(
                        self,
                        &mut batch,
                        &ss.script,
                        &ss.script_type,
                        &dormant_coverage_key(&key[key_prefix.len()..]),
                    );
                    if ss.block_number == 0 && !covered_genesis {
                        // Genesis is not indexed for this script yet: no
                        // record until the marker below is cleared.
                        stage.withhold(&key[key_prefix.len()..]);
                    }
                    if ss.block_number == 0 {
                        let pending = [
                            Key::Meta("HISTORY_GENESIS_PENDING_V1").into_vec(),
                            key[key_prefix.len()..].to_vec(),
                        ]
                        .concat();
                        batch.put(&pending, &registration_nonce);
                        genesis_pending.push(pending);
                    }
                }
            }
            SetScriptsCommand::Partial => {
                if scripts.is_empty() {
                    return;
                }
                let min_script_block_number = scripts.iter().map(|ss| ss.block_number).min();
                should_filter_genesis_block = min_script_block_number == Some(0);

                for mut ss in scripts {
                    let removed = self.rewind_after_registration(&mut ss, &mut batch, None);
                    should_filter_genesis_block |= ss.block_number == 0;
                    let key = [
                        key_prefix.as_ref(),
                        ss.script.as_slice(),
                        match ss.script_type {
                            ScriptType::Lock => &[0],
                            ScriptType::Type => &[1],
                        },
                    ]
                    .concat();
                    resulting.insert(key.clone(), ss.block_number);
                    batch.put(&key, &ss.block_number.to_be_bytes());
                    let mut registration_key = registration_prefix.clone();
                    registration_key.extend_from_slice(&key[key_prefix.len()..]);
                    let registration_floor = self.history_registration_start(&ss, &key);
                    let mut registration = registration_floor.to_be_bytes().to_vec();
                    registration.extend_from_slice(&registration_nonce);
                    batch.put(&registration_key, &registration);
                    let covered_genesis =
                        self.sync_covers_genesis(&stage, &key[key_prefix.len()..]);
                    self.stage_sync_register(
                        &mut stage,
                        &key[key_prefix.len()..],
                        previous_cursors.get(&key).copied(),
                        registration_floor,
                        ss.block_number,
                        &registration,
                        removed,
                    );
                    self.stage_scoped_registration(
                        &mut batch,
                        &key[key_prefix.len()..],
                        &registration,
                        ss.block_number,
                    )
                    .expect("stage scoped registration");
                    let segment_key = [
                        Key::Meta("HISTORY_SEGMENT_V1").into_vec(),
                        key[key_prefix.len()..].to_vec(),
                    ]
                    .concat();
                    batch.put(&segment_key, &registration);
                    // A registration seeds this script; it is no longer unseeded.
                    batch.delete(
                        &[
                            Key::Meta(super::scan::HISTORY_UNSEEDED).into_vec(),
                            key[key_prefix.len()..].to_vec(),
                        ]
                        .concat(),
                    );
                    batch.delete(&dormant_coverage_key(&key[key_prefix.len()..]));
                    super::consumed_repair::stage_done_for_fresh_script(
                        self,
                        &mut batch,
                        &ss.script,
                        &ss.script_type,
                        &dormant_coverage_key(&key[key_prefix.len()..]),
                    );
                    if ss.block_number == 0 && !covered_genesis {
                        // Genesis is not indexed for this script yet: no
                        // record until the marker below is cleared.
                        stage.withhold(&key[key_prefix.len()..]);
                    }
                    if ss.block_number == 0 {
                        let pending = [
                            Key::Meta("HISTORY_GENESIS_PENDING_V1").into_vec(),
                            key[key_prefix.len()..].to_vec(),
                        ]
                        .concat();
                        batch.put(&pending, &registration_nonce);
                        genesis_pending.push(pending);
                    }
                }
            }
            SetScriptsCommand::Delete => {
                if scripts.is_empty() {
                    return;
                }

                for ss in scripts {
                    let key = [
                        key_prefix.as_ref(),
                        ss.script.as_slice(),
                        match ss.script_type {
                            ScriptType::Lock => &[0],
                            ScriptType::Type => &[1],
                        },
                    ]
                    .concat();
                    resulting.remove(&key);
                    self.stage_sync_unregister(&mut stage, &key[key_prefix.len()..]);
                    self.stage_dormant_coverage(&mut batch, &key[key_prefix.len()..]);
                    batch.delete(&key);
                    let mut registration_key = registration_prefix.clone();
                    registration_key.extend_from_slice(&key[key_prefix.len()..]);
                    batch.delete(&registration_key);
                    batch.delete(
                        &[
                            Key::Meta(SCAN_STATE).into_vec(),
                            registration_key[registration_prefix.len()..].to_vec(),
                        ]
                        .concat(),
                    );
                    batch.delete(
                        &[
                            Key::Meta("HISTORY_GENESIS_PENDING_V1").into_vec(),
                            registration_key[registration_prefix.len()..].to_vec(),
                        ]
                        .concat(),
                    );
                    let segment_key = [
                        Key::Meta("HISTORY_SEGMENT_V1").into_vec(),
                        registration_key[registration_prefix.len()..].to_vec(),
                    ]
                    .concat();
                    batch.delete(&segment_key);
                }
            }
        }

        // The frontier and matched-work reset are part of registration's
        // transaction. A crash must never expose rolled-back indexes under the
        // old high frontier, which the filter handler may copy into scripts.
        if let Some(number) = resulting.values().min() {
            batch.put(
                &Key::Meta(MIN_FILTERED_BLOCK_NUMBER).into_vec(),
                &number.to_le_bytes(),
            );
        }
        let matched_prefix = Key::Meta(MATCHED_FILTER_BLOCKS_KEY).into_vec();
        for kv in self.collect_iterator(
            IteratorStart::From(matched_prefix.clone()),
            IteratorDirection::Forward,
            Box::new(move |key| key.starts_with(&matched_prefix)),
            Box::new(|_key, value| Some(value.to_vec())),
            usize::MAX,
        ) {
            batch.delete(&kv.key);
        }
        stage.commit(batch).expect("batch commit should be ok");

        if should_filter_genesis_block {
            if StorageBackend::get(self, Key::Meta(SCAN_EPOCH).into_vec())
                .expect("read scan epoch")
                .is_some()
            {
                self.finish_scoped_genesis().expect("finish scoped genesis");
                return;
            }
            let block = self.get_genesis_block();
            self.filter_block_unscanned(block);
            // Genesis filtering commits its own index batch. A crash before this
            // marker removal causes a safe repeat on the next recovery registration.
            let mut settled = self.batch();
            let mut stage = SyncStage::default();
            let pending_prefix = Key::Meta("HISTORY_GENESIS_PENDING_V1").into_vec();
            for key in genesis_pending {
                self.stage_sync_genesis_indexed(&mut stage, &key[pending_prefix.len()..]);
                settled.delete(&key);
            }
            stage
                .commit(settled)
                .expect("genesis completion commit should be ok");
        }
    }

    /// The block through which a script's indexed rows are really scanned: its
    /// settled scan point while registered, or the dormant record kept when it
    /// was unregistered with cells still retained. `None` if nothing is known.
    fn script_scanned_point(&self, script: &Script, kind: &ScriptType) -> Option<u64> {
        let suffix = [
            script.as_slice(),
            match kind {
                ScriptType::Lock => &[0],
                ScriptType::Type => &[1],
            },
        ]
        .concat();
        let cursor = StorageBackend::get(
            self,
            [Key::Meta(FILTER_SCRIPTS_KEY).into_vec(), suffix.clone()].concat(),
        )
        .ok()
        .flatten();
        let Some(cursor) = cursor else {
            let dormant = StorageBackend::get(self, dormant_coverage_key(&suffix))
                .ok()
                .flatten()?;
            return Some(u64::from_be_bytes(dormant.as_slice().try_into().ok()?));
        };
        let cursor = u64::from_be_bytes(cursor.as_slice().try_into().ok()?);
        if StorageBackend::get(self, Key::Meta(SCAN_EPOCH).into_vec())
            .ok()
            .flatten()
            .is_some()
        {
            let kind = match kind {
                ScriptType::Lock => ScriptType::Lock,
                ScriptType::Type => ScriptType::Type,
            };
            if let Some(state) = ScanIdentity::registered(self, script, kind)
                .ok()
                .and_then(|identity| self.scan_state(&identity).ok().flatten())
            {
                return Some(state.settled.min(cursor));
            }
        }
        Some(cursor)
    }

    /// Whether the script still has any kept live-cell row. Exact match on the
    /// full script: a longer script sharing the raw prefix does not count.
    /// Stops at the first exact row, never collecting a longer-args
    /// neighbour's rows. A read error counts as rows: the answer that never
    /// lets a registration start above the scanned point and keeps the sync
    /// record behind.
    fn script_has_cell_rows(&self, script: &Script, kind: &ScriptType) -> bool {
        let prefix = [
            vec![match kind {
                ScriptType::Lock => KeyPrefix::CellLockScript as u8,
                ScriptType::Type => KeyPrefix::CellTypeScript as u8,
            }],
            super::extract_raw_data(script),
        ]
        .concat();
        // height(8) + tx index(4) + output index(4)
        let row_len = prefix.len() + 16;
        self.has_key_with_len(&prefix, row_len)
            .unwrap_or_else(|error| {
                log::warn!("cell row check failed ({error}); counted as rows");
                true
            })
    }

    /// The block of the lowest live-cell row the script keeps (exact script match).
    fn script_lowest_cell_block(&self, script: &Script, kind: &ScriptType) -> Option<u64> {
        let prefix = [
            vec![match kind {
                ScriptType::Lock => KeyPrefix::CellLockScript as u8,
                ScriptType::Type => KeyPrefix::CellTypeScript as u8,
            }],
            super::extract_raw_data(script),
        ]
        .concat();
        let row_len = prefix.len() + 16;
        let starts = prefix.clone();
        let prefix_len = prefix.len();
        // Keys sort by block number right after the script, so the first exact
        // row is the lowest.
        self.collect_iterator(
            IteratorStart::From(prefix),
            IteratorDirection::Forward,
            Box::new(move |key| key.starts_with(&starts)),
            Box::new(move |key, _| (key.len() == row_len).then(|| key.to_vec())),
            1,
        )
        .first()
        .and_then(|kv| kv.key.get(prefix_len..prefix_len + 8))
        .and_then(|bytes| <[u8; 8]>::try_from(bytes).ok())
        .map(u64::from_be_bytes)
    }

    /// Unregistering a script keeps its cells, so remember how far they were
    /// scanned: a later registration may not start above it (see the clamp in
    /// `update_filter_scripts`). Only written while cells are retained.
    fn stage_dormant_coverage(&self, batch: &mut Self::Batch, suffix: &[u8]) {
        let Some((&kind, script)) = suffix.split_last() else {
            return;
        };
        let (Ok(script), true) = (Script::from_slice(script), kind <= 1) else {
            return;
        };
        let kind = if kind == 0 {
            ScriptType::Lock
        } else {
            ScriptType::Type
        };
        let Some(point) = self.script_scanned_point(&script, &kind) else {
            return;
        };
        if self.script_has_cell_rows(&script, &kind) {
            batch.put(&dormant_coverage_key(suffix), &point.to_be_bytes());
        }
    }

    /// A segment is created atomically with a current-code registration. Legacy
    /// cursors without this marker cannot establish any historical coverage.
    /// Script progress is combined with global filtering and unsettled matches;
    /// rollback rewinds these cursors before they can authorize another segment.
    fn history_segment_coverage(&self, status: &ScriptStatus) -> Option<(u64, u64)> {
        if StorageBackend::get(self, Key::Meta(SCAN_EPOCH).into_vec())
            .ok()?
            .is_some()
        {
            let kind = match status.script_type {
                ScriptType::Lock => ScriptType::Lock,
                ScriptType::Type => ScriptType::Type,
            };
            let identity = ScanIdentity::registered(self, &status.script, kind).ok()?;
            let state = self.scan_state(&identity).ok()??;
            return Some((state.floor, state.settled));
        }
        let suffix = [
            status.script.as_slice(),
            match status.script_type {
                ScriptType::Lock => &[0],
                ScriptType::Type => &[1],
            },
        ]
        .concat();
        let read = |name: &str| {
            StorageBackend::get(self, [Key::Meta(name).into_vec(), suffix.clone()].concat())
                .ok()
                .flatten()
        };
        if read("HISTORY_GENESIS_PENDING_V1").is_some() {
            return None;
        }
        let registration = read("HISTORY_REGISTRATION_V1")?;
        if registration.len() != 24 || read("HISTORY_SEGMENT_V1")? != registration {
            return None;
        }
        let floor = u64::from_be_bytes(registration[..8].try_into().ok()?);
        let cursor = u64::from_be_bytes(read(FILTER_SCRIPTS_KEY)?.as_slice().try_into().ok()?);
        let mut through = cursor.min(self.get_min_filtered_block_number());
        if let Some(pending) = self.get_earliest_matched_blocks() {
            through = through.min(pending.start_number.checked_sub(1)?);
        }
        if floor > through {
            return None;
        }
        Some((floor, through))
    }

    /// The explicit recovery route always requests genesis. Only native segment
    /// continuity may turn that request into a safe partial resume.
    fn history_recovery_resume_start(&self, status: &ScriptStatus) -> u64 {
        match self.history_segment_coverage(status) {
            Some((0, through)) => through,
            _ => 0,
        }
    }

    fn history_registration_start(&self, status: &ScriptStatus, _script_key: &[u8]) -> u64 {
        match self.history_segment_coverage(status) {
            Some((floor, through)) if status.block_number <= through => {
                floor.min(status.block_number)
            }
            _ => status.block_number,
        }
    }

    /// Rewind cells and their undo history together to the exclusive scan start.
    /// Until rescan completes, cells represent this prefix, not latest spendability.
    fn rewind_after_registration(
        &self,
        status: &mut ScriptStatus,
        batch: &mut Self::Batch,
        indexing_frontier: Option<u64>,
    ) -> bool {
        let pending_genesis = [
            Key::Meta("HISTORY_GENESIS_PENDING_V1").into_vec(),
            status.script.as_slice().to_vec(),
            vec![match status.script_type {
                ScriptType::Lock => 0,
                ScriptType::Type => 1,
            }],
        ]
        .concat();
        if StorageBackend::get(self, pending_genesis)
            .expect("read pending genesis")
            .is_some()
        {
            status.block_number = 0;
        }
        let cell_prefix = match status.script_type {
            ScriptType::Lock => KeyPrefix::CellLockScript,
            ScriptType::Type => KeyPrefix::CellTypeScript,
        };
        let marker_key = [
            Key::Meta("CELL_REWIND_V1").into_vec(),
            vec![cell_prefix as u8],
            super::extract_raw_data(&status.script),
        ]
        .concat();
        let previous_cursor = self
            .get_filter_scripts()
            .into_iter()
            .find(|s| s.script == status.script && s.script_type == status.script_type)
            .map(|s| s.block_number);
        let previous = StorageBackend::get(self, marker_key.clone()).expect("read rewind marker");
        let parsed = previous.as_ref().and_then(|v| {
            if v.get(16..) != Some(status.script.as_slice()) {
                return None;
            }
            let frontier = u64::from_be_bytes(v.get(..8)?.try_into().ok()?);
            let start = u64::from_be_bytes(v.get(8..16)?.try_into().ok()?);
            if start > frontier {
                return None;
            }
            Some((frontier, start))
        });
        let mut pending = parsed;
        if let Some((frontier, safe_start)) = parsed {
            let covered = if StorageBackend::get(self, Key::Meta(SCAN_EPOCH).into_vec())
                .expect("read scan epoch")
                .is_some()
            {
                self.history_segment_coverage(status)
                    .map(|(_, through)| through)
                    .unwrap_or(0)
            } else {
                previous_cursor
                    .unwrap_or(0)
                    .min(self.get_min_filtered_block_number())
            };
            if previous_cursor.is_some()
                && covered >= frontier
                && self.get_earliest_matched_blocks().is_none()
            {
                batch.delete(&marker_key);
                pending = None;
            } else {
                // A new registration cannot manufacture coverage of an unfinished rewind.
                status.block_number = status
                    .block_number
                    .min(previous_cursor.map(|_| covered).unwrap_or(safe_start));
            }
        }
        let mut removed = false;
        if let Some(first) = status.block_number.checked_add(1) {
            let highest = self.rollback_script_to_block(status, first, batch);
            // Rows above the new start are gone: the caller lowers the sync
            // record in this batch (see stage_sync_register / stage_sync_cursor).
            removed = highest.is_some();
            if highest.is_some() || indexing_frontier.is_some() {
                // Preserve corrupt metadata so availability stays fail-closed.
                if previous.is_some() && parsed.is_none() {
                    return removed;
                }
                let frontier = highest
                    .unwrap_or(0)
                    .max(previous_cursor.unwrap_or(0))
                    .max(pending.map(|p| p.0).unwrap_or(0))
                    .max(indexing_frontier.unwrap_or(0));
                let safe_start = status
                    .block_number
                    .min(pending.map(|p| p.1).unwrap_or(status.block_number));
                let value = [
                    frontier.to_be_bytes().to_vec(),
                    safe_start.to_be_bytes().to_vec(),
                    status.script.as_slice().to_vec(),
                ]
                .concat();
                batch.put(&marker_key, &value);
            }
        }
        removed
    }

    /// Get scripts hash by block number
    fn get_scripts_hash(&self, block_number: BlockNumber) -> Vec<Byte32> {
        let key_prefix = Key::Meta(FILTER_SCRIPTS_KEY).into_vec();
        let key_prefix_clone = key_prefix.clone();
        let results = self.collect_iterator(
            IteratorStart::From(key_prefix.clone()),
            IteratorDirection::Forward,
            Box::new(move |key| key.starts_with(&key_prefix_clone)),
            Box::new(|_key, value| Some(value.to_vec())),
            usize::MAX,
        );

        results
            .into_iter()
            .filter_map(|kv| {
                let stored_block_number = BlockNumber::from_be_bytes(
                    kv.value.as_slice().try_into().expect("stored BlockNumber"),
                );
                if stored_block_number < block_number {
                    let script = Script::from_slice(&kv.key[key_prefix.len()..kv.key.len() - 1])
                        .expect("stored Script");
                    Some(script.calc_script_hash())
                } else {
                    None
                }
            })
            .collect()
    }

    /// Update block number for filter scripts
    fn update_block_number(&self, block_number: BlockNumber) {
        let key_prefix = Key::Meta(FILTER_SCRIPTS_KEY).into_vec();
        let key_prefix_len = key_prefix.len();
        let key_prefix_clone = key_prefix.clone();
        let results = self.collect_iterator(
            IteratorStart::From(key_prefix),
            IteratorDirection::Forward,
            Box::new(move |key| key.starts_with(&key_prefix_clone)),
            Box::new(|_key, value| Some(value.to_vec())),
            usize::MAX,
        );

        let mut batch = self.batch();
        let mut stage = SyncStage::default();
        for kv in results {
            let stored_block_number = BlockNumber::from_be_bytes(
                kv.value.as_slice().try_into().expect("stored BlockNumber"),
            );
            if stored_block_number < block_number {
                batch.put(&kv.key, &block_number.to_be_bytes());
                self.stage_sync_progress(
                    &mut stage,
                    &kv.key[key_prefix_len..],
                    Some(stored_block_number),
                    block_number,
                    "filter progress",
                );
            }
        }
        stage.commit(batch).expect("batch commit should be ok");
    }

    // ========== Matched blocks management ==========

    /// Get earliest matched blocks
    fn get_earliest_matched_blocks(&self) -> Option<MatchedBlocks> {
        self.get_matched_blocks_internal(IteratorDirection::Forward)
    }

    /// Get latest matched blocks
    fn get_latest_matched_blocks(&self) -> Option<MatchedBlocks> {
        self.get_matched_blocks_internal(IteratorDirection::Reverse)
    }

    /// Add matched blocks
    fn add_matched_blocks(
        &self,
        start_number: u64,
        blocks_count: u64,
        matched_blocks: Vec<(Byte32, bool)>,
    ) {
        assert!(!matched_blocks.is_empty());
        let mut key = Key::Meta(MATCHED_FILTER_BLOCKS_KEY).into_vec();
        key.extend(start_number.to_be_bytes());

        let mut value = blocks_count.to_le_bytes().to_vec();
        for (block_hash, proved) in matched_blocks {
            value.extend(block_hash.as_slice());
            value.push(u8::from(proved));
        }
        StorageBackend::put(self, key, value).expect("db put matched blocks should be ok");
    }

    /// Discarding unindexed work must rewind its scan obligation in the same
    /// commit. Cleanup/reorg callers cannot leave an empty queue at an advanced
    /// global cursor and manufacture complete coverage after a restart.
    fn remove_matched_blocks(&self, start_number: u64) {
        let mut key = Key::Meta(MATCHED_FILTER_BLOCKS_KEY).into_vec();
        key.extend(start_number.to_be_bytes());
        let debt = match StorageBackend::get(self, key.clone()).expect("read matched blocks") {
            Some(debt) => debt,
            None => return,
        };
        let (count, _) = parse_matched_blocks(&debt);
        let end = start_number
            .checked_add(count.checked_sub(1).expect("nonempty matched range"))
            .expect("matched range end");
        // Every later queued range depends on this contiguous filtered prefix.
        // Invalidating only this key lets later indexing jump the rewind gap.
        let prefix = Key::Meta(MATCHED_FILTER_BLOCKS_KEY).into_vec();
        let suffix = self.collect_iterator(
            IteratorStart::From(key.clone()),
            IteratorDirection::Forward,
            Box::new(move |k| k.starts_with(&prefix)),
            Box::new(|_, v| Some(v.to_vec())),
            usize::MAX,
        );
        let indexing_frontier = suffix.iter().fold(
            self.get_min_filtered_block_number().max(end),
            |frontier, row| {
                let start = u64::from_be_bytes(
                    row.key[row.key.len() - 8..]
                        .try_into()
                        .expect("range start"),
                );
                let (count, _) = parse_matched_blocks(&row.value);
                frontier.max(start.saturating_add(count.saturating_sub(1)))
            },
        );
        let rewind_to = start_number.saturating_sub(1);
        let mut batch = self.batch();
        let mut stage = SyncStage::default();
        let mut filtered = self.get_min_filtered_block_number().min(rewind_to);
        for mut status in self.get_filter_scripts() {
            let previous = status.block_number;
            status.block_number = status.block_number.min(rewind_to);
            let removed =
                self.rewind_after_registration(&mut status, &mut batch, Some(indexing_frontier));
            self.stage_sync_cursor(
                &mut stage,
                &script_suffix(&status.script, &status.script_type),
                Some(previous),
                status.block_number,
                removed.then_some(status.block_number),
                None,
                "matched work discarded",
            );
            filtered = filtered.min(status.block_number);
            let cursor_key = [
                Key::Meta(FILTER_SCRIPTS_KEY).into_vec(),
                status.script.as_slice().to_vec(),
                vec![match status.script_type {
                    ScriptType::Lock => 0,
                    ScriptType::Type => 1,
                }],
            ]
            .concat();
            batch.put(&cursor_key, &status.block_number.to_be_bytes());
        }
        batch.put(
            &Key::Meta(MIN_FILTERED_BLOCK_NUMBER).into_vec(),
            &filtered.to_le_bytes(),
        );
        for row in suffix {
            batch.delete(&row.key);
        }
        stage
            .commit(batch)
            .expect("discard matched suffix and rewind atomically");
    }

    /// Caller holds the matched-work write guard and has verified the bodies.
    /// Keep durable debt through every deterministic per-block index commit.
    /// Restart replays the entire ascending range; final cells/history are
    /// idempotent, including inputs spending earlier outputs in this range.
    /// Only the last batch advances cursors and acknowledges the range together.
    fn index_matched_range(
        &self,
        start_number: u64,
        blocks_count: u64,
        mut blocks: Vec<Block>,
    ) -> bool {
        // A delayed response may belong to discarded/replaced work. Validate the
        // entire identity before any index mutation, including durable ordering.
        // The all-scripts lane is retired: scoped stores index matched blocks
        // per script (`index_scan_range`) and never carry global matched work.
        if StorageBackend::get(self, Key::Meta(SCAN_EPOCH).into_vec())
            .expect("read scan epoch")
            .is_some()
        {
            return false;
        }
        let Some(earliest) = self.get_earliest_matched_blocks() else {
            return false;
        };
        if earliest.start_number != start_number
            || earliest.blocks_count != blocks_count
            || blocks_count == 0
        {
            return false;
        }
        let end = start_number
            .checked_add(blocks_count.checked_sub(1).expect("nonempty range"))
            .expect("matched range overflow");
        let mut debt_key = Key::Meta(MATCHED_FILTER_BLOCKS_KEY).into_vec();
        debt_key.extend(start_number.to_be_bytes());
        let Some(debt) = StorageBackend::get(self, debt_key.clone()).expect("read index debt")
        else {
            return false;
        };
        if self.get_min_filtered_block_number() < end {
            return false;
        }
        let (count, matched) = parse_matched_blocks(&debt);
        let expected: HashSet<_> = matched.into_iter().map(|(hash, _)| hash).collect();
        let actual: HashSet<_> = blocks
            .iter()
            .map(|block| block.calc_header_hash())
            .collect();
        if count != blocks_count
            || actual != expected
            || actual.len() != blocks.len()
            || !blocks.iter().all(|block| {
                let number: u64 = block.header().raw().number().unpack();
                number >= start_number && number <= end
            })
        {
            return false;
        }
        blocks.sort_by_key(|block| Unpack::<u64>::unpack(&block.header().raw().number()));
        for block in blocks {
            self.filter_block_unscanned(block);
        }
        let mut batch = self.batch();
        let mut stage = SyncStage::default();
        for status in self
            .get_filter_scripts()
            .into_iter()
            .filter(|status| status.block_number < end)
        {
            self.stage_sync_progress(
                &mut stage,
                &script_suffix(&status.script, &status.script_type),
                Some(status.block_number),
                end,
                "matched range indexed",
            );
            let cursor_key = [
                Key::Meta(FILTER_SCRIPTS_KEY).into_vec(),
                status.script.as_slice().to_vec(),
                vec![match status.script_type {
                    ScriptType::Lock => 0,
                    ScriptType::Type => 1,
                }],
            ]
            .concat();
            batch.put(&cursor_key, &end.to_be_bytes());
        }
        batch.delete(&debt_key);
        stage
            .commit(batch)
            .expect("index progress and range acknowledgement commit atomically");
        true
    }

    /// Cleanup invalid matched blocks
    fn cleanup_invalid_matched_blocks(&self) {
        use ckb_types::prelude::Unpack;
        use log::warn;

        let tip_number: u64 = self.get_tip_header().raw().number().unpack();

        loop {
            let entry = self.get_earliest_matched_blocks();
            if entry.is_none() {
                break;
            }

            let matched_blocks = entry.unwrap();
            let start_number = matched_blocks.start_number;
            let blocks_count = matched_blocks.blocks_count;
            let mut should_remove = false;

            for block in &matched_blocks.blocks {
                if let Some(header) = self.get_header(&block.hash) {
                    let stored_number: u64 = header.number();
                    if stored_number < start_number || stored_number >= start_number + blocks_count
                    {
                        warn!(
                            "Invalid matched block {:#x} at number {} outside expected range [{}, {}), removing entry at start_number={}",
                            block.hash, stored_number, start_number, start_number + blocks_count, start_number
                        );
                        should_remove = true;
                        break;
                    }
                } else if start_number + 1000 < tip_number {
                    warn!(
                        "Matched block {:#x} not found in storage, entry at start_number={} is {} blocks behind tip, removing",
                        block.hash, start_number, tip_number - start_number
                    );
                    should_remove = true;
                    break;
                }
            }

            if should_remove {
                self.remove_matched_blocks(start_number);
            } else {
                break;
            }
        }
    }

    // ========== Check points management ==========

    /// Get check points
    fn get_check_points(&self, start_index: CpIndex, limit: usize) -> Vec<Byte32> {
        let start_key = Key::CheckPointIndex(start_index).into_vec();
        let key_prefix = [KeyPrefix::CheckPointIndex as u8];
        let results = self.collect_iterator(
            IteratorStart::From(start_key),
            IteratorDirection::Forward,
            Box::new(move |key| key.starts_with(&key_prefix)),
            Box::new(|_key, value| Some(value.to_vec())),
            limit,
        );

        results
            .into_iter()
            .map(|kv| Byte32::from_slice(&kv.value).expect("stored block filter hash"))
            .collect()
    }

    /// Update check points
    fn update_check_points(&self, start_index: CpIndex, check_points: &[Byte32]) {
        let mut batch = self.batch();
        for (index, cp) in (start_index..).zip(check_points.iter()) {
            let key = Key::CheckPointIndex(index).into_vec();
            let value: Vec<u8> = Value::BlockFilterHash(cp).into();
            batch.put(&key, &value);
        }
        batch.commit().expect("batch commit should be ok");
    }

    /// Get last check point
    fn get_last_check_point(&self) -> (CpIndex, Byte32) {
        let index = self.get_max_check_point_index();
        let hash = self
            .get_check_points(index, 1)
            .first()
            .cloned()
            .expect("db get last check point should be ok");
        (index, hash)
    }

    /// Get max check point index
    fn get_max_check_point_index(&self) -> CpIndex {
        let key = Key::Meta(MAX_CHECK_POINT_INDEX).into_vec();
        StorageBackend::get(self, key)
            .expect("db get max check point index should be ok")
            .map(|data| CpIndex::from_be_bytes(data.as_slice().try_into().unwrap()))
            .expect("db get max check point index should be ok")
    }

    /// Update max check point index
    fn update_max_check_point_index(&self, index: CpIndex) {
        let key = Key::Meta(MAX_CHECK_POINT_INDEX).into_vec();
        let value = index.to_be_bytes().to_vec();
        StorageBackend::put(self, key, value).expect("db put max check point index should be ok");
    }

    // ========== Block and transaction management ==========

    /// Initialize genesis block
    fn init_genesis_block(&self, block: Block) {
        let genesis_hash = block.calc_header_hash();
        let genesis_block_key = Key::Meta(GENESIS_BLOCK_KEY).into_vec();
        if let Some(stored_genesis_hash) = StorageBackend::get(self, genesis_block_key.clone())
            .expect("get genesis block")
            .map(|v| v[0..32].to_vec())
        {
            if genesis_hash.as_slice() != stored_genesis_hash.as_slice() {
                panic!(
                    "genesis hash mismatch: stored={:#?}, new={}",
                    stored_genesis_hash, genesis_hash
                );
            }
        } else {
            let mut batch = self.batch();
            let block_hash = block.calc_header_hash();
            batch.put(
                &Key::Meta(LAST_STATE_KEY).into_vec(),
                block.header().as_slice(),
            );
            batch.put(
                &Key::BlockHash(&block_hash).into_vec(),
                block.header().as_slice(),
            );
            batch.put(&Key::BlockNumber(0).into_vec(), block_hash.as_slice());
            let mut genesis_hash_and_txs_hash = genesis_hash.as_slice().to_vec();
            block
                .transactions()
                .into_iter()
                .enumerate()
                .for_each(|(tx_index, tx)| {
                    let tx_hash = tx.calc_tx_hash();
                    genesis_hash_and_txs_hash.extend_from_slice(tx_hash.as_slice());
                    let key = Key::TxHash(&tx_hash).into_vec();
                    let value: Vec<u8> = Value::Transaction(0, tx_index as TxIndex, &tx).into();
                    batch.put(&key, &value);
                });
            batch.put(&genesis_block_key, &genesis_hash_and_txs_hash);
            batch.commit().expect("batch commit should be ok");
            self.update_last_state(&U256::zero(), &block.header(), &[]);
            let genesis_block_filter_hash: Byte32 = {
                let block_view = block.into_view();
                let provider = WrappedBlockView::new(&block_view);
                let parent_block_filter_hash = Byte32::zero();
                let (genesis_block_filter_vec, missing_out_points) =
                    build_filter_data(provider, &block_view.transactions());
                if !missing_out_points.is_empty() {
                    panic!("Genesis block shouldn't missing any out points.");
                }
                let genesis_block_filter_data = genesis_block_filter_vec.pack();
                calc_filter_hash(&parent_block_filter_hash, &genesis_block_filter_data).pack()
            };
            self.update_max_check_point_index(0);
            self.update_check_points(0, &[genesis_block_filter_hash]);
            self.update_min_filtered_block_number(0);
        }
    }

    /// Get genesis block
    fn get_genesis_block(&self) -> Block {
        let genesis_hash_and_txs_hash =
            StorageBackend::get(self, Key::Meta(GENESIS_BLOCK_KEY).into_vec())
                .expect("get genesis block")
                .expect("inited storage");
        let genesis_hash = Byte32::from_slice(&genesis_hash_and_txs_hash[0..32])
            .expect("stored genesis block hash");
        let genesis_header = Header::from_slice(
            &StorageBackend::get(self, Key::BlockHash(&genesis_hash).into_vec())
                .expect("db get should be ok")
                .expect("stored block hash / header mapping"),
        )
        .expect("stored header should be OK");

        let transactions: Vec<Transaction> = genesis_hash_and_txs_hash[32..]
            .chunks_exact(32)
            .map(|tx_hash| {
                Transaction::from_slice(
                    &StorageBackend::get(
                        self,
                        Key::TxHash(
                            &Byte32::from_slice(tx_hash).expect("stored genesis block tx hash"),
                        )
                        .into_vec(),
                    )
                    .expect("db get should be ok")
                    .expect("stored genesis block tx")[12..],
                )
                .expect("stored Transaction")
            })
            .collect();

        Block::new_builder()
            .header(genesis_header)
            .transactions(transactions.pack())
            .build()
    }

    /// Add fetched header
    fn add_fetched_header(&self, hwe: &HeaderWithExtension) {
        let mut batch = self.batch();
        let block_hash = hwe.header.calc_header_hash();
        batch.put(&Key::BlockHash(&block_hash).into_vec(), &hwe.to_vec());
        batch.put(
            &Key::BlockNumber(hwe.header.raw().number().unpack()).into_vec(),
            block_hash.as_slice(),
        );
        batch.commit().expect("batch commit should be ok");
    }

    /// Add fetched transaction with the existing unknown-ordinal sentinel.
    fn add_fetched_tx(&self, tx: &Transaction, hwe: &HeaderWithExtension) {
        self.try_add_fetched_txs(&[(tx, hwe)])
            .expect("batch commit should be ok");
    }

    /// Persist verified associations atomically without swallowing backend failure.
    /// This does not change script indexes or claim output liveness/index completeness.
    /// Membership proofs do not provide the transaction's block-order ordinal.
    /// Indexed coordinates are retained; absent/unknown records change only if their
    /// snapshot still matches at commit. A concurrent index write wins without error.
    /// Receipts carry the proven header independently of these indexing coordinates.
    fn try_add_fetched_txs(
        &self,
        transactions: &[(&Transaction, &HeaderWithExtension)],
    ) -> crate::error::Result<()> {
        if transactions.is_empty() {
            return Ok(());
        }
        let mut batch = self.batch();
        for (tx, hwe) in transactions {
            let block_hash = hwe.header.calc_header_hash();
            let block_number: u64 = hwe.header.raw().number().unpack();
            batch.put(&Key::BlockHash(&block_hash).into_vec(), &hwe.to_vec());
            batch.put(
                &Key::BlockNumber(block_number).into_vec(),
                block_hash.as_slice(),
            );
            let tx_hash = tx.calc_tx_hash();
            let key = Key::TxHash(&tx_hash).into_vec();
            let previous = StorageBackend::get(self, key.clone())?;
            if let Some(stored) = &previous {
                let ordinal = stored.get(8..12).ok_or_else(|| {
                    crate::error::Error::runtime("invalid stored transaction coordinates")
                })?;
                // Real coordinates belong to the script indexes, even across fork heights.
                // Membership recovery may add headers but cannot relocate indexed cells.
                if ordinal != u32::MAX.to_be_bytes() {
                    continue;
                }
            }
            let value: Vec<u8> = Value::Transaction(block_number, u32::MAX as TxIndex, tx).into();
            // Filtering may index this transaction after our read. Check the snapshot
            // inside the atomic commit so it cannot be replaced by an unknown ordinal.
            batch.compare_and_put(&key, previous.as_deref(), &value)?;
        }
        batch.commit()
    }

    /// Filter and store block data
    ///
    /// This method scans through all transactions in a block, matching them against
    /// the registered filter scripts. When matches are found, it:
    /// - Deletes spent UTXOs (cells consumed as inputs)
    /// - Creates new UTXO entries (cells created as outputs)
    /// - Records transaction history for matched scripts
    /// - Stores the matched transactions
    ///
    /// Only scripts whose scan has not passed this block are indexed. A
    /// historical replay for a newly registered script must never recreate a
    /// cell of a script that is already caught up (its spend would not be
    /// replayed), and must never index a creation after its spend.
    fn filter_block_unscanned(&self, block: Block) {
        let number: BlockNumber = block.header().raw().number().unpack();
        let scripts = self
            .get_filter_scripts()
            .into_iter()
            // A cursor at this very block is included: a rollback leaves the
            // cursor at the first block it removed, and the genesis block is
            // filtered at registration with cursor 0. Re-indexing it is safe
            // because nothing after the cursor has been indexed for the script.
            .filter(|ss| ss.block_number <= number)
            .map(|ss| (ss.script, ss.script_type))
            .collect();
        self.filter_block_for_scripts(block, &scripts)
            .expect("index block");
    }

    /// Index a block for every registered script, whatever its cursor. Test
    /// helper only: production code must use `filter_block_unscanned` or a
    /// per-script scan lane, so a replay can never resurrect a spent cell.
    #[cfg(test)]
    fn filter_block(&self, block: Block) {
        let scripts = self
            .get_filter_scripts()
            .into_iter()
            .map(|ss| (ss.script, ss.script_type))
            .collect();
        self.filter_block_for_scripts(block, &scripts)
            .expect("index block");
    }

    /// Index only the scripts whose contiguous scan includes this range. A
    /// historical replay must not recreate cells already spent in a live lane.
    fn filter_block_for_scripts(
        &self,
        block: Block,
        scripts: &HashSet<(packed::Script, ScriptType)>,
    ) -> crate::error::Result<()> {
        let block_number: BlockNumber = block.header().raw().number().unpack();
        let mut filter_matched = false;
        let mut batch = self.batch();
        let mut txs: HashMap<Byte32, (u32, Transaction)> = HashMap::new();

        for (tx_index, tx) in block.transactions().into_iter().enumerate() {
            // Process inputs - delete spent UTXOs and record input history
            for (input_index, input) in tx.raw().inputs().into_iter().enumerate() {
                let previous_tx_hash = input.previous_output().tx_hash();
                if let Some((generated_by_block_number, generated_by_tx_index, previous_tx)) =
                    self.get_transaction(&previous_tx_hash).or(txs
                        .get(&previous_tx_hash)
                        .map(|(tx_idx, tx)| (block_number, *tx_idx, tx.clone())))
                {
                    let previous_output_index: u32 = input.previous_output().index().unpack();
                    if let Some(previous_output) = previous_tx
                        .raw()
                        .outputs()
                        .get(previous_output_index as usize)
                    {
                        // Check lock script
                        let lock_script = previous_output.lock();
                        if scripts.contains(&(lock_script.clone(), ScriptType::Lock)) {
                            filter_matched = true;
                            // Delete UTXO
                            let key = Key::CellLockScript(
                                &lock_script,
                                generated_by_block_number,
                                generated_by_tx_index,
                                previous_output_index as OutputIndex,
                            )
                            .into_vec();
                            batch.delete(&key);
                            // Insert tx history
                            let key = Key::TxLockScript(
                                &lock_script,
                                block_number,
                                tx_index as TxIndex,
                                input_index as CellIndex,
                                CellType::Input,
                            )
                            .into_vec();
                            let tx_hash = tx.calc_tx_hash();
                            batch.put(&key, tx_hash.as_slice());
                            // Insert tx
                            let key = Key::TxHash(&tx_hash).into_vec();
                            let value: Vec<u8> =
                                Value::Transaction(block_number, tx_index as TxIndex, &tx).into();
                            batch.put(&key, &value);
                        }
                        // Check type script
                        if let Some(type_script) = previous_output.type_().to_opt() {
                            if scripts.contains(&(type_script.clone(), ScriptType::Type)) {
                                filter_matched = true;
                                // Delete UTXO
                                let key = Key::CellTypeScript(
                                    &type_script,
                                    generated_by_block_number,
                                    generated_by_tx_index,
                                    previous_output_index as OutputIndex,
                                )
                                .into_vec();
                                batch.delete(&key);
                                // Insert tx history
                                let key = Key::TxTypeScript(
                                    &type_script,
                                    block_number,
                                    tx_index as TxIndex,
                                    input_index as CellIndex,
                                    CellType::Input,
                                )
                                .into_vec();
                                let tx_hash = tx.calc_tx_hash();
                                batch.put(&key, tx_hash.as_slice());
                                // Insert tx
                                let key = Key::TxHash(&tx_hash).into_vec();
                                let value: Vec<u8> =
                                    Value::Transaction(block_number, tx_index as TxIndex, &tx)
                                        .into();
                                batch.put(&key, &value);
                            }
                        }
                    }
                }
            }

            // Process outputs - create new UTXOs and record output history
            for (output_index, output) in tx.raw().outputs().into_iter().enumerate() {
                let lock_script = output.lock();
                if scripts.contains(&(lock_script.clone(), ScriptType::Lock)) {
                    filter_matched = true;
                    let tx_hash = tx.calc_tx_hash();
                    // Insert UTXO
                    let key = Key::CellLockScript(
                        &lock_script,
                        block_number,
                        tx_index as TxIndex,
                        output_index as OutputIndex,
                    )
                    .into_vec();
                    batch.put(&key, tx_hash.as_slice());
                    // Insert tx history
                    let key = Key::TxLockScript(
                        &lock_script,
                        block_number,
                        tx_index as TxIndex,
                        output_index as CellIndex,
                        CellType::Output,
                    )
                    .into_vec();
                    batch.put(&key, tx_hash.as_slice());
                    // Insert tx
                    let key = Key::TxHash(&tx_hash).into_vec();
                    let value: Vec<u8> =
                        Value::Transaction(block_number, tx_index as TxIndex, &tx).into();
                    batch.put(&key, &value);
                }
                if let Some(type_script) = output.type_().to_opt() {
                    if scripts.contains(&(type_script.clone(), ScriptType::Type)) {
                        filter_matched = true;
                        let tx_hash = tx.calc_tx_hash();
                        // Insert UTXO
                        let key = Key::CellTypeScript(
                            &type_script,
                            block_number,
                            tx_index as TxIndex,
                            output_index as OutputIndex,
                        )
                        .into_vec();
                        batch.put(&key, tx_hash.as_slice());
                        // Insert tx history
                        let key = Key::TxTypeScript(
                            &type_script,
                            block_number,
                            tx_index as TxIndex,
                            output_index as CellIndex,
                            CellType::Output,
                        )
                        .into_vec();
                        batch.put(&key, tx_hash.as_slice());
                        // Insert tx
                        let key = Key::TxHash(&tx_hash).into_vec();
                        let value: Vec<u8> =
                            Value::Transaction(block_number, tx_index as TxIndex, &tx).into();
                        batch.put(&key, &value);
                    }
                }
            }

            txs.insert(tx.calc_tx_hash(), (tx_index as u32, tx));
        }

        // If any transaction matched, store the block header
        if filter_matched {
            let block_hash = block.calc_header_hash();
            let hwe = HeaderWithExtension {
                header: block.header(),
                extension: block.extension(),
            };
            batch.put(&Key::BlockHash(&block_hash).into_vec(), &hwe.to_vec());
            batch.put(
                &Key::BlockNumber(block_number).into_vec(),
                block_hash.as_slice(),
            );
        }
        batch.commit()
    }

    /// Undo one script in reverse transaction/cell order in the caller's atomic batch.
    /// Shared transaction bodies remain available to other scripts and input resolution.
    fn rollback_script_to_block(
        &self,
        ss: &ScriptStatus,
        to_number: BlockNumber,
        batch: &mut Self::Batch,
    ) -> Option<BlockNumber> {
        use super::extract_raw_data;
        let script = ss.script.clone();
        let mut key_prefix = vec![match ss.script_type {
            ScriptType::Lock => KeyPrefix::TxLockScript as u8,
            ScriptType::Type => KeyPrefix::TxTypeScript as u8,
        }];
        key_prefix.extend_from_slice(&extract_raw_data(&script));
        let mut start_key = key_prefix.clone();
        start_key.extend_from_slice(BlockNumber::MAX.to_be_bytes().as_ref());
        let key_prefix_len = key_prefix.len();

        let key_prefix_clone = key_prefix.clone();
        let results = self.collect_iterator(
            IteratorStart::From(start_key),
            IteratorDirection::Reverse,
            Box::new(move |key| {
                key.starts_with(&key_prefix_clone)
                    && (key.len() != key_prefix_len + 17
                        || u64::from_be_bytes(
                            key[key_prefix_len..key_prefix_len + 8]
                                .try_into()
                                .expect("stored height"),
                        ) >= to_number)
            }),
            // Raw script arguments are a prefix: longer neighboring scripts may
            // interleave. Skip their rows without terminating the selected scan.
            Box::new(move |key, value| {
                if key.len() != key_prefix_len + 17 {
                    return None;
                }
                let height =
                    u64::from_be_bytes(key[key_prefix_len..key_prefix_len + 8].try_into().ok()?);
                (height >= to_number).then(|| value.to_vec())
            }),
            usize::MAX,
        );

        let highest = results.first().map(|kv| {
            u64::from_be_bytes(
                kv.key[key_prefix_len..key_prefix_len + 8]
                    .try_into()
                    .expect("stored height"),
            )
        });
        for kv in results {
            let key = &kv.key;
            let value = &kv.value;
            let block_number = BlockNumber::from_be_bytes(
                key[key_prefix_len..key_prefix_len + 8]
                    .try_into()
                    .expect("stored BlockNumber"),
            );
            log::debug!("rollback {}", block_number);
            let tx_index = TxIndex::from_be_bytes(
                key[key_prefix_len + 8..key_prefix_len + 12]
                    .try_into()
                    .expect("stored TxIndex"),
            );
            let cell_index = CellIndex::from_be_bytes(
                key[key_prefix_len + 12..key_prefix_len + 16]
                    .try_into()
                    .expect("stored CellIndex"),
            );
            let tx_hash = packed::Byte32Reader::from_slice_should_be_ok(value).to_entity();
            if key[key_prefix_len + 16] == 0 {
                let (_, _, tx) = self
                    .get_transaction(&tx_hash)
                    .expect("stored transaction history");
                let input = tx.raw().inputs().get(cell_index as usize).unwrap();
                if let Some((generated_by_block_number, generated_by_tx_index, _previous_tx)) =
                    self.get_transaction(&input.previous_output().tx_hash())
                {
                    let key = match ss.script_type {
                        ScriptType::Lock => Key::CellLockScript(
                            &script,
                            generated_by_block_number,
                            generated_by_tx_index,
                            input.previous_output().index().unpack(),
                        ),
                        ScriptType::Type => Key::CellTypeScript(
                            &script,
                            generated_by_block_number,
                            generated_by_tx_index,
                            input.previous_output().index().unpack(),
                        ),
                    };
                    batch.put(
                        &key.into_vec(),
                        input.previous_output().tx_hash().as_slice(),
                    );
                };
                // delete tx history
                let key = match ss.script_type {
                    ScriptType::Lock => Key::TxLockScript(
                        &script,
                        block_number,
                        tx_index,
                        cell_index,
                        CellType::Input,
                    ),
                    ScriptType::Type => Key::TxTypeScript(
                        &script,
                        block_number,
                        tx_index,
                        cell_index,
                        CellType::Input,
                    ),
                }
                .into_vec();
                batch.delete(&key);
            } else {
                // delete utxo
                let key = match ss.script_type {
                    ScriptType::Lock => {
                        Key::CellLockScript(&script, block_number, tx_index, cell_index)
                    }
                    ScriptType::Type => {
                        Key::CellTypeScript(&script, block_number, tx_index, cell_index)
                    }
                }
                .into_vec();
                batch.delete(&key);

                // delete tx history
                let key = match ss.script_type {
                    ScriptType::Lock => Key::TxLockScript(
                        &script,
                        block_number,
                        tx_index,
                        cell_index,
                        CellType::Output,
                    ),
                    ScriptType::Type => Key::TxTypeScript(
                        &script,
                        block_number,
                        tx_index,
                        cell_index,
                        CellType::Output,
                    ),
                }
                .into_vec();
                batch.delete(&key);
            };
        }
        highest
    }

    /// Rollback to specified block number
    ///
    /// N.B. The specified block will be removed.
    fn rollback_to_block(&self, to_number: BlockNumber) {
        let scripts = self.get_filter_scripts();
        let registered: HashSet<Vec<u8>> = scripts
            .iter()
            .map(|ss| script_suffix(&ss.script, &ss.script_type))
            .collect();
        let mut batch = self.batch();
        let mut stage = SyncStage::default();
        // Blocks from `to_number` up are no longer canonical: the sync record
        // drops to `to_number - 1`. A scoped store does it in
        // stage_scoped_rollback below (which also handles a genesis reset).
        let scoped_store = StorageBackend::get(self, Key::Meta(SCAN_EPOCH).into_vec())
            .expect("read scan epoch")
            .is_some();

        for ss in scripts {
            // A rescan can lower progress while later indexes still exist.
            // Rollback invalidates those indexes regardless of scan progress.
            {
                self.rollback_script_to_block(&ss, to_number, &mut batch);
                if !scoped_store {
                    // Block `to_number` itself is removed: the record keeps
                    // through `to_number - 1`. The legacy lane leaves its cursor
                    // at `to_number`; stage_sync_cursor accepts a previous
                    // cursor one above `synced_to`, so progress still resumes.
                    let cursor = if ss.block_number >= to_number {
                        to_number
                    } else {
                        ss.block_number
                    };
                    self.stage_sync_cursor(
                        &mut stage,
                        &script_suffix(&ss.script, &ss.script_type),
                        Some(ss.block_number),
                        cursor,
                        Some(to_number.saturating_sub(1)),
                        None,
                        "reorg rollback",
                    );
                }
                let script = ss.script;

                // Never advance a rescan that already starts below the fork.
                if ss.block_number >= to_number {
                    let mut key = Key::Meta(FILTER_SCRIPTS_KEY).into_vec();
                    key.extend_from_slice(script.as_slice());
                    key.extend_from_slice(match ss.script_type {
                        ScriptType::Lock => &[0],
                        ScriptType::Type => &[1],
                    });
                    let value = to_number.to_be_bytes().to_vec();
                    batch.put(&key, &value);
                }
            }
        }

        // A dormant script's coverage cannot claim blocks the fork removed: lower
        // its record so a later registration rewinds over the fork.
        let dormant_prefix = Key::Meta("HISTORY_DORMANT_V1").into_vec();
        let starts = dormant_prefix.clone();
        let lowered = to_number.saturating_sub(1);
        for kv in self.collect_iterator(
            IteratorStart::From(dormant_prefix),
            IteratorDirection::Forward,
            Box::new(move |key| key.starts_with(&starts)),
            Box::new(|_key, value| Some(value.to_vec())),
            usize::MAX,
        ) {
            let recorded = kv
                .value
                .as_slice()
                .try_into()
                .map(u64::from_be_bytes)
                .unwrap_or(u64::MAX);
            if recorded > lowered {
                batch.put(&kv.key, &lowered.to_be_bytes());
            }
        }

        // Every unregistered script's record (dormant, with or without rows)
        // loses the blocks the fork removed.
        let lowered_unregistered = to_number.saturating_sub(1);
        let record_prefix = Key::Meta(super::sync_record::SYNC_RECORD).into_vec();
        let record_starts = record_prefix.clone();
        for kv in self.collect_iterator(
            IteratorStart::From(record_prefix.clone()),
            IteratorDirection::Forward,
            Box::new(move |key| key.starts_with(&record_starts)),
            Box::new(|_key, _value| Some(Vec::new())),
            usize::MAX,
        ) {
            let suffix = &kv.key[record_prefix.len()..];
            if !registered.contains(suffix) {
                self.stage_sync_unregistered_removed(
                    &mut stage,
                    suffix,
                    lowered_unregistered,
                    "reorg rollback (unregistered)",
                );
            }
        }

        let scoped = self
            .stage_scoped_rollback(&mut batch, &mut stage, to_number)
            .expect("stage scoped rollback");

        // we should also sync block filters again
        if self.get_min_filtered_block_number() >= to_number {
            batch.put(
                &Key::Meta(MIN_FILTERED_BLOCK_NUMBER).into_vec(),
                &to_number.saturating_sub(1).to_le_bytes(),
            );
        }

        stage.commit(batch).expect("batch commit should be ok");
        if scoped {
            self.finish_scoped_genesis()
                .expect("finish rollback genesis");
        }
    }

    /// Get transaction with header by transaction hash
    fn get_transaction_with_header(&self, tx_hash: &Byte32) -> Option<(Transaction, Header)> {
        self.get_transaction(tx_hash)
            .map(|(block_number, _tx_index, tx)| {
                let block_hash = Byte32::from_slice(
                    &StorageBackend::get(self, Key::BlockNumber(block_number).into_vec())
                        .expect("db get should be ok")
                        .expect("stored block number / hash mapping"),
                )
                .expect("stored block hash should be OK");

                let header = Header::from_slice(
                    &StorageBackend::get(self, Key::BlockHash(&block_hash).into_vec())
                        .expect("db get should be ok")
                        .expect("stored block hash / header mapping")[..Header::TOTAL_SIZE],
                )
                .expect("stored header should be OK");
                (tx, header)
            })
    }

    // ========== Chain state management ==========

    /// Update last state (tip header and total difficulty)
    fn update_last_state(
        &self,
        total_difficulty: &U256,
        tip_header: &Header,
        last_n_headers: &[HeaderView],
    ) {
        let key = Key::Meta(LAST_STATE_KEY).into_vec();
        let mut value = total_difficulty.to_le_bytes().to_vec();
        value.extend(tip_header.as_slice());
        StorageBackend::put(self, key, value).expect("db put last state should be ok");
        self.update_last_n_headers(last_n_headers);
    }

    /// Get last state (total difficulty and tip header)
    fn get_last_state(&self) -> (U256, Header) {
        let key = Key::Meta(LAST_STATE_KEY).into_vec();
        StorageBackend::get(self, key)
            .expect("db get last state should be ok")
            .map(|data| {
                let mut total_difficulty_bytes = [0u8; 32];
                total_difficulty_bytes.copy_from_slice(&data[0..32]);
                let total_difficulty = U256::from_le_bytes(&total_difficulty_bytes);
                let header = packed::HeaderReader::from_slice_should_be_ok(&data[32..]).to_entity();
                (total_difficulty, header)
            })
            .expect("tip header should be inited")
    }

    /// Get last N headers
    fn get_last_n_headers(&self) -> Vec<(u64, Byte32)> {
        let key = Key::Meta(LAST_N_HEADERS_KEY).into_vec();
        StorageBackend::get(self, key)
            .expect("db get last n headers should be ok")
            .map(|data| {
                assert!(data.len() % 40 == 0);
                let mut headers = Vec::with_capacity(data.len() / 40);
                for part in data.chunks(40) {
                    let number = u64::from_le_bytes(part[0..8].try_into().unwrap());
                    let hash = Byte32::from_slice(&part[8..]).expect("byte32 block hash");
                    headers.push((number, hash));
                }
                headers
            })
            .expect("last n headers should be inited")
    }

    /// Get tip header
    fn get_tip_header(&self) -> Header {
        self.get_last_state().1
    }

    /// Get minimum filtered block number
    fn get_min_filtered_block_number(&self) -> BlockNumber {
        let key = Key::Meta(MIN_FILTERED_BLOCK_NUMBER).into_vec();
        StorageBackend::get(self, key)
            .expect("db get min filtered block number should be ok")
            .map(|data| u64::from_le_bytes(data.as_slice().try_into().unwrap()))
            .unwrap_or_default()
    }

    /// Update minimum filtered block number
    fn update_min_filtered_block_number(&self, block_number: BlockNumber) {
        let key = Key::Meta(MIN_FILTERED_BLOCK_NUMBER).into_vec();
        let value = block_number.to_le_bytes().to_vec();
        StorageBackend::put(self, key, value)
            .expect("db put min filtered block number should be ok");
    }

    // ========== Additional methods ==========

    /// Get block hash by number
    fn get_block_hash(&self, block_number: BlockNumber) -> Option<Byte32> {
        StorageBackend::get(self, Key::BlockNumber(block_number).into_vec())
            .ok()
            .flatten()
            .map(|v| Byte32::from_slice(&v).expect("stored block hash"))
    }

    /// Get transaction
    fn get_transaction(&self, tx_hash: &Byte32) -> Option<(BlockNumber, u32, Transaction)> {
        StorageBackend::get(self, Key::TxHash(tx_hash).into_vec())
            .map(|v| {
                v.map(|v| {
                    (
                        BlockNumber::from_be_bytes(v[0..8].try_into().expect("stored BlockNumber")),
                        TxIndex::from_be_bytes(v[8..12].try_into().expect("stored TxIndex")),
                        Transaction::from_slice(&v[12..]).expect("stored Transaction"),
                    )
                })
            })
            .expect("db get should be ok")
    }

    /// Get header by hash
    fn get_header(&self, hash: &Byte32) -> Option<HeaderView> {
        StorageBackend::get(self, Key::BlockHash(hash).into_vec())
            .map(|v| {
                v.map(|v| {
                    Header::from_slice(&v[..Header::TOTAL_SIZE])
                        .expect("stored Header")
                        .into_view()
                })
            })
            .expect("db get should be ok")
    }

    // ========== Private helper methods ==========

    /// Update last N headers
    fn update_last_n_headers(&self, headers: &[HeaderView]) {
        let key = Key::Meta(LAST_N_HEADERS_KEY).into_vec();
        let mut value: Vec<u8> = Vec::with_capacity(headers.len() * 40);
        for header in headers {
            value.extend(header.number().to_le_bytes());
            value.extend(header.hash().as_slice());
        }
        StorageBackend::put(self, key, value).expect("db put last n headers should be ok");
    }

    /// Update min filtered block number by scripts
    fn update_min_filtered_block_number_by_scripts(&self) {
        let key_prefix = Key::Meta(FILTER_SCRIPTS_KEY).into_vec();
        let key_prefix_clone = key_prefix.clone();
        let results = self.collect_iterator(
            IteratorStart::From(key_prefix),
            IteratorDirection::Forward,
            Box::new(move |key| key.starts_with(&key_prefix_clone)),
            Box::new(|_key, value| Some(value.to_vec())),
            usize::MAX,
        );

        let min_block_number = results
            .into_iter()
            .map(|kv| {
                BlockNumber::from_be_bytes(
                    kv.value.as_slice().try_into().expect("stored BlockNumber"),
                )
            })
            .min();

        if let Some(n) = min_block_number {
            self.update_min_filtered_block_number(n);
        }
    }

    /// Clear matched blocks
    fn clear_matched_blocks(&self) {
        let key_prefix = Key::Meta(MATCHED_FILTER_BLOCKS_KEY).into_vec();
        let key_prefix_clone = key_prefix.clone();
        let results = self.collect_iterator(
            IteratorStart::From(key_prefix),
            IteratorDirection::Forward,
            Box::new(move |key| key.starts_with(&key_prefix_clone)),
            Box::new(|_key, value| Some(value.to_vec())),
            usize::MAX,
        );

        let mut batch = self.batch();
        for kv in results {
            batch.delete(&kv.key);
        }
        batch.commit().expect("batch commit should be ok");
    }

    /// Get matched blocks internal helper
    fn get_matched_blocks_internal(&self, direction: IteratorDirection) -> Option<MatchedBlocks> {
        let key_prefix = Key::Meta(MATCHED_FILTER_BLOCKS_KEY).into_vec();
        let iter_from = match direction {
            IteratorDirection::Forward => key_prefix.clone(),
            IteratorDirection::Reverse => {
                let mut key = key_prefix.clone();
                key.extend(u64::MAX.to_be_bytes());
                key
            }
        };

        let key_prefix_clone = key_prefix.clone();
        let results = self.collect_iterator(
            IteratorStart::From(iter_from),
            direction,
            Box::new(move |key| key.starts_with(&key_prefix_clone)),
            Box::new(|_key, value| Some(value.to_vec())),
            1,
        );

        results.into_iter().next().map(|kv| {
            let key = &kv.key;
            let value = &kv.value;
            let mut u64_bytes = [0u8; 8];
            u64_bytes.copy_from_slice(&key[key_prefix.len()..]);
            let start_number = u64::from_be_bytes(u64_bytes);
            let (blocks_count, raw_blocks) = parse_matched_blocks(value);
            let blocks = raw_blocks
                .into_iter()
                .map(|(hash, proved)| MatchedBlock { hash, proved })
                .collect();
            MatchedBlocks {
                start_number,
                blocks_count,
                blocks,
            }
        })
    }
}
