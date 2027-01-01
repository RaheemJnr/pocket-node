use ckb_types::packed::Script;

use crate::storage::{self, LightClientStorage};
use crate::tests::utils::new_storage;

#[test]
fn scoped_scan_settlement_does_not_advance_other_script() {
    use crate::storage::scan::{ScanIdentity, ScanState, ScanStorage};
    use crate::storage::{ScriptStatus, ScriptType};
    use ckb_types::prelude::*;
    let (store, _dir) = new_storage("scoped_scan_settlement");
    let old = Script::new_builder().args(vec![1u8].pack()).build();
    let live = Script::new_builder().args(vec![2u8].pack()).build();
    store.update_filter_scripts(
        vec![
            ScriptStatus {
                script: old.clone(),
                script_type: ScriptType::Lock,
                block_number: 10,
            },
            ScriptStatus {
                script: live.clone(),
                script_type: ScriptType::Lock,
                block_number: 100,
            },
        ],
        Default::default(),
    );
    let old_id = ScanIdentity::registered(&store, &old, ScriptType::Lock).unwrap();
    let live_id = ScanIdentity::registered(&store, &live, ScriptType::Lock).unwrap();
    store
        .install_scan_states(
            [7; 16],
            vec![
                ScanState::settled(old_id.clone(), [7; 16], 10, 10),
                ScanState::settled(live_id.clone(), [7; 16], 100, 100),
            ],
        )
        .unwrap();
    let debt = store
        .begin_scan_range(&old_id, [7; 16], 11, 20, [9; 32], vec![[1; 32]])
        .unwrap();
    store
        .begin_scan_range(&live_id, [7; 16], 101, 101, [9; 32], vec![])
        .unwrap();
    assert_eq!(store.scan_state(&old_id).unwrap().unwrap().settled, 10);
    assert_eq!(store.scan_state(&live_id).unwrap().unwrap().settled, 101);
    assert!(store
        .finish_scan_range(&old_id, [7; 16], debt.id, &[])
        .is_err());
    store
        .finish_scan_range(&old_id, [7; 16], debt.id, &[[1; 32]])
        .unwrap();
    let cursors = store.get_filter_scripts();
    assert_eq!(
        cursors
            .iter()
            .find(|s| s.script == old)
            .unwrap()
            .block_number,
        20
    );
    assert_eq!(
        cursors
            .iter()
            .find(|s| s.script == live)
            .unwrap()
            .block_number,
        101
    );
}

#[test]
fn scoped_scan_rejects_gaps_and_stale_registration() {
    use crate::storage::scan::{ScanIdentity, ScanState, ScanStorage};
    use crate::storage::{ScriptStatus, ScriptType};
    let (store, _dir) = new_storage("scoped_scan_stale");
    let script = Script::default();
    store.update_filter_scripts(
        vec![ScriptStatus {
            script: script.clone(),
            script_type: ScriptType::Lock,
            block_number: 10,
        }],
        Default::default(),
    );
    let id = ScanIdentity::registered(&store, &script, ScriptType::Lock).unwrap();
    store
        .install_scan_states(
            [7; 16],
            vec![ScanState::settled(id.clone(), [7; 16], 10, 10)],
        )
        .unwrap();
    assert!(store
        .begin_scan_range(&id, [7; 16], 12, 20, [9; 32], vec![])
        .is_err());
    assert!(store
        .begin_scan_range(&id, [8; 16], 11, 20, [9; 32], vec![])
        .is_err());
    assert!(store
        .begin_scan_range(&id, [7; 16], 11, 10, [9; 32], vec![])
        .is_err());
    let pending = store
        .begin_scan_range(&id, [7; 16], 11, 20, [9; 32], vec![[1; 32]])
        .unwrap();
    store.update_filter_scripts(
        vec![ScriptStatus {
            script,
            script_type: ScriptType::Lock,
            block_number: 10,
        }],
        Default::default(),
    );
    assert!(store
        .finish_scan_range(&id, [7; 16], pending.id, &[[1; 32]])
        .is_err());
    assert_eq!(store.get_filter_scripts()[0].block_number, 10);
}

#[test]
fn begin_scan_ranges_rejects_stale_epoch_or_gap() {
    use crate::storage::scan::{ScanIdentity, ScanState, ScanStorage};
    use crate::storage::{ScriptStatus, ScriptType};
    use ckb_types::prelude::*;
    let (store, _dir) = new_storage("begin_scan_ranges_rejects");
    let scripts: Vec<_> = (1..=3u8)
        .map(|n| Script::new_builder().args([n].pack()).build())
        .collect();
    let heights = [10u64, 300, 900];
    store.update_filter_scripts(
        scripts
            .iter()
            .zip(heights)
            .map(|(script, block_number)| ScriptStatus {
                script: script.clone(),
                script_type: ScriptType::Lock,
                block_number,
            })
            .collect(),
        Default::default(),
    );
    let ids: Vec<_> = scripts
        .iter()
        .map(|s| ScanIdentity::registered(&store, s, ScriptType::Lock).unwrap())
        .collect();
    store
        .install_scan_states(
            [7; 16],
            ids.iter()
                .zip(heights)
                .map(|(id, n)| ScanState::settled(id.clone(), [7; 16], n, n))
                .collect(),
        )
        .unwrap();
    let items = |matched: Option<usize>| -> Vec<(ScanIdentity, u64, Vec<[u8; 32]>)> {
        ids.iter()
            .zip(heights)
            .enumerate()
            .map(|(i, (id, n))| {
                let hashes = if matched == Some(i) {
                    vec![[1; 32]]
                } else {
                    vec![]
                };
                (id.clone(), n + 1, hashes)
            })
            .collect()
    };
    let unchanged = |store: &crate::storage::Storage| {
        for (id, n) in ids.iter().zip(heights) {
            let state = store.scan_state(id).unwrap().unwrap();
            assert_eq!((state.settled, state.pending), (n, None));
        }
    };
    // Stale epoch: nothing written.
    assert!(store
        .begin_scan_ranges([8; 16], 1000, [9; 32], items(None))
        .is_err());
    unchanged(&store);
    // The range ends before the last member's next block: all or nothing.
    assert!(store
        .begin_scan_ranges([7; 16], 899, [9; 32], items(None))
        .is_err());
    unchanged(&store);
    // A script listed twice.
    let mut twice = items(None);
    twice.push(twice[0].clone());
    assert!(store
        .begin_scan_ranges([7; 16], 1000, [9; 32], twice)
        .is_err());
    unchanged(&store);
    // Duplicate matches in one member.
    let mut duplicate = items(None);
    duplicate[1].2 = vec![[1; 32], [1; 32]];
    assert!(store
        .begin_scan_ranges([7; 16], 1000, [9; 32], duplicate)
        .is_err());
    unchanged(&store);
    // A member that already holds a different pending range.
    store
        .begin_scan_range(&ids[2], [7; 16], 901, 950, [9; 32], vec![[2; 32]])
        .unwrap();
    assert!(store
        .begin_scan_ranges([7; 16], 1000, [9; 32], items(None))
        .is_err());
    for (id, n) in ids.iter().zip(heights).take(2) {
        assert_eq!(store.scan_state(id).unwrap().unwrap().settled, n);
    }
    // Valid: each member's range starts at its own next block.
    let ranges = store
        .begin_scan_ranges([7; 16], 1000, [9; 32], items(Some(1))[..2].to_vec())
        .unwrap();
    assert_eq!(
        ranges.iter().map(|r| r.start).collect::<Vec<_>>(),
        vec![11, 301]
    );
    assert_eq!(store.scan_state(&ids[0]).unwrap().unwrap().settled, 1000);
    let b = store.scan_state(&ids[1]).unwrap().unwrap();
    assert_eq!(b.settled, 300);
    assert_eq!(b.pending.unwrap().matches, vec![[1; 32]]);
    let cursors: Vec<_> = store
        .get_filter_scripts()
        .iter()
        .map(|s| s.block_number)
        .collect();
    assert!(cursors.contains(&1000) && cursors.contains(&300));
}

#[test]
fn begin_scan_ranges_rejects_member_that_moved_since_selection() {
    use crate::storage::scan::{ScanIdentity, ScanState, ScanStorage};
    use crate::storage::{ScriptStatus, ScriptType};
    use ckb_types::prelude::*;
    let (store, _dir) = new_storage("begin_scan_ranges_moved");
    let scripts: Vec<_> = (1..=2u8)
        .map(|n| Script::new_builder().args([n].pack()).build())
        .collect();
    store.update_filter_scripts(
        scripts
            .iter()
            .map(|script| ScriptStatus {
                script: script.clone(),
                script_type: ScriptType::Lock,
                block_number: 10,
            })
            .collect(),
        Default::default(),
    );
    let ids: Vec<_> = scripts
        .iter()
        .map(|s| ScanIdentity::registered(&store, s, ScriptType::Lock).unwrap())
        .collect();
    store
        .install_scan_states(
            [7; 16],
            ids.iter()
                .map(|id| ScanState::settled(id.clone(), [7; 16], 10, 10))
                .collect(),
        )
        .unwrap();
    // Both were selected at block 11; then B settled 11..=50 elsewhere.
    store
        .begin_scan_range(&ids[1], [7; 16], 11, 50, [9; 32], vec![])
        .unwrap();
    // B's next block (51) is still inside the range, but the reply was for 11.
    assert!(store
        .begin_scan_ranges(
            [7; 16],
            1000,
            [9; 32],
            vec![(ids[0].clone(), 11, vec![]), (ids[1].clone(), 11, vec![])],
        )
        .is_err());
    let a = store.scan_state(&ids[0]).unwrap().unwrap();
    let b = store.scan_state(&ids[1]).unwrap().unwrap();
    assert_eq!((a.settled, a.pending), (10, None), "nothing is written");
    assert_eq!((b.settled, b.pending), (50, None));
    let cursors: Vec<_> = store
        .get_filter_scripts()
        .iter()
        .map(|s| s.block_number)
        .collect();
    assert!(cursors.contains(&10) && cursors.contains(&50));
}

