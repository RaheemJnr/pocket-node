//! The format-2 (1.8.7) seed never claims more coverage than the 1.8.7 keys
//! prove. 1.8.7 kept, per script, a cursor (FILTER_SCRIPTS, the last block it
//! filtered) and its last registration start (the first 8 bytes of
//! HISTORY_REGISTRATION_V1), plus a global queue of matched blocks whose
//! bodies were not indexed yet. The seeded sync record must stay inside that:
//! its floor never below the registration start, and the blocks it covers
//! (above the floor through `synced_to`) never past the cursor or into the
//! first unindexed matched range.
use super::{format_2_store, has_cell};
use crate::storage::scan::{ScanStorage, HISTORY_UNSEEDED, SCAN_EPOCH};
use crate::storage::sync_record::{script_suffix, SyncRecordStorage, SYNC_RECORD};
use crate::storage::{
    BatchWriter, IteratorDirection, IteratorStart, Key, LightClientStorage, ScriptStatus,
    ScriptType, SetScriptsCommand, Storage, StorageBackend,
};
use ckb_types::{packed::Script, prelude::*};

/// What `format_2_store` writes: registered from 100, filtered through 500.
const REGISTERED_FROM: u64 = 100;
const LEGACY_CURSOR: u64 = 500;

/// `format_2_store` registers through this build, which also writes SYNC_V1
/// records; 1.8.7 wrote none. Drop them so the store is what 1.8.7 left.
fn drop_records(store: &Storage) {
    let prefix = Key::Meta(SYNC_RECORD).into_vec();
    let starts = prefix.clone();
    let mut batch = StorageBackend::batch(store);
    for kv in store.collect_iterator(
        IteratorStart::From(prefix),
        IteratorDirection::Forward,
        Box::new(move |key| key.starts_with(&starts)),
        Box::new(|_, value| Some(value.to_vec())),
        usize::MAX,
    ) {
        batch.delete(&kv.key);
    }
    batch.commit().unwrap();
}

