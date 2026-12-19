//! Regression tests: the light client never serves a cell that is already spent.
//! A and B: a historical replay for another script resurrecting a spent cell.
//! C: a registration start above the scanned point opening an unscanned gap.
use super::*;
use crate::storage::consumed_repair::ConsumedRepair;
use crate::storage::scan::{ScanIdentity, ScanStorage};
use crate::storage::{
    BatchWriter, HeaderWithExtension, Key, LightClientStorage, ScriptStatus, ScriptType,
    SetScriptsCommand, StorageBackend,
};
use crate::tests::utils::new_storage;
use ckb_types::{
    core::{BlockBuilder, BlockView, EpochNumberWithFraction, TransactionBuilder, TransactionView},
    packed::{Byte32, CellInput, CellOutput, OutPoint, Script},
};

fn block(n: u64, tx: Option<TransactionView>) -> BlockView {
    let b = BlockBuilder::default()
        .epoch(EpochNumberWithFraction::new(0, 0, 100).full_value())
        .number(n);
    match tx {
        Some(tx) => b.transaction(tx).build(),
        None => b.build(),
    }
}

fn lock(byte: u8) -> Script {
    Script::new_builder().args(vec![byte].pack()).build()
}

fn pay(outputs: &[(&Script, u64)]) -> TransactionView {
    let mut b = TransactionBuilder::default();
    for (s, cap) in outputs {
        b = b
            .output(
                CellOutput::new_builder()
                    .capacity(*cap)
                    .lock((*s).clone())
                    .build(),
            )
            .output_data(Vec::<u8>::new().pack());
    }
    b.build()
}

fn spend(prev: &TransactionView, index: u32, to: &Script) -> TransactionView {
    TransactionBuilder::default()
        .input(
            CellInput::new_builder()
                .previous_output(OutPoint::new(prev.hash(), index))
                .build(),
        )
        .output(
            CellOutput::new_builder()
                .capacity(50u64)
                .lock(to.clone())
                .build(),
        )
        .output_data(Vec::<u8>::new().pack())
        .build()
}

fn has(storage: &crate::storage::Storage, key: Vec<u8>) -> bool {
    StorageBackend::get(storage, key).unwrap().is_some()
}

fn status(script: &Script, block_number: u64) -> ScriptStatus {
    ScriptStatus {
        script: script.clone(),
        script_type: ScriptType::Lock,
        block_number,
    }
}

fn cursor_of(storage: &crate::storage::Storage, script: &Script) -> u64 {
    storage
        .get_filter_scripts()
        .into_iter()
        .find(|s| s.script == *script)
        .map(|s| s.block_number)
        .expect("registered")
}

/// A: a second script registered below a caught-up wallet replays old blocks.
/// The replay must not index them for the wallet, whose cursor is past them.
#[test]
fn replay_for_another_script_does_not_resurrect_spent_cell() {
    let (storage, _dir) = new_storage("spent-a");
    let (wallet, other, stranger) = (lock(1), lock(2), lock(3));
    storage.update_filter_scripts(vec![status(&wallet, 1)], SetScriptsCommand::All);
    let tx10 = pay(&[(&wallet, 100), (&other, 200)]);
    let b10 = block(10, Some(tx10.clone()));
    storage.filter_block(b10.data());
    storage.filter_block(block(20, Some(spend(&tx10, 0, &stranger))).data());
    storage.update_block_number(1000);
    storage.update_min_filtered_block_number(1000);
    let wallet_cell = Key::CellLockScript(&wallet, 10, 0, 0).into_vec();
    assert!(!has(&storage, wallet_cell.clone()), "spent at 20");

    storage.update_filter_scripts(vec![status(&other, 1)], SetScriptsCommand::Partial);
    storage.add_matched_blocks(2, 99, vec![(b10.hash(), true)]);
    storage.update_min_filtered_block_number(100);
    assert!(storage.index_matched_range(2, 99, vec![b10.data()]));

    assert!(
        !has(&storage, wallet_cell),
        "replay must not resurrect the wallet cell"
    );
    assert!(
        has(&storage, Key::CellLockScript(&other, 10, 0, 1).into_vec()),
        "the replayed script still gets its own cell"
    );
}