#[test]
fn scoped_scan_debt_survives_reopen_without_publishing_progress() {
    use crate::storage::scan::{ScanIdentity, ScanState, ScanStorage};
    use crate::storage::{ScriptStatus, ScriptType, Storage};
    let (store, dir) = new_storage("scoped_scan_reopen");
    let script = Script::default();
    store.update_filter_scripts(
        vec![ScriptStatus {
            script: script.clone(),
            script_type: ScriptType::Lock,
            block_number: 10,
        }],
        Default::default(),
    );
    let id = ScanIdentity::registered(&store, &script, ScriptType::Lock).unwrap();
    store
        .install_scan_states(
            [7; 16],
            vec![ScanState::settled(id.clone(), [7; 16], 10, 10)],
        )
        .unwrap();
    let range = store
        .begin_scan_range(&id, [7; 16], 11, 20, [9; 32], vec![[1; 32], [2; 32]])
        .unwrap();
    drop(store);
    let reopened = Storage::new(dir.path().join("store.db"));
    assert_eq!(reopened.get_filter_scripts()[0].block_number, 10);
    assert_eq!(
        reopened.scan_state(&id).unwrap().unwrap().pending,
        Some(range.clone())
    );
    assert!(reopened
        .finish_scan_range(&id, [7; 16], range.id, &[[1; 32], [1; 32]])
        .is_err());
    reopened
        .finish_scan_range(&id, [7; 16], range.id, &[[2; 32], [1; 32]])
        .unwrap();
    drop(reopened);
    let settled = Storage::new(dir.path().join("store.db"));
    assert_eq!(settled.get_filter_scripts()[0].block_number, 20);
    assert!(settled.scan_state(&id).unwrap().unwrap().pending.is_none());
}

#[test]
fn scoped_scan_rejects_registration_floor_mismatch() {
    use crate::storage::scan::{ScanIdentity, ScanState, ScanStorage, SCAN_STATE};
    use crate::storage::{Key, ScriptStatus, ScriptType, StorageBackend};
    let (store, _dir) = new_storage("scoped_floor_mismatch");
    let script = Script::default();
    store.update_filter_scripts(
        vec![ScriptStatus {
            script: script.clone(),
            script_type: ScriptType::Lock,
            block_number: 10,
        }],
        Default::default(),
    );
    let id = ScanIdentity::registered(&store, &script, ScriptType::Lock).unwrap();
    let invalid = ScanState::settled(id.clone(), [7; 16], 1, 10);
    assert!(store
        .install_scan_states([7; 16], vec![invalid.clone()])
        .is_err());
    store
        .install_scan_states(
            [7; 16],
            vec![ScanState::settled(id.clone(), [7; 16], 10, 10)],
        )
        .unwrap();
    StorageBackend::put(
        &store,
        [Key::Meta(SCAN_STATE).into_vec(), id.suffix.clone()].concat(),
        serde_json::to_vec(&invalid).unwrap(),
    )
    .unwrap();
    assert!(store.scan_state(&id).is_err());
}

#[test]
fn duplicate_registration_uses_lowest_floor_and_settles_genesis() {
    use crate::storage::scan::{ScanIdentity, ScanStorage};
    use crate::storage::{ScriptStatus, ScriptType, SetScriptsCommand};
    use ckb_types::core::BlockBuilder;
    for partial in [false, true] {
        for reverse in [false, true] {
            let (store, _dir) = new_storage("duplicate_registration");
            store.init_genesis_block(BlockBuilder::default().build().data());
            store.prepare_scoped_scans().unwrap();
            let script = Script::default();
            let mut scripts = vec![0, 10]
                .into_iter()
                .map(|block_number| ScriptStatus {
                    script: script.clone(),
                    script_type: ScriptType::Lock,
                    block_number,
                })
                .collect::<Vec<_>>();
            if reverse {
                scripts.reverse();
            }
            store.update_filter_scripts(
                scripts,
                if partial {
                    SetScriptsCommand::Partial
                } else {
                    SetScriptsCommand::All
                },
            );
            store.prepare_scoped_scans().unwrap();
            let id = ScanIdentity::registered(&store, &script, ScriptType::Lock).unwrap();
            let state = store.scan_state(&id).unwrap().unwrap();
            assert_eq!(state.floor, 0);
            assert_eq!(state.settled, 0);
            assert_eq!(store.get_filter_scripts().len(), 1);
        }
    }
}

#[test]
fn scoped_history_index_does_not_resurrect_other_wallet_spent_output() {
    use crate::storage::scan::{ScanIdentity, ScanState, ScanStorage};
    use crate::storage::{Key, ScriptStatus, ScriptType, StorageBackend};
    use ckb_types::{
        core::{BlockBuilder, EpochNumberWithFraction, TransactionBuilder},
        packed::{CellInput, CellOutput, OutPoint},
        prelude::*,
    };
    let (store, _dir) = new_storage("scoped_index_spent");
    let live = Script::new_builder().args(vec![1u8].pack()).build();
    let old = Script::new_builder().args(vec![2u8].pack()).build();
    store.update_filter_scripts(
        vec![ScriptStatus {
            script: live.clone(),
            script_type: ScriptType::Lock,
            block_number: 1,
        }],
        Default::default(),
    );
    let tx = TransactionBuilder::default()
        .output(
            CellOutput::new_builder()
                .capacity(100u64)
                .lock(live.clone())
                .build(),
        )
        .output_data(vec![0u8].pack())
        .output(
            CellOutput::new_builder()
                .capacity(200u64)
                .lock(old.clone())
                .build(),
        )
        .output_data(vec![0u8].pack())
        .build();
    let block = BlockBuilder::default()
        .epoch(EpochNumberWithFraction::new(0, 0, 100).full_value())
        .number(10u64)
        .transaction(tx.clone())
        .build();
    store.filter_block(block.data());
    let spend = TransactionBuilder::default()
        .input(
            CellInput::new_builder()
                .previous_output(OutPoint::new(tx.hash(), 0))
                .build(),
        )
        .build();
    store.filter_block(
        BlockBuilder::default()
            .epoch(EpochNumberWithFraction::new(0, 0, 100).full_value())
            .number(20u64)
            .transaction(spend)
            .build()
            .data(),
    );
    store.update_block_number(100);
    store.update_min_filtered_block_number(100);
    store.update_filter_scripts(
        vec![ScriptStatus {
            script: old.clone(),
            script_type: ScriptType::Lock,
            block_number: 1,
        }],
        crate::storage::SetScriptsCommand::Partial,
    );
    assert!(
        StorageBackend::get(&store, Key::CellLockScript(&old, 10, 0, 1).into_vec())
            .unwrap()
            .is_none(),
        "historical cell must be absent before scoped replay"
    );
    let live_id = ScanIdentity::registered(&store, &live, ScriptType::Lock).unwrap();
    let old_id = ScanIdentity::registered(&store, &old, ScriptType::Lock).unwrap();
    store
        .install_scan_states(
            [7; 16],
            vec![
                ScanState::settled(live_id, [7; 16], 1, 100),
                ScanState::settled(old_id.clone(), [7; 16], 1, 1),
            ],
        )
        .unwrap();
    let range = store
        .begin_scan_range(
            &old_id,
            [7; 16],
            2,
            10,
            [9; 32],
            vec![block.hash().as_slice().try_into().unwrap()],
        )
        .unwrap();
    store
        .index_scan_range(&old_id, [7; 16], range.id, vec![block.data()])
        .unwrap();
    assert!(
        StorageBackend::get(&store, Key::CellLockScript(&live, 10, 0, 0).into_vec())
            .unwrap()
            .is_none(),
        "history replay must not resurrect the other wallet's spent output"
    );
    assert!(
        StorageBackend::get(&store, Key::CellLockScript(&old, 10, 0, 1).into_vec())
            .unwrap()
            .is_some()
    );
    assert_eq!(store.scan_state(&old_id).unwrap().unwrap().settled, 10);
}

#[test]
fn test_forget_update_min_filtred_number() {
    let (storage, _tmp_dir) = new_storage("forget_update_min_filtred_block");
    storage.update_min_filtered_block_number(66);
    storage.update_filter_scripts(
        vec![
            storage::ScriptStatus {
                script: Script::default(),
                script_type: storage::ScriptType::Lock,
                block_number: 33,
            },
            storage::ScriptStatus {
                script: Script::default(),
                script_type: storage::ScriptType::Type,
                block_number: 44,
            },
        ],
        Default::default(),
    );
    assert_eq!(storage.get_min_filtered_block_number(), 33);
}