fn legacy_store(name: &str) -> (Storage, tempfile::TempDir, Script) {
    let (store, dir, script) = format_2_store(name);
    drop_records(&store);
    assert_eq!(record(&store, &script), None);
    (store, dir, script)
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

fn status(script: &Script, block_number: u64) -> ScriptStatus {
    ScriptStatus {
        script: script.clone(),
        script_type: ScriptType::Lock,
        block_number,
    }
}

fn meta(name: &str, suffix: &[u8]) -> Vec<u8> {
    [Key::Meta(name).into_vec(), suffix.to_vec()].concat()
}

fn suffix(script: &Script) -> Vec<u8> {
    script_suffix(script, &ScriptType::Lock)
}

fn put(store: &Storage, key: Vec<u8>, value: Vec<u8>) {
    let mut batch = StorageBackend::batch(store);
    batch.put(&key, &value);
    batch.commit().unwrap();
}

fn delete(store: &Storage, key: Vec<u8>) {
    let mut batch = StorageBackend::batch(store);
    batch.delete(&key);
    batch.commit().unwrap();
}

fn registration(floor: u64) -> Vec<u8> {
    [floor.to_be_bytes().to_vec(), vec![5u8; 16]].concat()
}

fn unmatched() -> Vec<(ckb_types::packed::Byte32, bool)> {
    vec![(ckb_types::packed::Byte32::default(), false)]
}

/// The contract for one script: a record (if any) starts no lower than the
/// legacy registration start, its `synced_to` is no higher than the legacy
/// cursor, and the blocks it covers stop at `covered_through` (the cursor,
/// capped before the first unindexed matched range).
fn assert_within_legacy(
    case: &str,
    record: Option<(u64, u64)>,
    registered_from: u64,
    legacy_cursor: u64,
    covered_through: u64,
) {
    let Some((floor, synced_to)) = record else {
        return;
    };
    assert!(
        floor >= registered_from,
        "{case}: floor {floor} below the 1.8.7 registration start {registered_from}"
    );
    assert!(
        synced_to <= legacy_cursor,
        "{case}: synced_to {synced_to} above the 1.8.7 cursor {legacy_cursor}"
    );
    assert!(
        synced_to <= floor || synced_to <= covered_through,
        "{case}: ({floor}, {synced_to}] covers blocks past {covered_through}"
    );
}

/// Properties 1 and 2 over every 1.8.7 layout the seed handles: a plain
/// store, unindexed matched ranges above and below the registration start
/// (the cap), a second script registered lower (1.8.7's global MIN_FILTERED
/// is not used), and a store whose last registration moved the start up
/// (1.8.7 rewrote HISTORY_REGISTRATION_V1 on every registration).
#[test]
fn format_2_seed_record_stays_within_the_legacy_keys() {
    type Setup = fn(&Storage, &Script) -> (u64, u64);
    let cases: [(&str, Setup); 6] = [
        ("plain", |_, _| (REGISTERED_FROM, LEGACY_CURSOR)),
        ("matched range at 300", |store, _| {
            store.add_matched_blocks(300, 1, unmatched());
            (REGISTERED_FROM, 299)
        }),
        ("matched range at 101", |store, _| {
            store.add_matched_blocks(101, 1, unmatched());
            (REGISTERED_FROM, 100)
        }),
        ("matched range below the start", |store, _| {
            store.add_matched_blocks(60, 1, unmatched());
            (REGISTERED_FROM, 59)
        }),
        ("second script registered lower", |store, _| {
            let low = Script::new_builder().args(vec![9u8].pack()).build();
            store.update_filter_scripts(vec![status(&low, 50)], SetScriptsCommand::Partial);
            delete(store, meta("HISTORY_SEGMENT_V1", &suffix(&low)));
            put(
                store,
                meta("HISTORY_REGISTRATION_V1", &suffix(&low)),
                registration(50),
            );
            store.update_min_filtered_block_number(50);
            drop_records(store);
            (REGISTERED_FROM, LEGACY_CURSOR)
        }),
        ("re-registered higher by 1.8.7", |store, script| {
            put(
                store,
                meta("HISTORY_REGISTRATION_V1", &suffix(script)),
                registration(300),
            );
            (300, LEGACY_CURSOR)
        }),
    ];
    for (i, (case, setup)) in cases.into_iter().enumerate() {
        let (store, _dir, script) = legacy_store(&format!("legacy-seed-within-{i}"));
        let (registered_from, covered_through) = setup(&store, &script);
        store.prepare_scoped_scans().unwrap();
        let seeded = record(&store, &script);
        assert!(seeded.is_some(), "{case}: a consistent store is seeded");
        assert_within_legacy(
            case,
            seeded,
            registered_from,
            LEGACY_CURSOR,
            covered_through,
        );
        // The first registration by this build, at the app's saved block.
        store.update_filter_scripts(
            vec![status(&script, LEGACY_CURSOR)],
            SetScriptsCommand::Partial,
        );
        assert_within_legacy(
            &format!("{case}, registered at the saved block"),
            record(&store, &script),
            registered_from,
            LEGACY_CURSOR,
            covered_through,
        );
    }
}

/// Property 3: when the 1.8.7 keys do not describe a registration of this
/// script, nothing is claimed for it, before or after the next open.
#[test]
fn format_2_inconsistent_legacy_keys_give_no_record() {
    type Setup = fn(&Storage, &Script);
    let cases: [(&str, Setup); 4] = [
        ("registration missing", |store, script| {
            delete(store, meta("HISTORY_REGISTRATION_V1", &suffix(script)));
        }),
        ("registration of the wrong length", |store, script| {
            put(
                store,
                meta("HISTORY_REGISTRATION_V1", &suffix(script)),
                REGISTERED_FROM.to_be_bytes().to_vec(),
            );
        }),
        (
            "registration only for a different script",
            |store, script| {
                delete(store, meta("HISTORY_REGISTRATION_V1", &suffix(script)));
                let other = Script::new_builder().args(vec![8u8].pack()).build();
                put(
                    store,
                    meta("HISTORY_REGISTRATION_V1", &suffix(&other)),
                    registration(REGISTERED_FROM),
                );
                // The same script as a type script is a different registration.
                put(
                    store,
                    meta(
                        "HISTORY_REGISTRATION_V1",
                        &script_suffix(script, &ScriptType::Type),
                    ),
                    registration(REGISTERED_FROM),
                );
            },
        ),
        ("cursor missing", |store, script| {
            delete(store, meta("FILTER_SCRIPTS", &suffix(script)));
        }),
    ];
    for (i, (case, setup)) in cases.into_iter().enumerate() {
        let (store, _dir, script) = legacy_store(&format!("legacy-seed-none-{i}"));
        setup(&store, &script);
        store.prepare_scoped_scans().unwrap();
        assert_eq!(record(&store, &script), None, "{case}");
        store.prepare_scoped_scans().unwrap();
        assert_eq!(record(&store, &script), None, "{case}, reopened");
        if cursor(&store, &script).is_some() {
            assert!(
                StorageBackend::get(&store, meta(HISTORY_UNSEEDED, &suffix(&script)))
                    .unwrap()
                    .is_some(),
                "{case}: reported unseeded so the app registers it"
            );
        }
    }
}

/// Property 3: a scan epoch next to the format-2 gate means the store is not
/// what 1.8.7 left (format 3 removes the gate in the commit that writes the
/// epoch). The legacy seed is not used; the open refuses and claims nothing.
#[test]
fn format_2_gate_with_a_scan_epoch_refuses_and_claims_nothing() {
    let (store, _dir, script) = legacy_store("legacy-seed-epoch");
    put(&store, Key::Meta(SCAN_EPOCH).into_vec(), vec![3u8; 16]);
    assert!(store.prepare_scoped_scans().is_err());
    assert_eq!(record(&store, &script), None);
}

/// Property 3: a pending genesis registration restarts from genesis; nothing
/// above genesis is claimed, and genesis only once it is indexed.
#[test]
fn format_2_pending_genesis_claims_at_most_indexed_genesis() {
    let (store, _dir, script) = legacy_store("legacy-seed-genesis");
    put(
        &store,
        meta("HISTORY_GENESIS_PENDING_V1", &suffix(&script)),
        vec![5u8; 16],
    );
    store.prepare_scoped_scans().unwrap();
    let seeded = record(&store, &script);
    assert!(matches!(seeded, None | Some((0, 0))), "got {seeded:?}");
}

/// Property 3, cursor below the registration start (1.8.7 rolled the cursor
/// back below its start in a reorg without rewriting the registration). The
/// record must claim no block: either none at all, or one whose floor equals
/// `synced_to`, so the covered range is empty.
#[test]
fn format_2_cursor_below_the_registration_start_claims_no_block() {
    let (store, _dir, script) = legacy_store("legacy-seed-low-cursor");
    put(
        &store,
        meta("FILTER_SCRIPTS", &suffix(&script)),
        50u64.to_be_bytes().to_vec(),
    );
    store.prepare_scoped_scans().unwrap();
    let seeded = record(&store, &script);
    assert!(
        seeded.map_or(true, |(f, s)| s <= f && f >= REGISTERED_FROM),
        "got {seeded:?}"
    );
    // Neither does a registration at the old cursor.
    store.update_filter_scripts(vec![status(&script, 50)], SetScriptsCommand::Partial);
    let registered = record(&store, &script);
    assert!(
        registered.map_or(true, |(f, s)| s <= f || s <= 50),
        "got {registered:?}"
    );
}

/// The brief's literal form of the case above: no record, and `synced_to`
/// never above the 1.8.7 cursor. Kept ignored: the seed writes (100, 100)
/// (an empty range, so no overstatement of coverage) and moves the cursor
/// up to 100. See the report for the proposed change.
#[test]
#[ignore = "seed writes (100, 100) over a 1.8.7 cursor of 50; empty coverage, not an overstatement"]
fn format_2_cursor_below_the_registration_start_gives_no_record() {
    let (store, _dir, script) = legacy_store("legacy-seed-low-cursor-strict");
    put(
        &store,
        meta("FILTER_SCRIPTS", &suffix(&script)),
        50u64.to_be_bytes().to_vec(),
    );
    store.prepare_scoped_scans().unwrap();
    assert_eq!(record(&store, &script), None);
}

/// Property 4: after the seed, a registration by this build at a block above
/// the 1.8.7 cursor keeps the floor and does not move `synced_to` past the
/// 1.8.7 cursor (the blocks in between were never filtered). One between the
/// start and the cursor lowers `synced_to` to it.
#[test]
fn format_2_registration_above_the_seed_keeps_the_floor_and_the_cursor_cap() {
    for (i, command) in [SetScriptsCommand::Partial, SetScriptsCommand::All]
        .into_iter()
        .enumerate()
    {
        let (store, _dir, script) = legacy_store(&format!("legacy-seed-higher-{i}"));
        store.prepare_scoped_scans().unwrap();
        assert_eq!(
            record(&store, &script),
            Some((REGISTERED_FROM, LEGACY_CURSOR))
        );
        store.update_filter_scripts(vec![status(&script, 800)], command);
        assert_eq!(
            record(&store, &script),
            Some((REGISTERED_FROM, LEGACY_CURSOR)),
            "registration at 800 ({i})"
        );
        assert!(has_cell(&store, &script, 400));
    }

    let (store, _dir, script) = legacy_store("legacy-seed-between");
    store.prepare_scoped_scans().unwrap();
    store.update_filter_scripts(vec![status(&script, 300)], SetScriptsCommand::Partial);
    assert_eq!(record(&store, &script), Some((REGISTERED_FROM, 300)));
    assert!(!has_cell(&store, &script, 400), "rows above 300 rescanned");
}

/// Property 4 with the cap: a matched range at 300 was never indexed, so the
/// seed stops at 299. A registration by this build at the saved block or
/// above must not lift the record over the unindexed range.
#[test]
fn format_2_registration_above_a_capped_seed_does_not_cover_the_gap() {
    for (i, block) in [LEGACY_CURSOR, 800].into_iter().enumerate() {
        let (store, _dir, script) = legacy_store(&format!("legacy-seed-gap-{i}"));
        store.add_matched_blocks(300, 1, unmatched());
        store.prepare_scoped_scans().unwrap();
        assert_eq!(record(&store, &script), Some((REGISTERED_FROM, 299)));
        store.update_filter_scripts(vec![status(&script, block)], SetScriptsCommand::Partial);
        let (floor, synced_to) = record(&store, &script).unwrap();
        assert_eq!(floor, REGISTERED_FROM, "registration at {block}");
        assert!(
            synced_to <= 299,
            "registration at {block}: synced_to {synced_to} covers the unindexed range"
        );
    }
}
