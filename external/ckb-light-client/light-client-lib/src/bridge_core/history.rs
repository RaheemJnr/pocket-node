//! Bounded authoritative history from a consistent SQLite read under the chain guard.
use super::{types::*, BridgeError};
use crate::{
    protocols::light_client::recovery::{ChainSnapshot, RecoveryIdentity},
    storage::{extract_raw_data, Key, KeyPrefix, Storage},
};
use ckb_types::{packed, prelude::*};
use rusqlite::{Connection, OptionalExtension};
use serde_json::{json, Value};
use std::collections::{BTreeMap, BTreeSet};
const MAX_INTERACTIONS: usize = 20_000;
// Separate work budget: neighbor scripts do not consume exact interactions,
// but dense prefix ranges still fail closed after 100k raw rows (+1 lookahead).
const MAX_HISTORY_SCAN_ROWS: usize = 100_000;
const HISTORY_SCAN_CHUNK: usize = 512;
/// Block filters trail the header tip by a few blocks in steady state. A scoped
/// script within this many blocks of the tip is served, as 1.8.7.1 served the
/// unscoped set; a script further behind is still rescanning and stays
/// unavailable so a partial balance is never shown or cached.
const SCOPED_FILTER_LAG: u64 = 100;
fn unavailable() -> BridgeError {
    BridgeError::Storage("authoritative history unavailable".into())
}
const READ_FAILED: &str = "storage read failed";
/// A failed store read or write, as opposed to data that is not ready.
/// Callers that only ask "ready or not" still see an error either way.
fn read_failed(error: rusqlite::Error) -> BridgeError {
    BridgeError::Storage(format!("{READ_FAILED}: {error}"))
}
/// Whether `error` is a failed store read rather than a not-ready answer.
pub(crate) fn is_read_failure(error: &BridgeError) -> bool {
    matches!(error, BridgeError::Storage(message) if message.starts_with(READ_FAILED))
}
fn read(conn: &Connection, key: Vec<u8>) -> Result<Vec<u8>, BridgeError> {
    conn.query_row("SELECT value FROM kv WHERE key = ?1", [key], |r| r.get(0))
        .optional()
        .map_err(read_failed)?
        .ok_or_else(unavailable)
}
fn optional_read(conn: &Connection, key: Vec<u8>) -> Result<Option<Vec<u8>>, BridgeError> {
    conn.query_row("SELECT value FROM kv WHERE key=?1", [key], |row| row.get(0))
        .optional()
        .map_err(read_failed)
}
fn scoped_state(
    conn: &Connection,
    suffix: &[u8],
) -> Result<Option<crate::storage::scan::ScanState>, BridgeError> {
    use crate::storage::scan::{ScanState, SCAN_EPOCH, SCAN_STATE};
    let Some(epoch) = optional_read(conn, Key::Meta(SCAN_EPOCH).into_vec())? else {
        return Ok(None);
    };
    let key = |name| [Key::Meta(name).into_vec(), suffix.to_vec()].concat();
    let state: ScanState =
        serde_json::from_slice(&read(conn, key(SCAN_STATE))?).map_err(|_| unavailable())?;
    state.validate().map_err(|_| unavailable())?;
    let registration = read(conn, key("HISTORY_REGISTRATION_V1"))?;
    let cursor = read(conn, key("FILTER_SCRIPTS"))?;
    if state.identity.suffix != suffix
        || state.identity.registration != registration
        || registration.len() != 24
        || epoch != state.epoch
        || cursor != state.settled.to_be_bytes()
        || registration[..8] != state.floor.to_be_bytes()
        || optional_read(conn, key("HISTORY_GENESIS_PENDING_V1"))?.is_some()
    {
        return Err(unavailable());
    }
    Ok(Some(state))
}
fn scoped_cells_ready(
    conn: &Connection,
    prefix: &[u8],
    tip: u64,
    markers: &[(Vec<u8>, Vec<u8>)],
) -> Result<u64, BridgeError> {
    scoped_cells_ready_with(conn, prefix, tip, markers, None)
}
/// Every registered script (the FILTER_SCRIPTS rows) for readiness checks, so
/// a caller checking many prefixes under one hold loads it once.
pub(crate) fn registered_scripts(
    conn: &Connection,
) -> Result<Vec<(Vec<u8>, Vec<u8>)>, BridgeError> {
    prefixed(
        conn,
        &Key::Meta("FILTER_SCRIPTS").into_vec(),
        MAX_INTERACTIONS,
    )
}
/// [`scoped_cells_ready`] with the registered scripts already loaded under
/// the same hold (`None`: load them here).
fn scoped_cells_ready_with(
    conn: &Connection,
    prefix: &[u8],
    tip: u64,
    markers: &[(Vec<u8>, Vec<u8>)],
    scripts: Option<&[(Vec<u8>, Vec<u8>)]>,
) -> Result<u64, BridgeError> {
    let kind = match prefix.first() {
        Some(p) if *p == KeyPrefix::CellLockScript as u8 => 0,
        Some(p) if *p == KeyPrefix::CellTypeScript as u8 => 1,
        _ => return Err(unavailable()),
    };
    let scripts_prefix = Key::Meta("FILTER_SCRIPTS").into_vec();
    let mut covered = BTreeMap::new();
    let loaded;
    let scripts = match scripts {
        Some(scripts) => scripts,
        None => {
            loaded = registered_scripts(conn)?;
            &loaded
        }
    };
    for (key, _) in scripts {
        let suffix = key.get(scripts_prefix.len()..).ok_or_else(unavailable)?;
        if suffix.last() != Some(&kind) {
            continue;
        }
        let script =
            packed::Script::from_slice(&suffix[..suffix.len() - 1]).map_err(|_| unavailable())?;
        let exact = [vec![prefix[0]], extract_raw_data(&script)].concat();
        if !exact.starts_with(prefix) && !prefix.starts_with(&exact) {
            continue;
        }
        let state = scoped_state(conn, suffix)?.ok_or_else(unavailable)?;
        // MIN_FILTERED_NUMBER is not a coverage bound here: scoped ranges never
        // advance it, and a rewind resets it with the script cursor.
        if state.floor > tip
            || state.pending.is_some()
            || state.settled.saturating_add(SCOPED_FILTER_LAG) < tip
        {
            return Err(unavailable());
        }
        covered.insert(exact, state.settled);
    }
    if covered.is_empty() {
        return Err(unavailable());
    }
    // Retained indexes for a deleted/unregistered neighbor cannot silently enter
    // a prefix balance. Every returned exact script needs current coverage.
    // Walk keys in bounded chunks, without imposing the history interaction
    // budget on a wallet's live-cell count or loading cell values into memory.
    let mut upper = prefix.to_vec();
    while upper.last() == Some(&255) {
        upper.pop();
    }
    *upper.last_mut().ok_or_else(unavailable)? += 1;
    let mut lower = prefix.to_vec();
    let mut exclusive = false;
    loop {
        let sql = if exclusive {
            "SELECT key FROM kv WHERE key>?1 AND key<?2 ORDER BY key LIMIT ?3"
        } else {
            "SELECT key FROM kv WHERE key>=?1 AND key<?2 ORDER BY key LIMIT ?3"
        };
        let mut stmt = conn.prepare(sql).map_err(read_failed)?;
        let keys = stmt
            .query_map(
                rusqlite::params![lower, upper, HISTORY_SCAN_CHUNK as i64],
                |row| row.get::<_, Vec<u8>>(0),
            )
            .map_err(read_failed)?
            .collect::<Result<Vec<_>, _>>()
            .map_err(read_failed)?;
        let count = keys.len();
        for key in keys {
            let exact = key
                .get(..key.len().checked_sub(16).ok_or_else(unavailable)?)
                .ok_or_else(unavailable)?;
            if !covered.contains_key(exact) {
                return Err(unavailable());
            }
            lower = key;
        }
        if count < HISTORY_SCAN_CHUNK {
            break;
        }
        exclusive = true;
    }
    // A deleted neighbor's valid marker is harmless when it has no retained
    // cells. The key walk above still rejects any cells lacking coverage.
    for (key, value) in markers {
        let frontier = u64::from_be_bytes(
            value
                .get(..8)
                .ok_or_else(unavailable)?
                .try_into()
                .map_err(|_| unavailable())?,
        );
        let start = u64::from_be_bytes(
            value
                .get(8..16)
                .ok_or_else(unavailable)?
                .try_into()
                .map_err(|_| unavailable())?,
        );
        let script = packed::Script::from_slice(value.get(16..).ok_or_else(unavailable)?)
            .map_err(|_| unavailable())?;
        let exact = [vec![prefix[0]], extract_raw_data(&script)].concat();
        if start > frontier
            || *key != [Key::Meta("CELL_REWIND_V1").into_vec(), exact.clone()].concat()
        {
            return Err(unavailable());
        }
        // A rewound script exposes undone spends until it is rebuilt through
        // its old frontier, whatever the lag allowance above.
        if covered
            .get(&exact)
            .is_some_and(|settled| *settled < frontier.min(tip))
        {
            return Err(unavailable());
        }
    }
    // The height the served set is complete to: the lowest settled filter
    // across the queried scripts, never above the tip.
    Ok(covered.values().copied().min().unwrap_or(tip).min(tip))
}