fn indexed_recovery_fixture(proven_height: u64, rollback_spend: bool) {
    use crate::storage::{HeaderWithExtension, Key, ScriptStatus, ScriptType, StorageBackend};
    use ckb_types::{
        core::{BlockBuilder, TransactionBuilder},
        packed::{CellInput, CellOutput, OutPoint},
        prelude::*,
    };
    let (storage, _dir) = new_storage("indexed_recovery");
    let lock = Script::new_builder().args(vec![1u8].pack()).build();
    let type_script = Script::new_builder().args(vec![2u8].pack()).build();
    storage.update_filter_scripts(
        vec![
            ScriptStatus {
                script: lock.clone(),
                script_type: ScriptType::Lock,
                block_number: 1,
            },
            ScriptStatus {
                script: type_script.clone(),
                script_type: ScriptType::Type,
                block_number: 1,
            },
        ],
        Default::default(),
    );
    let tx = TransactionBuilder::default()
        .output(
            CellOutput::new_builder()
                .capacity(100u64)
                .lock(lock.clone())
                .type_(Some(type_script.clone()).pack())
                .build(),
        )
        .output_data(vec![0u8; 8].pack())
        .build();
    let block = BlockBuilder::default()
        .epoch(ckb_types::core::EpochNumberWithFraction::new(0, 0, 100).full_value())
        .number(10u64)
        .transaction(TransactionBuilder::default().build())
        .transaction(tx.clone())
        .build();
    storage.filter_block(block.data());
    let fetched = BlockBuilder::default()
        .epoch(ckb_types::core::EpochNumberWithFraction::new(0, 0, 100).full_value())
        .number(proven_height)
        .transaction(tx.clone())
        .build();
    storage
        .try_add_fetched_txs(&[(
            &tx.data(),
            &HeaderWithExtension {
                header: fetched.data().header(),
                extension: None,
            },
        )])
        .unwrap();
    assert!(storage.get_header(&fetched.hash()).is_some());
    let spend = TransactionBuilder::default()
        .input(
            CellInput::new_builder()
                .previous_output(OutPoint::new(tx.hash(), 0))
                .build(),
        )
        .build();
    storage.filter_block(
        BlockBuilder::default()
            .epoch(ckb_types::core::EpochNumberWithFraction::new(0, 0, 100).full_value())
            .number(30u64)
            .transaction(spend)
            .build()
            .data(),
    );
    if rollback_spend {
        storage.update_filter_scripts(
            vec![
                ScriptStatus {
                    script: lock.clone(),
                    script_type: ScriptType::Lock,
                    block_number: 30,
                },
                ScriptStatus {
                    script: type_script.clone(),
                    script_type: ScriptType::Type,
                    block_number: 30,
                },
            ],
            Default::default(),
        );
        storage.rollback_to_block(30);
    }
    for (script, is_type) in [(&lock, false), (&type_script, true)] {
        let key = |height, ordinal| {
            if is_type {
                Key::CellTypeScript(script, height, ordinal, 0).into_vec()
            } else {
                Key::CellLockScript(script, height, ordinal, 0).into_vec()
            }
        };
        assert_eq!(
            StorageBackend::get(&storage, key(10, 1)).unwrap(),
            if rollback_spend {
                Some(tx.hash().as_slice().to_vec())
            } else {
                None
            },
            "real indexed cell after spend/rollback"
        );
        assert_eq!(
            StorageBackend::get(&storage, key(proven_height, u32::MAX)).unwrap(),
            None,
            "no synthetic ordinal cell"
        );
    }
    let (height, ordinal, stored) = storage.get_transaction(&tx.hash()).unwrap();
    assert_eq!((height, ordinal), (10, 1));
    assert_eq!(stored.as_slice(), tx.data().as_slice());
}

#[test]
fn recovery_same_height_preserves_indexed_spend() {
    indexed_recovery_fixture(10, false);
}
#[test]
fn recovery_other_height_preserves_indexed_spend() {
    indexed_recovery_fixture(20, false);
}
#[test]
fn recovery_same_height_preserves_indexed_rollback() {
    indexed_recovery_fixture(10, true);
}
#[test]
fn recovery_other_height_preserves_indexed_rollback() {
    indexed_recovery_fixture(20, true);
}

// Park a proof batch after it has observed storage, then commit a real indexed block
// before its writes land. This deterministic ordering reproduces the concurrent race.
struct IndexBeforeCommit {
    storage: storage::Storage,
    block: ckb_types::packed::Block,
}
struct IndexBeforeCommitBatch {
    inner: storage::Batch,
    storage: storage::Storage,
    block: ckb_types::packed::Block,
}
impl storage::BatchWriter for IndexBeforeCommitBatch {
    fn put(&mut self, key: &[u8], value: &[u8]) {
        self.inner.put(key, value);
    }
    fn compare_and_put(
        &mut self,
        key: &[u8],
        expected: Option<&[u8]>,
        value: &[u8],
    ) -> crate::error::Result<()> {
        self.inner.compare_and_put(key, expected, value)
    }
    fn delete(&mut self, key: &[u8]) {
        self.inner.delete(key);
    }
    fn commit(self) -> crate::error::Result<()> {
        self.storage.filter_block(self.block);
        self.inner.commit()
    }
}
impl storage::StorageBackend for IndexBeforeCommit {
    type Batch = IndexBeforeCommitBatch;
    fn get(&self, key: Vec<u8>) -> crate::error::Result<Option<Vec<u8>>> {
        self.storage.get(key)
    }
    fn put(&self, key: Vec<u8>, value: Vec<u8>) -> crate::error::Result<()> {
        storage::StorageBackend::put(&self.storage, key, value)
    }
    fn delete(&self, key: &[u8]) -> crate::error::Result<()> {
        storage::StorageBackend::delete(&self.storage, key)
    }
    fn batch(&self) -> Self::Batch {
        IndexBeforeCommitBatch {
            inner: storage::StorageBackend::batch(&self.storage),
            storage: self.storage.clone(),
            block: self.block.clone(),
        }
    }
    fn collect_iterator(
        &self,
        start: storage::IteratorStart,
        direction: storage::IteratorDirection,
        take: storage::TakeWhileFn,
        map: storage::FilterMapFn,
        limit: usize,
    ) -> Vec<storage::KVPair> {
        storage::StorageBackend::collect_iterator(&self.storage, start, direction, take, map, limit)
    }
}
impl LightClientStorage for IndexBeforeCommit {}

fn recovery_races_filter(existing_unknown: bool) {
    use crate::storage::{HeaderWithExtension, ScriptStatus, ScriptType};
    use ckb_types::{
        core::{BlockBuilder, TransactionBuilder},
        packed::CellOutput,
        prelude::*,
    };
    let (storage, _dir) = new_storage("recovery_races_filter");
    let script = Script::default();
    storage.update_filter_scripts(
        vec![ScriptStatus {
            script: script.clone(),
            script_type: ScriptType::Lock,
            block_number: 1,
        }],
        Default::default(),
    );
    let tx = TransactionBuilder::default()
        .output(CellOutput::new_builder().lock(script).build())
        .output_data(vec![1u8].pack())
        .build();
    let indexed = BlockBuilder::default()
        .epoch(ckb_types::core::EpochNumberWithFraction::new(0, 0, 100).full_value())
        .number(10u64)
        .transaction(TransactionBuilder::default().build())
        .transaction(tx.clone())
        .build();
    let fetched = BlockBuilder::default()
        .epoch(ckb_types::core::EpochNumberWithFraction::new(0, 0, 100).full_value())
        .number(20u64)
        .transaction(tx.clone())
        .build();
    let hwe = HeaderWithExtension {
        header: fetched.data().header(),
        extension: None,
    };
    if existing_unknown {
        storage.add_fetched_tx(&tx.data(), &hwe);
    }
    let interleaved = IndexBeforeCommit {
        storage: storage.clone(),
        block: indexed.data(),
    };
    interleaved
        .try_add_fetched_txs(&[(&tx.data(), &hwe)])
        .unwrap();
    let (height, ordinal, _) = storage.get_transaction(&tx.hash()).unwrap();
    assert_eq!(
        (height, ordinal),
        (10, 1),
        "indexed commit wins over stale fetched snapshot"
    );
}
#[test]
fn recovery_absent_snapshot_cannot_overwrite_concurrent_index() {
    recovery_races_filter(false);
}
#[test]
fn recovery_unknown_snapshot_cannot_overwrite_concurrent_index() {
    recovery_races_filter(true);
}

#[test]
fn history_registration_preserves_original_horizon() {
    use crate::storage::{Key, ScriptStatus, ScriptType, StorageBackend};
    use ckb_types::prelude::*;
    let (storage, _dir) = new_storage("history_horizon");
    let script = Script::default();
    storage.update_filter_scripts(
        vec![ScriptStatus {
            script: script.clone(),
            script_type: ScriptType::Lock,
            block_number: 12,
        }],
        Default::default(),
    );
    storage.update_block_number(90);
    let mut key = Key::Meta("HISTORY_REGISTRATION_V1").into_vec();
    key.extend_from_slice(script.as_slice());
    key.push(0);
    let metadata = StorageBackend::get(&storage, key).unwrap();
    assert!(
        metadata.is_some(),
        "registration must retain original horizon independently of scan progress"
    );
    assert_eq!(&metadata.unwrap()[..8], &12u64.to_be_bytes());
}

#[test]
fn history_registration_rebuilds_known_bodies_without_touching_other_scripts() {
    use crate::storage::{
        CellType, Key, ScriptStatus, ScriptType, SetScriptsCommand, StorageBackend,
    };
    use ckb_types::{
        core::{BlockBuilder, TransactionBuilder},
        packed::CellOutput,
        prelude::*,
    };
    let (storage, _dir) = new_storage("history_rebuild");
    let script = Script::default();
    let status = |script_type, block_number| ScriptStatus {
        script: script.clone(),
        script_type,
        block_number,
    };
    storage.update_filter_scripts(
        vec![status(ScriptType::Lock, 1), status(ScriptType::Type, 1)],
        SetScriptsCommand::All,
    );
    let tx = TransactionBuilder::default()
        .output(
            CellOutput::new_builder()
                .lock(script.clone())
                .type_(Some(script.clone()).pack())
                .build(),
        )
        .output_data(Vec::<u8>::new().pack())
        .build();
    let block = BlockBuilder::default()
        .epoch(ckb_types::core::EpochNumberWithFraction::new(0, 0, 100).full_value())
        .number(10u64)
        .transaction(tx.clone())
        .build()
        .data();
    storage.filter_block(block.clone());
    storage.update_block_number(20);
    let lock_key = Key::TxLockScript(&script, 10, 0, 0, CellType::Output).into_vec();
    let type_key = Key::TxTypeScript(&script, 10, 0, 0, CellType::Output).into_vec();
    storage.update_filter_scripts(vec![status(ScriptType::Lock, 1)], SetScriptsCommand::Delete);
    storage.rollback_to_block(10);
    storage.update_filter_scripts(
        vec![status(ScriptType::Lock, 1)],
        SetScriptsCommand::Partial,
    );
    assert!(
        StorageBackend::get(&storage, lock_key.clone())
            .unwrap()
            .is_none(),
        "unregistered orphan history must be rebuilt on re-registration"
    );
    assert!(
        storage.get_transaction(&tx.hash()).is_some(),
        "known body remains available for input resolution"
    );
    storage.filter_block(block.clone());
    assert!(
        StorageBackend::get(&storage, lock_key.clone())
            .unwrap()
            .is_some(),
        "known transaction body must still be reindexed"
    );
    assert!(StorageBackend::get(&storage, type_key.clone())
        .unwrap()
        .is_some());
    storage.update_filter_scripts(
        vec![status(ScriptType::Lock, 1)],
        SetScriptsCommand::Partial,
    );
    assert!(
        StorageBackend::get(&storage, type_key.clone())
            .unwrap()
            .is_some(),
        "other script history survives registration"
    );
    storage.filter_block(block);
    // A rescan may lower progress while later history is still present (for example,
    // a higher-start registration preserves the covered boundary itself).
    storage.update_filter_scripts(
        vec![status(ScriptType::Lock, 10), status(ScriptType::Type, 10)],
        SetScriptsCommand::Partial,
    );
    storage.rollback_to_block(10);
    assert!(StorageBackend::get(&storage, lock_key).unwrap().is_none());
    assert!(StorageBackend::get(&storage, type_key).unwrap().is_none());
}

