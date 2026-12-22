//! Sync record (SYNC_V1), shadow mode: written next to the old keys.
use super::{format_2_store, has_cell};
use crate::storage::scan::{ScanIdentity, ScanStorage, HISTORY_UNSEEDED, SCAN_EPOCH};
use crate::storage::sync_record::{
    script_suffix, sync_divergences, sync_record_key, Divergence, SyncRecordStorage, SYNC_RECORD,
};
use crate::storage::{
    BatchWriter, IteratorDirection, IteratorStart, Key, LightClientStorage, ScriptStatus,
    ScriptType, SetScriptsCommand, Storage, StorageBackend,
};
use crate::tests::utils::new_storage;
use ckb_types::{
    core::{BlockBuilder, EpochNumberWithFraction, TransactionBuilder},
    packed::{CellOutput, Script},
    prelude::*,
};

fn script(arg: u8) -> Script {
    Script::new_builder().args(vec![arg].pack()).build()
}

fn status(script: &Script, block_number: u64) -> ScriptStatus {
    ScriptStatus {
        script: script.clone(),
        script_type: ScriptType::Lock,
        block_number,
    }
}

fn record(store: &Storage, script: &Script) -> Option<(u64, u64)> {
    store
        .sync_record(script, &ScriptType::Lock)
        .map(|r| (r.floor, r.synced_to))
}

fn cursor(store: &Storage, script: &Script) -> Option<u64> {
    store
        .get_filter_scripts()
        .into_iter()
        .find(|s| &s.script == script)
        .map(|s| s.block_number)
}

fn epoch(store: &Storage) -> [u8; 16] {
    StorageBackend::get(store, Key::Meta(SCAN_EPOCH).into_vec())
        .unwrap()
        .unwrap()
        .as_slice()
        .try_into()
        .unwrap()
}

fn all_records(store: &Storage) -> Vec<(Vec<u8>, Vec<u8>)> {
    let prefix = Key::Meta(SYNC_RECORD).into_vec();
    let starts = prefix.clone();
    store
        .collect_iterator(
            IteratorStart::From(prefix),
            IteratorDirection::Forward,
            Box::new(move |key| key.starts_with(&starts)),
            Box::new(|_, value| Some(value.to_vec())),
            usize::MAX,
        )
        .into_iter()
        .map(|kv| (kv.key, kv.value))
        .collect()
}

/// Make a store look like one written before SYNC_V1 existed.
fn drop_records(store: &Storage) {
    let mut batch = StorageBackend::batch(store);
    for (key, _) in all_records(store) {
        batch.delete(&key);
    }
    batch.commit().unwrap();
}

/// A scoped (format 3) store with `script` registered at `start`.
fn scoped_store(name: &str, script: &Script, start: u64) -> (Storage, tempfile::TempDir) {
    let (store, dir) = new_storage(name);
    store.init_genesis_block(BlockBuilder::default().build().data());
    store.prepare_scoped_scans().unwrap();
    store.update_filter_scripts(vec![status(script, start)], SetScriptsCommand::All);
    (store, dir)
}

/// Settle an empty filter range up to `end`.
fn advance(store: &Storage, script: &Script, end: u64) {
    let id = ScanIdentity::registered(store, script, ScriptType::Lock).unwrap();
    let settled = store.scan_state(&id).unwrap().unwrap().settled;
    store
        .begin_scan_range(&id, epoch(store), settled + 1, end, [9; 32], vec![])
        .unwrap();
}

/// Index one block holding a live cell for `script` at `number`.
fn add_cell(store: &Storage, script: &Script, number: u64) {
    let tx = TransactionBuilder::default()
        .output(
            CellOutput::new_builder()
                .capacity(number + 1000)
                .lock(script.clone())
                .build(),
        )
        .output_data(vec![0u8].pack())
        .build();
    store.filter_block(
        BlockBuilder::default()
            .epoch(EpochNumberWithFraction::new(0, 0, 100).full_value())
            .number(number)
            .transaction(tx)
            .build()
            .data(),
    );
}

fn counts() -> [u64; 4] {
    [
        sync_divergences(Divergence::DataRemoved),
        sync_divergences(Divergence::RewindKept),
        sync_divergences(Divergence::RegistrationGap),
        sync_divergences(Divergence::StaleRebuilt),
    ]
}

#[test]
fn reorg_lowers_synced_to_and_a_rewind_without_deletion_keeps_it() {
    let lock = script(1);
    let (store, _dir) = scoped_store("sync-forward-only", &lock, 10);
    assert_eq!(record(&store, &lock), Some((10, 10)));
    advance(&store, &lock, 50);
    assert_eq!(record(&store, &lock), Some((10, 50)));
    assert_eq!(cursor(&store, &lock), Some(50));

    // Reorg rollback to 30: blocks from 30 up are gone, the record drops to 29.
    let before = counts();
    store.rollback_to_block(30);
    assert_eq!(cursor(&store, &lock), Some(29));
    assert_eq!(record(&store, &lock), Some((10, 29)));
    assert_eq!(counts(), [before[0] + 1, before[1], before[2], before[3]]);

    // A registration below the cursor that deletes nothing (no rows above
    // block 5): the filtered blocks are still covered, the record stays.
    store.update_filter_scripts(vec![status(&lock, 5)], SetScriptsCommand::Partial);
    assert_eq!(cursor(&store, &lock), Some(5));
    assert_eq!(record(&store, &lock), Some((10, 29)));
    assert_eq!(
        counts(),
        [before[0] + 1, before[1] + 1, before[2], before[3]]
    );

    // Refiltering below synced_to is progress, not another divergence.
    advance(&store, &lock, 20);
    assert_eq!(record(&store, &lock), Some((10, 29)));
    advance(&store, &lock, 60);
    assert_eq!(record(&store, &lock), Some((10, 60)));
    assert_eq!(cursor(&store, &lock), Some(60));
    assert_eq!(
        counts(),
        [before[0] + 1, before[1] + 1, before[2], before[3]]
    );
}

#[test]
fn a_rewind_that_deletes_rows_lowers_the_record() {
    let lock = script(14);
    let (store, _dir) = scoped_store("sync-rewind-deletes", &lock, 100);
    add_cell(&store, &lock, 110);
    add_cell(&store, &lock, 150);
    advance(&store, &lock, 200);
    assert_eq!(record(&store, &lock), Some((100, 200)));

    let before = counts();
    store.update_filter_scripts(vec![status(&lock, 120)], SetScriptsCommand::Partial);
    assert!(
        !has_cell(&store, &lock, 150),
        "rewind deleted the row at 150"
    );
    assert_eq!(record(&store, &lock), Some((100, 120)));
    assert_eq!(counts(), [before[0] + 1, before[1], before[2], before[3]]);

    // Below the floor: nothing covered remains; the record matches the old keys.
    store.update_filter_scripts(vec![status(&lock, 50)], SetScriptsCommand::Partial);
    assert!(!has_cell(&store, &lock, 110));
    assert_eq!(record(&store, &lock), Some((50, 50)));
    let id = ScanIdentity::registered(&store, &lock, ScriptType::Lock).unwrap();
    let state = store.scan_state(&id).unwrap().unwrap();
    assert_eq!((state.floor, state.settled), (50, 50));
    assert_eq!(counts(), [before[0] + 2, before[1], before[2], before[3]]);
}

/// A scoped rollback below the floor restarts the script from genesis: the
/// record is withheld until genesis is indexed again (here the marker clear
/// fails once), then (0, 0).
#[test]
fn scoped_rollback_to_genesis_withholds_the_record_until_genesis_is_reindexed() {
    let lock = script(15);
    let (store, dir) = scoped_store("sync-genesis-reset", &lock, 100);
    add_cell(&store, &lock, 150);
    advance(&store, &lock, 200);
    assert_eq!(record(&store, &lock), Some((100, 200)));

    let before = counts();
    let mut faulty = Faulty::new(store);
    faulty.fail_genesis_clear = true;
    let crashed = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        faulty.rollback_to_block(50);
    }));
    assert!(crashed.is_err(), "the marker clear failed");
    drop(faulty);
    let store = Storage::new(dir.path().join("store.db"));
    assert_eq!(cursor(&store, &lock), Some(0));
    assert_eq!(record(&store, &lock), None, "withheld until genesis");
    assert!(!has_cell(&store, &lock, 150));
    assert_eq!(counts(), [before[0] + 1, before[1], before[2], before[3]]);

    store.prepare_scoped_scans().unwrap();
    let id = ScanIdentity::registered(&store, &lock, ScriptType::Lock).unwrap();
    let state = store.scan_state(&id).unwrap().unwrap();
    assert_eq!((state.floor, state.settled), (0, 0));
    assert_eq!(record(&store, &lock), Some((0, 0)));
    assert_eq!(counts(), [before[0] + 1, before[1], before[2], before[3]]);
}