fn prefixed(
    conn: &Connection,
    prefix: &[u8],
    cap: usize,
) -> Result<Vec<(Vec<u8>, Vec<u8>)>, BridgeError> {
    let mut upper = prefix.to_vec();
    while upper.last() == Some(&255) {
        upper.pop();
    }
    *upper.last_mut().ok_or_else(unavailable)? += 1;
    let mut stmt = conn
        .prepare("SELECT key,value FROM kv WHERE key >= ?1 AND key < ?2 ORDER BY key LIMIT ?3")
        .map_err(read_failed)?;
    let rows = stmt
        .query_map(rusqlite::params![prefix, upper, (cap + 1) as i64], |r| {
            Ok((r.get(0)?, r.get(1)?))
        })
        .map_err(read_failed)?;
    let result = rows.collect::<Result<Vec<_>, _>>().map_err(read_failed)?;
    if result.len() > cap {
        return Err(unavailable());
    }
    Ok(result)
}
/// Exact-history selection only; cell queries intentionally retain prefix semantics.
/// The connection/chain guards held by snapshot keep this keyset walk consistent.
fn exact_history_rows(
    conn: &Connection,
    prefix: &[u8],
    exact_cap: usize,
    raw_cap: usize,
) -> Result<Vec<(Vec<u8>, Vec<u8>)>, BridgeError> {
    let exact_len = prefix.len() + 17;
    let mut upper = prefix.to_vec();
    while upper.last() == Some(&255) {
        upper.pop();
    }
    *upper.last_mut().ok_or_else(unavailable)? += 1;
    let mut lower = prefix.to_vec();
    let mut exclusive = false;
    let mut scanned = 0;
    let mut selected = Vec::new();
    loop {
        // One lookahead distinguishes a complete exact-budget walk from a
        // truncated range. Each query seeks after the prior key, never OFFSETs.
        let limit = (raw_cap - scanned).min(HISTORY_SCAN_CHUNK - 1) + 1;
        let sql = if exclusive {
            "SELECT key,CASE WHEN length(key)<=?3 THEN value END FROM kv WHERE key>?1 AND key<?2 ORDER BY key LIMIT ?4"
        } else {
            "SELECT key,CASE WHEN length(key)<=?3 THEN value END FROM kv WHERE key>=?1 AND key<?2 ORDER BY key LIMIT ?4"
        };
        let mut stmt = conn.prepare(sql).map_err(|_| unavailable())?;
        let rows = stmt
            .query_map(
                rusqlite::params![lower, upper, exact_len as i64, limit as i64],
                |r| {
                    let key: Vec<u8> = r.get(0)?;
                    // Do not deserialize irrelevant neighbor values (which may be NULL/corrupt).
                    let value: Option<Vec<u8>> = if key.len() <= exact_len {
                        Some(r.get(1)?)
                    } else {
                        None
                    };
                    Ok((key, value))
                },
            )
            .map_err(|_| unavailable())?
            .collect::<Result<Vec<_>, _>>()
            .map_err(|_| unavailable())?;
        let count = rows.len();
        for (key, value) in rows {
            if scanned == raw_cap || key.len() < exact_len {
                return Err(unavailable());
            }
            scanned += 1;
            lower = key.clone();
            if key.len() == exact_len {
                if selected.len() == exact_cap {
                    return Err(unavailable());
                }
                selected.push((key, value.ok_or_else(unavailable)?));
            }
        }
        if count < limit {
            return Ok(selected);
        }
        exclusive = true;
    }
}
/// Availability only: rewound cells must not enter coin selection before rebuilding.
/// Caller retains the matched read lock through the subsequent cells/capacity query.
pub(crate) fn cells_ready(
    storage: &Storage,
    cell_prefix: &[u8],
    chain: &ChainSnapshot,
) -> Result<u64, BridgeError> {
    let conn = storage.conn.lock().map_err(|_| unavailable())?;
    cells_ready_in(&conn, cell_prefix, chain, None)
}