#[test]
fn history_rollback_cleans_indexes_even_when_scan_progress_was_lowered() {
    use crate::storage::{
        CellType, Key, ScriptStatus, ScriptType, SetScriptsCommand, StorageBackend,
    };
    use ckb_types::{
        core::{BlockBuilder, TransactionBuilder},
        packed::CellOutput,
        prelude::*,
    };
    let (storage, _dir) = new_storage("history_lowered_progress");
    let script = Script::default();
    storage.update_filter_scripts(
        vec![ScriptStatus {
            script: script.clone(),
            script_type: ScriptType::Lock,
            block_number: 1,
        }],
        SetScriptsCommand::All,
    );
    let tx = TransactionBuilder::default()
        .output(CellOutput::new_builder().lock(script.clone()).build())
        .output_data(Vec::<u8>::new().pack())
        .build();
    storage.filter_block(
        BlockBuilder::default()
            .epoch(ckb_types::core::EpochNumberWithFraction::new(0, 0, 100).full_value())
            .number(10u64)
            .transaction(tx)
            .build()
            .data(),
    );
    // Simulate persisted lowered progress with later indexes from an earlier scan.
    let key = [
        Key::Meta("FILTER_SCRIPTS").into_vec(),
        script.as_slice().to_vec(),
        vec![0],
    ]
    .concat();
    StorageBackend::put(&storage, key, 1u64.to_be_bytes().to_vec()).unwrap();
    storage.rollback_to_block(10);
    assert!(StorageBackend::get(
        &storage,
        Key::TxLockScript(&script, 10, 0, 0, CellType::Output).into_vec()
    )
    .unwrap()
    .is_none());
    assert_eq!(
        storage.get_filter_scripts()[0].block_number,
        1,
        "rollback must not advance lowered progress"
    );
}

fn history_rollback_at_replacement_tip(reinclude: bool) {
    use crate::protocols::light_client::recovery::{
        ChainSnapshot, RecoveryIdentity, RecoveryRegistry,
    };
    use crate::storage::{ScriptStatus, ScriptType, SetScriptsCommand};
    use ckb_types::{
        core::{BlockBuilder, EpochNumberWithFraction, TransactionBuilder},
        packed::CellOutput,
        prelude::*,
        U256,
    };
    let (storage, _dir) = new_storage("history_rollback_at_tip");
    let script = Script::default();
    let tx = TransactionBuilder::default()
        .output(CellOutput::new_builder().lock(script.clone()).build())
        .output_data(Vec::<u8>::new().pack())
        .build();
    let block = |nonce| {
        BlockBuilder::default()
            .epoch(EpochNumberWithFraction::new(0, 0, 100).full_value())
            .number(20u64)
            .nonce(nonce)
    };
    let original = block(0u128).transaction(tx.clone()).build();
    let replacement = if reinclude {
        block(1u128).transaction(tx.clone()).build()
    } else {
        block(1u128).build()
    };
    storage.update_filter_scripts(
        vec![ScriptStatus {
            script: script.clone(),
            script_type: ScriptType::Lock,
            block_number: 1,
        }],
        SetScriptsCommand::All,
    );
    storage.filter_block(original.data());
    storage.update_block_number(20);
    storage.update_min_filtered_block_number(20);
    storage.update_last_state(&U256::from(1u64), &original.data().header(), &[]);
    let registry = RecoveryRegistry::new(
        RecoveryIdentity {
            genesis_hash: ckb_types::packed::Byte32::new([1; 32]),
            store_generation: "fixture".into(),
            run_nonce: [1; 16],
        },
        ChainSnapshot {
            anchor: original.data().header(),
        },
    );
    let snapshot = || {
        registry
            .with_chain_snapshot(|identity, chain| {
                crate::bridge_core::history::snapshot(&storage, &script, identity, chain, "TESTNET")
            })
            .unwrap()
    };
    let hash = format!("{:#x}", tx.hash());
    assert_eq!(
        snapshot().unwrap()["hashes"],
        serde_json::json!([hash.clone()])
    );

    let update = registry.begin_chain_update().unwrap();
    storage.rollback_to_block(20);
    storage.update_last_state(&U256::from(2u64), &replacement.data().header(), &[]);
    registry
        .finish_chain_update(
            update,
            ChainSnapshot {
                anchor: replacement.data().header(),
            },
        )
        .unwrap();
    assert_eq!(storage.get_min_filtered_block_number(), 19);
    assert!(
        snapshot().is_err(),
        "removed replacement tip is not scanned: no absence authority may reach the cache"
    );

    // The single-block [20,21) filter batch must select this script, even
    // though the existing per-script rollback cursor is 20.
    assert!(storage
        .get_scripts_hash(21)
        .contains(&script.calc_script_hash()));
    if reinclude {
        storage.add_matched_blocks(20, 1, vec![(replacement.hash(), true)]);
        storage.update_min_filtered_block_number(20);
        assert!(
            snapshot().is_err(),
            "filter cursor alone does not prove matched block processing"
        );
    }
    if reinclude {
        assert!(storage.index_matched_range(20, 1, vec![replacement.data()]));
    } else {
        storage.filter_block(replacement.data());
        storage.update_block_number(20);
        storage.update_min_filtered_block_number(20);
    }
    let complete = snapshot().unwrap();
    assert_eq!(complete["tipHeight"], "20");
    assert_eq!(complete["tipHash"], format!("{:#x}", replacement.hash()));
    assert_eq!(
        complete["hashes"],
        if reinclude {
            serde_json::json!([hash])
        } else {
            serde_json::json!([])
        },
        "only scanned replacement membership can preserve reinclusion or authorize orphan cleanup"
    );
}

#[test]
fn history_rollback_at_tip_withholds_absence_until_reincluded_transaction_is_indexed() {
    history_rollback_at_replacement_tip(true);
}

#[test]
fn history_rollback_at_tip_allows_absence_only_after_empty_replacement_scan() {
    history_rollback_at_replacement_tip(false);
}

#[test]
fn whole_review_rescan_must_preserve_cell_rollback_undo() {
    use crate::storage::{Key, ScriptStatus, ScriptType, SetScriptsCommand, StorageBackend};
    use ckb_types::{
        core::{BlockBuilder, EpochNumberWithFraction, TransactionBuilder},
        packed::CellOutput,
        prelude::*,
    };
    let (storage, _dir) = new_storage("whole_review_rescan_cells");
    let script = Script::default();
    let register = || {
        storage.update_filter_scripts(
            vec![ScriptStatus {
                script: script.clone(),
                script_type: ScriptType::Lock,
                block_number: 1,
            }],
            SetScriptsCommand::Partial,
        )
    };
    register();
    let tx = TransactionBuilder::default()
        .output(CellOutput::new_builder().lock(script.clone()).build())
        .output_data(Vec::<u8>::new().pack())
        .build();
    storage.filter_block(
        BlockBuilder::default()
            .epoch(EpochNumberWithFraction::new(0, 0, 100).full_value())
            .number(10u64)
            .transaction(tx.clone())
            .build()
            .data(),
    );
    storage.update_block_number(20);
    storage.update_min_filtered_block_number(20);
    let key = Key::CellLockScript(&script, 10, 0, 0).into_vec();
    assert!(StorageBackend::get(&storage, key.clone())
        .unwrap()
        .is_some());
    register(); // coherent rewind removes the orphan cell and its history together
    storage.rollback_to_block(10);
    assert!(
        StorageBackend::get(&storage, key).unwrap().is_none(),
        "orphan output must be removed even if rescan registration happened before reorg"
    );
}

#[test]
fn whole_review_rescan_must_restore_orphan_spent_cell() {
    use crate::storage::{Key, ScriptStatus, ScriptType, SetScriptsCommand, StorageBackend};
    use ckb_types::{
        core::{BlockBuilder, EpochNumberWithFraction, TransactionBuilder},
        packed::{CellInput, CellOutput, OutPoint},
        prelude::*,
    };
    for rescan in [false, true] {
        let (storage, _dir) = new_storage("whole_review_spent_cells");
        let script = Script::default();
        let register = || {
            storage.update_filter_scripts(
                vec![ScriptStatus {
                    script: script.clone(),
                    script_type: ScriptType::Lock,
                    block_number: 1,
                }],
                SetScriptsCommand::Partial,
            )
        };
        let block = |n| {
            BlockBuilder::default()
                .epoch(EpochNumberWithFraction::new(0, 0, 100).full_value())
                .number(n)
        };
        register();
        let tx = TransactionBuilder::default()
            .output(CellOutput::new_builder().lock(script.clone()).build())
            .output_data(Vec::<u8>::new().pack())
            .build();
        storage.filter_block(block(5u64).transaction(tx.clone()).build().data());
        let spend = TransactionBuilder::default()
            .input(
                CellInput::new_builder()
                    .previous_output(OutPoint::new(tx.hash(), 0))
                    .build(),
            )
            .build();
        storage.filter_block(block(10u64).transaction(spend).build().data());
        storage.update_block_number(20);
        storage.update_min_filtered_block_number(20);
        let key = Key::CellLockScript(&script, 5, 0, 0).into_vec();
        assert!(StorageBackend::get(&storage, key.clone())
            .unwrap()
            .is_none());
        if rescan {
            register();
        }
        storage.rollback_to_block(10);
        if rescan {
            // Registration at 1 rewinds creation at 5 too. Restore it by actual scanning.
            assert!(StorageBackend::get(&storage, key.clone())
                .unwrap()
                .is_none());
            storage.filter_block(block(5u64).transaction(tx.clone()).build().data());
        }
        assert!(
            StorageBackend::get(&storage, key).unwrap().is_some(),
            "canonical creation must be available; rescan={rescan}"
        );
    }
}