/// B: the creating block lies below the wallet's start, so its spend was
/// indexed without resolving the input. A replay must not index the creation.
#[test]
fn creation_replayed_after_spend_is_not_resurrected() {
    let (storage, _dir) = new_storage("spent-b");
    let (wallet, other) = (lock(1), lock(2));
    storage.update_filter_scripts(vec![status(&wallet, 15)], SetScriptsCommand::All);
    let tx10 = pay(&[(&wallet, 100), (&other, 200)]);
    let b10 = block(10, Some(tx10.clone()));
    storage.filter_block(block(20, Some(spend(&tx10, 0, &wallet))).data());
    storage.filter_block(block(30, Some(pay(&[(&wallet, 300)]))).data());
    storage.update_block_number(1000);
    storage.update_min_filtered_block_number(1000);

    storage.update_filter_scripts(vec![status(&other, 1)], SetScriptsCommand::Partial);
    storage.add_matched_blocks(2, 99, vec![(b10.hash(), true)]);
    storage.update_min_filtered_block_number(100);
    assert!(storage.index_matched_range(2, 99, vec![b10.data()]));

    assert!(!has(
        &storage,
        Key::CellLockScript(&wallet, 10, 0, 0).into_vec()
    ));
    assert!(
        has(&storage, Key::CellLockScript(&wallet, 20, 0, 0).into_vec()),
        "change kept"
    );
    assert!(
        has(&storage, Key::CellLockScript(&wallet, 30, 0, 0).into_vec()),
        "live kept"
    );
}

/// Scoped store with a wallet cell at block 10, scanned (settled) through 10.
fn scoped_wallet_with_cell(storage: &crate::storage::Storage, wallet: &Script) -> ScanIdentity {
    storage.init_genesis_block(BlockBuilder::default().build().data());
    storage.update_filter_scripts(vec![status(wallet, 1)], SetScriptsCommand::All);
    storage.prepare_scoped_scans().unwrap();
    let id = ScanIdentity::registered(storage, wallet, ScriptType::Lock).unwrap();
    let st = storage.scan_state(&id).unwrap().unwrap();
    let b10 = block(10, Some(pay(&[(wallet, 100)])));
    let hash: [u8; 32] = b10.hash().as_slice().try_into().unwrap();
    let range = storage
        .begin_scan_range(&id, st.epoch, 2, 10, [9; 32], vec![hash])
        .unwrap();
    storage
        .index_scan_range(&id, st.epoch, range.id, vec![b10.data()])
        .unwrap();
    id
}

/// C: a start above the scanned point, with cells kept, is clamped. A spend
/// inside the skipped range can no longer hide behind a served live cell.
#[test]
fn forward_registration_is_clamped_to_the_settled_point() {
    let (storage, _dir) = new_storage("spent-c");
    let wallet = lock(1);
    let id = scoped_wallet_with_cell(&storage, &wallet);
    let wallet_cell = Key::CellLockScript(&wallet, 10, 0, 0).into_vec();
    assert!(has(&storage, wallet_cell.clone()));
    assert_eq!(storage.scan_state(&id).unwrap().unwrap().settled, 10);

    for command in [SetScriptsCommand::All, SetScriptsCommand::Partial] {
        storage.update_filter_scripts(vec![status(&wallet, 50)], command);
        let id = ScanIdentity::registered(&storage, &wallet, ScriptType::Lock).unwrap();
        let st = storage.scan_state(&id).unwrap().unwrap();
        assert_eq!((st.floor, st.settled), (1, 10), "no gap between 10 and 50");
        assert_eq!(cursor_of(&storage, &wallet), 10);
        assert!(
            has(&storage, wallet_cell.clone()),
            "cell below the clamp is kept"
        );
    }
    // The scan continues contiguously from 11.
    let id = ScanIdentity::registered(&storage, &wallet, ScriptType::Lock).unwrap();
    let st = storage.scan_state(&id).unwrap().unwrap();
    assert!(storage
        .begin_scan_range(&id, st.epoch, 11, 100, [9; 32], vec![])
        .is_ok());
}