/// [`cells_ready`] on a connection the caller already holds locked, so it can
/// share one observation with other reads. Never locks the connection itself.
/// `scripts`: [`registered_scripts`] loaded once under the same hold, or
/// `None` to load them here. A failed store read is an error for which
/// [`is_read_failure`] holds; any other error means not ready.
pub(crate) fn cells_ready_in(
    conn: &Connection,
    cell_prefix: &[u8],
    chain: &ChainSnapshot,
    scripts: Option<&[(Vec<u8>, Vec<u8>)]>,
) -> Result<u64, BridgeError> {
    let marker_prefix = [Key::Meta("CELL_REWIND_V1").into_vec(), cell_prefix.to_vec()].concat();
    let markers = prefixed(&conn, &marker_prefix, MAX_INTERACTIONS)?;
    // A process may have indexed only part of a retained matched range.
    // Do not expose its transient unspent set before replay settles the debt.
    if !prefixed(&conn, &Key::Meta("MATCHED_BLOCKS").into_vec(), 0)?.is_empty() {
        return Err(unavailable());
    }
    let state = read(&conn, Key::Meta("LAST_STATE").into_vec())?;
    if state.get(32..) != Some(chain.anchor.as_slice()) {
        return Err(unavailable());
    }
    let tip: u64 = chain.anchor.raw().number().unpack();
    if tip == 0 {
        return Err(unavailable());
    }
    if optional_read(
        &conn,
        Key::Meta(crate::storage::scan::SCAN_EPOCH).into_vec(),
    )?
    .is_some()
    {
        return scoped_cells_ready_with(conn, cell_prefix, tip, &markers, scripts);
    }
    // Fresh/reset stores have no rewind markers, but genesis is not a verified empty wallet.
    if markers.is_empty() {
        return Ok(tip);
    }
    let filtered = read(&conn, Key::Meta("MIN_FILTERED_NUMBER").into_vec())?;
    let filtered = u64::from_le_bytes(filtered.as_slice().try_into().map_err(|_| unavailable())?);
    if !prefixed(&conn, &Key::Meta("MATCHED_BLOCKS").into_vec(), 0)?.is_empty() {
        return Err(unavailable());
    }
    for (key, value) in markers {
        let frontier = u64::from_be_bytes(
            value
                .get(..8)
                .ok_or_else(unavailable)?
                .try_into()
                .map_err(|_| unavailable())?,
        );
        let start = u64::from_be_bytes(
            value
                .get(8..16)
                .ok_or_else(unavailable)?
                .try_into()
                .map_err(|_| unavailable())?,
        );
        let script = packed::Script::from_slice(value.get(16..).ok_or_else(unavailable)?)
            .map_err(|_| unavailable())?;
        let kind = match cell_prefix.first() {
            Some(p) if *p == KeyPrefix::CellLockScript as u8 => 0,
            Some(p) if *p == KeyPrefix::CellTypeScript as u8 => 1,
            _ => return Err(unavailable()),
        };
        let expected_key = [
            Key::Meta("CELL_REWIND_V1").into_vec(),
            vec![cell_prefix[0]],
            extract_raw_data(&script),
        ]
        .concat();
        if key != expected_key || start > frontier {
            return Err(unavailable());
        }
        let cursor = read(
            &conn,
            [
                Key::Meta("FILTER_SCRIPTS").into_vec(),
                script.as_slice().to_vec(),
                vec![kind],
            ]
            .concat(),
        )?;
        let cursor = u64::from_be_bytes(cursor.as_slice().try_into().map_err(|_| unavailable())?);
        let required = frontier.min(tip);
        if cursor < required || filtered < required {
            return Err(unavailable());
        }
        // Completion is durable: later reorgs again have a coherent undo index.
        // Clear here to avoid forcing another rewind after normal wallet switching.
        conn.execute("DELETE FROM kv WHERE key = ?1", [key])
            .map_err(read_failed)?;
    }
    Ok(tip)
}