#[test]
fn history_registration_rewinds_lock_and_type_cells_in_dependency_order() {
    use crate::storage::{Key, ScriptStatus, ScriptType, SetScriptsCommand, StorageBackend};
    use ckb_types::{
        core::{BlockBuilder, EpochNumberWithFraction, TransactionBuilder},
        packed::{CellInput, CellOutput, OutPoint},
        prelude::*,
    };
    for selected in &[ScriptType::Lock, ScriptType::Type] {
        let (storage, _dir) = new_storage("history_cell_prefix");
        let script = Script::default();
        let status = |script_type: &ScriptType, block_number| ScriptStatus {
            script: script.clone(),
            script_type: match script_type {
                ScriptType::Lock => ScriptType::Lock,
                ScriptType::Type => ScriptType::Type,
            },
            block_number,
        };
        let block = |n| {
            BlockBuilder::default()
                .epoch(EpochNumberWithFraction::new(0, 0, 100).full_value())
                .number(n)
        };
        let output = || {
            CellOutput::new_builder()
                .lock(script.clone())
                .type_(Some(script.clone()).pack())
                .build()
        };
        let cell = |kind: &ScriptType, n| match kind {
            ScriptType::Lock => Key::CellLockScript(&script, n, 0, 0).into_vec(),
            ScriptType::Type => Key::CellTypeScript(&script, n, 0, 0).into_vec(),
        };
        let other = if *selected == ScriptType::Lock {
            &ScriptType::Type
        } else {
            &ScriptType::Lock
        };
        storage.update_filter_scripts(
            vec![status(&ScriptType::Lock, 1), status(&ScriptType::Type, 1)],
            SetScriptsCommand::All,
        );
        let creation = TransactionBuilder::default()
            .output(output())
            .output_data(Vec::<u8>::new().pack())
            .build();
        let spend = TransactionBuilder::default()
            .input(
                CellInput::new_builder()
                    .previous_output(OutPoint::new(creation.hash(), 0))
                    .build(),
            )
            .output(output())
            .output_data(Vec::<u8>::new().pack())
            .build();
        let spend_again = TransactionBuilder::default()
            .input(
                CellInput::new_builder()
                    .previous_output(OutPoint::new(spend.hash(), 0))
                    .build(),
            )
            .output(output())
            .output_data(Vec::<u8>::new().pack())
            .build();
        storage.filter_block(block(5u64).transaction(creation.clone()).build().data());
        storage.filter_block(block(10u64).transaction(spend.clone()).build().data());
        storage.filter_block(block(15u64).transaction(spend_again.clone()).build().data());
        storage.update_block_number(20);
        // A registration at the current cursor does not undo cells. A start above
        // the scanned point is clamped to it: it must never open an unscanned gap
        // over the cells the script keeps.
        for height in [20, u64::MAX] {
            storage
                .update_filter_scripts(vec![status(selected, height)], SetScriptsCommand::Partial);
            assert!(StorageBackend::get(&storage, cell(selected, 15))
                .unwrap()
                .is_some());
            let cursor = storage
                .get_filter_scripts()
                .into_iter()
                .find(|s| s.script_type == *selected)
                .map(|s| s.block_number);
            assert_eq!(
                cursor,
                Some(20),
                "start {height} clamps to the scanned point"
            );
        }
        storage.update_filter_scripts(vec![status(selected, 5)], SetScriptsCommand::Partial);
        assert!(
            StorageBackend::get(&storage, cell(selected, 5))
                .unwrap()
                .is_some(),
            "exclusive boundary creation must be restored"
        );
        assert!(
            StorageBackend::get(&storage, cell(selected, 10))
                .unwrap()
                .is_none(),
            "intermediate output must not survive reverse undo"
        );
        assert!(StorageBackend::get(&storage, cell(selected, 15))
            .unwrap()
            .is_none());
        assert!(StorageBackend::get(&storage, cell(other, 5))
            .unwrap()
            .is_none());
        assert!(
            StorageBackend::get(&storage, cell(other, 15))
                .unwrap()
                .is_some(),
            "other script type remains untouched"
        );
        assert!(storage.get_transaction(&spend.hash()).is_some());
        storage.rollback_to_block(10);
        assert!(StorageBackend::get(&storage, cell(selected, 5))
            .unwrap()
            .is_some());
        assert!(StorageBackend::get(&storage, cell(other, 5))
            .unwrap()
            .is_some());
        // Replacement omits old output15 and reincludes spend at11.
        storage.filter_block(block(11u64).transaction(spend.clone()).build().data());
        storage.filter_block(block(15u64).build().data());
        storage.update_block_number(20);
        for kind in &[ScriptType::Lock, ScriptType::Type] {
            assert!(StorageBackend::get(&storage, cell(kind, 5))
                .unwrap()
                .is_none());
            assert!(StorageBackend::get(&storage, cell(kind, 10))
                .unwrap()
                .is_none());
            assert!(StorageBackend::get(&storage, cell(kind, 11))
                .unwrap()
                .is_some());
            assert!(StorageBackend::get(&storage, cell(kind, 15))
                .unwrap()
                .is_none());
        }
    }
}

#[test]
fn history_rewind_cells_unavailable_until_actual_rebuild() {
    use crate::bridge_core::history::cells_ready;
    use crate::protocols::light_client::recovery::ChainSnapshot;
    use crate::storage::{
        Key, KeyPrefix, ScriptStatus, ScriptType, SetScriptsCommand, Storage, StorageBackend,
    };
    use ckb_types::{
        core::{BlockBuilder, EpochNumberWithFraction, TransactionBuilder},
        packed::{CellInput, CellOutput, OutPoint},
        prelude::*,
        U256,
    };
    for selected in &[ScriptType::Lock, ScriptType::Type] {
        let (storage, dir) = new_storage("history_rewind_availability");
        let script = Script::default()
            .as_builder()
            .args(vec![1u8, 2].pack())
            .build();
        let status = |n| ScriptStatus {
            script: script.clone(),
            script_type: match selected {
                ScriptType::Lock => ScriptType::Lock,
                ScriptType::Type => ScriptType::Type,
            },
            block_number: n,
        };
        let block = |n| {
            BlockBuilder::default()
                .epoch(EpochNumberWithFraction::new(0, 0, 100).full_value())
                .number(n)
        };
        let chain = ChainSnapshot {
            anchor: block(20u64).build().data().header(),
        };
        storage.update_last_state(&U256::zero(), &chain.anchor, &[]);
        let prefix = [
            vec![match selected {
                ScriptType::Lock => KeyPrefix::CellLockScript as u8,
                ScriptType::Type => KeyPrefix::CellTypeScript as u8,
            }],
            crate::storage::extract_raw_data(&script),
        ]
        .concat();
        let type_prefix = [
            vec![match selected {
                ScriptType::Lock => KeyPrefix::CellTypeScript as u8,
                ScriptType::Type => KeyPrefix::CellLockScript as u8,
            }],
            crate::storage::extract_raw_data(&script),
        ]
        .concat();
        storage.update_filter_scripts(vec![status(1)], SetScriptsCommand::Partial);
        assert!(
            cells_ready(&storage, &prefix, &chain).is_ok(),
            "new registration is not a global sync gate"
        );
        let tx = TransactionBuilder::default()
            .output(
                CellOutput::new_builder()
                    .lock(script.clone())
                    .type_(Some(script.clone()).pack())
                    .build(),
            )
            .output_data(Vec::<u8>::new().pack())
            .build();
        let spend = TransactionBuilder::default()
            .input(
                CellInput::new_builder()
                    .previous_output(OutPoint::new(tx.hash(), 0))
                    .build(),
            )
            .build();
        storage.filter_block(block(5u64).transaction(tx.clone()).build().data());
        storage.filter_block(block(10u64).transaction(spend.clone()).build().data());
        storage.update_block_number(20);
        storage.update_min_filtered_block_number(20);
        storage.update_filter_scripts(vec![status(20)], SetScriptsCommand::Partial);
        assert!(
            cells_ready(&storage, &prefix, &chain).is_ok(),
            "current-cursor registration is unchanged"
        );
        storage.update_filter_scripts(vec![status(5)], SetScriptsCommand::Partial);
        assert!(StorageBackend::get(
            &storage,
            match selected {
                ScriptType::Lock => Key::CellLockScript(&script, 5, 0, 0).into_vec(),
                ScriptType::Type => Key::CellTypeScript(&script, 5, 0, 0).into_vec(),
            }
        )
        .unwrap()
        .is_some());
        assert!(
            cells_ready(&storage, &prefix, &chain).is_err(),
            "restored spent input must be unavailable to cell/capacity queries"
        );
        // Both public query paths enumerate starts_with(prefix), so a shorter-args
        // query would return this script's restored cells even without its own marker.
        let shorter_prefix = &prefix[..prefix.len() - 1];
        assert!(StorageBackend::get(
            &storage,
            [
                Key::Meta("CELL_REWIND_V1").into_vec(),
                shorter_prefix.to_vec()
            ]
            .concat()
        )
        .unwrap()
        .is_none());
        assert!(
            cells_ready(&storage, shorter_prefix, &chain).is_err(),
            "prefix query must guard the longer script it returns"
        );
        assert!(cells_ready(&storage, &type_prefix, &chain).is_ok());
        let marker_key = [Key::Meta("CELL_REWIND_V1").into_vec(), prefix.clone()].concat();
        let marker = StorageBackend::get(&storage, marker_key.clone())
            .unwrap()
            .unwrap();
        StorageBackend::put(&storage, marker_key.clone(), vec![0u8; 4]).unwrap();
        assert!(
            cells_ready(&storage, &prefix, &chain).is_err(),
            "malformed marker fails closed"
        );
        StorageBackend::put(&storage, marker_key.clone(), marker).unwrap();
        drop(storage);
        let storage = Storage::new(dir.path().join("store.db"));
        assert!(
            cells_ready(&storage, &prefix, &chain).is_err(),
            "guard survives reopen"
        );
        storage.update_filter_scripts(vec![status(20)], SetScriptsCommand::Partial);
        assert_eq!(
            storage.get_filter_scripts()[0].block_number,
            5,
            "forward jump cannot skip repair"
        );
        storage.update_filter_scripts(vec![status(20)], SetScriptsCommand::Delete);
        storage.update_filter_scripts(vec![status(20)], SetScriptsCommand::Partial);
        assert_eq!(storage.get_filter_scripts()[0].block_number, 5);
        assert!(cells_ready(&storage, &prefix, &chain).is_err());
        // A shorter canonical tip needs only its actual replacement coverage.
        let shorter = ChainSnapshot {
            anchor: block(8u64).build().data().header(),
        };
        storage.rollback_to_block(8);
        storage.update_last_state(&U256::zero(), &shorter.anchor, &[]);
        assert!(cells_ready(&storage, &prefix, &shorter).is_err());
        storage.filter_block(block(8u64).build().data());
        storage.update_block_number(8);
        assert!(
            cells_ready(&storage, &prefix, &shorter).is_err(),
            "global coverage is independent"
        );
        storage.update_min_filtered_block_number(8);
        let replacement = block(8u64).build().data();
        storage.add_matched_blocks(8, 1, vec![(replacement.calc_header_hash(), true)]);
        assert!(cells_ready(&storage, &prefix, &shorter).is_err());
        assert!(storage.index_matched_range(8, 1, vec![replacement]));
        assert!(cells_ready(&storage, &prefix, &shorter).is_ok());
        assert!(
            StorageBackend::get(&storage, marker_key).unwrap().is_none(),
            "completed guard retires durably"
        );
        storage.update_filter_scripts(vec![status(8)], SetScriptsCommand::Partial);
        assert_eq!(storage.get_filter_scripts()[0].block_number, 8);
        // Rebuilding to the original frontier removes the restored spent cell.
        storage.update_last_state(&U256::zero(), &chain.anchor, &[]);
        storage.filter_block(block(10u64).transaction(spend).build().data());
        storage.update_block_number(20);
        storage.update_min_filtered_block_number(20);
        assert!(cells_ready(&storage, &prefix, &chain).is_ok());
        assert!(StorageBackend::get(
            &storage,
            match selected {
                ScriptType::Lock => Key::CellLockScript(&script, 5, 0, 0).into_vec(),
                ScriptType::Type => Key::CellTypeScript(&script, 5, 0, 0).into_vec(),
            }
        )
        .unwrap()
        .is_none());
    }
}