/// A reorg to block 1 keeps nothing of an unregistered record above a
/// non-zero floor: it is withheld, never lowered to (0, 0), which would claim
/// genesis. A later registration at block 0 is then withheld until genesis
/// is indexed.
#[test]
fn a_reorg_below_the_floor_withholds_an_unregistered_record() {
    let lock = script(28);
    let (store, dir) = scoped_store("sync-unregistered-below-floor", &lock, 100);
    advance(&store, &lock, 200);
    store.update_filter_scripts(vec![status(&lock, 200)], SetScriptsCommand::Delete);
    assert_eq!(record(&store, &lock), Some((100, 200)));
    let before = counts();
    store.rollback_to_block(1);
    assert_eq!(record(&store, &lock), None);
    assert_eq!(counts(), [before[0] + 1, before[1], before[2], before[3]]);

    let mut faulty = Faulty::new(store);
    faulty.fail_genesis_clear = true;
    let crashed = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        faulty.update_filter_scripts(vec![status(&lock, 0)], SetScriptsCommand::Partial);
    }));
    assert!(crashed.is_err(), "the marker clear failed");
    drop(faulty);
    let store = Storage::new(dir.path().join("store.db"));
    assert_eq!(cursor(&store, &lock), Some(0));
    assert_eq!(record(&store, &lock), None, "withheld until genesis");
    store.prepare_scoped_scans().unwrap();
    assert_eq!(record(&store, &lock), Some((0, 0)));
}

#[test]
fn legacy_lane_progress_and_rollback_follow_the_same_rule() {
    let lock = script(2);
    let (store, _dir) = new_storage("sync-legacy-lane");
    store.init_genesis_block(BlockBuilder::default().build().data());
    store.update_filter_scripts(vec![status(&lock, 10)], SetScriptsCommand::All);
    assert_eq!(record(&store, &lock), Some((10, 10)));
    store.update_block_number(100);
    assert_eq!(record(&store, &lock), Some((10, 100)));
    store.update_min_filtered_block_number(100);
    let before = counts();
    store.rollback_to_block(60);
    // Block 60 is removed: the record keeps through 59. The legacy lane
    // leaves its cursor at 60, and progress from there still resumes.
    assert_eq!(cursor(&store, &lock), Some(60));
    assert_eq!(record(&store, &lock), Some((10, 59)));
    assert_eq!(counts(), [before[0] + 1, before[1], before[2], before[3]]);
    store.update_block_number(80);
    assert_eq!(cursor(&store, &lock), Some(80));
    assert_eq!(record(&store, &lock), Some((10, 80)));
}

#[test]
fn registration_keeps_an_existing_record_and_seeds_a_missing_one() {
    let lock = script(3);
    let (store, _dir) = scoped_store("sync-register", &lock, 100);
    advance(&store, &lock, 200);
    assert_eq!(record(&store, &lock), Some((100, 200)));

    // Same script again with other start hints: the record wins.
    let before = counts();
    store.update_filter_scripts(vec![status(&lock, 200)], SetScriptsCommand::Partial);
    assert_eq!(record(&store, &lock), Some((100, 200)));
    assert_eq!(counts(), before);
    // A gap above the record, with no rows at all: nothing to misdescribe,
    // so the record restarts from the registration.
    store.update_filter_scripts(vec![status(&lock, 900)], SetScriptsCommand::Partial);
    assert_eq!(cursor(&store, &lock), Some(900));
    assert_eq!(record(&store, &lock), Some((900, 900)));
    assert_eq!(counts(), [before[0], before[1], before[2] + 1, before[3]]);
    advance(&store, &lock, 950);
    assert_eq!(record(&store, &lock), Some((900, 950)));

    // A script with no record is seeded from its registration.
    let other = script(4);
    store.update_filter_scripts(vec![status(&other, 42)], SetScriptsCommand::Partial);
    assert_eq!(record(&store, &other), Some((42, 42)));
    let genesis = script(5);
    store.update_filter_scripts(vec![status(&genesis, 0)], SetScriptsCommand::Partial);
    assert_eq!(record(&store, &genesis), Some((0, 0)));
}

#[test]
fn rescan_resets_floor_and_synced_to() {
    let lock = script(6);
    let (store, _dir) = scoped_store("sync-rescan", &lock, 100);
    advance(&store, &lock, 300);
    assert_eq!(
        store
            .rescan_sync_records(&[(&lock, &ScriptType::Lock, 7)])
            .unwrap(),
        1
    );
    assert_eq!(record(&store, &lock), Some((7, 7)));
    // The record's rescan does not touch the old keys.
    assert_eq!(cursor(&store, &lock), Some(300));
}

/// Unregistering (Delete, or an All replacement) keeps the script's cells and
/// history, so its record stays. No removal path deletes a script's cells or
/// transactions, so no path deletes a record.
#[test]
fn removal_keeps_the_record_because_the_data_stays() {
    let lock = script(7);
    let (store, _dir) = scoped_store("sync-removal", &lock, 100);
    let tx = TransactionBuilder::default()
        .output(
            CellOutput::new_builder()
                .capacity(1000u64)
                .lock(lock.clone())
                .build(),
        )
        .output_data(vec![0u8].pack())
        .build();
    store.filter_block(
        BlockBuilder::default()
            .epoch(EpochNumberWithFraction::new(0, 0, 100).full_value())
            .number(150u64)
            .transaction(tx)
            .build()
            .data(),
    );
    advance(&store, &lock, 200);
    assert_eq!(record(&store, &lock), Some((100, 200)));

    store.update_filter_scripts(vec![status(&lock, 200)], SetScriptsCommand::Delete);
    assert_eq!(cursor(&store, &lock), None);
    assert!(has_cell(&store, &lock, 150), "cells stay on removal");
    assert_eq!(record(&store, &lock), Some((100, 200)));

    store.update_filter_scripts(vec![status(&lock, 200)], SetScriptsCommand::All);
    let other = script(8);
    store.update_filter_scripts(vec![status(&other, 10)], SetScriptsCommand::All);
    assert_eq!(cursor(&store, &lock), None);
    assert!(has_cell(&store, &lock, 150), "cells stay on replacement");
    assert_eq!(record(&store, &lock), Some((100, 200)));
}

/// Format 3 (1.8.8 to 1.8.10): no records yet. Open backfills from
/// SCAN_STATE_V2, skips unseeded scripts, and a second open changes nothing.
#[test]
fn backfill_format_3_store_and_second_open_is_a_no_op() {
    let lock = script(9);
    let unseeded = script(10);
    let (store, _dir) = scoped_store("sync-backfill-3", &lock, 100);
    store.update_filter_scripts(
        vec![status(&lock, 100), status(&unseeded, 300)],
        SetScriptsCommand::Partial,
    );
    advance(&store, &lock, 250);
    drop_records(&store);
    StorageBackend::put(
        &store,
        [
            Key::Meta(HISTORY_UNSEEDED).into_vec(),
            script_suffix(&unseeded, &ScriptType::Lock),
        ]
        .concat(),
        vec![1],
    )
    .unwrap();

    store.prepare_scoped_scans().unwrap();
    assert_eq!(record(&store, &lock), Some((100, 250)));
    assert_eq!(record(&store, &unseeded), None, "the app seeds unseeded");
    let first = all_records(&store);
    store.prepare_scoped_scans().unwrap();
    assert_eq!(store.backfill_sync_records(), 0);
    assert_eq!(all_records(&store), first);

    // Registering the unseeded script seeds its record.
    store.update_filter_scripts(vec![status(&unseeded, 300)], SetScriptsCommand::Partial);
    assert_eq!(record(&store, &unseeded), Some((300, 300)));
}

/// Format 2 (1.8.7): the migration seeds the record from the 1.8.7
/// registration and cursor; a script with no registration start is unseeded
/// and gets none.
#[test]
fn backfill_format_2_store_follows_the_seeded_coverage() {
    let (store, _dir, lock) = format_2_store("sync-backfill-2");
    let unseeded = script(11);
    store.update_filter_scripts(vec![status(&unseeded, 300)], SetScriptsCommand::Partial);
    let mut batch = StorageBackend::batch(&store);
    batch.delete(
        &[
            Key::Meta("HISTORY_REGISTRATION_V1").into_vec(),
            script_suffix(&unseeded, &ScriptType::Lock),
        ]
        .concat(),
    );
    batch.commit().unwrap();
    drop_records(&store);

    store.prepare_scoped_scans().unwrap();
    assert_eq!(record(&store, &lock), Some((100, 500)));
    assert_eq!(cursor(&store, &lock), Some(500));
    assert_eq!(record(&store, &unseeded), None);
    let first = all_records(&store);
    store.prepare_scoped_scans().unwrap();
    assert_eq!(all_records(&store), first);
}