/// A start below the settled point still rewinds.
#[test]
fn backward_registration_still_rewinds() {
    let (storage, _dir) = new_storage("spent-rewind");
    let wallet = lock(1);
    scoped_wallet_with_cell(&storage, &wallet);
    storage.update_filter_scripts(vec![status(&wallet, 5)], SetScriptsCommand::Partial);
    assert_eq!(cursor_of(&storage, &wallet), 5);
    assert!(!has(
        &storage,
        Key::CellLockScript(&wallet, 10, 0, 0).into_vec()
    ));
}

/// A script without kept cells may still start later: nothing is skipped over.
#[test]
fn forward_registration_without_cells_is_allowed() {
    let (storage, _dir) = new_storage("spent-nocells");
    let wallet = lock(1);
    storage.init_genesis_block(BlockBuilder::default().build().data());
    storage.update_filter_scripts(vec![status(&wallet, 1)], SetScriptsCommand::All);
    storage.prepare_scoped_scans().unwrap();
    storage.update_filter_scripts(vec![status(&wallet, 50)], SetScriptsCommand::All);
    assert_eq!(cursor_of(&storage, &wallet), 50);
}

/// An unregistered script keeps a dormant coverage record, so registering it
/// again cannot skip over history that was never scanned.
#[test]
fn dormant_script_cannot_be_reregistered_above_its_coverage() {
    let (storage, _dir) = new_storage("spent-dormant");
    let wallet = lock(1);
    scoped_wallet_with_cell(&storage, &wallet);
    storage.update_filter_scripts(vec![status(&wallet, 10)], SetScriptsCommand::Delete);
    assert!(storage.get_filter_scripts().is_empty());
    storage.update_filter_scripts(vec![status(&wallet, 50)], SetScriptsCommand::Partial);
    assert_eq!(cursor_of(&storage, &wallet), 10);
    assert!(has(
        &storage,
        Key::CellLockScript(&wallet, 10, 0, 0).into_vec()
    ));
    // Same through an ALL that drops the script and a later ALL that returns it.
    storage.update_filter_scripts(vec![], SetScriptsCommand::All);
    assert!(storage.get_filter_scripts().is_empty());
    storage.update_filter_scripts(vec![status(&wallet, 70)], SetScriptsCommand::All);
    assert_eq!(cursor_of(&storage, &wallet), 10);
}

/// A store written before the done markers existed: registration of an empty
/// script now marks it done, so the legacy-damage tests forget those markers.
fn forget_done_markers(storage: &crate::storage::Storage) {
    let prefix = Key::Meta("CONSUMED_REPAIR_SCRIPT_V1").into_vec();
    let keys: Vec<Vec<u8>> = storage
        .iterator_collect(
            crate::storage::IteratorMode::From(&prefix, crate::storage::Direction::Forward),
            |(key, _)| key.starts_with(&prefix),
        )
        .into_iter()
        .map(|(key, _)| key)
        .collect();
    let mut batch = storage.batch();
    for key in keys {
        batch.delete(&key);
    }
    batch.commit().unwrap();
}

/// Damaged store as written by <= 1.8.7.1: the wallet's cell row is back
/// although its spend (change to the wallet) is in the wallet's history.
fn damaged_store(name: &str) -> (crate::storage::Storage, tempfile::TempDir, Script, Script) {
    let (storage, dir) = new_storage(name);
    let (wallet, other) = (lock(1), lock(2));
    storage.update_filter_scripts(vec![status(&wallet, 1)], SetScriptsCommand::All);
    let tx10 = pay(&[(&wallet, 100), (&other, 200)]);
    let b10 = block(10, Some(tx10.clone()));
    storage.filter_block(b10.data());
    // Spent at 20 to the wallet's own change, plus a live cell at 30.
    storage.filter_block(block(20, Some(spend(&tx10, 0, &wallet))).data());
    storage.filter_block(block(30, Some(pay(&[(&wallet, 300)]))).data());
    // The old global replay: the creation is indexed again for the wallet.
    let scripts = [(wallet.clone(), ScriptType::Lock)].into_iter().collect();
    storage
        .filter_block_for_scripts(b10.data(), &scripts)
        .unwrap();
    assert!(has(
        &storage,
        Key::CellLockScript(&wallet, 10, 0, 0).into_vec()
    ));
    forget_done_markers(&storage);
    (storage, dir, wallet, other)
}