#[test]
fn history_registration_does_not_rewind_scripts_with_longer_argument_prefix() {
    use crate::storage::{
        CellType, Key, ScriptStatus, ScriptType, SetScriptsCommand, StorageBackend,
    };
    use ckb_types::{
        core::{BlockBuilder, EpochNumberWithFraction, TransactionBuilder},
        packed::{CellInput, CellOutput, OutPoint},
        prelude::*,
    };
    let (storage, _dir) = new_storage("history_neighbor_script");
    let script = Script::default();
    let neighbor = script.clone().as_builder().args(vec![1u8].pack()).build();
    let status = |s: Script, n| ScriptStatus {
        script: s,
        script_type: ScriptType::Lock,
        block_number: n,
    };
    storage.update_filter_scripts(
        vec![status(script.clone(), 1), status(neighbor.clone(), 1)],
        SetScriptsCommand::All,
    );
    let tx = TransactionBuilder::default()
        .output(CellOutput::new_builder().lock(script.clone()).build())
        .output_data(Vec::<u8>::new().pack())
        .output(CellOutput::new_builder().lock(neighbor.clone()).build())
        .output_data(Vec::<u8>::new().pack())
        .build();
    storage.filter_block(
        BlockBuilder::default()
            .epoch(EpochNumberWithFraction::new(0, 0, 100).full_value())
            .number(10u64)
            .transaction(tx.clone())
            .build()
            .data(),
    );
    let spend = TransactionBuilder::default()
        .input(
            CellInput::new_builder()
                .previous_output(OutPoint::new(tx.hash(), 1))
                .build(),
        )
        .build();
    storage.filter_block(
        BlockBuilder::default()
            .epoch(EpochNumberWithFraction::new(0, 0, 100).full_value())
            .number(15u64)
            .transaction(spend)
            .build()
            .data(),
    );
    storage.update_block_number(20);
    storage.update_min_filtered_block_number(20);
    storage.update_filter_scripts(vec![status(script.clone(), 1)], SetScriptsCommand::Partial);
    assert!(
        StorageBackend::get(&storage, Key::CellLockScript(&script, 10, 0, 0).into_vec())
            .unwrap()
            .is_none()
    );
    assert!(
        StorageBackend::get(&storage, Key::CellLockScript(&script, 10, 0, 1).into_vec())
            .unwrap()
            .is_none(),
        "neighbor undo must not manufacture a cell under the selected script"
    );
    assert!(StorageBackend::get(
        &storage,
        Key::CellLockScript(&neighbor, 10, 0, 1).into_vec()
    )
    .unwrap()
    .is_none());
    assert!(StorageBackend::get(
        &storage,
        Key::TxLockScript(&neighbor, 10, 0, 1, CellType::Output).into_vec()
    )
    .unwrap()
    .is_some());
}

#[test]
fn scoped_migration_preserves_verified_frontiers_and_is_idempotent() {
    use crate::storage::scan::{ScanIdentity, ScanStorage};
    use crate::storage::{ScriptStatus, ScriptType};
    use ckb_types::prelude::*;
    let (storage, _dir) = new_storage("scoped-migration");
    let live = Script::default();
    let old = Script::new_builder().args(vec![1u8].pack()).build();
    storage.update_filter_scripts(
        vec![
            ScriptStatus {
                script: live.clone(),
                script_type: ScriptType::Lock,
                block_number: 100,
            },
            ScriptStatus {
                script: old.clone(),
                script_type: ScriptType::Lock,
                block_number: 10,
            },
        ],
        Default::default(),
    );
    storage.update_min_filtered_block_number(100);
    storage.prepare_scoped_scans().unwrap();
    let live_id = ScanIdentity::registered(&storage, &live, ScriptType::Lock).unwrap();
    let old_id = ScanIdentity::registered(&storage, &old, ScriptType::Lock).unwrap();
    let before = storage.scan_state(&live_id).unwrap().unwrap();
    assert_eq!((before.floor, before.settled), (100, 100));
    assert_eq!(storage.scan_state(&old_id).unwrap().unwrap().settled, 10);
    storage.prepare_scoped_scans().unwrap();
    assert_eq!(storage.scan_state(&live_id).unwrap().unwrap(), before);
}

#[test]
fn scoped_migration_does_not_promote_ambiguous_legacy_debt() {
    use crate::storage::scan::{ScanIdentity, ScanStorage};
    use crate::storage::{ScriptStatus, ScriptType};
    use ckb_types::core::BlockBuilder;
    let (storage, _dir) = new_storage("scoped-migration-debt");
    storage.init_genesis_block(BlockBuilder::default().build().data());
    let script = Script::default();
    storage.update_filter_scripts(
        vec![ScriptStatus {
            script: script.clone(),
            script_type: ScriptType::Lock,
            block_number: 0,
        }],
        Default::default(),
    );
    storage.update_block_number(100);
    storage.update_min_filtered_block_number(100);
    storage.add_matched_blocks(11, 10, vec![(ckb_types::packed::Byte32::default(), false)]);
    storage.prepare_scoped_scans().unwrap();
    let id = ScanIdentity::registered(&storage, &script, ScriptType::Lock).unwrap();
    let state = storage.scan_state(&id).unwrap().unwrap();
    assert_eq!((state.floor, state.settled), (0, 10));
    assert!(storage.get_earliest_matched_blocks().is_none());
}

#[test]
fn scoped_registration_preserves_other_wallet_pending_work() {
    use crate::storage::scan::{ScanIdentity, ScanStorage};
    use crate::storage::{ScriptStatus, ScriptType, SetScriptsCommand};
    use ckb_types::{core::BlockBuilder, prelude::*};
    let (storage, _dir) = new_storage("scoped-register");
    storage.init_genesis_block(BlockBuilder::default().build().data());
    let live = Script::default();
    storage.update_filter_scripts(
        vec![ScriptStatus {
            script: live.clone(),
            script_type: ScriptType::Lock,
            block_number: 100,
        }],
        Default::default(),
    );
    storage.prepare_scoped_scans().unwrap();
    let id = ScanIdentity::registered(&storage, &live, ScriptType::Lock).unwrap();
    let before = storage.scan_state(&id).unwrap().unwrap();
    let range = storage
        .begin_scan_range(&id, before.epoch, 101, 101, [9; 32], vec![[1; 32]])
        .unwrap();
    let old = Script::new_builder().args(vec![1u8].pack()).build();
    storage.update_filter_scripts(
        vec![ScriptStatus {
            script: old.clone(),
            script_type: ScriptType::Lock,
            block_number: 0,
        }],
        SetScriptsCommand::Partial,
    );
    let states = storage.scan_states().unwrap().unwrap();
    assert_eq!(states.len(), 2);
    assert_eq!(
        storage.scan_state(&id).unwrap().unwrap().pending,
        Some(range)
    );
    assert_eq!(storage.scan_state(&id).unwrap().unwrap().settled, 100);
    let old_id = ScanIdentity::registered(&storage, &old, ScriptType::Lock).unwrap();
    assert_eq!(storage.scan_state(&old_id).unwrap().unwrap().settled, 0);
}