/// Format 1 (1.8.6): the 1 -> 2 upgrade moves the scripts aside and drops
/// chain data, so there is nothing to backfill; the app's registration seeds
/// the record.
#[test]
fn backfill_format_1_store_has_nothing_to_claim() {
    let lock = script(12);
    let (store, dir) = new_storage("sync-backfill-1");
    let path = dir.path().join("store.db");
    store.init_genesis_block(BlockBuilder::default().build().data());
    store.update_filter_scripts(vec![status(&lock, 100)], SetScriptsCommand::All);
    store.update_block_number(400);
    drop_records(&store);
    drop(store);
    assert_eq!(
        crate::bridge_core::store_version::ensure_store_version(&path).unwrap(),
        crate::bridge_core::store_version::StoreVersionAction::Upgraded { from: 1, to: 3 }
    );

    let store = Storage::new(&path);
    store.init_genesis_block(BlockBuilder::default().build().data());
    store.prepare_scoped_scans().unwrap();
    assert!(all_records(&store).is_empty());
    store.update_filter_scripts(vec![status(&lock, 100)], SetScriptsCommand::All);
    assert_eq!(record(&store, &lock), Some((100, 100)));
}

#[test]
fn unreadable_record_reads_as_none_and_is_reseeded_on_open() {
    let lock = script(13);
    let (store, _dir) = scoped_store("sync-corrupt", &lock, 100);
    let key = sync_record_key(&script_suffix(&lock, &ScriptType::Lock));
    StorageBackend::put(&store, key, vec![9, 9]).unwrap();
    assert_eq!(store.sync_record(&lock, &ScriptType::Lock), None);
    store.prepare_scoped_scans().unwrap();
    assert_eq!(record(&store, &lock), Some((100, 100)));
}

/// A scoped store where `lock` (registered at 100) keeps only history rows:
/// funded at 150, spent at 160, settled through 200.
fn history_only_store(name: &str, lock: &Script) -> (Storage, tempfile::TempDir) {
    let other = script(17);
    let (store, dir) = scoped_store(name, lock, 100);
    let funding = TransactionBuilder::default()
        .output(
            CellOutput::new_builder()
                .capacity(1000u64)
                .lock(lock.clone())
                .build(),
        )
        .output_data(vec![0u8].pack())
        .build();
    let spend = TransactionBuilder::default()
        .input(ckb_types::packed::CellInput::new(
            ckb_types::packed::OutPoint::new(funding.hash(), 0),
            0,
        ))
        .output(
            CellOutput::new_builder()
                .capacity(900u64)
                .lock(other.clone())
                .build(),
        )
        .output_data(vec![0u8].pack())
        .build();
    for (number, tx) in [(150u64, funding), (160, spend)] {
        store.filter_block(
            BlockBuilder::default()
                .epoch(EpochNumberWithFraction::new(0, 0, 100).full_value())
                .number(number)
                .transaction(tx)
                .build()
                .data(),
        );
    }
    assert!(!has_cell(&store, lock, 150), "spent");
    advance(&store, lock, 200);
    assert_eq!(record(&store, lock), Some((100, 200)));
    (store, dir)
}

/// A gap above the record keeps it when the script still has rows (here only
/// history: its cell was spent, so the scanned-point clamp does not apply).
#[test]
fn registration_gap_with_history_rows_keeps_the_record() {
    let lock = script(16);
    let (store, _dir) = history_only_store("sync-gap-rows", &lock);
    let before = counts();
    store.update_filter_scripts(vec![status(&lock, 900)], SetScriptsCommand::Partial);
    assert_eq!(cursor(&store, &lock), Some(900));
    assert_eq!(record(&store, &lock), Some((100, 200)));
    assert_eq!(counts(), [before[0], before[1], before[2] + 1, before[3]]);
    // 201..900 were never filtered: progress above the gap does not move it.
    advance(&store, &lock, 950);
    assert_eq!(record(&store, &lock), Some((100, 200)));
}

/// A registration exactly one above the record leaves that block unfiltered
/// (the next range starts at registration + 1): progress must not claim it.
/// Only the legacy reorg rollback may resume one above the record.
#[test]
fn registration_one_above_the_record_is_not_contiguous() {
    let lock = script(18);
    let (store, _dir) = history_only_store("sync-gap-one", &lock);
    let before = counts();
    store.update_filter_scripts(vec![status(&lock, 201)], SetScriptsCommand::Partial);
    assert_eq!(cursor(&store, &lock), Some(201));
    assert_eq!(record(&store, &lock), Some((100, 200)));
    assert_eq!(counts(), [before[0], before[1], before[2] + 1, before[3]]);
    advance(&store, &lock, 300);
    assert_eq!(record(&store, &lock), Some((100, 200)));
}

/// B1: a reorg lowers every unregistered script's record, including one with
/// no rows (so no HISTORY_DORMANT_V1 key).
#[test]
fn reorg_lowers_an_unregistered_record_without_rows() {
    let lock = script(18);
    let (store, _dir) = scoped_store("sync-unregistered-reorg", &lock, 100);
    advance(&store, &lock, 200);
    store.update_filter_scripts(vec![status(&lock, 200)], SetScriptsCommand::Delete);
    assert_eq!(cursor(&store, &lock), None);
    assert_eq!(record(&store, &lock), Some((100, 200)));
    let before = counts();
    store.rollback_to_block(150);
    assert_eq!(record(&store, &lock), Some((100, 149)));
    assert_eq!(counts(), [before[0] + 1, before[1], before[2], before[3]]);
}

/// B2: a downgraded build moves the old keys (here a rollback to 120 that
/// deletes the row at 150) without touching SYNC_V1. The next open sees the
/// anchor no longer matches and rebuilds the record from the old keys.
#[test]
fn downgrade_round_trip_rebuilds_a_stale_record() {
    use crate::storage::scan::{ScanState, SCAN_STATE};
    let lock = script(19);
    let (store, _dir) = scoped_store("sync-downgrade", &lock, 100);
    add_cell(&store, &lock, 150);
    advance(&store, &lock, 200);
    assert_eq!(record(&store, &lock), Some((100, 200)));
    // An open with matching anchors changes nothing.
    let before = counts();
    store.prepare_scoped_scans().unwrap();
    assert_eq!(counts(), before);

    // What a build without the record does: old keys only.
    let suffix = script_suffix(&lock, &ScriptType::Lock);
    let id = ScanIdentity::registered(&store, &lock, ScriptType::Lock).unwrap();
    let mut state: ScanState = store.scan_state(&id).unwrap().unwrap();
    state.settled = 120;
    let mut batch = StorageBackend::batch(&store);
    batch.put(
        &[Key::Meta(SCAN_STATE).into_vec(), suffix.clone()].concat(),
        &serde_json::to_vec(&state).unwrap(),
    );
    batch.put(
        &[Key::Meta("FILTER_SCRIPTS").into_vec(), suffix.clone()].concat(),
        &120u64.to_be_bytes(),
    );
    batch.delete(&Key::CellLockScript(&lock, 150, 0, 0).into_vec());
    batch.commit().unwrap();
    assert_eq!(record(&store, &lock), Some((100, 200)), "stale until open");

    store.prepare_scoped_scans().unwrap();
    assert_eq!(record(&store, &lock), Some((100, 120)));
    assert_eq!(counts(), [before[0], before[1], before[2], before[3] + 1]);
    // Rebuilt with a fresh anchor: the next open is a no-op.
    let rebuilt = all_records(&store);
    store.prepare_scoped_scans().unwrap();
    assert_eq!(all_records(&store), rebuilt);
    assert_eq!(counts(), [before[0], before[1], before[2], before[3] + 1]);

    // A downgraded re-registration writes a new registration nonce: also stale.
    let mut registration = StorageBackend::get(
        &store,
        [
            Key::Meta("HISTORY_REGISTRATION_V1").into_vec(),
            suffix.clone(),
        ]
        .concat(),
    )
    .unwrap()
    .unwrap();
    registration[23] ^= 1;
    let mut state: ScanState = store.scan_state(&id).unwrap().unwrap();
    state.identity.registration = registration.clone();
    let mut batch = StorageBackend::batch(&store);
    for name in ["HISTORY_REGISTRATION_V1", "HISTORY_SEGMENT_V1"] {
        batch.put(
            &[Key::Meta(name).into_vec(), suffix.clone()].concat(),
            &registration,
        );
    }
    batch.put(
        &[Key::Meta(SCAN_STATE).into_vec(), suffix.clone()].concat(),
        &serde_json::to_vec(&state).unwrap(),
    );
    batch.commit().unwrap();
    store.prepare_scoped_scans().unwrap();
    assert_eq!(record(&store, &lock), Some((100, 120)));
    assert_eq!(counts(), [before[0], before[1], before[2], before[3] + 2]);
}