#[test]
fn repair_removes_consumed_cells_once_and_keeps_live_ones() {
    let (storage, _dir, wallet, other) = damaged_store("repair");
    let stale = Key::CellLockScript(&wallet, 10, 0, 0).into_vec();
    let change = Key::CellLockScript(&wallet, 20, 0, 0).into_vec();
    let live = Key::CellLockScript(&wallet, 30, 0, 0).into_vec();
    let other_cell = Key::CellLockScript(&other, 10, 0, 1).into_vec();
    let before_other = has(&storage, other_cell.clone());

    let first = storage.repair_consumed_cells().unwrap();
    assert_eq!((first.cells_removed, first.complete), (1, true));
    assert!(!has(&storage, stale));
    assert!(has(&storage, change.clone()) && has(&storage, live.clone()));
    assert_eq!(has(&storage, other_cell), before_other);

    // The per-script marker skips later runs.
    let second = storage.repair_consumed_cells().unwrap();
    assert_eq!(
        (second.cells_removed, second.scripts, second.complete),
        (0, 0, true)
    );
    assert!(has(&storage, change) && has(&storage, live));
}

/// A pending send's inputs live only in pending/fetched state, never in the
/// script's history, so the repair can never touch them.
#[test]
fn repair_never_touches_pending_send_inputs() {
    let (storage, _dir) = new_storage("repair-pending");
    let (wallet, stranger) = (lock(1), lock(3));
    storage.update_filter_scripts(vec![status(&wallet, 1)], SetScriptsCommand::All);
    let tx10 = pay(&[(&wallet, 100)]);
    storage.filter_block(block(10, Some(tx10.clone())).data());
    // A broadcast send spending that cell, stored as a fetched transaction
    // (no history rows), as the app's own pending send is.
    let pending = spend(&tx10, 0, &stranger);
    storage.add_fetched_tx(
        &pending.data(),
        &HeaderWithExtension {
            header: block(40, None).header().data(),
            extension: None,
        },
    );
    assert!(storage.get_transaction(&pending.hash()).is_some());
    let cell = Key::CellLockScript(&wallet, 10, 0, 0).into_vec();
    let stats = storage.repair_consumed_cells().unwrap();
    assert_eq!(stats.cells_removed, 0);
    assert!(has(&storage, cell), "the pending send's input stays live");
}

/// A script registered after the first run is repaired on the launch it first
/// appears, and only once.
#[test]
fn wallet_registered_later_is_repaired_once() {
    let (storage, _dir, wallet, other) = damaged_store("repair-later");
    let stale = Key::CellLockScript(&wallet, 10, 0, 0).into_vec();
    storage.update_block_number(30);
    storage.update_min_filtered_block_number(30);
    // The wallet is not registered at the first launch.
    storage.update_filter_scripts(vec![status(&other, 30)], SetScriptsCommand::All);
    forget_done_markers(&storage);
    let first = storage.repair_consumed_cells().unwrap();
    assert_eq!((first.scripts, first.complete), (1, true));
    assert!(
        has(&storage, stale.clone()),
        "dormant wallet not walked yet"
    );
    // Switched back later: the next launch repairs it.
    storage.update_filter_scripts(vec![status(&wallet, 30)], SetScriptsCommand::Partial);
    let second = storage.repair_consumed_cells().unwrap();
    assert_eq!((second.scripts, second.cells_removed), (1, 1));
    assert!(!has(&storage, stale));
    let third = storage.repair_consumed_cells().unwrap();
    assert_eq!(
        (third.scripts, third.cells_removed, third.complete),
        (0, 0, true)
    );
}

