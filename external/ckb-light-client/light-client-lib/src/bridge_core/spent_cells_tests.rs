//! Regression tests: the light client never serves a cell that is already spent.
//! A and B: a historical replay for another script resurrecting a spent cell.
//! C: a registration start above the scanned point opening an unscanned gap.
use super::*;
use crate::storage::consumed_repair::ConsumedRepair;
use crate::storage::scan::{ScanIdentity, ScanStorage};
use crate::storage::{
    HeaderWithExtension, Key, LightClientStorage, ScriptStatus, ScriptType, SetScriptsCommand,
    StorageBackend,
};
use crate::tests::utils::new_storage;
use ckb_types::{
    core::{BlockBuilder, BlockView, EpochNumberWithFraction, TransactionBuilder, TransactionView},
    packed::{CellInput, CellOutput, OutPoint, Script},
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

/// Skipping old history is an explicit wipe: the script's rows go, and the new
/// start is then honoured.
#[test]
fn explicit_wipe_allows_a_later_start() {
    let (storage, _dir) = new_storage("spent-wipe");
    let wallet = lock(1);
    scoped_wallet_with_cell(&storage, &wallet);
    storage.wipe_script_rows(&status(&wallet, 10));
    assert!(!has(
        &storage,
        Key::CellLockScript(&wallet, 10, 0, 0).into_vec()
    ));
    storage.update_filter_scripts(vec![status(&wallet, 50)], SetScriptsCommand::All);
    assert_eq!(cursor_of(&storage, &wallet), 50);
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

    // The marker skips later runs; the per-script walk itself is idempotent too.
    let second = storage.repair_consumed_cells().unwrap();
    assert_eq!(
        (second.cells_removed, second.scripts, second.complete),
        (0, 0, true)
    );
    let rerun = storage
        .repair_script_consumed_cells(&status(&wallet, 1), b"scratch-marker")
        .unwrap();
    assert_eq!(rerun.1, 0);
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

/// A script registered after the repair is not walked again.
#[test]
fn repair_runs_once_per_store() {
    let (storage, _dir, wallet, _other) = damaged_store("repair-once");
    let first = storage.repair_consumed_cells().unwrap();
    assert_eq!(first.scripts, 1);
    storage.update_filter_scripts(vec![status(&lock(9), 1)], SetScriptsCommand::Partial);
    assert_eq!(storage.repair_consumed_cells().unwrap().scripts, 0);
    assert!(!has(
        &storage,
        Key::CellLockScript(&wallet, 10, 0, 0).into_vec()
    ));
}