/// A store that fails on demand: batch commits (all of them, or only the
/// one that clears a genesis marker), record reads, or fallible listings.
struct Faulty {
    inner: Storage,
    fail_commit: std::sync::Arc<std::sync::atomic::AtomicBool>,
    fail_genesis_clear: bool,
    fail_record_reads: bool,
    fail_listing: bool,
}

struct FaultyBatch {
    inner: <Storage as StorageBackend>::Batch,
    fail: bool,
    fail_genesis_clear: bool,
    clears_genesis: bool,
}

impl Faulty {
    fn new(inner: Storage) -> Self {
        Self {
            inner,
            fail_commit: Default::default(),
            fail_genesis_clear: false,
            fail_record_reads: false,
            fail_listing: false,
        }
    }
}

impl BatchWriter for FaultyBatch {
    fn put(&mut self, key: &[u8], value: &[u8]) {
        self.inner.put(key, value);
    }
    fn delete(&mut self, key: &[u8]) {
        self.clears_genesis |= key.starts_with(&Key::Meta("HISTORY_GENESIS_PENDING_V1").into_vec());
        self.inner.delete(key);
    }
    fn commit(self) -> crate::error::Result<()> {
        if self.fail || (self.fail_genesis_clear && self.clears_genesis) {
            return Err(crate::error::Error::runtime("injected commit failure"));
        }
        self.inner.commit()
    }
}

impl StorageBackend for Faulty {
    type Batch = FaultyBatch;
    fn get(&self, key: Vec<u8>) -> crate::error::Result<Option<Vec<u8>>> {
        if self.fail_record_reads && key.starts_with(&Key::Meta(SYNC_RECORD).into_vec()) {
            return Err(crate::error::Error::runtime("injected read failure"));
        }
        StorageBackend::get(&self.inner, key)
    }
    fn put(&self, key: Vec<u8>, value: Vec<u8>) -> crate::error::Result<()> {
        StorageBackend::put(&self.inner, key, value)
    }
    fn delete(&self, key: &[u8]) -> crate::error::Result<()> {
        StorageBackend::delete(&self.inner, key)
    }
    fn batch(&self) -> Self::Batch {
        FaultyBatch {
            inner: StorageBackend::batch(&self.inner),
            fail: self.fail_commit.load(std::sync::atomic::Ordering::SeqCst),
            fail_genesis_clear: self.fail_genesis_clear,
            clears_genesis: false,
        }
    }
    fn collect_iterator(
        &self,
        start: IteratorStart,
        direction: IteratorDirection,
        take: crate::storage::TakeWhileFn,
        map: crate::storage::FilterMapFn,
        limit: usize,
    ) -> Vec<crate::storage::KVPair> {
        StorageBackend::collect_iterator(&self.inner, start, direction, take, map, limit)
    }
    fn try_collect_iterator(
        &self,
        start: IteratorStart,
        direction: IteratorDirection,
        take: crate::storage::TakeWhileFn,
        map: crate::storage::FilterMapFn,
        limit: usize,
    ) -> crate::error::Result<Vec<crate::storage::KVPair>> {
        if self.fail_listing {
            return Err(crate::error::Error::runtime("injected listing failure"));
        }
        StorageBackend::try_collect_iterator(&self.inner, start, direction, take, map, limit)
    }
}

impl LightClientStorage for Faulty {}

/// S1: backfill is best effort. A failed commit, a record read error or a
/// failed listing of the scripts or records leaves startup
/// (`prepare_scoped_scans`) unaffected and writes nothing.
#[test]
fn backfill_errors_never_fail_startup() {
    for mode in 0..3 {
        let lock = script(20);
        let (store, dir) = scoped_store("sync-backfill-faulty", &lock, 100);
        drop_records(&store);
        let mut faulty = Faulty::new(store);
        match mode {
            0 => faulty
                .fail_commit
                .store(true, std::sync::atomic::Ordering::SeqCst),
            1 => faulty.fail_record_reads = true,
            _ => faulty.fail_listing = true,
        }
        assert!(faulty.prepare_scoped_scans().is_ok(), "mode {mode}");
        assert_eq!(faulty.backfill_sync_records(), 0);
        drop(faulty);
        let store = Storage::new(dir.path().join("store.db"));
        assert_eq!(record(&store, &lock), None);
        // A healthy open later writes it.
        store.prepare_scoped_scans().unwrap();
        assert_eq!(record(&store, &lock), Some((100, 100)));
    }
}

/// A divergence counts only once its batch commits: a failed stale rebuild
/// counts nothing, and the retry that commits counts once.
#[test]
fn divergences_count_only_after_the_batch_commits() {
    use crate::storage::scan::{ScanState, SCAN_STATE};
    let lock = script(21);
    let (store, dir) = scoped_store("sync-divergence-commit", &lock, 100);
    advance(&store, &lock, 200);
    // A build without the record moves the old cursor to 120.
    let suffix = script_suffix(&lock, &ScriptType::Lock);
    let id = ScanIdentity::registered(&store, &lock, ScriptType::Lock).unwrap();
    let mut state: ScanState = store.scan_state(&id).unwrap().unwrap();
    state.settled = 120;
    let mut batch = StorageBackend::batch(&store);
    batch.put(
        &[Key::Meta(SCAN_STATE).into_vec(), suffix.clone()].concat(),
        &serde_json::to_vec(&state).unwrap(),
    );
    batch.put(
        &[Key::Meta("FILTER_SCRIPTS").into_vec(), suffix].concat(),
        &120u64.to_be_bytes(),
    );
    batch.commit().unwrap();

    let before = counts();
    let faulty = Faulty::new(store);
    faulty
        .fail_commit
        .store(true, std::sync::atomic::Ordering::SeqCst);
    assert!(faulty.prepare_scoped_scans().is_ok());
    assert_eq!(faulty.backfill_sync_records(), 0);
    assert_eq!(counts(), before, "a failed commit counts nothing");
    faulty
        .fail_commit
        .store(false, std::sync::atomic::Ordering::SeqCst);
    assert_eq!(faulty.backfill_sync_records(), 1);
    assert_eq!(counts(), [before[0], before[1], before[2], before[3] + 1]);
    assert_eq!(faulty.backfill_sync_records(), 0);
    drop(faulty);
    let store = Storage::new(dir.path().join("store.db"));
    store.prepare_scoped_scans().unwrap();
    assert_eq!(record(&store, &lock), Some((100, 120)));
    assert_eq!(counts(), [before[0], before[1], before[2], before[3] + 1]);
}

/// An older build's scoped rollback writes a new scan epoch. Here it leaves
/// the script's cursor and registration alone (its cursor was already below
/// the fork), but the record still claimed the removed blocks. The epoch in
/// the anchor shows the record is stale; it is rebuilt from the old keys.
#[test]
fn an_older_build_rollback_that_moves_only_the_epoch_rebuilds_the_record() {
    use crate::storage::scan::{ScanState, SCAN_STATE};
    let lock = script(22);
    let (store, _dir) = scoped_store("sync-epoch-stale", &lock, 100);
    advance(&store, &lock, 200);
    // The cursor goes back to 120 without deleting rows: the record stays.
    store.update_filter_scripts(vec![status(&lock, 120)], SetScriptsCommand::Partial);
    assert_eq!(cursor(&store, &lock), Some(120));
    assert_eq!(record(&store, &lock), Some((100, 200)));
    let before = counts();
    store.prepare_scoped_scans().unwrap();
    assert_eq!(counts(), before, "matching anchor: nothing to do");

    // The older build rolls back to 150: cursor 120 and the registration are
    // untouched, only the epoch (and the scan state's copy of it) changes.
    let new_epoch = [0x5a; 16];
    let suffix = script_suffix(&lock, &ScriptType::Lock);
    let id = ScanIdentity::registered(&store, &lock, ScriptType::Lock).unwrap();
    let mut state: ScanState = store.scan_state(&id).unwrap().unwrap();
    state.epoch = new_epoch;
    let mut batch = StorageBackend::batch(&store);
    batch.put(&Key::Meta(SCAN_EPOCH).into_vec(), &new_epoch);
    batch.put(
        &[Key::Meta(SCAN_STATE).into_vec(), suffix].concat(),
        &serde_json::to_vec(&state).unwrap(),
    );
    batch.commit().unwrap();

    store.prepare_scoped_scans().unwrap();
    assert_eq!(record(&store, &lock), Some((100, 120)));
    assert_eq!(counts(), [before[0], before[1], before[2], before[3] + 1]);
}