pub(crate) fn snapshot(
    storage: &Storage,
    script: &packed::Script,
    identity: &RecoveryIdentity,
    chain: &ChainSnapshot,
    network: &str,
) -> Result<Value, BridgeError> {
    // Excludes registrations and every DB write; caller excludes partial rollback/tip updates.
    let conn = storage.conn.lock().map_err(|_| unavailable())?;
    let state = read(&conn, Key::Meta("LAST_STATE").into_vec())?;
    if state.get(32..) != Some(chain.anchor.as_slice()) {
        return Err(unavailable());
    }
    let tip: u64 = chain.anchor.raw().number().unpack();
    let suffix = [script.as_slice(), &[0]].concat();
    let progress = read(
        &conn,
        [Key::Meta("FILTER_SCRIPTS").into_vec(), suffix.clone()].concat(),
    )?;
    let through = u64::from_be_bytes(progress.as_slice().try_into().map_err(|_| unavailable())?);
    let scoped = scoped_state(&conn, &suffix)?;
    if scoped
        .as_ref()
        .is_some_and(|s| s.pending.is_some() || s.settled < tip)
    {
        return Err(unavailable());
    }
    // Inclusive rollback removes R but leaves the script cursor at R. The global
    // filter cursor rewinds to R-1, so both cursors must cover the canonical tip.
    let filtered = read(&conn, Key::Meta("MIN_FILTERED_NUMBER").into_vec())?;
    let filtered_through =
        u64::from_le_bytes(filtered.as_slice().try_into().map_err(|_| unavailable())?);
    if scoped.is_none() && filtered_through < tip {
        return Err(unavailable());
    }
    let genesis_pending: bool = conn
        .query_row(
            "SELECT EXISTS(SELECT 1 FROM kv WHERE key = ?1)",
            [[
                Key::Meta("HISTORY_GENESIS_PENDING_V1").into_vec(),
                suffix.clone(),
            ]
            .concat()],
            |row| row.get(0),
        )
        .map_err(|_| unavailable())?;
    if genesis_pending {
        return Err(unavailable());
    }
    let registration = read(
        &conn,
        [
            Key::Meta("HISTORY_REGISTRATION_V1").into_vec(),
            suffix.clone(),
        ]
        .concat(),
    )?;
    if registration.len() != 24 || through < tip {
        return Err(unavailable());
    }
    let start = u64::from_be_bytes(registration[..8].try_into().map_err(|_| unavailable())?);
    if tip == 0 || start > tip {
        return Err(unavailable());
    }
    if !prefixed(&conn, &Key::Meta("MATCHED_BLOCKS").into_vec(), 0)?.is_empty() {
        return Err(unavailable());
    }
    let prefix = [
        vec![KeyPrefix::TxLockScript as u8],
        extract_raw_data(script),
    ]
    .concat();
    let mut hashes = BTreeSet::new();
    for (key, value) in exact_history_rows(&conn, &prefix, MAX_INTERACTIONS, MAX_HISTORY_SCAN_ROWS)?
    {
        if key.len() != prefix.len() + 17 {
            return Err(unavailable());
        }
        let tail = &key[prefix.len()..];
        let height = u64::from_be_bytes(tail[..8].try_into().map_err(|_| unavailable())?);
        if height > tip || tail[16] > 1 {
            return Err(unavailable());
        }
        let hash = packed::Byte32::from_slice(&value).map_err(|_| unavailable())?;
        let stored = read(&conn, Key::TxHash(&hash).into_vec())?;
        if stored.get(..12) != Some(&tail[..12]) {
            return Err(unavailable());
        }
        let tx = packed::Transaction::from_slice(stored.get(12..).ok_or_else(unavailable)?)
            .map_err(|_| unavailable())?;
        if tx.calc_tx_hash() != hash {
            return Err(unavailable());
        }
        let index =
            u32::from_be_bytes(tail[12..16].try_into().map_err(|_| unavailable())?) as usize;
        if (tail[16] == 0 && index >= tx.raw().inputs().len())
            || (tail[16] == 1 && index >= tx.raw().outputs().len())
        {
            return Err(unavailable());
        }
        hashes.insert(format!("{hash:#x}"));
    }
    let hex = |bytes: &[u8]| bytes.iter().map(|b| format!("{b:02x}")).collect::<String>();
    let segment = conn
        .query_row(
            "SELECT value FROM kv WHERE key = ?1",
            [[Key::Meta("HISTORY_SEGMENT_V1").into_vec(), suffix].concat()],
            |row| row.get::<_, Vec<u8>>(0),
        )
        .optional()
        .map_err(|_| unavailable())?;
    let durable_coverage = if scoped.is_some() {
        2
    } else if segment.as_deref() == Some(registration.as_slice()) {
        1
    } else {
        0
    };
    Ok(
        json!({"version":1,"durableCoverageVersion":durable_coverage,"complete":true,"network":network,
        "genesisHash":format!("{:#x}",identity.genesis_hash),"storeGeneration":identity.store_generation,
        "script":ckb_jsonrpc_types::Script::from(script.clone()),
        "registration":hex(&registration[8..]),"startHeight":start.to_string(),
        "tipHeight":tip.to_string(),"tipHash":format!("{:#x}",chain.anchor.calc_header_hash()),
        "processedThrough":through.to_string(),"hashes":hashes}),
    )
}
pub fn get_history_snapshot(script_json: &str) -> Result<String, BridgeError> {
    if !is_running() {
        return Err(BridgeError::NotInitialized);
    }
    let script: ckb_jsonrpc_types::Script =
        serde_json::from_str(script_json).map_err(|_| unavailable())?;
    let storage = STORAGE_WITH_DATA.get().ok_or_else(unavailable)?;
    let peers = PEERS.get().ok_or_else(unavailable)?;
    // Filter/index batches and registrations hold this write lock. Try-read keeps
    // the synchronous bridge fail-closed and avoids waiting while acquiring authority.
    let _matched = peers
        .matched_blocks()
        .try_read()
        .map_err(|_| unavailable())?;
    let consensus = CONSENSUS.get().ok_or_else(unavailable)?;
    let network = match consensus.id.as_str() {
        "ckb" => "MAINNET",
        "ckb_testnet" => "TESTNET",
        _ => return Err(unavailable()),
    };
    let value = peers
        .recovery()
        .with_chain_snapshot(|identity, chain| {
            snapshot(storage.storage(), &script.into(), identity, chain, network)
        })
        .map_err(|_| unavailable())??;
    serde_json::to_string(&value).map_err(|_| unavailable())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::protocols::light_client::recovery::RecoveryRegistry;
    use crate::storage::{
        LightClientStorage, ScriptStatus, ScriptType, SetScriptsCommand, StorageBackend,
    };
    use ckb_types::{
        core::{BlockBuilder, TransactionBuilder},
        U256,
    };
    fn scoped_cell_fixture(floor: u64) -> (Connection, Vec<u8>) {
        use crate::storage::scan::{ScanIdentity, ScanState, SCAN_EPOCH, SCAN_STATE};
        let conn = Connection::open_in_memory().unwrap();
        conn.execute_batch("CREATE TABLE kv(key BLOB PRIMARY KEY, value BLOB NOT NULL)")
            .unwrap();
        let script = packed::Script::new_builder().args(vec![1u8].pack()).build();
        let suffix = [script.as_slice(), &[0]].concat();
        let registration = [floor.to_be_bytes().to_vec(), vec![7; 16]].concat();
        let state = ScanState::settled(
            ScanIdentity {
                suffix: suffix.clone(),
                registration: registration.clone(),
            },
            [7; 16],
            floor,
            floor,
        );
        for (key, value) in [
            (Key::Meta(SCAN_EPOCH).into_vec(), vec![7; 16]),
            (
                [Key::Meta("FILTER_SCRIPTS").into_vec(), suffix.clone()].concat(),
                floor.to_be_bytes().to_vec(),
            ),
            (
                [
                    Key::Meta("HISTORY_REGISTRATION_V1").into_vec(),
                    suffix.clone(),
                ]
                .concat(),
                registration,
            ),
            (
                [Key::Meta(SCAN_STATE).into_vec(), suffix].concat(),
                serde_json::to_vec(&state).unwrap(),
            ),
        ] {
            conn.execute(
                "INSERT INTO kv VALUES(?1,?2)",
                rusqlite::params![key, value],
            )
            .unwrap();
        }
        (
            conn,
            [
                vec![KeyPrefix::CellLockScript as u8],
                extract_raw_data(&script),
            ]
            .concat(),
        )
    }

    #[test]
    fn scoped_cells_reject_floor_above_tip() {
        let (conn, prefix) = scoped_cell_fixture(20);
        assert!(scoped_cells_ready(&conn, &prefix, 10, &[]).is_err());
        assert!(scoped_cells_ready(&conn, &prefix, 20, &[]).is_ok());
    }

    // Device shape: settled 20, header tip 22. Filters always trail the tip, so
    // gating on the tip made every send and balance read unavailable.
    #[test]
    fn scoped_cells_serve_settled_script_while_filters_trail_tip() {
        let (conn, prefix) = scoped_cell_fixture(20);
        assert!(scoped_cells_ready(&conn, &prefix, 22, &[]).is_ok());
        // N1: the reported height is the settled one, not the tip.
        assert_eq!(scoped_cells_ready(&conn, &prefix, 22, &[]).unwrap(), 20);
        assert_eq!(scoped_cells_ready(&conn, &prefix, 20, &[]).unwrap(), 20);
        assert!(scoped_cells_ready(&conn, &prefix, 20 + SCOPED_FILTER_LAG, &[]).is_ok());
        // A script still rescanning far behind the tip stays unavailable.
        assert!(scoped_cells_ready(&conn, &prefix, 21 + SCOPED_FILTER_LAG, &[]).is_err());
    }

    // A rewound script must be rebuilt through its old frontier before its
    // cells are served, even inside the lag allowance.
    #[test]
    fn scoped_cells_reject_rewound_script_below_its_frontier() {
        let (conn, prefix) = scoped_cell_fixture(20);
        let script = packed::Script::new_builder().args(vec![1u8].pack()).build();
        let marker = |frontier: u64| {
            (
                [Key::Meta("CELL_REWIND_V1").into_vec(), prefix.clone()].concat(),
                [
                    frontier.to_be_bytes().as_slice(),
                    10u64.to_be_bytes().as_slice(),
                    script.as_slice(),
                ]
                .concat(),
            )
        };
        assert!(scoped_cells_ready(&conn, &prefix, 22, &[marker(21)]).is_err());
        assert!(scoped_cells_ready(&conn, &prefix, 22, &[marker(20)]).is_ok());
        // A frontier above the tip only needs coverage through the tip.
        assert!(scoped_cells_ready(&conn, &prefix, 20, &[marker(30)]).is_ok());
    }

    #[test]
    fn scoped_cells_accept_dense_covered_prefix_and_reject_uncovered_neighbor() {
        let (mut conn, prefix) = scoped_cell_fixture(10);
        let tx = conn.transaction().unwrap();
        {
            let mut insert = tx.prepare("INSERT INTO kv VALUES(?1,?2)").unwrap();
            for index in 0..=MAX_HISTORY_SCAN_ROWS {
                let key = [prefix.clone(), (index as u128).to_be_bytes().to_vec()].concat();
                insert.execute(rusqlite::params![key, vec![0u8]]).unwrap();
            }
        }
        tx.commit().unwrap();
        assert!(scoped_cells_ready(&conn, &prefix, 10, &[]).is_ok());
        let key = [prefix.clone(), vec![2], vec![0; 16]].concat();
        conn.execute(
            "INSERT INTO kv VALUES(?1,?2)",
            rusqlite::params![key, vec![0u8]],
        )
        .unwrap();
        assert!(scoped_cells_ready(&conn, &prefix, 10, &[]).is_err());
    }

    #[test]
    fn scoped_cells_ignore_valid_deleted_neighbor_marker_without_cells() {
        let (conn, prefix) = scoped_cell_fixture(10);
        let neighbor = packed::Script::new_builder()
            .args(vec![1u8, 2].pack())
            .build();
        let exact = [
            vec![KeyPrefix::CellLockScript as u8],
            extract_raw_data(&neighbor),
        ]
        .concat();
        let marker = (
            [Key::Meta("CELL_REWIND_V1").into_vec(), exact.clone()].concat(),
            [
                20u64.to_be_bytes().as_slice(),
                10u64.to_be_bytes().as_slice(),
                neighbor.as_slice(),
            ]
            .concat(),
        );
        assert!(scoped_cells_ready(&conn, &prefix, 10, &[marker.clone()]).is_ok());
        conn.execute(
            "INSERT INTO kv VALUES(?1,?2)",
            rusqlite::params![[exact, vec![0; 16]].concat(), vec![0u8]],
        )
        .unwrap();
        assert!(scoped_cells_ready(&conn, &prefix, 10, &[marker]).is_err());
    }

    // These are the shared availability checks used by both cells and capacity.
    #[test]
    fn no_marker_reset_genesis_cells_and_capacity_are_unavailable() {
        let (storage, _dir) = crate::tests::utils::new_storage("reset-genesis-cells");
        let genesis = BlockBuilder::default().build().data();
        storage.init_genesis_block(genesis.clone());
        let chain = ChainSnapshot {
            anchor: genesis.header(),
        };
        let script = packed::Script::default();
        storage.update_filter_scripts(
            vec![ScriptStatus {
                script: script.clone(),
                script_type: ScriptType::Lock,
                block_number: 0,
            }],
            SetScriptsCommand::All,
        );
        for kind in [KeyPrefix::CellLockScript, KeyPrefix::CellTypeScript] {
            let prefix = [vec![kind as u8], extract_raw_data(&script)].concat();
            assert!(
                cells_ready(&storage, &prefix, &chain).is_err(),
                "reset genesis cannot certify an empty balance or spendable cells"
            );
        }
    }

    #[test]
    fn no_marker_mismatched_canonical_state_is_unavailable() {
        let (storage, _dir) = crate::tests::utils::new_storage("mismatched-empty-cells");
        storage.init_genesis_block(BlockBuilder::default().build().data());
        let tip = BlockBuilder::default()
            .epoch(ckb_types::core::EpochNumberWithFraction::new(0, 0, 100).full_value())
            .number(10u64)
            .build()
            .data()
            .header();
        let chain = ChainSnapshot { anchor: tip };
        let prefix = [
            vec![KeyPrefix::CellLockScript as u8],
            extract_raw_data(&packed::Script::default()),
        ]
        .concat();
        assert!(cells_ready(&storage, &prefix, &chain).is_err());
    }

    #[test]
    fn no_marker_canonical_nonzero_empty_wallet_is_available() {
        let (storage, _dir) = crate::tests::utils::new_storage("canonical-empty-cells");
        storage.init_genesis_block(BlockBuilder::default().build().data());
        let tip = BlockBuilder::default()
            .epoch(ckb_types::core::EpochNumberWithFraction::new(0, 0, 100).full_value())
            .number(10u64)
            .build()
            .data()
            .header();
        storage.update_last_state(&U256::zero(), &tip, &[]);
        let chain = ChainSnapshot { anchor: tip };
        for kind in [KeyPrefix::CellLockScript, KeyPrefix::CellTypeScript] {
            let prefix = [
                vec![kind as u8],
                extract_raw_data(&packed::Script::default()),
            ]
            .concat();
            assert!(cells_ready(&storage, &prefix, &chain).is_ok());
        }
    }

    #[test]
    fn authoritative_history_rollback_reinclusion_and_horizon() {
        let (storage, _dir) = crate::tests::utils::new_storage("history_snapshot");
        let script = packed::Script::default();
        let tip = BlockBuilder::default()
            .epoch(ckb_types::core::EpochNumberWithFraction::new(0, 0, 100).full_value())
            .number(20u64)
            .build()
            .data()
            .header();
        let mut chain = ChainSnapshot {
            anchor: tip.clone(),
        };
        let identity = RecoveryIdentity {
            genesis_hash: packed::Byte32::default(),
            store_generation: "store".into(),
            run_nonce: [1; 16],
        };
        storage.update_last_state(&U256::zero(), &tip, &[]);
        // Legacy DBs have no invented horizon, and registered but unscanned ranges fail closed.
        assert!(snapshot(&storage, &script, &identity, &chain, "TESTNET").is_err());
        storage.update_filter_scripts(
            vec![ScriptStatus {
                script: script.clone(),
                script_type: ScriptType::Lock,
                block_number: 1,
            }],
            SetScriptsCommand::All,
        );
        assert!(snapshot(&storage, &script, &identity, &chain, "TESTNET").is_err());
        let tx = TransactionBuilder::default()
            .output(
                packed::CellOutput::new_builder()
                    .lock(script.clone())
                    .build(),
            )
            .output_data(Vec::<u8>::new().pack())
            .build();
        storage.filter_block(
            BlockBuilder::default()
                .epoch(ckb_types::core::EpochNumberWithFraction::new(0, 0, 100).full_value())
                .number(10u64)
                .transaction(tx.clone())
                .build()
                .data(),
        );
        storage.update_block_number(20);
        storage.update_min_filtered_block_number(20);
        let before = snapshot(&storage, &script, &identity, &chain, "TESTNET").unwrap();
        assert_eq!(before["hashes"], json!([format!("{:#x}", tx.hash())]));
        assert_eq!(before["startHeight"], "1");
        let pending_genesis = [
            Key::Meta("HISTORY_GENESIS_PENDING_V1").into_vec(),
            script.as_slice().to_vec(),
            vec![0],
        ]
        .concat();
        StorageBackend::put(&storage, pending_genesis.clone(), vec![1]).unwrap();
        assert!(snapshot(&storage, &script, &identity, &chain, "TESTNET").is_err());
        StorageBackend::delete(&storage, &pending_genesis).unwrap();
        storage.rollback_to_block(10);
        let replacement_tip = tip.clone().as_builder().nonce(1u128).build();
        storage.update_last_state(&U256::zero(), &replacement_tip, &[]);
        assert!(snapshot(&storage, &script, &identity, &chain, "TESTNET").is_err());
        chain = ChainSnapshot {
            anchor: replacement_tip,
        };
        assert!(snapshot(&storage, &script, &identity, &chain, "TESTNET").is_err());
        storage.update_block_number(20);
        storage.update_min_filtered_block_number(20);
        assert_eq!(
            snapshot(&storage, &script, &identity, &chain, "TESTNET").unwrap()["hashes"],
            json!([])
        );
        storage.filter_block(
            BlockBuilder::default()
                .epoch(ckb_types::core::EpochNumberWithFraction::new(0, 0, 100).full_value())
                .number(11u64)
                .transaction(tx.clone())
                .build()
                .data(),
        );
        assert_eq!(
            snapshot(&storage, &script, &identity, &chain, "TESTNET").unwrap()["hashes"],
            before["hashes"]
        );
        storage.update_filter_scripts(
            vec![ScriptStatus {
                script: script.clone(),
                script_type: ScriptType::Lock,
                block_number: 15,
            }],
            SetScriptsCommand::Partial,
        );
        assert!(snapshot(&storage, &script, &identity, &chain, "TESTNET").is_err());
        storage.update_block_number(20);
        storage.update_min_filtered_block_number(20);
        let after = snapshot(&storage, &script, &identity, &chain, "TESTNET").unwrap();
        assert_eq!(after["startHeight"], "1");
        assert_ne!(before["registration"], after["registration"]);
        storage.add_matched_blocks(20, 1, vec![(packed::Byte32::default(), false)]);
        assert!(snapshot(&storage, &script, &identity, &chain, "TESTNET").is_err());
        storage.remove_matched_blocks(20);
        let key = Key::TxHash(&tx.hash()).into_vec();
        let original_body = StorageBackend::get(&storage, key.clone()).unwrap().unwrap();
        StorageBackend::put(&storage, key.clone(), vec![0u8; 12]).unwrap();
        assert!(snapshot(&storage, &script, &identity, &chain, "TESTNET").is_err());
        StorageBackend::put(&storage, key, original_body).unwrap();
        // A missing body is not silently skipped into a false absence proof.
        StorageBackend::delete(&storage, &Key::TxHash(&tx.hash()).into_vec()).unwrap();
        assert!(snapshot(&storage, &script, &identity, &chain, "TESTNET").is_err());
    }
    #[test]
    fn unfinished_scan_resumes_without_losing_floor_and_forward_skip_breaks_it() {
        let (storage, _dir) = crate::tests::utils::new_storage("history_partial_resume");
        storage.init_genesis_block(BlockBuilder::default().build().data());
        let script = packed::Script::default();
        let register = |height| {
            storage.update_filter_scripts(
                vec![ScriptStatus {
                    script: script.clone(),
                    script_type: ScriptType::Lock,
                    block_number: height,
                }],
                SetScriptsCommand::All,
            )
        };
        let key = [
            Key::Meta("HISTORY_REGISTRATION_V1").into_vec(),
            script.as_slice().to_vec(),
            vec![0],
        ]
        .concat();
        let floor = || {
            u64::from_be_bytes(
                StorageBackend::get(&storage, key.clone()).unwrap().unwrap()[..8]
                    .try_into()
                    .unwrap(),
            )
        };
        register(0);
        storage.update_block_number(10);
        storage.update_min_filtered_block_number(10);
        // No completed-tip snapshot has ever been requested.
        register(10);
        assert_eq!(
            floor(),
            0,
            "interrupted partial recovery must retain genesis coverage"
        );
        register(15);
        assert_eq!(
            floor(),
            15,
            "requested forward jump must not manufacture coverage"
        );
    }

    #[test]
    fn recovery_resume_rejects_interrupted_genesis_and_caps_unsettled_matching() {
        let (storage, _dir) = crate::tests::utils::new_storage("history_genesis_crash");
        storage.init_genesis_block(BlockBuilder::default().build().data());
        let status = ScriptStatus {
            script: packed::Script::default(),
            script_type: ScriptType::Lock,
            block_number: 0,
        };
        storage.update_filter_scripts(
            vec![ScriptStatus {
                script: status.script.clone(),
                script_type: ScriptType::Lock,
                block_number: 0,
            }],
            SetScriptsCommand::All,
        );
        storage.update_block_number(10);
        storage.update_min_filtered_block_number(10);
        assert_eq!(storage.history_recovery_resume_start(&status), 10);
        let pending = [
            Key::Meta("HISTORY_GENESIS_PENDING_V1").into_vec(),
            status.script.as_slice().to_vec(),
            vec![0],
        ]
        .concat();
        StorageBackend::put(&storage, pending.clone(), vec![1]).unwrap();
        assert_eq!(
            storage.history_recovery_resume_start(&status),
            0,
            "genesis commit interruption cannot be skipped"
        );
        storage.update_filter_scripts(
            vec![ScriptStatus {
                script: status.script.clone(),
                script_type: ScriptType::Lock,
                block_number: 10,
            }],
            SetScriptsCommand::All,
        );
        assert_eq!(
            storage.get_filter_scripts()[0].block_number,
            0,
            "ordinary resume must settle pending genesis before advancing"
        );
        storage.update_block_number(10);
        storage.update_min_filtered_block_number(10);
        StorageBackend::delete(&storage, &pending).unwrap();
        storage.add_matched_blocks(7, 1, vec![(packed::Byte32::default(), false)]);
        assert_eq!(
            storage.history_recovery_resume_start(&status),
            6,
            "pending matching must be rescanned"
        );
    }

    #[test]
    fn recovery_segment_survives_restart_but_legacy_or_removed_script_does_not_resume() {
        let (storage, dir) = crate::tests::utils::new_storage("history_restart");
        storage.init_genesis_block(BlockBuilder::default().build().data());
        let status = ScriptStatus {
            script: packed::Script::default(),
            script_type: ScriptType::Lock,
            block_number: 0,
        };
        storage.update_filter_scripts(
            vec![ScriptStatus {
                script: status.script.clone(),
                script_type: ScriptType::Lock,
                block_number: 0,
            }],
            SetScriptsCommand::All,
        );
        storage.update_block_number(10);
        storage.update_min_filtered_block_number(10);
        drop(storage);
        let storage = Storage::new(dir.path().join("store.db"));
        assert_eq!(storage.history_recovery_resume_start(&status), 10);
        let segment = [
            Key::Meta("HISTORY_SEGMENT_V1").into_vec(),
            status.script.as_slice().to_vec(),
            vec![0],
        ]
        .concat();
        StorageBackend::delete(&storage, &segment).unwrap();
        assert_eq!(
            storage.history_recovery_resume_start(&status),
            0,
            "legacy cursors cannot prove an original boundary"
        );
        storage.update_filter_scripts(vec![], SetScriptsCommand::All);
        assert_eq!(storage.history_recovery_resume_start(&status), 0);
    }

    #[test]
    fn discarded_unindexed_range_cannot_turn_into_complete_history_after_restart() {
        let (storage, dir) = crate::tests::utils::new_storage("history_lost_index_debt");
        storage.init_genesis_block(BlockBuilder::default().build().data());
        let script = packed::Script::default();
        storage.update_filter_scripts(
            vec![ScriptStatus {
                script: script.clone(),
                script_type: ScriptType::Lock,
                block_number: 0,
            }],
            SetScriptsCommand::All,
        );
        let tip = BlockBuilder::default()
            .epoch(ckb_types::core::EpochNumberWithFraction::new(0, 0, 100).full_value())
            .number(12u64)
            .build()
            .data()
            .header();
        storage.update_last_state(&U256::zero(), &tip, &[]);
        storage.update_min_filtered_block_number(12);
        storage.add_matched_blocks(10, 3, vec![(packed::Byte32::default(), true)]);
        // Original synchronizer's first durable mutation, then process death.
        storage.remove_matched_blocks(10);
        drop(storage);
        let storage = Storage::new(dir.path().join("store.db"));
        // The real out-of-order/unmatched filter path advances to the global cursor.
        storage.update_block_number(storage.get_min_filtered_block_number());
        let identity = RecoveryIdentity {
            genesis_hash: packed::Byte32::default(),
            store_generation: "store".into(),
            run_nonce: [1; 16],
        };
        let chain = ChainSnapshot { anchor: tip };
        assert!(
            snapshot(&storage, &script, &identity, &chain, "TESTNET").is_err(),
            "lost matched indexing debt must not certify false absence"
        );
    }

    #[test]
    fn bounded_read_exact_budget_is_complete_but_extra_row_and_corruption_fail() {
        let conn = Connection::open_in_memory().unwrap();
        conn.execute_batch("CREATE TABLE kv(key BLOB PRIMARY KEY,value BLOB)")
            .unwrap();
        for key in [vec![1u8, 0], vec![1u8, 1]] {
            conn.execute(
                "INSERT INTO kv VALUES (?1, ?2)",
                rusqlite::params![key, vec![0u8]],
            )
            .unwrap();
        }
        assert_eq!(prefixed(&conn, &[1], 2).unwrap().len(), 2);
        assert!(prefixed(&conn, &[1], 1).is_err());
        conn.execute("INSERT INTO kv VALUES (?1, NULL)", [vec![1u8, 2]])
            .unwrap();
        assert!(prefixed(&conn, &[1], 4).is_err());
    }
    fn ready_exact_history(
        scripts: &[packed::Script],
    ) -> (Storage, tempfile::TempDir, RecoveryIdentity, ChainSnapshot) {
        let (storage, dir) = crate::tests::utils::new_storage("exact_history");
        let tip = BlockBuilder::default()
            .epoch(ckb_types::core::EpochNumberWithFraction::new(0, 0, 100).full_value())
            .number(100u64)
            .build()
            .data()
            .header();
        storage.update_last_state(&U256::zero(), &tip, &[]);
        storage.update_filter_scripts(
            scripts
                .iter()
                .map(|script| ScriptStatus {
                    script: script.clone(),
                    script_type: ScriptType::Lock,
                    block_number: 1,
                })
                .collect(),
            SetScriptsCommand::All,
        );
        let identity = RecoveryIdentity {
            genesis_hash: packed::Byte32::default(),
            store_generation: "exact".into(),
            run_nonce: [1; 16],
        };
        (storage, dir, identity, ChainSnapshot { anchor: tip })
    }
    fn finish_exact_history(storage: &Storage) {
        storage.update_block_number(100);
        storage.update_min_filtered_block_number(100);
    }
    #[test]
    fn exact_history_skips_interleaved_longer_args_and_keeps_shared_transactions() {
        let script = packed::Script::default();
        let neighbors: Vec<_> = [5u64, 15, 30]
            .iter()
            .map(|n| {
                script
                    .clone()
                    .as_builder()
                    .args(n.to_be_bytes().to_vec().pack())
                    .build()
            })
            .collect();
        let other_code = script
            .clone()
            .as_builder()
            .code_hash(packed::Byte32::new([1; 32]))
            .build();
        let other_type = script.clone().as_builder().hash_type(1u8).build();
        let mut scripts = vec![script.clone(), other_code.clone(), other_type.clone()];
        scripts.extend(neighbors.iter().cloned());
        let (storage, _dir, identity, chain) = ready_exact_history(&scripts);
        let mut expected = BTreeSet::new();
        for (height, locks) in [
            (10, vec![script.clone()]),
            (20, vec![script.clone(), neighbors[1].clone()]),
            (
                25,
                vec![
                    neighbors[0].clone(),
                    neighbors[2].clone(),
                    other_code,
                    other_type,
                ],
            ),
        ] {
            let mut builder = TransactionBuilder::default();
            for lock in locks {
                builder = builder
                    .output(packed::CellOutput::new_builder().lock(lock).build())
                    .output_data(Vec::<u8>::new().pack());
            }
            let tx = builder.build();
            if height != 25 {
                expected.insert(format!("{:#x}", tx.hash()));
            }
            storage.filter_block(
                BlockBuilder::default()
                    .epoch(ckb_types::core::EpochNumberWithFraction::new(0, 0, 100).full_value())
                    .number(height as u64)
                    .transaction(tx)
                    .build()
                    .data(),
            );
        }
        finish_exact_history(&storage);
        let actual = snapshot(&storage, &script, &identity, &chain, "TESTNET").unwrap();
        assert_eq!(actual["hashes"], json!(expected));
        assert_eq!(actual["complete"], true);
    }
    #[test]
    fn exact_history_empty_with_more_than_twenty_thousand_neighbor_rows_is_complete() {
        let script = packed::Script::default();
        let neighbor = script
            .clone()
            .as_builder()
            .args(5u64.to_be_bytes().to_vec().pack())
            .build();
        let (storage, _dir, identity, chain) = ready_exact_history(&[script.clone()]);
        {
            let mut conn = storage.conn.lock().unwrap();
            let transaction = conn.transaction().unwrap();
            for index in 0..20_001u32 {
                let key =
                    Key::TxLockScript(&neighbor, 5, index, 0, crate::storage::CellType::Output)
                        .into_vec();
                // Even unreadable values outside this exact script must not be decoded.
                transaction
                    .execute("INSERT INTO kv VALUES (?1,NULL)", [key])
                    .unwrap();
            }
            transaction.commit().unwrap();
        }
        finish_exact_history(&storage);
        let result = snapshot(&storage, &script, &identity, &chain, "TESTNET").unwrap();
        assert_eq!(result["hashes"], json!([]));
        assert_eq!(result["complete"], true);
        // An exact interaction after the dense neighboring range must still be read.
        let tx = TransactionBuilder::default()
            .output(
                packed::CellOutput::new_builder()
                    .lock(script.clone())
                    .build(),
            )
            .output_data(Vec::<u8>::new().pack())
            .build();
        storage.filter_block(
            BlockBuilder::default()
                .epoch(ckb_types::core::EpochNumberWithFraction::new(0, 0, 100).full_value())
                .number(10u64)
                .transaction(tx.clone())
                .build()
                .data(),
        );
        assert_eq!(
            snapshot(&storage, &script, &identity, &chain, "TESTNET").unwrap()["hashes"],
            json!([format!("{:#x}", tx.hash())])
        );
    }
    #[test]
    fn exact_history_selected_cap_raw_work_cap_and_corruption_are_independent() {
        let mut conn = Connection::open_in_memory().unwrap();
        conn.execute_batch("CREATE TABLE kv(key BLOB PRIMARY KEY,value BLOB)")
            .unwrap();
        let key = |index: u32, long: bool| {
            let mut key = vec![1u8];
            key.extend_from_slice(&[0u8; 13]);
            key.extend_from_slice(&index.to_be_bytes());
            if long {
                key.push(0);
            }
            key
        };
        let transaction = conn.transaction().unwrap();
        for index in 0..20_000u32 {
            transaction
                .execute(
                    "INSERT INTO kv VALUES (?1,?2)",
                    rusqlite::params![key(index, false), vec![0u8; 32]],
                )
                .unwrap();
        }
        transaction.commit().unwrap();
        assert_eq!(
            exact_history_rows(&conn, &[1], 20_000, 100_000)
                .unwrap()
                .len(),
            20_000
        );
        conn.execute(
            "INSERT INTO kv VALUES (?1,?2)",
            rusqlite::params![key(20_000, false), vec![0u8; 32]],
        )
        .unwrap();
        assert!(exact_history_rows(&conn, &[1], 20_000, 100_000).is_err());
        conn.execute("DELETE FROM kv WHERE key=?1", [key(20_000, false)])
            .unwrap();
        // Raw work at the exact budget is complete; one additional neighbor is not.
        assert_eq!(
            exact_history_rows(&conn, &[1], 20_000, 20_000)
                .unwrap()
                .len(),
            20_000
        );
        conn.execute("INSERT INTO kv VALUES (?1,NULL)", [key(20_000, true)])
            .unwrap();
        assert!(exact_history_rows(&conn, &[1], 20_000, 20_000).is_err());
        assert_eq!(
            exact_history_rows(&conn, &[1], 20_000, 20_001)
                .unwrap()
                .len(),
            20_000
        );
        conn.execute("DELETE FROM kv", []).unwrap();
        // Empty exact history is not proof of an empty prefix when work ran out.
        for index in 0..3 {
            conn.execute("INSERT INTO kv VALUES (?1,NULL)", [key(index, true)])
                .unwrap();
        }
        assert!(exact_history_rows(&conn, &[1], 0, 2).is_err());
        assert!(exact_history_rows(&conn, &[1], 0, 3).unwrap().is_empty());
        conn.execute(
            "INSERT INTO kv VALUES (?1,?2)",
            rusqlite::params![vec![1u8, 0], vec![0u8; 32]],
        )
        .unwrap();
        assert!(
            exact_history_rows(&conn, &[1], 20_000, 100_000).is_err(),
            "short keys cannot be skipped as neighbors"
        );
        conn.execute("DELETE FROM kv", []).unwrap();
        conn.execute("INSERT INTO kv VALUES (?1,NULL)", [key(0, false)])
            .unwrap();
        assert!(
            exact_history_rows(&conn, &[1], 20_000, 100_000).is_err(),
            "exact values remain fail-closed"
        );
    }
    #[test]
    fn exact_history_keeps_a_spend_after_its_funding_output_is_consumed() {
        let script = packed::Script::default();
        let (storage, _dir, identity, chain) = ready_exact_history(&[script.clone()]);
        let funding = TransactionBuilder::default()
            .output(
                packed::CellOutput::new_builder()
                    .lock(script.clone())
                    .build(),
            )
            .output_data(Vec::<u8>::new().pack())
            .build();
        let spend = TransactionBuilder::default()
            .input(
                packed::CellInput::new_builder()
                    .previous_output(
                        packed::OutPoint::new_builder()
                            .tx_hash(funding.hash())
                            .index(0u32)
                            .build(),
                    )
                    .build(),
            )
            .build();
        for (height, tx) in [(10u64, funding.clone()), (20u64, spend.clone())] {
            storage.filter_block(
                BlockBuilder::default()
                    .epoch(ckb_types::core::EpochNumberWithFraction::new(0, 0, 100).full_value())
                    .number(height)
                    .transaction(tx)
                    .build()
                    .data(),
            );
        }
        finish_exact_history(&storage);
        let hashes: BTreeSet<_> = [funding.hash(), spend.hash()]
            .iter()
            .map(|hash| format!("{hash:#x}"))
            .collect();
        assert_eq!(
            snapshot(&storage, &script, &identity, &chain, "TESTNET").unwrap()["hashes"],
            json!(hashes)
        );
        assert!(
            StorageBackend::get(&storage, Key::CellLockScript(&script, 10, 0, 0).into_vec())
                .unwrap()
                .is_none()
        );
    }

    #[test]
    fn chain_guard_refuses_snapshot_during_rollback_and_after_shutdown() {
        let identity = RecoveryIdentity {
            genesis_hash: packed::Byte32::new([1; 32]),
            store_generation: "store".into(),
            run_nonce: [1; 16],
        };
        let chain = ChainSnapshot {
            anchor: packed::Header::default(),
        };
        let registry = RecoveryRegistry::new(identity, chain.clone());
        assert!(registry.with_chain_snapshot(|_, _| ()).is_ok());
        // Contended authority fails closed immediately, including reentrant reads.
        assert!(registry
            .with_chain_snapshot(|_, _| registry.with_chain_snapshot(|_, _| ()))
            .unwrap()
            .is_err());
        let update = registry.begin_chain_update().unwrap();
        assert!(registry
            .with_chain_snapshot(|_, _| panic!("must not read mid rollback"))
            .is_err());
        registry.finish_chain_update(update, chain).unwrap();
        assert!(registry.with_chain_snapshot(|_, _| ()).is_ok());
        registry.revoke_run();
        assert!(registry.with_chain_snapshot(|_, _| ()).is_err());
    }
}

#[cfg(test)]
#[path = "history_crash_tests.rs"]
mod crash_tests;

#[cfg(test)]
#[path = "spent_cells_tests.rs"]
mod spent_cells_tests;