#[test]
fn scoped_reorg_rewinds_exclusively_and_rejects_old_epoch_work() {
    use crate::storage::scan::{ScanIdentity, ScanStorage};
    use crate::storage::{ScriptStatus, ScriptType};
    use ckb_types::core::BlockBuilder;
    let (storage, _dir) = new_storage("scoped-reorg");
    storage.init_genesis_block(BlockBuilder::default().build().data());
    let script = Script::default();
    storage.update_filter_scripts(
        vec![ScriptStatus {
            script: script.clone(),
            script_type: ScriptType::Lock,
            block_number: 0,
        }],
        Default::default(),
    );
    storage.update_block_number(100);
    storage.update_min_filtered_block_number(100);
    storage.prepare_scoped_scans().unwrap();
    let id = ScanIdentity::registered(&storage, &script, ScriptType::Lock).unwrap();
    let before = storage.scan_state(&id).unwrap().unwrap();
    let range = storage
        .begin_scan_range(&id, before.epoch, 101, 110, [9; 32], vec![[1; 32]])
        .unwrap();
    storage.rollback_to_block(90);
    let after = storage.scan_state(&id).unwrap().unwrap();
    assert_eq!(after.settled, 89);
    assert_ne!(after.epoch, before.epoch);
    assert!(after.pending.is_none());
    assert!(storage
        .finish_scan_range(&id, before.epoch, range.id, &[[1; 32]])
        .is_err());
    assert!(storage
        .begin_scan_range(&id, before.epoch, 90, 100, [9; 32], vec![])
        .is_err());
}