/// A rollback in this build writes a new epoch and restamps every record,
/// registered or not, in the same batch: the next open finds nothing stale
/// and an unregistered record (an ordinary unregister) is kept.
#[test]
fn a_rollback_in_this_build_restamps_every_record() {
    let lock = script(23);
    let gone = script(24);
    let (store, _dir) = scoped_store("sync-epoch-restamp", &lock, 100);
    store.update_filter_scripts(vec![status(&gone, 100)], SetScriptsCommand::Partial);
    advance(&store, &lock, 300);
    advance(&store, &gone, 300);
    store.update_filter_scripts(vec![status(&gone, 300)], SetScriptsCommand::Delete);
    // An ordinary unregister keeps the record across an open.
    store.prepare_scoped_scans().unwrap();
    assert_eq!(record(&store, &gone), Some((100, 300)));

    let old_epoch = epoch(&store);
    store.rollback_to_block(250);
    assert_ne!(epoch(&store), old_epoch);
    for script in [&lock, &gone] {
        let anchor = store.sync_record(script, &ScriptType::Lock).unwrap().anchor;
        assert_eq!(anchor.epoch, Some(epoch(&store)));
    }
    let before = counts();
    let records = all_records(&store);
    store.prepare_scoped_scans().unwrap();
    assert_eq!(counts(), before);
    assert_eq!(all_records(&store), records);
    assert_eq!(record(&store, &lock), Some((100, 249)));
    assert_eq!(record(&store, &gone), Some((100, 249)));
}

/// An older build rolled the chain back while a script was unregistered: its
/// record was not lowered and there are no old keys to rebuild it from. The
/// epoch no longer matches, so the open withholds it (reads as unknown).
#[test]
fn an_unregistered_record_from_before_an_older_build_rollback_is_withheld() {
    let lock = script(25);
    let (store, _dir) = scoped_store("sync-unregistered-stale", &lock, 100);
    advance(&store, &lock, 200);
    store.update_filter_scripts(vec![status(&lock, 200)], SetScriptsCommand::Delete);
    assert_eq!(record(&store, &lock), Some((100, 200)));

    // What the older build's scoped rollback leaves: only a new epoch (no
    // registered script has scan state to restamp).
    StorageBackend::put(&store, Key::Meta(SCAN_EPOCH).into_vec(), vec![0x6b; 16]).unwrap();
    let before = counts();
    store.prepare_scoped_scans().unwrap();
    assert_eq!(record(&store, &lock), None);
    assert_eq!(counts(), [before[0], before[1], before[2], before[3] + 1]);
    // Registering it again seeds a fresh record.
    store.update_filter_scripts(vec![status(&lock, 200)], SetScriptsCommand::Partial);
    assert_eq!(record(&store, &lock), Some((200, 200)));
}

/// A registration at block 0 claims nothing until genesis is indexed: if the
/// commit that clears the genesis marker fails, no record exists; the next
/// open indexes genesis and publishes (0, 0) with the marker clear.
#[test]
fn a_genesis_registration_claims_nothing_until_genesis_is_indexed() {
    for scoped in [true, false] {
        let lock = script(26);
        let genesis = script(27);
        let (store, dir) = if scoped {
            scoped_store("sync-genesis-pending", &lock, 100)
        } else {
            let (store, dir) = new_storage("sync-genesis-pending-legacy");
            store.init_genesis_block(BlockBuilder::default().build().data());
            (store, dir)
        };
        let mut faulty = Faulty::new(store);
        faulty.fail_genesis_clear = true;
        let crashed = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            faulty.update_filter_scripts(vec![status(&genesis, 0)], SetScriptsCommand::Partial);
        }));
        assert!(crashed.is_err(), "the marker clear failed");
        drop(faulty);
        let store = Storage::new(dir.path().join("store.db"));
        let marker = [
            Key::Meta("HISTORY_GENESIS_PENDING_V1").into_vec(),
            script_suffix(&genesis, &ScriptType::Lock),
        ]
        .concat();
        assert!(StorageBackend::get(&store, marker.clone())
            .unwrap()
            .is_some());
        assert_eq!(cursor(&store, &genesis), Some(0));
        assert_eq!(record(&store, &genesis), None, "scoped {scoped}");

        if scoped {
            store.prepare_scoped_scans().unwrap();
        } else {
            // The legacy lane repeats genesis indexing on the next registration.
            store.update_filter_scripts(vec![status(&genesis, 0)], SetScriptsCommand::Partial);
        }
        assert!(StorageBackend::get(&store, marker).unwrap().is_none());
        assert_eq!(record(&store, &genesis), Some((0, 0)));
        if scoped {
            // A record that already covers genesis is kept across another
            // registration at block 0.
            advance(&store, &genesis, 50);
            store.update_filter_scripts(vec![status(&genesis, 0)], SetScriptsCommand::Partial);
            assert_eq!(record(&store, &genesis), Some((0, 50)));
        }
    }
}

/// B: a reorg in this build meets an unregistered record whose epoch is
/// already stale (an older build rolled back first, and no open rechecked it
/// yet). It is withheld, not lowered and restamped as if still valid.
#[test]
fn a_reorg_withholds_an_unregistered_record_with_a_stale_epoch() {
    let lock = script(29);
    let kept = script(30);
    let (store, _dir) = scoped_store("sync-unregistered-stale-reorg", &lock, 100);
    advance(&store, &lock, 200);
    store.update_filter_scripts(vec![status(&lock, 200)], SetScriptsCommand::Delete);
    // A second unregistered record, written under the current epoch.
    store.update_filter_scripts(vec![status(&kept, 100)], SetScriptsCommand::Partial);
    advance(&store, &kept, 200);
    store.update_filter_scripts(vec![status(&kept, 200)], SetScriptsCommand::Delete);
    // Only `lock`'s record predates the older build's rollback: restamp
    // `kept` as if written after it.
    let new_epoch = [0x7c; 16];
    let suffix = script_suffix(&kept, &ScriptType::Lock);
    let mut current = store.sync_record(&kept, &ScriptType::Lock).unwrap();
    current.anchor.epoch = Some(new_epoch);
    // Staged as is, so it keeps the `unregistered` mark this build set.
    let mut stage = crate::storage::sync_record::SyncStage::default();
    stage.put(&suffix, current);
    let mut batch = StorageBackend::batch(&store);
    batch.put(&Key::Meta(SCAN_EPOCH).into_vec(), &new_epoch);
    stage.commit(batch).unwrap();

    let before = counts();
    store.rollback_to_block(150);
    assert_eq!(record(&store, &lock), None, "stale epoch: withheld");
    assert_eq!(
        record(&store, &kept),
        Some((100, 149)),
        "current epoch: lowered"
    );
    assert_eq!(
        store
            .sync_record(&kept, &ScriptType::Lock)
            .unwrap()
            .anchor
            .epoch,
        Some(epoch(&store))
    );
    assert_eq!(
        counts(),
        [before[0] + 1, before[1], before[2], before[3] + 1]
    );
}

/// C: progress meets a record whose anchor no longer matches the committed
/// old keys (a downgrade moved the cursor and no open rechecked it yet). It is
/// withheld rather than carried forward over blocks it may not cover; the
/// next open rebuilds it from the validated scan state.
#[test]
fn progress_withholds_a_record_whose_anchor_no_longer_matches() {
    use crate::storage::scan::{ScanState, SCAN_STATE};
    let lock = script(31);
    let (store, _dir) = scoped_store("sync-anchor-mismatch", &lock, 100);
    advance(&store, &lock, 200);
    let suffix = script_suffix(&lock, &ScriptType::Lock);
    let id = ScanIdentity::registered(&store, &lock, ScriptType::Lock).unwrap();
    let mut state: ScanState = store.scan_state(&id).unwrap().unwrap();
    state.settled = 120;
    let mut batch = StorageBackend::batch(&store);
    batch.put(
        &[Key::Meta(SCAN_STATE).into_vec(), suffix.clone()].concat(),
        &serde_json::to_vec(&state).unwrap(),
    );
    batch.put(
        &[Key::Meta("FILTER_SCRIPTS").into_vec(), suffix].concat(),
        &120u64.to_be_bytes(),
    );
    batch.commit().unwrap();

    advance(&store, &lock, 300);
    assert_eq!(cursor(&store, &lock), Some(300));
    assert_eq!(record(&store, &lock), None, "not carried forward");
    store.prepare_scoped_scans().unwrap();
    assert_eq!(record(&store, &lock), Some((100, 300)), "rebuilt at open");

    // With a matching anchor, a rewind that deletes nothing still keeps it.
    store.update_filter_scripts(vec![status(&lock, 150)], SetScriptsCommand::Partial);
    assert_eq!(record(&store, &lock), Some((100, 300)));
    advance(&store, &lock, 320);
    assert_eq!(record(&store, &lock), Some((100, 320)));
}