/// A corrupt history transaction must never panic or block init: it is skipped.
#[test]
fn repair_skips_a_corrupt_history_transaction() {
    let (storage, _dir) = new_storage("repair-corrupt");
    let wallet = lock(1);
    storage.update_filter_scripts(vec![status(&wallet, 1)], SetScriptsCommand::All);
    let t10 = pay(&[(&wallet, 100)]);
    storage.filter_block(block(10, Some(t10.clone())).data());
    let live = Key::CellLockScript(&wallet, 10, 0, 0).into_vec();
    let mut batch = storage.batch();
    batch.put(&Key::TxHash(&t10.hash()).into_vec(), &[0u8; 14]);
    batch.commit().unwrap();
    let stats = storage.repair_consumed_cells().unwrap();
    assert_eq!((stats.cells_removed, stats.complete), (0, true));
    assert!(has(&storage, live));
}

/// Out of budget mid-script: progress is kept, the next launch resumes, and the
/// result matches an unbounded run.
#[test]
fn repair_resumes_after_running_out_of_budget() {
    let (storage, _dir, wallet, _other) = damaged_store("repair-resume");
    let stale = Key::CellLockScript(&wallet, 10, 0, 0).into_vec();
    let mut runs = 0;
    loop {
        // One history row per chunk and no time: one chunk per launch.
        let stats = storage
            .repair_consumed_cells_bounded(std::time::Duration::ZERO, 1)
            .unwrap();
        runs += 1;
        if stats.complete {
            break;
        }
        assert!(runs < 50, "must finish");
    }
    assert!(runs > 1, "work was split across launches");
    assert!(!has(&storage, stale));
    assert!(has(
        &storage,
        Key::CellLockScript(&wallet, 20, 0, 0).into_vec()
    ));
    assert!(has(
        &storage,
        Key::CellLockScript(&wallet, 30, 0, 0).into_vec()
    ));
}

/// A longer script that shares this script's raw prefix does not count as
/// "keeps cell rows": the script has none.
#[test]
fn cell_rows_check_is_exact_not_a_prefix() {
    let (storage, _dir) = new_storage("spent-exact");
    let wallet = lock(1);
    let longer = Script::new_builder().args(vec![1u8, 2u8].pack()).build();
    storage.init_genesis_block(BlockBuilder::default().build().data());
    storage.update_filter_scripts(
        vec![status(&wallet, 1), status(&longer, 1)],
        SetScriptsCommand::All,
    );
    storage.filter_block(block(10, Some(pay(&[(&longer, 100)]))).data());
    assert!(has(
        &storage,
        Key::CellLockScript(&longer, 10, 0, 0).into_vec()
    ));
    assert!(!storage.script_has_cell_rows(&wallet, &ScriptType::Lock));
    assert!(storage.script_has_cell_rows(&longer, &ScriptType::Lock));
}

/// A reorg lowers a dormant script's coverage, so re-registering it rewinds
/// over the fork instead of resuming above it.
#[test]
fn reorg_lowers_dormant_coverage() {
    let (storage, _dir) = new_storage("spent-dormant-reorg");
    let wallet = lock(1);
    scoped_wallet_with_cell(&storage, &wallet);
    storage.update_filter_scripts(vec![status(&wallet, 10)], SetScriptsCommand::Delete);
    storage.rollback_to_block(8);
    storage.update_filter_scripts(vec![status(&wallet, 30)], SetScriptsCommand::Partial);
    assert_eq!(cursor_of(&storage, &wallet), 7);
}