/// A store exactly as released 1.8.7 (format 2) leaves it: the script was
/// registered at 100 (`HISTORY_REGISTRATION_V1`, no `HISTORY_SEGMENT_V1`), its
/// cursor and the global filtered height are 500, it holds cells at 150 and
/// 400, and the 2 -> 3 upgrade step stamped the migration gate.
fn format_2_store(name: &str) -> (crate::storage::Storage, tempfile::TempDir, Script) {
    use crate::storage::{BatchWriter, Key, ScriptStatus, ScriptType, StorageBackend};
    use ckb_types::{
        core::{BlockBuilder, EpochNumberWithFraction, TransactionBuilder},
        packed::CellOutput,
        prelude::*,
    };
    let (store, dir) = new_storage(name);
    store.init_genesis_block(BlockBuilder::default().build().data());
    let script = Script::new_builder().args(vec![7u8].pack()).build();
    store.update_filter_scripts(
        vec![ScriptStatus {
            script: script.clone(),
            script_type: ScriptType::Lock,
            block_number: 100,
        }],
        Default::default(),
    );
    for number in [150u64, 400] {
        let tx = TransactionBuilder::default()
            .output(
                CellOutput::new_builder()
                    .capacity(number)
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
    store.update_block_number(500);
    store.update_min_filtered_block_number(500);
    let suffix = [script.as_slice(), &[0u8]].concat();
    let mut batch = StorageBackend::batch(&store);
    batch.delete(&[Key::Meta("HISTORY_SEGMENT_V1").into_vec(), suffix.clone()].concat());
    batch.put(
        &[Key::Meta("HISTORY_REGISTRATION_V1").into_vec(), suffix].concat(),
        &[100u64.to_be_bytes().to_vec(), vec![5u8; 16]].concat(),
    );
    batch.put(&Key::Meta("SCAN_MIGRATION_REQUIRED_V2").into_vec(), &[1u8]);
    batch.commit().unwrap();
    (store, dir, script)
}

fn has_cell(store: &crate::storage::Storage, script: &Script, number: u64) -> bool {
    use crate::storage::{Key, StorageBackend};
    StorageBackend::get(store, Key::CellLockScript(script, number, 0, 0).into_vec())
        .unwrap()
        .is_some()
}

fn genesis_pending(store: &crate::storage::Storage, script: &Script) -> bool {
    use crate::storage::{Key, StorageBackend};
    use ckb_types::prelude::Entity;
    StorageBackend::get(
        store,
        [
            Key::Meta("HISTORY_GENESIS_PENDING_V1").into_vec(),
            script.as_slice().to_vec(),
            vec![0u8],
        ]
        .concat(),
    )
    .unwrap()
    .is_some()
}

/// P1: a 1.8.7 store keeps its sync point: no rewind, no lost cells, no
/// genesis restart, and its coverage is seeded from the 1.8.7 registration.
#[test]
fn format_2_upgrade_keeps_the_sync_point_and_cells() {
    use crate::storage::scan::{ScanIdentity, ScanStorage};
    use crate::storage::ScriptType;
    let (store, _dir, script) = format_2_store("format2-keep");
    assert!(has_cell(&store, &script, 150) && has_cell(&store, &script, 400));

    store.prepare_scoped_scans().unwrap();

    let status = store
        .get_filter_scripts()
        .into_iter()
        .find(|s| s.script == script)
        .unwrap();
    assert_eq!(status.block_number, 500, "cursor kept");
    assert!(has_cell(&store, &script, 150), "cell at 150 kept");
    assert!(has_cell(&store, &script, 400), "cell at 400 kept");
    assert!(!genesis_pending(&store, &script), "no genesis restart");
    let id = ScanIdentity::registered(&store, &script, ScriptType::Lock).unwrap();
    let state = store.scan_state(&id).unwrap().unwrap();
    assert_eq!((state.floor, state.settled), (100, 500));
    assert_eq!(store.get_min_filtered_block_number(), 500);
}

/// P1b: an unindexed matched range at 300 caps coverage at 299; the cell
/// above it is rolled back for rescan, the one below is kept.
#[test]
fn format_2_upgrade_stops_coverage_before_an_unindexed_matched_range() {
    use crate::storage::scan::{ScanIdentity, ScanStorage};
    use crate::storage::ScriptType;
    let (store, _dir, script) = format_2_store("format2-matched");
    store.add_matched_blocks(300, 1, vec![(ckb_types::packed::Byte32::default(), false)]);

    store.prepare_scoped_scans().unwrap();

    let id = ScanIdentity::registered(&store, &script, ScriptType::Lock).unwrap();
    let state = store.scan_state(&id).unwrap().unwrap();
    assert_eq!((state.floor, state.settled), (100, 299));
    assert!(has_cell(&store, &script, 150));
    assert!(
        !has_cell(&store, &script, 400),
        "above coverage: rolled back for rescan"
    );
    assert!(!genesis_pending(&store, &script));
}

/// P1c: after the seed, a normal (non-recovery) PARTIAL registration at the
/// saved block loses nothing and keeps the 1.8.7 floor.
#[test]
fn format_2_upgrade_then_partial_registration_at_saved_block_keeps_coverage() {
    use crate::storage::scan::{ScanIdentity, ScanStorage};
    use crate::storage::{ScriptStatus, ScriptType, SetScriptsCommand};
    let (store, _dir, script) = format_2_store("format2-partial");
    store.prepare_scoped_scans().unwrap();

    store.update_filter_scripts(
        vec![ScriptStatus {
            script: script.clone(),
            script_type: ScriptType::Lock,
            block_number: 500,
        }],
        SetScriptsCommand::Partial,
    );

    assert!(has_cell(&store, &script, 150) && has_cell(&store, &script, 400));
    let id = ScanIdentity::registered(&store, &script, ScriptType::Lock).unwrap();
    let state = store.scan_state(&id).unwrap().unwrap();
    assert_eq!((state.floor, state.settled), (100, 500));
}

/// A format-2 script with no registration start still restarts from genesis,
/// and is reported as unseeded until it is registered again.
#[test]
fn format_2_script_without_registration_is_marked_unseeded() {
    use crate::storage::scan::ScanStorage;
    use crate::storage::{
        BatchWriter, Key, ScriptStatus, ScriptType, SetScriptsCommand, StorageBackend,
    };
    use ckb_types::prelude::Entity;
    let (store, _dir, script) = format_2_store("format2-unseeded");
    let suffix = [script.as_slice(), &[0u8]].concat();
    let mut batch = StorageBackend::batch(&store);
    batch.delete(
        &[
            Key::Meta("HISTORY_REGISTRATION_V1").into_vec(),
            suffix.clone(),
        ]
        .concat(),
    );
    batch.commit().unwrap();
    let marker = [
        Key::Meta(crate::storage::scan::HISTORY_UNSEEDED).into_vec(),
        suffix,
    ]
    .concat();

    store.prepare_scoped_scans().unwrap();

    assert!(StorageBackend::get(&store, marker.clone())
        .unwrap()
        .is_some());
    // A3: its cells are kept and it is not restarted from genesis; the app
    // registers it from the wallet's own start.
    assert_eq!(
        store
            .get_filter_scripts()
            .into_iter()
            .find(|s| s.script == script)
            .unwrap()
            .block_number,
        500
    );
    assert!(has_cell(&store, &script, 150) && has_cell(&store, &script, 400));
    assert!(!genesis_pending(&store, &script));
    store.update_filter_scripts(
        vec![ScriptStatus {
            script: script.clone(),
            script_type: ScriptType::Lock,
            block_number: 120,
        }],
        SetScriptsCommand::Partial,
    );
    assert!(
        StorageBackend::get(&store, marker).unwrap().is_none(),
        "a registration clears it"
    );
    // Registered at its own start, it rescans from there.
    let id =
        crate::storage::scan::ScanIdentity::registered(&store, &script, ScriptType::Lock).unwrap();
    let state = store.scan_state(&id).unwrap().unwrap();
    assert_eq!(state.settled, 120);
}

/// A 1.8.7 store with a second script registered lower (here a candidate at
/// 50), so 1.8.7's global MIN_FILTERED is 50 while the main script's own
/// cursor is 500.
fn format_2_store_with_low_candidate(
    name: &str,
) -> (crate::storage::Storage, tempfile::TempDir, Script, Script) {
    use crate::storage::{
        BatchWriter, Key, ScriptStatus, ScriptType, SetScriptsCommand, StorageBackend,
    };
    use ckb_types::prelude::*;
    let (store, dir, main) = format_2_store(name);
    let candidate = Script::new_builder().args(vec![9u8].pack()).build();
    store.update_filter_scripts(
        vec![ScriptStatus {
            script: candidate.clone(),
            script_type: ScriptType::Lock,
            block_number: 50,
        }],
        SetScriptsCommand::Partial,
    );
    let suffix = [candidate.as_slice(), &[0u8]].concat();
    let mut batch = StorageBackend::batch(&store);
    batch.delete(&[Key::Meta("HISTORY_SEGMENT_V1").into_vec(), suffix.clone()].concat());
    batch.put(
        &[Key::Meta("HISTORY_REGISTRATION_V1").into_vec(), suffix].concat(),
        &[50u64.to_be_bytes().to_vec(), vec![6u8; 16]].concat(),
    );
    batch.commit().unwrap();
    store.update_min_filtered_block_number(50);
    (store, dir, main, candidate)
}

fn status_of(store: &crate::storage::Storage, script: &Script) -> u64 {
    store
        .get_filter_scripts()
        .into_iter()
        .find(|s| &s.script == script)
        .unwrap()
        .block_number
}

/// A1: a lower script must not drag another script's coverage down. After
/// the seed and an ALL registration at the saved blocks, the main script's
/// cells survive and its coverage is (100, 500), not (500, 500) over a gap.
#[test]
fn format_2_seed_is_per_script_and_survives_registration_at_saved_blocks() {
    use crate::storage::scan::{ScanIdentity, ScanStorage};
    use crate::storage::{ScriptStatus, ScriptType, SetScriptsCommand};
    let (store, _dir, main, candidate) = format_2_store_with_low_candidate("format2-a1");
    assert_eq!(status_of(&store, &main), 500);
    assert_eq!(status_of(&store, &candidate), 50);
    assert_eq!(store.get_min_filtered_block_number(), 50);

    store.prepare_scoped_scans().unwrap();
    assert!(has_cell(&store, &main, 150) && has_cell(&store, &main, 400));

    store.update_filter_scripts(
        vec![
            ScriptStatus {
                script: main.clone(),
                script_type: ScriptType::Lock,
                block_number: 500,
            },
            ScriptStatus {
                script: candidate.clone(),
                script_type: ScriptType::Lock,
                block_number: 50,
            },
        ],
        SetScriptsCommand::All,
    );
    assert!(has_cell(&store, &main, 150), "cell at 150 kept");
    assert!(has_cell(&store, &main, 400), "cell at 400 kept");
    let id = ScanIdentity::registered(&store, &main, ScriptType::Lock).unwrap();
    let state = store.scan_state(&id).unwrap().unwrap();
    assert_eq!((state.floor, state.settled), (100, 500));
}

/// A2: P1b (an unindexed matched range at 300) followed by a registration at
/// the saved block. The rolled-back gap must be rescanned: the registration
/// is clamped to the seeded coverage, never (500, 500).
#[test]
fn format_2_seed_below_cursor_clamps_a_later_registration_at_the_saved_block() {
    use crate::storage::scan::{ScanIdentity, ScanStorage};
    use crate::storage::{ScriptStatus, ScriptType, SetScriptsCommand};
    let (store, _dir, script) = format_2_store("format2-a2");
    store.add_matched_blocks(300, 1, vec![(ckb_types::packed::Byte32::default(), false)]);
    store.prepare_scoped_scans().unwrap();
    assert!(!has_cell(&store, &script, 400));

    store.update_filter_scripts(
        vec![ScriptStatus {
            script: script.clone(),
            script_type: ScriptType::Lock,
            block_number: 500,
        }],
        SetScriptsCommand::All,
    );
    let id = ScanIdentity::registered(&store, &script, ScriptType::Lock).unwrap();
    let state = store.scan_state(&id).unwrap().unwrap();
    assert!(
        state.settled <= 299,
        "coverage must stop before the gap, got {:?}",
        (state.floor, state.settled)
    );
    assert_eq!(state.floor, 100);
    assert!(
        status_of(&store, &script) <= 299,
        "the cursor rescans the gap"
    );
    assert!(has_cell(&store, &script, 150));
}

/// F6: the floor is never lowered below the script's own registration start.
#[test]
fn format_2_seed_never_lowers_the_floor_below_the_registration_start() {
    use crate::storage::scan::{ScanIdentity, ScanStorage};
    use crate::storage::ScriptType;
    let (store, _dir, script) = format_2_store("format2-f6");
    store.add_matched_blocks(60, 1, vec![(ckb_types::packed::Byte32::default(), false)]);
    store.prepare_scoped_scans().unwrap();
    let id = ScanIdentity::registered(&store, &script, ScriptType::Lock).unwrap();
    let state = store.scan_state(&id).unwrap().unwrap();
    assert_eq!(state.floor, 100);
    assert!(state.settled >= state.floor);
}

/// P7: a user who picks Full history after the upgrade registers from 0; the
/// floor drops to genesis and the script rescans from there.
#[test]
fn format_2_upgrade_then_full_history_registration_rescans_from_genesis() {
    use crate::storage::scan::{ScanIdentity, ScanStorage};
    use crate::storage::{ScriptStatus, ScriptType, SetScriptsCommand};
    let (store, _dir, script) = format_2_store("format2-full");
    store.prepare_scoped_scans().unwrap();

    store.update_filter_scripts(
        vec![ScriptStatus {
            script: script.clone(),
            script_type: ScriptType::Lock,
            block_number: 0,
        }],
        SetScriptsCommand::Partial,
    );

    let id = ScanIdentity::registered(&store, &script, ScriptType::Lock).unwrap();
    let state = store.scan_state(&id).unwrap().unwrap();
    assert_eq!(state.floor, 0, "floor drops to genesis");
    assert_eq!(state.settled, 0, "rescans from genesis");
}

fn rewind_marker(store: &crate::storage::Storage, script: &Script) -> Option<Vec<u8>> {
    use crate::storage::{Key, KeyPrefix, StorageBackend};
    StorageBackend::get(
        store,
        [
            Key::Meta("CELL_REWIND_V1").into_vec(),
            vec![KeyPrefix::CellLockScript as u8],
            crate::storage::extract_raw_data(script),
        ]
        .concat(),
    )
    .unwrap()
}

/// GP (G1): a 1.8.7 script with a pending genesis registration restarts from
/// genesis. The app must not register it at its saved block above that: it
/// is reported unseeded and a rewind marker clamps a registration at the
/// saved block back to genesis.
#[test]
fn format_2_pending_genesis_script_is_clamped_to_genesis_on_registration() {
    use crate::storage::scan::{ScanIdentity, ScanStorage};
    use crate::storage::{
        BatchWriter, Key, ScriptStatus, ScriptType, SetScriptsCommand, StorageBackend,
    };
    use ckb_types::prelude::Entity;
    let (store, _dir, script) = format_2_store("format2-gp");
    let suffix = [script.as_slice(), &[0u8]].concat();
    let mut batch = StorageBackend::batch(&store);
    batch.put(
        &[
            Key::Meta("HISTORY_REGISTRATION_V1").into_vec(),
            suffix.clone(),
        ]
        .concat(),
        &[0u64.to_be_bytes().to_vec(), vec![5u8; 16]].concat(),
    );
    batch.put(
        &[
            Key::Meta("HISTORY_GENESIS_PENDING_V1").into_vec(),
            suffix.clone(),
        ]
        .concat(),
        &[5u8; 16],
    );
    batch.commit().unwrap();

    store.prepare_scoped_scans().unwrap();

    let unseeded = [
        Key::Meta(crate::storage::scan::HISTORY_UNSEEDED).into_vec(),
        suffix,
    ]
    .concat();
    assert!(
        StorageBackend::get(&store, unseeded).unwrap().is_some(),
        "reported unseeded"
    );
    assert!(
        rewind_marker(&store, &script).is_some(),
        "rewind marker staged"
    );

    store.update_filter_scripts(
        vec![ScriptStatus {
            script: script.clone(),
            script_type: ScriptType::Lock,
            block_number: 500,
        }],
        SetScriptsCommand::All,
    );
    let id = ScanIdentity::registered(&store, &script, ScriptType::Lock).unwrap();
    let state = store.scan_state(&id).unwrap().unwrap();
    assert_eq!(
        state.settled,
        0,
        "clamped to genesis, got {:?}",
        (state.floor, state.settled)
    );
    assert_eq!(status_of(&store, &script), 0);
}

/// G5: a corrupt rewind marker (its embedded script does not match) is kept,
/// so availability stays fail-closed; the seed does not overwrite it.
#[test]
fn format_2_seed_keeps_a_corrupt_rewind_marker() {
    use crate::storage::scan::ScanStorage;
    use crate::storage::{BatchWriter, Key, KeyPrefix, StorageBackend};
    let (store, _dir, script) = format_2_store("format2-g5");
    let key = [
        Key::Meta("CELL_REWIND_V1").into_vec(),
        vec![KeyPrefix::CellLockScript as u8],
        crate::storage::extract_raw_data(&script),
    ]
    .concat();
    let corrupt = [
        900u64.to_be_bytes().to_vec(),
        10u64.to_be_bytes().to_vec(),
        b"not this script".to_vec(),
    ]
    .concat();
    let mut batch = StorageBackend::batch(&store);
    batch.put(&key, &corrupt);
    batch.commit().unwrap();
    store.add_matched_blocks(300, 1, vec![(ckb_types::packed::Byte32::default(), false)]);

    store.prepare_scoped_scans().unwrap();

    assert_eq!(rewind_marker(&store, &script), Some(corrupt));
}

mod legacy_seed;
mod sync_record;