/// D: a record whose point read fails while a rollback stages it is withheld
/// in that batch, and the epoch restamp never reloads it. The registered one
/// is rebuilt at the next open from the validated scan state.
#[test]
fn a_record_read_error_during_a_rollback_withholds_it() {
    let lock = script(32);
    let gone = script(33);
    let (store, dir) = scoped_store("sync-rollback-read-error", &lock, 100);
    store.update_filter_scripts(vec![status(&gone, 100)], SetScriptsCommand::Partial);
    advance(&store, &lock, 300);
    advance(&store, &gone, 300);
    store.update_filter_scripts(vec![status(&gone, 300)], SetScriptsCommand::Delete);

    let mut faulty = Faulty::new(store);
    faulty.fail_record_reads = true;
    faulty.rollback_to_block(250);
    drop(faulty);
    let store = Storage::new(dir.path().join("store.db"));
    assert_eq!(cursor(&store, &lock), Some(249));
    assert_eq!(record(&store, &lock), None);
    assert_eq!(record(&store, &gone), None);
    store.prepare_scoped_scans().unwrap();
    assert_eq!(record(&store, &lock), Some((100, 249)));
    assert_eq!(record(&store, &gone), None);
}

/// Move `lock`'s old cursor to 120 the way a build without the record does,
/// leaving the stored record (100, 200) unproven, with no open to repair it.
fn downgrade_cursor_to_120(store: &Storage, lock: &Script) {
    use crate::storage::scan::{ScanState, SCAN_STATE};
    let suffix = script_suffix(lock, &ScriptType::Lock);
    let id = ScanIdentity::registered(store, lock, ScriptType::Lock).unwrap();
    let mut state: ScanState = store.scan_state(&id).unwrap().unwrap();
    state.settled = 120;
    let mut batch = StorageBackend::batch(store);
    batch.put(
        &[Key::Meta(SCAN_STATE).into_vec(), suffix.clone()].concat(),
        &serde_json::to_vec(&state).unwrap(),
    );
    batch.put(
        &[Key::Meta("FILTER_SCRIPTS").into_vec(), suffix].concat(),
        &120u64.to_be_bytes(),
    );
    batch.commit().unwrap();
    assert_eq!(record(store, lock), Some((100, 200)), "stored, unproven");
}

/// 1: a registration never carries an unproven record forward. Re-registering
/// at the old cursor deletes nothing, but the stale (100, 200) is replaced by
/// what the registration writes; a proven record is still kept.
#[test]
fn registration_does_not_carry_an_unproven_record_forward() {
    let lock = script(34);
    let (store, _dir) = scoped_store("sync-register-unproven", &lock, 100);
    advance(&store, &lock, 200);
    downgrade_cursor_to_120(&store, &lock);
    store.update_filter_scripts(vec![status(&lock, 120)], SetScriptsCommand::Partial);
    let (_, synced_to) = record(&store, &lock).unwrap();
    assert_eq!(synced_to, 120, "never the stale 200");
    // Proven now: a rewind that deletes nothing keeps it as before.
    advance(&store, &lock, 300);
    let (floor, _) = record(&store, &lock).unwrap();
    store.update_filter_scripts(vec![status(&lock, 150)], SetScriptsCommand::Partial);
    assert_eq!(record(&store, &lock), Some((floor, 300)));
}

/// 2: unregistering (Delete, or an All registration that leaves the script
/// out) checks the full anchor while the old keys still exist: an unproven
/// record is withheld, a proven one is kept.
#[test]
fn unregister_withholds_an_unproven_record_and_keeps_a_proven_one() {
    for all in [false, true] {
        let lock = script(35);
        let kept = script(36);
        let (store, _dir) = scoped_store("sync-unregister-unproven", &lock, 100);
        store.update_filter_scripts(vec![status(&kept, 100)], SetScriptsCommand::Partial);
        advance(&store, &lock, 200);
        advance(&store, &kept, 200);
        downgrade_cursor_to_120(&store, &lock);
        if all {
            let other = script(37);
            store.update_filter_scripts(vec![status(&other, 10)], SetScriptsCommand::All);
        } else {
            store.update_filter_scripts(
                vec![status(&lock, 120), status(&kept, 200)],
                SetScriptsCommand::Delete,
            );
        }
        assert_eq!(cursor(&store, &lock), None);
        assert_eq!(record(&store, &lock), None, "all {all}");
        assert_eq!(record(&store, &kept), Some((100, 200)), "all {all}");
        store.prepare_scoped_scans().unwrap();
        assert_eq!(record(&store, &lock), None);
        assert_eq!(record(&store, &kept), Some((100, 200)));
    }
}

/// 5: the history existence check matches exact rows only, and stops at the
/// first one: a row of a script whose args extend this one's (same prefix,
/// longer key) does not count.
#[test]
fn history_existence_check_counts_only_exact_rows() {
    use crate::storage::KeyPrefix;
    let (store, _dir) = new_storage("sync-history-exists");
    let prefix = [vec![KeyPrefix::TxLockScript as u8], vec![1, 2, 3]].concat();
    let exact_len = prefix.len() + 17;
    assert!(!store.has_key_with_len(&prefix, exact_len).unwrap());
    let longer = [prefix.clone(), vec![9; 18]].concat();
    let outside = [
        vec![KeyPrefix::TxLockScript as u8],
        vec![1, 2, 4],
        vec![0; 17],
    ]
    .concat();
    StorageBackend::put(&store, longer, vec![0]).unwrap();
    StorageBackend::put(&store, outside, vec![0]).unwrap();
    assert!(!store.has_key_with_len(&prefix, exact_len).unwrap());
    for i in 0..3u8 {
        StorageBackend::put(&store, [prefix.clone(), vec![i; 17]].concat(), vec![0]).unwrap();
    }
    assert!(store.has_key_with_len(&prefix, exact_len).unwrap());
    // An all-0xff prefix has no upper bound and still works.
    let top = vec![0xff, 0xff];
    assert!(!store.has_key_with_len(&top, 4).unwrap());
    StorageBackend::put(&store, vec![0xff, 0xff, 0, 0], vec![0]).unwrap();
    assert!(store.has_key_with_len(&top, 4).unwrap());

    // Through the record logic: a script with only a longer-args neighbor's
    // history has no rows of its own.
    let short = Script::new_builder().args(vec![5u8].pack()).build();
    let long = Script::new_builder().args(vec![5u8, 6].pack()).build();
    let neighbor = [
        vec![KeyPrefix::TxLockScript as u8],
        crate::storage::extract_raw_data(&long),
        vec![0; 17],
    ]
    .concat();
    StorageBackend::put(&store, neighbor, vec![0]).unwrap();
    assert!(!store.script_has_any_rows(&short, &ScriptType::Lock));
    assert!(store.script_has_any_rows(&long, &ScriptType::Lock));
}

/// What an older build leaves when it rewinds `lock` to 120 (dropping rows
/// above it) and then unregisters it, all without touching the record or the
/// scan epoch.
fn older_build_rewinds_and_unregisters(store: &Storage, lock: &Script) {
    use crate::storage::scan::SCAN_STATE;
    let suffix = script_suffix(lock, &ScriptType::Lock);
    let mut batch = StorageBackend::batch(store);
    batch.put(
        &[Key::Meta("FILTER_SCRIPTS").into_vec(), suffix.clone()].concat(),
        &120u64.to_be_bytes(),
    );
    batch.commit().unwrap();
    let mut batch = StorageBackend::batch(store);
    for name in ["FILTER_SCRIPTS", "HISTORY_REGISTRATION_V1", SCAN_STATE] {
        batch.delete(&[Key::Meta(name).into_vec(), suffix.clone()].concat());
    }
    batch.commit().unwrap();
}