/// A read failure mid-repair is never taken for the end of history: the script is
/// not marked done, the resume key stays, and storage keeps working (the failed
/// read must not poison the connection lock). Once readable, a later run finishes.
#[test]
fn repair_read_error_leaves_the_script_resumable_and_storage_usable() {
    let (storage, _dir, wallet, _other) = damaged_store("repair-read-error");
    let stale = Key::CellLockScript(&wallet, 10, 0, 0).into_vec();
    // An unreadable history row after the damaged ones (a NULL value fails the read).
    let bad_key = Key::TxLockScript(&wallet, 40, 0, 0, crate::storage::CellType::Output).into_vec();
    {
        let conn = storage.conn.lock().unwrap();
        conn.execute(
            "INSERT INTO kv VALUES (?1, NULL)",
            rusqlite::params![bad_key.clone()],
        )
        .unwrap();
    }
    // One row per chunk: the first launch makes progress and leaves a resume key.
    let first = storage
        .repair_consumed_cells_bounded(std::time::Duration::ZERO, 1)
        .unwrap();
    assert!(!first.complete);
    let mut failed = false;
    for _ in 0..20 {
        let stats = storage
            .repair_consumed_cells_bounded(std::time::Duration::ZERO, 1)
            .unwrap();
        if stats.failed_scripts > 0 {
            failed = true;
            break;
        }
    }
    assert!(failed, "the unreadable row is reported as a failed script");
    // Not done, resume key kept.
    let suffix = [wallet.as_slice(), &[0u8]].concat();
    let done = [
        Key::Meta("CONSUMED_REPAIR_SCRIPT_V1").into_vec(),
        suffix.clone(),
    ]
    .concat();
    let resume = [Key::Meta("CONSUMED_REPAIR_RESUME_V1").into_vec(), suffix].concat();
    assert!(!has(&storage, done));
    assert!(has(&storage, resume));
    // Init-style reads still work: the connection lock is not poisoned.
    assert_eq!(storage.get_filter_scripts().len(), 1);
    assert!(storage.get_transaction(&Byte32::default()).is_none());
    // The row becomes readable: the next launches finish and repair the cell.
    {
        let conn = storage.conn.lock().unwrap();
        conn.execute("DELETE FROM kv WHERE key = ?1", rusqlite::params![bad_key])
            .unwrap();
    }
    let mut complete = false;
    for _ in 0..50 {
        if storage
            .repair_consumed_cells_bounded(std::time::Duration::ZERO, 1)
            .unwrap()
            .complete
        {
            complete = true;
            break;
        }
    }
    assert!(complete);
    assert!(!has(&storage, stale));
}

/// A wallet removed before dormant records existed keeps cells but has neither a
/// cursor nor a dormant record. A cell created at 10 and spent at 20 while the
/// wallet was absent must be gone after a re-import at 50: the start is rewound
/// to the lowest retained cell, so block 20 is scanned.
#[test]
fn reimport_without_a_coverage_record_rewinds_to_the_lowest_retained_cell() {
    let (storage, _dir) = new_storage("spent-no-record");
    let wallet = lock(1);
    let stranger = lock(3);
    scoped_wallet_with_cell(&storage, &wallet);
    let cell = Key::CellLockScript(&wallet, 10, 0, 0).into_vec();
    // Removed by an older build: no dormant record is kept.
    storage.update_filter_scripts(vec![status(&wallet, 10)], SetScriptsCommand::Delete);
    let suffix = [wallet.as_slice(), &[0u8]].concat();
    StorageBackend::delete(
        &storage,
        &[Key::Meta("HISTORY_DORMANT_V1").into_vec(), suffix].concat(),
    )
    .unwrap();
    assert!(has(&storage, cell.clone()));

    storage.update_filter_scripts(vec![status(&wallet, 50)], SetScriptsCommand::All);
    assert!(cursor_of(&storage, &wallet) <= 10, "rewound to the cell");

    // The scan reaches block 20, which spent the cell while the wallet was absent.
    let tx10 = pay(&[(&wallet, 100)]);
    let b20 = block(20, Some(spend(&tx10, 0, &stranger)));
    let id = ScanIdentity::registered(&storage, &wallet, ScriptType::Lock).unwrap();
    let st = storage.scan_state(&id).unwrap().unwrap();
    let hash: [u8; 32] = b20.hash().as_slice().try_into().unwrap();
    let range = storage
        .begin_scan_range(&id, st.epoch, st.settled + 1, 100, [9; 32], vec![hash])
        .unwrap();
    storage
        .index_scan_range(&id, st.epoch, range.id, vec![b20.data()])
        .unwrap();
    assert!(!has(&storage, cell), "the spent cell is gone");
}