/// #669 item 2: an unregistered record is proven only if this build
/// unregistered the script (the record then carries the `unregistered` mark,
/// set after checking the full anchor). One an older build unregistered,
/// here after rewinding it without changing the epoch, is not proven: it is
/// never carried into a new registration and the next open withholds it. A
/// marked record whose script an older build registered again is not proven
/// either.
#[test]
fn an_unregistered_record_is_proven_only_if_this_build_unregistered_it() {
    use crate::storage::sync_record::SyncStage;
    let lock = script(38);
    let kept = script(39);
    let gone = script(40);
    let (store, _dir) = scoped_store("sync-unregister-older-build", &lock, 100);
    for other in [&kept, &gone] {
        store.update_filter_scripts(vec![status(other, 100)], SetScriptsCommand::Partial);
    }
    for script in [&lock, &kept, &gone] {
        advance(&store, script, 200);
    }
    let suffix = |script: &Script| script_suffix(script, &ScriptType::Lock);
    let proven = |script: &Script| {
        store
            .proven_sync_record(&SyncStage::default(), &suffix(script))
            .is_some()
    };
    let marked = |script: &Script| {
        store
            .sync_record(script, &ScriptType::Lock)
            .unwrap()
            .unregistered
    };
    let before_epoch = epoch(&store);

    // This build unregisters `kept`: proven by its full anchor, marked.
    store.update_filter_scripts(vec![status(&kept, 200)], SetScriptsCommand::Delete);
    assert_eq!(record(&store, &kept), Some((100, 200)));
    assert!(marked(&kept));
    assert!(proven(&kept));

    // An older build unregisters `lock` after rewinding it: same epoch, the
    // stored record still says (100, 200), but nothing proves it.
    older_build_rewinds_and_unregisters(&store, &lock);
    assert_eq!(epoch(&store), before_epoch);
    assert_eq!(record(&store, &lock), Some((100, 200)), "stored, unmarked");
    assert!(!marked(&lock));
    assert!(!proven(&lock));

    // Registering it again does not carry (100, 200) forward.
    let before = counts();
    store.update_filter_scripts(vec![status(&lock, 120)], SetScriptsCommand::Partial);
    assert_eq!(record(&store, &lock), Some((120, 120)));
    assert_eq!(counts(), before, "seeded as if there were no record");

    // An open withholds an unmarked unregistered record and keeps a marked one.
    older_build_rewinds_and_unregisters(&store, &gone);
    assert_eq!(record(&store, &gone), Some((100, 200)));
    let before = counts();
    store.prepare_scoped_scans().unwrap();
    assert_eq!(record(&store, &gone), None, "unmarked: withheld");
    assert_eq!(record(&store, &kept), Some((100, 200)), "marked: kept");
    assert_eq!(counts(), [before[0], before[1], before[2], before[3] + 1]);

    // A marked record whose script an older build registered again, even
    // with the very keys of its anchor, is not proven.
    let anchor = store.sync_record(&kept, &ScriptType::Lock).unwrap().anchor;
    let mut batch = StorageBackend::batch(&store);
    batch.put(
        &[Key::Meta("FILTER_SCRIPTS").into_vec(), suffix(&kept)].concat(),
        &anchor.cursor.unwrap().to_be_bytes(),
    );
    batch.put(
        &[
            Key::Meta("HISTORY_REGISTRATION_V1").into_vec(),
            suffix(&kept),
        ]
        .concat(),
        &anchor.registration.unwrap(),
    );
    batch.commit().unwrap();
    assert!(!proven(&kept));
}

/// #669 item 3: the cell-row check matches exact rows only (a longer-args
/// neighbour's row does not count) through the bounded exact-length query,
/// and a read error counts as rows instead of panicking or reading as none.
#[test]
fn cell_row_check_is_exact_and_a_read_error_counts_as_rows() {
    use crate::storage::KeyPrefix;
    let (store, _dir) = new_storage("sync-cell-rows-exact");
    let short = Script::new_builder().args(vec![5u8].pack()).build();
    let long = Script::new_builder().args(vec![5u8, 6].pack()).build();
    let row = |script: &Script, tail: u8| {
        [
            vec![KeyPrefix::CellLockScript as u8],
            crate::storage::extract_raw_data(script),
            vec![tail; 16],
        ]
        .concat()
    };
    for tail in 0..3 {
        StorageBackend::put(&store, row(&long, tail), vec![0]).unwrap();
    }
    assert!(!store.script_has_cell_rows(&short, &ScriptType::Lock));
    assert!(store.script_has_cell_rows(&long, &ScriptType::Lock));
    StorageBackend::put(&store, row(&short, 0xff), vec![0]).unwrap();
    assert!(store.script_has_cell_rows(&short, &ScriptType::Lock));

    let rename = |from: &str, to: &str| {
        store
            .conn
            .lock()
            .unwrap()
            .execute_batch(&format!("ALTER TABLE {from} RENAME TO {to}"))
            .unwrap();
    };
    rename("kv", "kv_hidden");
    let other = script(41);
    assert!(store.script_has_cell_rows(&other, &ScriptType::Lock));
    rename("kv_hidden", "kv");
    assert!(!store.script_has_cell_rows(&other, &ScriptType::Lock));
}

fn rescan(store: &Storage, lock: &Script, start: u64) {
    crate::bridge_core::query::rescan_before_register(store, &[status(lock, start)], &[true])
        .unwrap();
}

/// The record as a reader trusts it: only while the old keys prove it.
fn proven(store: &Storage, lock: &Script) -> Option<(u64, u64)> {
    store
        .proven_sync_record(
            &crate::storage::sync_record::SyncStage::default(),
            &script_suffix(lock, &ScriptType::Lock),
        )
        .map(|r| (r.floor, r.synced_to))
}

/// What a registration below the record leaves without a rescan: with rows the
/// rewind deletes them and lowers the record (`DataRemoved`); with no rows
/// above the new start the record is kept behind the cursor (`RewindKept`),
/// the gap the rescan closes.
#[test]
fn registration_below_the_record_without_rescan_keeps_a_gap_only_when_rows_are_absent() {
    for (with_rows, partial) in [(true, true), (true, false), (false, true), (false, false)] {
        let lock = script(40);
        let (store, _dir) = scoped_store("sync-below", &lock, 100);
        if with_rows {
            add_cell(&store, &lock, 150);
        }
        advance(&store, &lock, 300);
        let command = if partial {
            SetScriptsCommand::Partial
        } else {
            SetScriptsCommand::All
        };
        store.update_filter_scripts(vec![status(&lock, 40)], command);
        assert_eq!(cursor(&store, &lock), Some(40));
        let expected = if with_rows { (40, 40) } else { (100, 300) };
        assert_eq!(record(&store, &lock), Some(expected), "rows={with_rows} partial={partial}");
    }
}

#[test]
fn rescan_below_the_record_lowers_it_before_registration() {
    for partial in [true, false] {
        let lock = script(41);
        let (store, _dir) = scoped_store("sync-rescan-below", &lock, 100);
        advance(&store, &lock, 300);
        rescan(&store, &lock, 40);
        assert_eq!(record(&store, &lock), Some((40, 40)));
        let command = if partial {
            SetScriptsCommand::Partial
        } else {
            SetScriptsCommand::All
        };
        let before = counts();
        store.update_filter_scripts(vec![status(&lock, 40)], command);
        assert_eq!(cursor(&store, &lock), Some(40));
        assert_eq!(record(&store, &lock), Some((40, 40)));
        assert_eq!(counts(), before, "no RewindKept: cursor equals the record");
    }
}

/// The interrupted rescan: the script is unregistered and registered again
/// without a rescan flag. The resume point is the lowered one, not the old
/// `synced_to`.
#[test]
fn an_interrupted_rescan_resumes_from_the_lowered_record() {
    let lock = script(42);
    let (store, _dir) = scoped_store("sync-rescan-interrupted", &lock, 100);
    advance(&store, &lock, 300);
    rescan(&store, &lock, 40);
    store.update_filter_scripts(vec![status(&lock, 40)], SetScriptsCommand::Partial);
    // Wallet switch: the script is dropped before the cursor climbs back.
    let other = script(43);
    store.update_filter_scripts(vec![status(&other, 10)], SetScriptsCommand::All);
    assert_eq!(cursor(&store, &lock), None);
    assert_eq!(record(&store, &lock), Some((40, 40)));
    // The app resumes from min(record synced_to, cursor): 40.
    store.update_filter_scripts(vec![status(&lock, 40)], SetScriptsCommand::Partial);
    assert_eq!(cursor(&store, &lock), Some(40));
    assert_eq!(record(&store, &lock), Some((40, 40)));
}

#[test]
fn without_a_rescan_flag_nothing_changes() {
    let lock = script(44);
    let (store, _dir) = scoped_store("sync-rescan-absent", &lock, 100);
    advance(&store, &lock, 300);
    crate::bridge_core::query::rescan_before_register(&store, &[status(&lock, 40)], &[false])
        .unwrap();
    assert_eq!(record(&store, &lock), Some((100, 300)));
    let before = counts();
    store.update_filter_scripts(vec![status(&lock, 40)], SetScriptsCommand::Partial);
    assert_eq!(record(&store, &lock), Some((100, 300)));
    assert_eq!(counts(), [before[0], before[1] + 1, before[2], before[3]]);
}

/// Raising a record is never safe: a rescan at or above `synced_to`, or for a
/// script with no record, does nothing.
#[test]
fn rescan_at_or_above_the_record_is_a_no_op() {
    let lock = script(45);
    let (store, _dir) = scoped_store("sync-rescan-above", &lock, 100);
    advance(&store, &lock, 300);
    for start in [300, 301, 900] {
        rescan(&store, &lock, start);
        assert_eq!(record(&store, &lock), Some((100, 300)), "start {start}");
    }
    rescan(&store, &script(46), 5);
    assert_eq!(record(&store, &script(46)), None);
    // Just below the record lowers synced_to; the floor never rises.
    rescan(&store, &lock, 299);
    assert_eq!(record(&store, &lock), Some((100, 299)));
}

/// The floor never rises: a rescan to X between the floor and synced_to keeps
/// the old floor, and one below the floor lowers both.
#[test]
fn rescan_keeps_the_old_floor_when_it_is_lower() {
    let lock = script(47);
    let (store, _dir) = scoped_store("sync-rescan-floor", &lock, 0);
    advance(&store, &lock, 300);
    assert_eq!(record(&store, &lock), Some((0, 300)));
    rescan(&store, &lock, 150);
    assert_eq!(record(&store, &lock), Some((0, 150)));
    store.update_filter_scripts(vec![status(&lock, 150)], SetScriptsCommand::Partial);
    assert_eq!(proven(&store, &lock), Some((0, 150)));

    let other = script(48);
    let (store, _dir) = scoped_store("sync-rescan-floor-low", &other, 100);
    advance(&store, &other, 300);
    rescan(&store, &other, 40);
    assert_eq!(record(&store, &other), Some((40, 40)));
}

/// The record a reader trusts (proven by the old keys) is the lowered one
/// after rescan plus registration, for both commands.
#[test]
fn the_proven_record_is_the_lowered_one_after_rescan_and_registration() {
    for partial in [true, false] {
        let lock = script(49);
        let (store, _dir) = scoped_store("sync-rescan-proven", &lock, 100);
        advance(&store, &lock, 300);
        rescan(&store, &lock, 40);
        assert_eq!(proven(&store, &lock), Some((40, 40)), "after rescan");
        let command = if partial {
            SetScriptsCommand::Partial
        } else {
            SetScriptsCommand::All
        };
        store.update_filter_scripts(vec![status(&lock, 40)], command);
        assert_eq!(proven(&store, &lock), Some((40, 40)), "partial {partial}");
    }
}

/// A cursor write from the old cursor between the rescan and the registration
/// does not carry the record forward: it is not contiguous with the lowered one.
#[test]
fn a_cursor_advance_from_the_old_cursor_after_a_rescan_does_not_raise_the_record() {
    let lock = script(50);
    let (store, _dir) = scoped_store("sync-rescan-interleave", &lock, 100);
    advance(&store, &lock, 300);
    rescan(&store, &lock, 40);
    store.update_block_number(310);
    assert_eq!(record(&store, &lock), Some((40, 40)));
    store.update_filter_scripts(vec![status(&lock, 40)], SetScriptsCommand::Partial);
    assert_eq!(cursor(&store, &lock), Some(40));
    assert_eq!(proven(&store, &lock), Some((40, 40)));
}

fn genesis_marker(lock: &Script) -> Vec<u8> {
    [
        Key::Meta("HISTORY_GENESIS_PENDING_V1").into_vec(),
        script_suffix(lock, &ScriptType::Lock),
    ]
    .concat()
}

/// A rescan to block 0 must not claim genesis: the record is withheld, the
/// registration at 0 applies the genesis-pending rule, and after a failed
/// marker clear and a reopen the record is unknown with the marker present.
/// Without the failure the script ends in the normal genesis-covered state.
#[test]
fn a_rescan_to_block_zero_keeps_the_genesis_pending_rule() {
    let lock = script(51);
    let (store, dir) = scoped_store("sync-rescan-genesis", &lock, 100);
    advance(&store, &lock, 300);
    rescan(&store, &lock, 0);
    assert_eq!(record(&store, &lock), None, "withheld, not (0, 0)");
    let mut faulty = Faulty::new(store);
    faulty.fail_genesis_clear = true;
    let crashed = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        faulty.update_filter_scripts(vec![status(&lock, 0)], SetScriptsCommand::Partial);
    }));
    assert!(crashed.is_err(), "the marker clear failed");
    drop(faulty);
    let store = Storage::new(dir.path().join("store.db"));
    assert!(StorageBackend::get(&store, genesis_marker(&lock))
        .unwrap()
        .is_some());
    assert_eq!(record(&store, &lock), None);
    assert_eq!(proven(&store, &lock), None);

    let other = script(52);
    let (store, _dir) = scoped_store("sync-rescan-genesis-ok", &other, 100);
    advance(&store, &other, 300);
    rescan(&store, &other, 0);
    store.update_filter_scripts(vec![status(&other, 0)], SetScriptsCommand::Partial);
    assert!(StorageBackend::get(&store, genesis_marker(&other))
        .unwrap()
        .is_none());
    assert_eq!(proven(&store, &other), Some((0, 0)));

    // A record that already covers genesis is lowered normally.
    let covered = script(53);
    let (store, _dir) = scoped_store("sync-rescan-genesis-covered", &covered, 0);
    advance(&store, &covered, 300);
    rescan(&store, &covered, 0);
    assert_eq!(record(&store, &covered), Some((0, 0)));
}

/// A failing record write makes the rescan step fail, so `set_scripts` skips
/// the registration and reports it as not landed.
#[test]
fn a_failing_rescan_is_an_error_and_writes_nothing() {
    let lock = script(54);
    let (store, _dir) = scoped_store("sync-rescan-error", &lock, 100);
    advance(&store, &lock, 300);
    let faulty = Faulty::new(store);
    faulty
        .fail_commit
        .store(true, std::sync::atomic::Ordering::SeqCst);
    let result = crate::bridge_core::query::rescan_before_register(
        &faulty,
        &[status(&lock, 40)],
        &[true],
    );
    assert!(result.is_err());
    faulty
        .fail_commit
        .store(false, std::sync::atomic::Ordering::SeqCst);
    assert_eq!(record(&faulty.inner, &lock), Some((100, 300)));
}

/// A dormant (unregistered) proven record keeps its coverage when lowered: it
/// stays proven, and the registration registers from it instead of reseeding.
#[test]
fn rescan_of_an_unregistered_proven_record_keeps_the_floor_and_the_proof() {
    let lock = script(55);
    let (store, _dir) = scoped_store("sync-rescan-dormant", &lock, 0);
    advance(&store, &lock, 300);
    store.update_filter_scripts(vec![status(&script(56), 10)], SetScriptsCommand::All);
    assert_eq!(cursor(&store, &lock), None);
    assert_eq!(proven(&store, &lock), Some((0, 300)));
    rescan(&store, &lock, 150);
    assert_eq!(proven(&store, &lock), Some((0, 150)), "still proven");
    store.update_filter_scripts(vec![status(&lock, 150)], SetScriptsCommand::Partial);
    assert_eq!(proven(&store, &lock), Some((0, 150)));
}

/// Only a proven record is lowered: an unproven one (its old keys moved
/// without it) is left alone and the registration reseeds as before.
#[test]
fn rescan_ignores_a_record_the_old_keys_do_not_prove() {
    let lock = script(57);
    let (store, _dir) = scoped_store("sync-rescan-unproven", &lock, 100);
    advance(&store, &lock, 200);
    downgrade_cursor_to_120(&store, &lock);
    assert_eq!(proven(&store, &lock), None);
    let raw = record(&store, &lock);
    rescan(&store, &lock, 40);
    assert_eq!(record(&store, &lock), raw, "left as it was");
    assert_eq!(proven(&store, &lock), None);
}

/// A failed record read is an error, not a no-op: nothing is lowered and the
/// set must not register.
#[test]
fn a_record_read_error_fails_the_rescan() {
    let lock = script(58);
    let (store, _dir) = scoped_store("sync-rescan-read-error", &lock, 100);
    advance(&store, &lock, 300);
    let mut faulty = Faulty::new(store);
    faulty.fail_record_reads = true;
    let result =
        crate::bridge_core::query::rescan_before_register(&faulty, &[status(&lock, 40)], &[true]);
    assert!(result.is_err());
    assert_eq!(record(&faulty.inner, &lock), Some((100, 300)));
}

/// Two flagged scripts are lowered in one commit: when it fails, neither moved.
#[test]
fn flagged_rescans_commit_once_or_not_at_all() {
    let a = script(59);
    let b = script(60);
    let (store, _dir) = scoped_store("sync-rescan-atomic", &a, 100);
    store.update_filter_scripts(vec![status(&b, 100)], SetScriptsCommand::Partial);
    advance(&store, &a, 300);
    advance(&store, &b, 300);
    let faulty = Faulty::new(store);
    faulty
        .fail_commit
        .store(true, std::sync::atomic::Ordering::SeqCst);
    let scripts = [status(&a, 40), status(&b, 40)];
    assert!(
        crate::bridge_core::query::rescan_before_register(&faulty, &scripts, &[true, true])
            .is_err()
    );
    assert_eq!(record(&faulty.inner, &a), Some((100, 300)));
    assert_eq!(record(&faulty.inner, &b), Some((100, 300)));
    faulty
        .fail_commit
        .store(false, std::sync::atomic::Ordering::SeqCst);
    crate::bridge_core::query::rescan_before_register(&faulty, &scripts, &[true, true]).unwrap();
    assert_eq!(record(&faulty.inner, &a), Some((40, 40)));
    assert_eq!(record(&faulty.inner, &b), Some((40, 40)));
}