/// No retained cells and no record: the requested start is kept.
#[test]
fn no_record_and_no_cells_keeps_the_requested_start() {
    let (storage, _dir) = new_storage("spent-no-record-no-cells");
    let wallet = lock(1);
    storage.init_genesis_block(BlockBuilder::default().build().data());
    storage.update_filter_scripts(vec![status(&wallet, 50)], SetScriptsCommand::All);
    assert_eq!(cursor_of(&storage, &wallet), 50);
}

/// A read failure in one script's history must not stop the others: script A has
/// an unreadable row, script B has a stale spent cell. One run repairs B and
/// leaves A not done and resumable.
#[test]
fn repair_read_failure_is_isolated_to_its_script() {
    let (storage, _dir) = new_storage("repair-isolated");
    let (a, b, stranger) = (lock(1), lock(4), lock(3));
    storage.update_filter_scripts(vec![status(&a, 1), status(&b, 1)], SetScriptsCommand::All);
    // A: two readable history rows, then an unreadable one.
    storage.filter_block(block(10, Some(pay(&[(&a, 100)]))).data());
    storage.filter_block(block(20, Some(pay(&[(&a, 50)]))).data());
    let bad_key = Key::TxLockScript(&a, 40, 0, 0, crate::storage::CellType::Output).into_vec();
    {
        let conn = storage.conn.lock().unwrap();
        conn.execute(
            "INSERT INTO kv VALUES (?1, NULL)",
            rusqlite::params![bad_key],
        )
        .unwrap();
    }
    // B: created at 10, spent at 20, creation replayed (legacy damage).
    let tx10 = pay(&[(&b, 100)]);
    let b10 = block(10, Some(tx10.clone()));
    storage.filter_block(b10.data());
    storage.filter_block(block(20, Some(spend(&tx10, 0, &stranger))).data());
    let only_b = [(b.clone(), ScriptType::Lock)].into_iter().collect();
    storage
        .filter_block_for_scripts(b10.data(), &only_b)
        .unwrap();
    forget_done_markers(&storage);
    let stale = Key::CellLockScript(&b, 10, 0, 0).into_vec();
    assert!(has(&storage, stale.clone()));

    let stats = storage
        .repair_consumed_cells_bounded(std::time::Duration::from_secs(30), 1)
        .unwrap();
    assert_eq!((stats.failed_scripts, stats.complete), (1, false));
    assert!(!has(&storage, stale), "B was repaired despite A failing");

    let marker = |name: &str, script: &Script| {
        has(
            &storage,
            [
                Key::Meta(name).into_vec(),
                script.as_slice().to_vec(),
                vec![0],
            ]
            .concat(),
        )
    };
    assert!(!marker("CONSUMED_REPAIR_SCRIPT_V1", &a), "A is not done");
    assert!(
        marker("CONSUMED_REPAIR_RESUME_V1", &a),
        "A keeps its resume key"
    );
    assert!(marker("CONSUMED_REPAIR_SCRIPT_V1", &b), "B is done");
}

/// A panic under the connection lock poisons it. Clearing the poison after a
/// caught panic keeps storage usable, so init can continue.
#[test]
fn clearing_lock_poison_after_a_caught_panic_keeps_storage_usable() {
    let (storage, _dir) = new_storage("spent-poison");
    let wallet = lock(1);
    storage.update_filter_scripts(vec![status(&wallet, 1)], SetScriptsCommand::All);
    let caught = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let _guard = storage.conn.lock().unwrap();
        panic!("simulated failure under the storage lock");
    }));
    assert!(caught.is_err());
    assert!(storage.conn.is_poisoned());
    StorageBackend::clear_lock_poison(&storage);
    assert!(!storage.conn.is_poisoned());
    assert_eq!(storage.get_filter_scripts().len(), 1);
}

fn repair_done(storage: &crate::storage::Storage, script: &Script) -> bool {
    !crate::storage::consumed_repair::repair_pending(storage, script.as_slice(), &ScriptType::Lock)
}

/// A script registered with no stored rows cannot hold a stale-spent row, so it
/// is done at registration and needs no repair.
#[test]
fn fresh_script_is_done_at_registration() {
    let (storage, _dir) = new_storage("fresh-done");
    let wallet = lock(1);
    assert!(!repair_done(&storage, &wallet));
    storage.update_filter_scripts(vec![status(&wallet, 1)], SetScriptsCommand::All);
    assert!(repair_done(&storage, &wallet));
}

#[test]
fn script_with_cells_only_is_not_marked_done() {
    let (storage, _dir) = new_storage("cells-only");
    let wallet = lock(1);
    StorageBackend::put(
        &storage,
        Key::CellLockScript(&wallet, 10, 0, 0).into_vec(),
        vec![0u8; 32],
    )
    .unwrap();
    storage.update_filter_scripts(vec![status(&wallet, 1)], SetScriptsCommand::All);
    assert!(!repair_done(&storage, &wallet));
}

#[test]
fn script_with_history_only_is_not_marked_done() {
    let (storage, _dir) = new_storage("history-only");
    let wallet = lock(1);
    StorageBackend::put(
        &storage,
        Key::TxLockScript(&wallet, 10, 0, 0, crate::storage::CellType::Output).into_vec(),
        vec![0u8; 32],
    )
    .unwrap();
    storage.update_filter_scripts(vec![status(&wallet, 1)], SetScriptsCommand::Partial);
    assert!(!repair_done(&storage, &wallet));
}

/// A longer neighbouring script shares the raw prefix: any row under the prefix
/// blocks the marker.
#[test]
fn neighbour_prefix_row_blocks_the_marker() {
    let (storage, _dir) = new_storage("neighbour");
    let wallet = lock(1);
    let neighbour = Script::new_builder().args(vec![1u8, 9].pack()).build();
    StorageBackend::put(
        &storage,
        Key::CellLockScript(&neighbour, 10, 0, 0).into_vec(),
        vec![0u8; 32],
    )
    .unwrap();
    storage.update_filter_scripts(vec![status(&wallet, 1)], SetScriptsCommand::All);
    assert!(!repair_done(&storage, &wallet));
}

/// A marker already present is never rewritten, and an existing one is kept.
#[test]
fn existing_marker_is_kept_when_rows_exist() {
    let (storage, _dir) = new_storage("marker-kept");
    let wallet = lock(1);
    storage.update_filter_scripts(vec![status(&wallet, 1)], SetScriptsCommand::All);
    storage.filter_block(block(10, Some(pay(&[(&wallet, 100)]))).data());
    storage.update_filter_scripts(vec![status(&wallet, 1)], SetScriptsCommand::Partial);
    assert!(repair_done(&storage, &wallet));
}

/// The probe stops at the first row: a large history is never read.
#[test]
fn registration_probe_reads_at_most_one_row_of_a_large_history() {
    let (storage, _dir) = new_storage("probe-bounded");
    let wallet = lock(1);
    let mut batch = StorageBackend::batch(&storage);
    for i in 0..10_000u64 {
        BatchWriter::put(
            &mut batch,
            &Key::TxLockScript(&wallet, i, 0, 0, crate::storage::CellType::Output).into_vec(),
            &[0u8; 32],
        );
    }
    BatchWriter::commit(batch).unwrap();
    let prefix = [
        vec![crate::storage::KeyPrefix::TxLockScript as u8],
        crate::storage::extract_raw_data(&wallet),
    ]
    .concat();
    let visited = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
    let empty = crate::storage::consumed_repair::prefix_is_empty(&storage, prefix, &visited).unwrap();
    assert!(!empty);
    assert!(visited.load(std::sync::atomic::Ordering::Relaxed) <= 2);
}
