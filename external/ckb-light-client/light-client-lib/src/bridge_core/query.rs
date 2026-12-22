//! Platform-neutral query APIs
//!
//! Each function returns the exact JSON string the corresponding JNI export
//! returns, so the platform bridges only have to marshal a `String`.

use crate::storage::LightClientStorage;
use super::error::BridgeError;
use super::types::*;
use crate::service::{
    Cell, CellType, CellsCapacity, FetchStatus, LocalNode, Pagination, RemoteNode, ScriptStatus,
    ScriptType, SearchKey, SetScriptsCommand, Status, TransactionWithStatus, Tx, TxStatus,
    TxWithCell,
};
use crate::storage::{self, extract_raw_data, Direction, IteratorMode, Key, KeyPrefix, Storage};
use crate::verify::verify_tx;
use ckb_jsonrpc_types::{BlockView, HeaderView, JsonBytes, Transaction};
use ckb_network::extract_peer_id;
use ckb_systemtime::unix_time_as_millis;
use ckb_types::{
    core, packed,
    prelude::{IntoBlockView, IntoHeaderView, IntoTransactionView, *},
    H256,
};
use log::{debug, error, info, warn};
use std::str::FromStr;
use std::sync::Arc;

/// Bail out unless the light client is running, matching the JNI `check_running!`
/// behaviour (warn, then report failure to the caller).
fn ensure_running() -> Result<(), BridgeError> {
    if !is_running() {
        warn!("Light client not running, current state: {}", get_state());
        return Err(BridgeError::NotInitialized);
    }
    Ok(())
}

/// Serialize a value to the JSON string the bridges hand back.
fn to_json<T: serde::Serialize>(value: &T) -> Result<String, BridgeError> {
    serde_json::to_string(value).map_err(|e| {
        error!("Failed to serialize to JSON: {}", e);
        BridgeError::Internal(e.to_string())
    })
}

/// Get tip header
pub fn get_tip_header() -> Result<String, BridgeError> {
    ensure_running()?;

    let swc = STORAGE_WITH_DATA.get().ok_or_else(|| {
        error!("Storage not initialized");
        BridgeError::Storage("storage not initialized".to_owned())
    })?;

    let tip_header = swc.storage().get_tip_header();
    let header_view: HeaderView = tip_header.into_view().into();

    to_json(&header_view)
}

/// Get local node info
pub fn local_node_info() -> Result<String, BridgeError> {
    ensure_running()?;

    let net_controller = NET_CONTROL.get().ok_or_else(|| {
        error!("Network controller not initialized");
        BridgeError::Network("network controller not initialized".to_owned())
    })?;

    let _consensus = CONSENSUS.get().ok_or_else(|| {
        error!("Consensus not initialized");
        BridgeError::NotInitialized
    })?;

    let node_id = net_controller.node_id();

    let node_info = LocalNode {
        active: is_running(),
        addresses: vec![], // TODO: get actual addresses
        connections: (net_controller.connected_peers().len() as u64).into(),
        node_id,
        protocols: vec![], // TODO: get actual protocols
        version: env!("CARGO_PKG_VERSION").to_owned(),
    };

    to_json(&node_info)
}

/// Get peers
pub fn get_peers() -> Result<String, BridgeError> {
    ensure_running()?;

    let net_controller = NET_CONTROL.get().ok_or_else(|| {
        error!("Network controller not initialized");
        BridgeError::Network("network controller not initialized".to_owned())
    })?;

    let mut remote_nodes = Vec::new();

    // connected_peers() returns Vec<(SessionId, Peer)>
    for (_session_id, peer) in net_controller.connected_peers() {
        // Extract peer_id from the connected address
        let node_id = extract_peer_id(&peer.connected_addr)
            .map(|id| id.to_base58())
            .unwrap_or_else(|| "unknown".to_owned());

        // Calculate connection duration in milliseconds
        let connected_duration_ms = peer.connected_time.elapsed().as_millis() as u64;

        let remote_node = RemoteNode {
            version: peer
                .identify_info
                .as_ref()
                .map(|info| info.client_version.clone())
                .unwrap_or_else(|| "unknown".to_owned()),
            node_id,
            addresses: vec![], // TODO: get actual addresses
            connected_duration: connected_duration_ms.into(),
            sync_state: None,  // TODO: get sync state
            protocols: vec![], // TODO: get actual protocols
        };

        remote_nodes.push(remote_node);
    }

    to_json(&remote_nodes)
}

/// Genesis block as a JSON `BlockView`.
pub fn get_genesis_block() -> Result<String, BridgeError> {
    ensure_running()?;

    let swc = STORAGE_WITH_DATA.get().ok_or_else(|| {
        error!("Storage not initialized");
        BridgeError::Storage("storage not initialized".to_owned())
    })?;

    let genesis_block = swc.storage().get_genesis_block();

    // Convert packed::Block to BlockView via core::BlockView
    let core_block_view: ckb_types::core::BlockView = genesis_block.into_view();
    let block_view: BlockView = core_block_view.into();

    to_json(&block_view)
}

/// Parse a `0x`-prefixed or bare hash into the packed `Byte32` storage keys use.
fn parse_byte32(context: &str, hash_str: &str) -> Result<packed::Byte32, BridgeError> {
    let hash_hex = hash_str.strip_prefix("0x").unwrap_or(hash_str);
    let h256 = H256::from_str(hash_hex).map_err(|e| {
        error!("{}: invalid hash '{}': {}", context, hash_str, e);
        BridgeError::Internal(format!("invalid hash '{}': {}", hash_str, e))
    })?;

    // H256 is always 32 bytes so the conversion cannot fail in practice;
    // pattern-match anyway to avoid an FFI panic landmine.
    packed::Byte32::from_slice(h256.as_bytes()).map_err(|e| {
        error!("{}: Byte32 conversion failed: {}", context, e);
        BridgeError::Internal(format!("Byte32 conversion failed: {}", e))
    })
}

/// Header for a block hash, as a JSON `HeaderView`.
pub fn get_header(hash_str: &str) -> Result<String, BridgeError> {
    ensure_running()?;

    let swc = STORAGE_WITH_DATA.get().ok_or_else(|| {
        error!("Storage not initialized");
        BridgeError::Storage("storage not initialized".to_owned())
    })?;

    let hash = parse_byte32("get_header", hash_str)?;

    match swc.storage().get_header(&hash) {
        Some(header) => {
            let header_view: HeaderView = header.into();
            to_json(&header_view)
        }
        None => Err(BridgeError::NotFound(format!(
            "header not found for hash '{}'",
            hash_str
        ))),
    }
}

/// Header for a block number, as a JSON `HeaderView`.
///
/// Two-hop lookup (BlockNumber -> BlockHash -> Header), so it only resolves for
/// blocks the light client has actually processed (ones with matched
/// transactions).
pub fn get_header_by_number(number_str: &str) -> Result<String, BridgeError> {
    ensure_running()?;

    // Strip 0x prefix if present and parse as u64
    let num_hex = number_str.strip_prefix("0x").unwrap_or(number_str);
    let radix = if number_str.starts_with("0x") { 16 } else { 10 };
    let block_num: u64 = u64::from_str_radix(num_hex, radix).map_err(|e| {
        warn!(
            "get_header_by_number: invalid block number '{}': {}",
            number_str, e
        );
        BridgeError::Internal(format!("invalid block number '{}': {}", number_str, e))
    })?;

    let swc = STORAGE_WITH_DATA.get().ok_or_else(|| {
        error!("get_header_by_number: storage not initialized");
        BridgeError::Storage("storage not initialized".to_owned())
    })?;

    // Hop 1: BlockNumber -> BlockHash
    let block_hash_bytes = match swc.storage().get(Key::BlockNumber(block_num).into_vec()) {
        Ok(Some(bytes)) => bytes,
        Ok(None) => {
            debug!(
                "get_header_by_number: no block hash for number {}",
                block_num
            );
            return Err(BridgeError::NotFound(format!(
                "no block hash for number {}",
                block_num
            )));
        }
        Err(e) => {
            error!(
                "get_header_by_number: db error for block {}: {}",
                block_num, e
            );
            return Err(BridgeError::Storage(e.to_string()));
        }
    };

    let block_hash = packed::Byte32::from_slice(&block_hash_bytes).map_err(|e| {
        error!(
            "get_header_by_number: malformed block hash for block {}: {}",
            block_num, e
        );
        BridgeError::Storage(format!("malformed block hash for block {}", block_num))
    })?;

    // Hop 2: BlockHash -> Header
    match swc.storage().get_header(&block_hash) {
        Some(header) => {
            let header_view: HeaderView = header.into();
            to_json(&header_view)
        }
        None => {
            warn!(
                "get_header_by_number: block hash found but header missing for number {}",
                block_num
            );
            Err(BridgeError::NotFound(format!(
                "header missing for number {}",
                block_num
            )))
        }
    }
}

/// Fetch a header, as a JSON `FetchStatus<HeaderView>`.
///
/// Returns the header when it is already stored, otherwise reports (and, on
/// the first call, queues) the fetch.
pub fn fetch_header(hash_str: &str) -> Result<String, BridgeError> {
    ensure_running()?;

    let swc = STORAGE_WITH_DATA.get().ok_or_else(|| {
        error!("Storage not initialized");
        BridgeError::Storage("storage not initialized".to_owned())
    })?;

    let peers = PEERS.get().ok_or_else(|| {
        error!("Peers not initialized");
        BridgeError::Network("peers not initialized".to_owned())
    })?;

    let hash = parse_byte32("fetch_header", hash_str)?;

    let fetch_status: FetchStatus<HeaderView> = if let Some(header) = swc.storage().get_header(&hash)
    {
        FetchStatus::Fetched {
            data: header.into(),
        }
    } else if peers.fetching_headers().contains_key(&hash) {
        FetchStatus::Fetching {
            first_sent: 0.into(),
        }
    } else {
        // Add to fetch queue
        let _net_controller = NET_CONTROL.get().ok_or_else(|| {
            error!("Network controller not initialized");
            BridgeError::Network("network controller not initialized".to_owned())
        })?;

        let timestamp = unix_time_as_millis();
        peers.add_fetch_header(hash.clone(), timestamp);

        FetchStatus::Added {
            timestamp: timestamp.into(),
        }
    };

    to_json(&fetch_status)
}

/// One entry of the `set_scripts` payload: a `ScriptStatus` plus app flags.
#[derive(serde::Deserialize)]
pub(crate) struct Registration {
    #[serde(flatten)]
    pub(crate) status: ScriptStatus,
    #[serde(default)]
    history_recovery: bool,
    /// The user chose an earlier start for this script: lower its sync
    /// record to the registration before registering (see
    /// `rescan_sync_records`). Absent or false changes nothing. Unknown
    /// fields are ignored, so an older library accepts this payload.
    #[serde(default)]
    rescan: bool,
}

/// Replace, extend or delete the filter scripts the node syncs for.
///
/// `command` is 0 = All (replace), 1 = Partial (merge), 2 = Delete.
pub fn set_scripts(scripts_str: &str, command: i32) -> Result<(), BridgeError> {
    if !is_running() {
        warn!("Light client not running");
        return Err(BridgeError::NotInitialized);
    }

    let scripts_json: Vec<Registration> = serde_json::from_str(scripts_str).map_err(|e| {
        error!("Failed to parse scripts JSON: {}", e);
        BridgeError::Internal(format!("failed to parse scripts JSON: {}", e))
    })?;

    // Convert service::ScriptStatus to storage::ScriptStatus
    let recovery: Vec<bool> = scripts_json.iter().map(|s| s.history_recovery).collect();
    let rescan: Vec<bool> = scripts_json.iter().map(|s| s.rescan).collect();
    let mut scripts: Vec<storage::ScriptStatus> = scripts_json
        .into_iter()
        .map(|registration| { let s = registration.status; storage::ScriptStatus {
            script: s.script.into(),
            script_type: match s.script_type {
                ScriptType::Lock => storage::ScriptType::Lock,
                ScriptType::Type => storage::ScriptType::Type,
            },
            block_number: s.block_number.into(),
        }})
        .collect();

    let cmd = match command {
        0 => SetScriptsCommand::All,
        1 => SetScriptsCommand::Partial,
        2 => SetScriptsCommand::Delete,
        _ => {
            error!("Invalid command: {}", command);
            return Err(BridgeError::Internal(format!(
                "invalid set_scripts command: {}",
                command
            )));
        }
    };

    let swc = STORAGE_WITH_DATA.get().ok_or_else(|| {
        error!("Storage not initialized");
        BridgeError::Storage("storage not initialized".to_owned())
    })?;

    let mut rescan_error = None;
    set_scripts_ordered(
        || {
            PEERS.get().cloned().ok_or_else(|| {
                error!("Peers not initialized");
                BridgeError::Network("peers not initialized".to_owned())
            })
        },
        || {
            // The app does not combine `history_recovery` with `rescan` today.
            // If it ever did, the rescan below would use the block number after
            // this rewrite, which is the one the registration stores.
            debug_assert!(
                !recovery.iter().zip(&rescan).any(|(r, s)| *r && *s),
                "history_recovery and rescan are not combined"
            );
            for (status, recovery) in scripts.iter_mut().zip(recovery) {
                if recovery {
                    status.block_number = swc.storage().history_recovery_resume_start(status);
                }
            }
            match rescan_before_register(swc.storage(), &scripts, &rescan) {
                Ok(()) => swc.storage().update_filter_scripts(scripts, cmd.into()),
                Err(e) => rescan_error = Some(e),
            }
        },
    )?;
    rescan_error.map_or(Ok(()), Err)
}

/// Lower the sync record of every script flagged `rescan` to its registration
/// block (`block_number` is the cursor the record uses, so it is passed as is).
/// Runs inside `set_scripts_ordered`'s write section, before
/// `update_filter_scripts`. All flagged scripts are lowered in one commit; an
/// error is returned (nothing changed) so the caller skips the registration:
/// nothing has been written for this set, so `set_scripts` reports "not
/// landed" cleanly.
pub(crate) fn rescan_before_register<S: LightClientStorage + ?Sized>(
    storage: &S,
    scripts: &[storage::ScriptStatus],
    rescan: &[bool],
) -> Result<(), BridgeError> {
    use crate::storage::sync_record::SyncRecordStorage;
    let flagged: Vec<_> = scripts
        .iter()
        .zip(rescan)
        .filter(|(_, flagged)| **flagged)
        .map(|(status, _)| {
            (
                &status.script,
                &status.script_type,
                status.block_number,
            )
        })
        .collect();
    if flagged.is_empty() {
        return Ok(());
    }
    match storage.rescan_sync_records(&flagged) {
        Ok(0) => Ok(()),
        Ok(count) => {
            info!("sync record lowered for {} rescanned script(s)", count);
            Ok(())
        }
        Err(e) => {
            error!("sync record rescan failed: {}", e);
            Err(BridgeError::Storage(format!("sync record rescan failed: {e}")))
        }
    }
}

/// Core of `set_scripts`: every fallible step runs before the storage write,
/// so an `Err` always means nothing landed (#555). Previously the storage
/// write ran before the `PEERS` lookup, so a failed lookup reported "not
/// landed" even though the new script set was already in storage, and
/// Kotlin/Swift rolled back state the light client was already running.
///
/// `get_peers` and `update_storage` are injected so the ordering can be unit
/// tested without the process-global `PEERS`/`STORAGE_WITH_DATA` `OnceLock`s,
/// which cannot be unset once set (see the `tests` module below).
fn set_scripts_ordered(
    get_peers: impl FnOnce() -> Result<Arc<crate::protocols::Peers>, BridgeError>,
    update_storage: impl FnOnce(),
) -> Result<(), BridgeError> {
    let peers = get_peers()?;

    // Match the service/RPC lock order: exclude old filter/index work BEFORE
    // landing new registration progress. Clear the old matched set after the write.
    // Peers lookup still precedes every mutation (#555).
    let mut matched_blocks = peers.matched_blocks().blocking_write();
    update_storage();

    peers.clear_matched_blocks(&mut matched_blocks);

    Ok(())
}

/// Filter scripts currently synced for, as a JSON array of `ScriptStatus`.
pub fn get_scripts() -> Result<String, BridgeError> {
    ensure_running()?;

    let swc = STORAGE_WITH_DATA.get().ok_or_else(|| {
        error!("Storage not initialized");
        BridgeError::Storage("storage not initialized".to_owned())
    })?;

    let storage = swc.storage();
    let scripts = storage.get_filter_scripts();
    // Convert storage::ScriptStatus to service::ScriptStatus for serialization.
    // A script the format-3 migration could not seed carries
    // `"history_unseeded": true` until it is registered again, so the app
    // registers it from the wallet's own start (see scan::HISTORY_UNSEEDED).
    let mut out = Vec::with_capacity(scripts.len());
    for s in scripts {
        let suffix = [
            s.script.as_slice(),
            &[match s.script_type {
                storage::ScriptType::Lock => 0,
                storage::ScriptType::Type => 1,
            }],
        ]
        .concat();
        let unseeded = storage::StorageBackend::get(
            storage,
            [
                Key::Meta(crate::storage::scan::HISTORY_UNSEEDED).into_vec(),
                suffix,
            ]
            .concat(),
        )
        .ok()
        .flatten()
        .is_some();
        let pending = crate::storage::consumed_repair::repair_pending(
            storage,
            s.script.as_slice(),
            &s.script_type,
        );
        let status = ScriptStatus {
            script: s.script.into(),
            script_type: match s.script_type {
                storage::ScriptType::Lock => ScriptType::Lock,
                storage::ScriptType::Type => ScriptType::Type,
            },
            block_number: s.block_number.into(),
        };
        let mut value =
            serde_json::to_value(&status).map_err(|e| BridgeError::Internal(e.to_string()))?;
        // `repair_pending` tells the app whether the one-off spent-cell repair
        // is still unfinished for this script. While true the app keeps its own
        // spent-outpoint filter; once false `get_cells` is trusted on its own.
        if let Some(object) = value.as_object_mut() {
            if unseeded {
                object.insert("history_unseeded".to_owned(), serde_json::Value::Bool(true));
            }
            object.insert(
                "repair_pending".to_owned(),
                serde_json::Value::Bool(pending),
            );
        }
        out.push(value);
    }

    to_json(&out)
}

/// Resolve the iteration direction the JNI/Swift callers pass as `"asc"`/`"desc"`.
fn direction_of(order: &str) -> Direction {
    if order == "asc" {
        Direction::Forward
    } else {
        Direction::Reverse
    }
}

/// Build the storage key prefix a search key scans under.
fn search_prefix(search_key: &SearchKey, lock_prefix: KeyPrefix, type_prefix: KeyPrefix) -> Vec<u8> {
    let mut prefix = match search_key.script_type {
        ScriptType::Lock => vec![lock_prefix as u8],
        ScriptType::Type => vec![type_prefix as u8],
    };
    let script: packed::Script = search_key.script.clone().into();
    prefix.extend_from_slice(extract_raw_data(&script).as_slice());
    prefix
}

/// Starting key for a paginated scan, and whether it is exclusive.
///
/// A cursor resumes strictly after (or before, in reverse) the last row of the
/// previous page, so a cursor row deleted between pages never makes the walk
/// skip the next live row.
fn from_key_for(prefix: &[u8], direction: Direction, cursor_str: &str) -> (Vec<u8>, bool) {
    if cursor_str.is_empty() {
        if matches!(direction, Direction::Forward) {
            (prefix.to_vec(), false)
        } else {
            let mut key = prefix.to_vec();
            key.extend(vec![0xff; 100]); // Max key for reverse iteration
            (key, false)
        }
    } else {
        // Cursor round-trip fix: `last_cursor` is emitted as a JsonBytes, which
        // reaches us as a bare `0x..` hex string. serde_json::from_str on the
        // raw hex fails (it wants a QUOTED JSON string) and silently fell back
        // to `prefix`, so every page-2 fetch returned empty and reads capped at
        // 100 items. Wrap it as the JSON string JsonBytes deserializes from.
        match serde_json::from_str::<JsonBytes>(&format!("\"{}\"", cursor_str)) {
            Ok(cursor) => (cursor.as_bytes().to_vec(), true),
            Err(_) => (prefix.to_vec(), false),
        }
    }
}

/// Whether a page step keeps reading or stops (the page is full).
enum Step {
    Continue,
    Stop,
}

/// Walk rows under `prefix` from `from_key`, reading SQL-limited chunks of
/// `max(limit, 1)` rows so each page costs O(page) rows and holds the SQLite
/// connection only per chunk. `visit` sees rows in order, exactly as the old
/// full-scan loop did, and returns `Step::Stop` once the page is full. Rows it
/// skips do not count toward the page, so another chunk is read to fill it.
fn scan_page<F>(
    storage: &Storage,
    prefix: &[u8],
    direction: Direction,
    from_key: Vec<u8>,
    exclusive: bool,
    limit: usize,
    mut visit: F,
) -> Result<(), BridgeError>
where
    F: FnMut(Vec<u8>, Vec<u8>) -> Result<Step, BridgeError>,
{
    let chunk = limit.max(1);
    let mut start = from_key;
    let mut exclusive = exclusive;
    loop {
        let (rows, more, next) =
            storage.iterator_page(&start, direction, exclusive, chunk, |(key, _)| {
                key.starts_with(prefix)
            });
        for (key, value) in rows {
            if let Step::Stop = visit(key, value)? {
                return Ok(());
            }
        }
        match (more, next) {
            (true, Some(key)) => {
                start = key;
                exclusive = true;
            }
            _ => return Ok(()),
        }
    }
}

/// Parse a `SearchKey` JSON argument.
fn parse_search_key(search_key_str: &str) -> Result<SearchKey, BridgeError> {
    serde_json::from_str(search_key_str).map_err(|e| {
        error!("Failed to parse search_key JSON: {}", e);
        BridgeError::Internal(format!("failed to parse search_key JSON: {}", e))
    })
}

/// Decode the trailing fields of a cell index key: block number, tx index and
/// output index.
///
/// Key layout: `prefix + script_data + block_number(8) + tx_index(4) + output_index(4)`.
/// `None` means the key is too short to carry them — a corrupt index rather
/// than a missing cell. Bounds-checked because this runs under UniFFI too,
/// where there is no `guard_jni` to turn an out-of-range index into a null.
fn decode_cell_key(key: &[u8]) -> Option<(u64, u32, u32)> {
    let len = key.len();
    // checked_sub first: it short-circuits before the other offsets are formed.
    let block_number = u64::from_be_bytes(key.get(len.checked_sub(16)?..len - 8)?.try_into().ok()?);
    let tx_index = u32::from_be_bytes(key.get(len - 8..len - 4)?.try_into().ok()?);
    let output_index = u32::from_be_bytes(key.get(len - 4..)?.try_into().ok()?);
    Some((block_number, tx_index, output_index))
}

/// Decode just the output index off the end of a cell index key.
///
/// `get_cells_capacity` needs nothing else, so it accepts the same keys it
/// always did rather than requiring the full 16-byte tail.
fn decode_cell_output_index(key: &[u8]) -> Option<u32> {
    let len = key.len();
    Some(u32::from_be_bytes(
        key.get(len.checked_sub(4)?..)?.try_into().ok()?,
    ))
}

/// Decode the trailing fields of a transaction index key: block number, tx
/// index, io index and the io-type flag.
///
/// Key layout: `... + block_number(8) + tx_index(4) + io_index(4) + io_type(1)`.
/// `None` means a corrupt index, as for [`decode_cell_key`].
fn decode_tx_key(key: &[u8]) -> Option<(u64, u32, u32, u8)> {
    let len = key.len();
    let block_number = u64::from_be_bytes(key.get(len.checked_sub(17)?..len - 9)?.try_into().ok()?);
    let tx_index = u32::from_be_bytes(key.get(len - 9..len - 5)?.try_into().ok()?);
    let io_index = u32::from_be_bytes(key.get(len - 5..len - 1)?.try_into().ok()?);
    let io_type = *key.last()?;
    Some((block_number, tx_index, io_index, io_type))
}

/// Strip the block number (8) and tx index (4) a stored `Value::Transaction`
/// carries in front of the molecule-encoded transaction.
///
/// `None` means the stored value is shorter than that prefix, i.e. corrupt.
fn stored_tx_body(value: &[u8]) -> Option<&[u8]> {
    value.get(12..)
}

/// Report a too-short index key.
fn corrupt_key(context: &str, len: usize) -> BridgeError {
    error!("{}: index key too short to decode: {} bytes", context, len);
    BridgeError::Storage(format!("corrupt index key ({} bytes)", len))
}

/// Report a too-short stored transaction value.
fn corrupt_tx_value(context: &str, len: usize) -> BridgeError {
    error!(
        "{}: stored transaction value too short: {} bytes",
        context, len
    );
    BridgeError::Storage(format!("corrupt stored transaction value ({} bytes)", len))
}

/// Live cells matching a search key, as a JSON `Pagination<Cell>`.
pub fn get_cells(
    search_key_str: &str,
    order: &str,
    limit: i32,
    cursor_str: &str,
) -> Result<String, BridgeError> {
    ensure_running()?;

    let search_key = parse_search_key(search_key_str)?;
    let direction = direction_of(order);

    let swc = STORAGE_WITH_DATA.get().ok_or_else(|| {
        error!("Storage not initialized");
        BridgeError::Storage("storage not initialized".to_owned())
    })?;

    let peers = PEERS.get().ok_or_else(|| BridgeError::Storage("cells unavailable".into()))?;

    // Build prefix based on script type (use Cell prefix, not Tx prefix)
    let prefix = search_prefix(
        &search_key,
        KeyPrefix::CellLockScript,
        KeyPrefix::CellTypeScript,
    );
    let _matched = super::cell_read::acquire(peers.matched_blocks(), peers.recovery(), |chain| {
        super::history::cells_ready(swc.storage(), &prefix, chain).map(|_| ())
    })?;

    // Determine from_key based on cursor
    let (from_key, exclusive) = from_key_for(&prefix, direction, cursor_str);

    // A row that cannot be decoded is skipped, exactly as before; only a
    // structurally corrupt key or stored value (which used to panic here)
    // fails the whole query.
    let limit = limit.max(0) as usize;
    let mut last_key = Vec::new();
    let mut cells: Vec<Cell> = Vec::new();

    scan_page(swc.storage(), &prefix, direction, from_key, exclusive, limit, |key, value| {
        if cells.len() >= limit {
            return Ok(Step::Stop);
        }

        let (block_number, tx_index, output_index) =
            decode_cell_key(&key).ok_or_else(|| corrupt_key("get_cells", key.len()))?;

        let Ok(tx_hash) = packed::Byte32::from_slice(&value) else {
            return Ok(Step::Continue);
        };

        // Get the transaction to extract output details
        let Ok(Some(tx_data)) = swc.storage().get(Key::TxHash(&tx_hash).into_vec()) else {
            return Ok(Step::Continue);
        };
        let tx_body = stored_tx_body(&tx_data)
            .ok_or_else(|| corrupt_tx_value("get_cells", tx_data.len()))?;
        let Ok(tx) = packed::Transaction::from_slice(tx_body) else {
            return Ok(Step::Continue);
        };

        let Some(output) = tx.raw().outputs().get(output_index as usize) else {
            return Ok(Step::Continue);
        };
        let output_data = tx.raw().outputs_data().get(output_index as usize);

        last_key = key.to_vec();

        cells.push(Cell {
            output: output.into(),
            output_data: output_data.map(|d| JsonBytes::from_bytes(d.raw_data())),
            out_point: ckb_jsonrpc_types::OutPoint {
                tx_hash: tx_hash.unpack(),
                index: output_index.into(),
            },
            block_number: block_number.into(),
            tx_index: tx_index.into(),
        });
        // Stop on the row that fills the page, so no extra chunk is read.
        Ok(if cells.len() >= limit { Step::Stop } else { Step::Continue })
    })?;

    let result = Pagination {
        objects: cells,
        last_cursor: JsonBytes::from_vec(last_key),
    };

    to_json(&result)
}

/// Transactions matching a search key, as a JSON `Pagination<Tx>`.
pub fn get_transactions(
    search_key_str: &str,
    order: &str,
    limit: i32,
    cursor_str: &str,
) -> Result<String, BridgeError> {
    ensure_running()?;

    let search_key = parse_search_key(search_key_str)?;
    let direction = direction_of(order);

    let swc = STORAGE_WITH_DATA.get().ok_or_else(|| {
        error!("Storage not initialized");
        BridgeError::Storage("storage not initialized".to_owned())
    })?;

    // Build prefix based on script type
    let prefix = search_prefix(&search_key, KeyPrefix::TxLockScript, KeyPrefix::TxTypeScript);

    // Determine from_key
    let (from_key, exclusive) = from_key_for(&prefix, direction, cursor_str);

    // As in `get_cells`: an undecodable row is skipped, a structurally corrupt
    // key or stored value fails the query instead of panicking.
    let limit = limit.max(0) as usize;
    let mut last_key = Vec::new();
    let mut txs: Vec<Tx> = Vec::new();

    scan_page(swc.storage(), &prefix, direction, from_key, exclusive, limit, |key, value| {
        if txs.len() >= limit {
            return Ok(Step::Stop);
        }

        let (block_number, tx_index, io_index, io_type_flag) =
            decode_tx_key(&key).ok_or_else(|| corrupt_key("get_transactions", key.len()))?;
        let io_type = if io_type_flag == 0 {
            CellType::Input
        } else {
            CellType::Output
        };

        let Ok(tx_hash) = packed::Byte32::from_slice(&value) else {
            return Ok(Step::Continue);
        };
        let Ok(Some(tx_data)) = swc.storage().get(Key::TxHash(&tx_hash).into_vec()) else {
            return Ok(Step::Continue);
        };
        let tx_body = stored_tx_body(&tx_data)
            .ok_or_else(|| corrupt_tx_value("get_transactions", tx_data.len()))?;
        let Ok(tx) = packed::Transaction::from_slice(tx_body) else {
            return Ok(Step::Continue);
        };

        // Wrapped in a closure so the `?`-on-Option skip paths below (including
        // the documented prev-tx ones) keep dropping just this row.
        let io_capacity = (|| -> Option<u64> {
            Some(if io_type == CellType::Input {
                // For input, io_index indexes into the inputs array; the spent
                // cell's capacity lives in the output that created it, so we
                // resolve it from the previous transaction.
                let input = tx.raw().inputs().get(io_index as usize)?;
                let out_point = input.previous_output();
                let prev_index: u32 = out_point.index().unpack();
                let prev_hash: H256 = out_point.tx_hash().unpack();
                let cur_hash: H256 = tx_hash.unpack();

                // The Ok(None) arm below is a near-unreachable defensive guard,
                // NOT the source of wrong activity amounts. `filter_block`
                // (storage/db/native.rs) only writes an input's index entry
                // inside `if let Some(prev_tx) = self.get_transaction(prev_hash)`
                // — it resolves the spent cell's lock from the locally-stored
                // previous tx to decide the input is ours — and nothing prunes
                // stored txs (the only delete is reorg rollback_to_block). So
                // whenever an input IS indexed, its previous tx is in storage
                // permanently, and this lookup resolves. Ok(None) can therefore
                // only happen on DB corruption or a mid-read reorg; we log and
                // drop that row rather than trust a bogus capacity.
                //
                // The genuine amount error lives at the WRITE layer, upstream of
                // this code and unfixable here: a cell funded BEFORE the sync
                // start block is never in storage, so filter_block never matches
                // or indexes the input that spends it. A tx mixing such a
                // pre-window input with an in-window output to us then shows only
                // the output, so its net looks positive and — because the Kotlin
                // side classifies direction by net sign — a send can render as a
                // receive. The spent cell's lock is genuinely unknowable from
                // local data, so no computation here recovers it. The remedy is
                // sync COVERAGE: sync from at/before the wallet's first funding
                // block (the Custom height option) so no cell is ever pre-window
                // and every amount is correct by construction. See
                // docs/SYNC_COVERAGE_AND_AMOUNTS.md.
                //
                // The malformed-data arm reports 0 (behavior preserved); both
                // arms log so anything unexpected is diagnosable in logcat.
                let prev_tx_bytes = match swc
                    .storage()
                    .get(Key::TxHash(&out_point.tx_hash()).into_vec())
                {
                    Ok(Some(bytes)) => bytes,
                    Ok(None) => {
                        warn!(
                            "get_transactions: indexed input references prev tx {:#x} \
                             not in storage (unexpected: DB corruption or mid-read reorg, since \
                             filter_block only indexes inputs whose prev tx it stored); \
                             input {}:{} of tx {:#x} dropped",
                            prev_hash, prev_index, io_index, cur_hash
                        );
                        return None;
                    }
                    Err(e) => {
                        error!(
                            "get_transactions: storage error resolving input capacity \
                             for tx {:#x}: {}",
                            cur_hash, e
                        );
                        return None;
                    }
                };
                prev_tx_bytes
                    .get(12..) // Skip block number (8) and tx index (4) in Value::Transaction
                    .and_then(|data| {
                        let prev_tx = packed::Transaction::from_slice(data).ok()?;
                        prev_tx.raw().outputs().get(prev_index as usize)
                    })
                    .map(|output: packed::CellOutput| {
                        Unpack::<core::Capacity>::unpack(&output.capacity()).as_u64()
                    })
                    .unwrap_or_else(|| {
                        warn!(
                            "get_transactions: malformed prev tx {:#x} for input {}:{} \
                             of tx {:#x}; capacity reported as 0",
                            prev_hash, prev_index, io_index, cur_hash
                        );
                        0
                    })
            } else {
                // For output, read capacity directly from the current transaction.
                let cur_hash: H256 = tx_hash.unpack();
                tx.raw()
                    .outputs()
                    .get(io_index as usize)
                    .map(|output: packed::CellOutput| {
                        Unpack::<core::Capacity>::unpack(&output.capacity()).as_u64()
                    })
                    .unwrap_or_else(|| {
                        warn!(
                            "get_transactions: output io_index {} out of range for tx {:#x}; \
                             capacity reported as 0",
                            io_index, cur_hash
                        );
                        0
                    })
            })
        })();
        let Some(io_capacity) = io_capacity else {
            return Ok(Step::Continue);
        };

        last_key = key.to_vec();
        txs.push(Tx::Ungrouped(TxWithCell {
            transaction: tx.into_view().into(),
            block_number: block_number.into(),
            tx_index: tx_index.into(),
            io_index: io_index.into(),
            io_type,
            io_capacity: io_capacity.into(),
        }));
        Ok(if txs.len() >= limit { Step::Stop } else { Step::Continue })
    })?;

    let result = Pagination {
        objects: txs,
        last_cursor: JsonBytes::from_vec(last_key),
    };

    to_json(&result)
}

/// Total capacity of the cells matching a search key, as a JSON `CellsCapacity`.
pub fn get_cells_capacity(search_key_str: &str) -> Result<String, BridgeError> {
    ensure_running()?;

    let search_key = parse_search_key(search_key_str)?;

    let swc = STORAGE_WITH_DATA.get().ok_or_else(|| {
        error!("Storage not initialized");
        BridgeError::Storage("storage not initialized".to_owned())
    })?;

    let peers = PEERS.get().ok_or_else(|| BridgeError::Storage("cells unavailable".into()))?;

    // Build prefix based on script type
    let prefix = search_prefix(
        &search_key,
        KeyPrefix::CellLockScript,
        KeyPrefix::CellTypeScript,
    );
    // N1: the capacity is complete only to the settled height, which can trail
    // the tip by up to SCOPED_FILTER_LAG blocks. Report that height.
    let mut settled = 0u64;
    let _matched = super::cell_read::acquire(peers.matched_blocks(), peers.recovery(), |chain| {
        settled = super::history::cells_ready(swc.storage(), &prefix, chain)?;
        Ok(())
    })?;

    // Iterate over cells and sum capacity
    let mode = IteratorMode::From(prefix.as_ref(), Direction::Forward);
    let items = swc
        .storage()
        .iterator_collect(mode, |(key, _)| key.starts_with(&prefix));

    // Same split as `get_cells`: skip an undecodable row, fail on a corrupt
    // key or stored value. `saturating_add` replaces the `sum()` that would
    // have panicked in a debug build on an overflow the chain cannot produce.
    let mut capacity: u64 = 0;
    for (key, value) in items {
        let output_index = decode_cell_output_index(&key)
            .ok_or_else(|| corrupt_key("get_cells_capacity", key.len()))?;

        let Ok(tx_hash) = packed::Byte32::from_slice(&value) else {
            continue;
        };
        let Ok(Some(tx_data)) = swc.storage().get(Key::TxHash(&tx_hash).into_vec()) else {
            continue;
        };
        let tx_body = stored_tx_body(&tx_data)
            .ok_or_else(|| corrupt_tx_value("get_cells_capacity", tx_data.len()))?;
        let Ok(tx) = packed::Transaction::from_slice(tx_body) else {
            continue;
        };
        let Some(output) = tx.raw().outputs().get(output_index as usize) else {
            continue;
        };

        capacity =
            capacity.saturating_add(Unpack::<core::Capacity>::unpack(&output.capacity()).as_u64());
    }

    // Get tip header for block info
    let tip_header = swc.storage().get_tip_header();
    let tip_view = tip_header.into_view();

    // block_number is the settled height (never above the tip); block_hash
    // stays the tip's, as before.
    let result = CellsCapacity {
        capacity: capacity.into(),
        block_hash: tip_view.hash().unpack(),
        block_number: settled.min(tip_view.number()).into(),
    };

    to_json(&result)
}

/// Verify a transaction and add it to the pending pool.
///
/// Returns the transaction hash as a JSON string on success. Failures carry
/// the real reason (malformed JSON, verification failure, uninitialized
/// globals) so callers can surface it instead of a generic network message.
pub fn send_transaction(tx_str: &str) -> Result<String, BridgeError> {
    ensure_running()?;

    let tx: Transaction = serde_json::from_str(tx_str).map_err(|e| {
        error!("Failed to parse transaction JSON: {}", e);
        BridgeError::Internal(format!("malformed transaction: {}", e))
    })?;

    let swc = STORAGE_WITH_DATA.get().ok_or_else(|| {
        error!("Storage not initialized");
        BridgeError::Storage("light client not ready (storage not initialized)".to_owned())
    })?;

    // Consensus and storage are published together at the tail of
    // `lifecycle::init`, so reaching this with storage present means the client
    // is not actually initialized rather than that sending failed.
    let consensus = CONSENSUS.get().map(Arc::clone).ok_or_else(|| {
        error!("Consensus not initialized");
        BridgeError::NotInitialized
    })?;

    // Convert to packed transaction and view
    let packed_tx: packed::Transaction = tx.into();
    let tx_view = packed_tx.into_view();

    // Verify the transaction
    let last_state = swc.storage().get_last_state().1.into_view();
    let cycles = verify_tx(tx_view.clone(), swc, consensus, &last_state).map_err(|e| {
        // Return the real reason (e.g. Unknown(OutPoint) for an
        // unresolvable input, Dead, capacity, or a script error) so the
        // caller can show it instead of a misleading network message.
        error!("Transaction verification failed: {:?}", e);
        BridgeError::Internal(format!("verification failed: {:?}", e))
    })?;

    // Add to pending transactions. Recover from poisoning rather than
    // double-panic on a lock that was poisoned by a prior panic — a
    // re-panic across the FFI boundary is undefined behavior.
    let mut pending_write = match swc.pending_txs().write() {
        Ok(g) => g,
        Err(poisoned) => {
            error!("pending_txs write lock poisoned; recovering: {:?}", poisoned);
            poisoned.into_inner()
        }
    };
    pending_write.push(tx_view.clone(), cycles);
    drop(pending_write);

    debug!("Transaction added to pending pool: {}", tx_view.hash());

    // Return the transaction hash
    let tx_hash: H256 = tx_view.hash().unpack();
    to_json(&tx_hash)
}

/// Transaction and its status, as a JSON `TransactionWithStatus`.
///
/// Reports `Unknown` (rather than failing) for a hash that is neither stored
/// nor pending.
pub fn get_transaction(hash_str: &str) -> Result<String, BridgeError> {
    ensure_running()?;

    // Strip 0x prefix if present — callers often pass "0xabc..." but
    // H256::from_str expects no prefix
    let byte32 = parse_byte32("get_transaction", hash_str)?;

    let swc = STORAGE_WITH_DATA.get().ok_or_else(|| {
        error!("get_transaction: storage not initialized");
        BridgeError::Storage("storage not initialized".to_owned())
    })?;

    // Recover from poisoning rather than double-panic across the FFI boundary.
    let pending_read = match swc.pending_txs().read() {
        Ok(g) => g,
        Err(poisoned) => {
            error!("get_transaction: pending_txs read lock poisoned; recovering");
            poisoned.into_inner()
        }
    };

    let result = if let Some((transaction, header)) =
        swc.storage().get_transaction_with_header(&byte32)
    {
        debug!("get_transaction: found committed tx {}", hash_str);
        TransactionWithStatus {
            transaction: Some(transaction.into_view().into()),
            cycles: None,
            tx_status: TxStatus {
                block_hash: Some(header.into_view().hash().unpack()),
                status: Status::Committed,
            },
        }
    } else if let Some((transaction, cycles, _)) = pending_read.get(&byte32) {
        debug!("get_transaction: found pending tx {}", hash_str);
        TransactionWithStatus {
            transaction: Some(transaction.into_view().into()),
            cycles: Some(cycles.into()),
            tx_status: TxStatus {
                block_hash: None,
                status: Status::Pending,
            },
        }
    } else {
        warn!(
            "get_transaction: tx not found in storage or pending: {}",
            hash_str
        );
        TransactionWithStatus {
            transaction: None,
            cycles: None,
            tx_status: TxStatus {
                block_hash: None,
                status: Status::Unknown,
            },
        }
    };

    to_json(&result)
}

/// Fetch status for a transaction, as a JSON `FetchStatus<TransactionWithStatus>`.
///
/// Returns the transaction when it is stored or pending, otherwise reports
/// (and, on the first call, queues) the fetch.
pub fn fetch_transaction(hash_str: &str) -> Result<String, BridgeError> {
    ensure_running()?;

    let byte32 = parse_byte32("fetch_transaction", hash_str)?;
    let tx_hash: H256 = byte32.unpack();

    let swc = STORAGE_WITH_DATA.get().ok_or_else(|| {
        error!("fetch_transaction: storage not initialized");
        BridgeError::Storage("storage not initialized".to_owned())
    })?;

    // 1. Check if tx is already in local storage (committed)
    if let Some((transaction, header)) = swc.storage().get_transaction_with_header(&byte32) {
        debug!("fetch_transaction: tx {} already in storage", hash_str);
        let tws = TransactionWithStatus {
            transaction: Some(transaction.into_view().into()),
            cycles: None,
            tx_status: TxStatus {
                block_hash: Some(header.into_view().hash().unpack()),
                status: Status::Committed,
            },
        };
        let fetch_status: FetchStatus<TransactionWithStatus> = FetchStatus::Fetched { data: tws };
        return to_json(&fetch_status);
    }

    // 2. Check if tx is in pending pool. Recover from poisoning to avoid
    // double-panic across the FFI boundary.
    let pending_read = match swc.pending_txs().read() {
        Ok(g) => g,
        Err(poisoned) => {
            error!("fetch_transaction: pending_txs read lock poisoned; recovering");
            poisoned.into_inner()
        }
    };
    if let Some((transaction, cycles, _)) = pending_read.get(&byte32) {
        debug!("fetch_transaction: tx {} is pending", hash_str);
        let tws = TransactionWithStatus {
            transaction: Some(transaction.into_view().into()),
            cycles: Some(cycles.into()),
            tx_status: TxStatus {
                block_hash: None,
                status: Status::Pending,
            },
        };
        let fetch_status: FetchStatus<TransactionWithStatus> = FetchStatus::Fetched { data: tws };
        return to_json(&fetch_status);
    }

    // 3. Check fetch queue status or add to fetch queue
    // Verify network controller is available before queuing fetches
    let _net_controller = NET_CONTROL.get().ok_or_else(|| {
        error!("fetch_transaction: network controller not initialized");
        BridgeError::Network("network controller not initialized".to_owned())
    })?;

    let now = unix_time_as_millis();
    let fetch_status: FetchStatus<TransactionWithStatus> =
        if let Some((added_ts, first_sent, missing)) = swc.get_tx_fetch_info(&tx_hash) {
            if missing {
                // Previously missing — re-add to fetch queue for retry.
                // Return NotFound (not Added) to mirror WASM/RPC behavior (rpc.rs:876-879):
                // the caller learns the tx was not found on the previous attempt.
                // On subsequent polls the status will progress to Added → Fetching → Fetched.
                debug!(
                    "fetch_transaction: tx {} was missing, re-adding to fetch queue",
                    hash_str
                );
                swc.add_fetch_tx(tx_hash, now);
                FetchStatus::NotFound
            } else if first_sent > 0 {
                debug!("fetch_transaction: tx {} is being fetched", hash_str);
                FetchStatus::Fetching {
                    first_sent: first_sent.into(),
                }
            } else {
                debug!("fetch_transaction: tx {} is queued for fetch", hash_str);
                FetchStatus::Added {
                    timestamp: added_ts.into(),
                }
            }
        } else {
            // Not in fetch queue — add it
            debug!("fetch_transaction: adding tx {} to fetch queue", hash_str);
            swc.add_fetch_tx(tx_hash, now);
            FetchStatus::Added {
                timestamp: now.into(),
            }
        };

    to_json(&fetch_status)
}

/// Estimate the cycles a transaction consumes.
///
/// Not implemented yet; always reports failure (the Android bridge has
/// returned null here since the JNI bridge was written).
pub fn estimate_cycles(_tx_str: &str) -> Result<String, BridgeError> {
    warn!("estimate_cycles not yet implemented");
    Err(BridgeError::Internal(
        "estimate_cycles is not implemented".to_owned(),
    ))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::protocols::Peers;
    use ckb_types::packed::Byte32;
    use std::cell::Cell;

    const REGISTRATION: &str = r#"{"script":{"code_hash":"0x9bd7e06f3ecf4be0f2fcd2188b23f1b9fcc88e5d4b65a8637b17723bbda3cce8","hash_type":"type","args":"0x50878ce52a68feb47237c29574d82288f58b5d21"},"script_type":"lock","block_number":"0x10""#;

    #[test]
    fn registration_json_rescan_is_optional_and_unknown_fields_are_ignored() {
        let parse = |extra: &str| {
            let json = format!("[{REGISTRATION}{extra}}}]");
            serde_json::from_str::<Vec<Registration>>(&json).unwrap()
        };
        assert!(!parse("")[0].rescan);
        assert!(!parse(r#","rescan":false"#)[0].rescan);
        assert!(parse(r#","rescan":true"#)[0].rescan);
        let both = parse(r#","rescan":true,"history_recovery":true,"future_field":1"#);
        assert!(both[0].rescan && both[0].history_recovery);
        assert_eq!(u64::from(both[0].status.block_number), 0x10);
        assert!(!parse(r#","future_field":"x""#)[0].rescan);
    }

    fn test_peers() -> Arc<Peers> {
        Arc::new(Peers::new(4, 2000, (0, Byte32::zero()), 0))
    }

    /// The regression this guards against (#555): the storage write used to
    /// run before the `PEERS` lookup, so a failed lookup reported `Err`
    /// although the new script set had already landed in storage. If
    /// `get_peers` fails, `update_storage` must never run.
    #[test]
    fn peers_lookup_failure_leaves_storage_untouched() {
        let storage_written = Cell::new(false);

        let result = set_scripts_ordered(
            || Err(BridgeError::Network("peers not initialized".to_owned())),
            || storage_written.set(true),
        );

        assert!(
            matches!(result, Err(BridgeError::Network(_))),
            "expected Network error, got {result:?}"
        );
        assert!(
            !storage_written.get(),
            "storage must not be written when the peers lookup fails"
        );
    }

    #[test]
    fn registration_storage_write_excludes_old_filter_work() {
        let peers = test_peers();
        set_scripts_ordered(|| Ok(Arc::clone(&peers)), || {
            assert!(peers.matched_blocks().try_write().is_err(), "registration must exclude in-flight old filter work");
        }).unwrap();
    }

    /// Happy path: once the peers lookup succeeds, storage is written and the
    /// matched blocks for the old script set are cleared.
    #[test]
    fn peers_lookup_success_writes_storage_and_clears_matched_blocks() {
        let peers = test_peers();
        peers
            .matched_blocks()
            .blocking_write()
            .insert(H256::default(), (true, None));
        let storage_written = Cell::new(false);

        let result = set_scripts_ordered(
            || Ok(Arc::clone(&peers)),
            || storage_written.set(true),
        );

        assert!(result.is_ok(), "expected Ok, got {result:?}");
        assert!(
            storage_written.get(),
            "storage must be written once the peers lookup succeeds"
        );
        assert!(
            peers.matched_blocks().blocking_read().is_empty(),
            "matched blocks must be cleared on the happy path"
        );
    }
    /// The previous paging: read every remaining row, then skip one for a cursor.
    fn old_walk(
        storage: &Storage,
        prefix: &[u8],
        direction: Direction,
        cursor: Option<&[u8]>,
        limit: usize,
    ) -> Vec<Vec<u8>> {
        let (from, skip) = match cursor {
            Some(cursor) => (cursor.to_vec(), 1),
            None if matches!(direction, Direction::Forward) => (prefix.to_vec(), 0),
            None => ([prefix, &[0xffu8; 100][..]].concat(), 0),
        };
        storage
            .iterator_collect(IteratorMode::From(&from, direction), |(k, _)| {
                k.starts_with(prefix)
            })
            .into_iter()
            .skip(skip)
            .take(limit)
            .map(|(k, _)| k)
            .collect()
    }

    /// The new paging through `scan_page` with a visitor that keeps every row.
    fn new_walk(
        storage: &Storage,
        prefix: &[u8],
        direction: Direction,
        cursor: Option<&[u8]>,
        limit: usize,
    ) -> Vec<Vec<u8>> {
        let (from, exclusive) = match cursor {
            Some(cursor) => (cursor.to_vec(), true),
            None if matches!(direction, Direction::Forward) => (prefix.to_vec(), false),
            None => ([prefix, &[0xffu8; 100][..]].concat(), false),
        };
        let mut keys = Vec::new();
        scan_page(storage, prefix, direction, from, exclusive, limit, |key, _| {
            if keys.len() >= limit {
                return Ok(Step::Stop);
            }
            keys.push(key);
            Ok(Step::Continue)
        })
        .unwrap();
        keys
    }

    fn big_store(dir: &tempfile::TempDir) -> Storage {
        let storage = Storage::new(dir.path().join("paging.db"));
        let mut batch = storage::StorageBackend::batch(&storage);
        for i in 0u32..10_000 {
            let mut key = vec![0x20, 0xAA];
            key.extend_from_slice(&i.to_be_bytes());
            storage::BatchWriter::put(&mut batch, &key, &[1u8]);
        }
        // Neighbours that must never appear in the walk.
        storage::BatchWriter::put(&mut batch, &[0x20, 0xA9, 0xff], &[1u8]);
        storage::BatchWriter::put(&mut batch, &[0x20, 0xAB, 0x00], &[1u8]);
        storage::BatchWriter::commit(batch).unwrap();
        storage
    }

    #[test]
    fn paged_walk_matches_the_full_scan_on_a_large_store() {
        let dir = tempfile::tempdir().unwrap();
        let storage = big_store(&dir);
        let prefix = [0x20u8, 0xAA];
        for direction in [Direction::Forward, Direction::Reverse] {
            for limit in [37usize, 100, 4096] {
                let mut old_cursor: Option<Vec<u8>> = None;
                let mut new_cursor: Option<Vec<u8>> = None;
                let mut total = 0;
                loop {
                    let old = old_walk(&storage, &prefix, direction, old_cursor.as_deref(), limit);
                    let new = new_walk(&storage, &prefix, direction, new_cursor.as_deref(), limit);
                    assert_eq!(old, new, "page differs ({direction:?}, limit {limit})");
                    total += new.len();
                    if new.is_empty() {
                        break;
                    }
                    old_cursor = old.last().cloned();
                    new_cursor = new.last().cloned();
                }
                assert_eq!(total, 10_000);
            }
        }
    }

    #[test]
    fn paged_walk_matches_with_rows_deleted_between_pages() {
        for direction in [Direction::Forward, Direction::Reverse] {
            let dir = tempfile::tempdir().unwrap();
            let storage = big_store(&dir);
            let prefix = [0x20u8, 0xAA];
            let mut cursor: Option<Vec<u8>> = None;
            let mut seen = Vec::new();
            let mut page = 0;
            loop {
                let rows = new_walk(&storage, &prefix, direction, cursor.as_deref(), 100);
                if rows.is_empty() {
                    break;
                }
                seen.extend(rows.iter().cloned());
                let last = rows.last().unwrap().clone();
                // Delete the cursor row itself (the F4 case) on some pages and
                // a few rows ahead of it on others.
                let mut batch = storage::StorageBackend::batch(&storage);
                storage::BatchWriter::delete(&mut batch, &last);
                if page % 2 == 1 {
                    let n = u32::from_be_bytes(last[2..6].try_into().unwrap());
                    let ahead = match direction {
                        Direction::Forward => n + 3,
                        Direction::Reverse => n.saturating_sub(3),
                    };
                    let mut key = vec![0x20, 0xAA];
                    key.extend_from_slice(&ahead.to_be_bytes());
                    storage::BatchWriter::delete(&mut batch, &key);
                }
                storage::BatchWriter::commit(batch).unwrap();
                cursor = Some(last);
                page += 1;
            }
            // Every row that was never deleted must have been seen exactly once.
            let mut expected: Vec<Vec<u8>> = (0u32..10_000)
                .map(|i| [&[0x20u8, 0xAA][..], &i.to_be_bytes()].concat())
                .collect();
            if matches!(direction, Direction::Reverse) {
                expected.reverse();
            }
            let seen_set: std::collections::HashSet<_> = seen.iter().cloned().collect();
            assert_eq!(seen_set.len(), seen.len(), "a row was returned twice");
            let remaining: Vec<Vec<u8>> = storage
                .iterator_collect(IteratorMode::From(&prefix, Direction::Forward), |(k, _)| {
                    k.starts_with(&prefix)
                })
                .into_iter()
                .map(|(k, _)| k)
                .collect();
            for key in &remaining {
                // Rows deleted ahead of the cursor were never visited; every
                // surviving row must have been.
                assert!(seen_set.contains(key), "live row skipped: {key:?}");
            }
            let _ = expected;
        }
    }

    #[test]
    fn deleted_cursor_row_does_not_skip_the_next_live_row() {
        let dir = tempfile::tempdir().unwrap();
        let storage = big_store(&dir);
        let prefix = [0x20u8, 0xAA];
        let first = new_walk(&storage, &prefix, Direction::Forward, None, 3);
        let cursor = first.last().unwrap().clone();
        let mut batch = storage::StorageBackend::batch(&storage);
        storage::BatchWriter::delete(&mut batch, &cursor);
        storage::BatchWriter::commit(batch).unwrap();
        let next = new_walk(&storage, &prefix, Direction::Forward, Some(&cursor), 1);
        assert_eq!(next[0], [&prefix[..], &3u32.to_be_bytes()].concat());
    }

    #[test]
    fn skipped_rows_do_not_shrink_a_page() {
        let dir = tempfile::tempdir().unwrap();
        let storage = big_store(&dir);
        let prefix = [0x20u8, 0xAA];
        let mut kept = Vec::new();
        // Skip every row whose index is not a multiple of 5: pages still fill.
        scan_page(&storage, &prefix, Direction::Forward, prefix.to_vec(), false, 10, |key, _| {
            if kept.len() >= 10 {
                return Ok(Step::Stop);
            }
            let n = u32::from_be_bytes(key[2..6].try_into().unwrap());
            if n % 5 == 0 {
                kept.push(n);
            }
            Ok(Step::Continue)
        })
        .unwrap();
        assert_eq!(kept, (0..10).map(|i| i * 5).collect::<Vec<_>>());
    }

    #[test]
    fn paged_walk_reads_o_page_rows() {
        let dir = tempfile::tempdir().unwrap();
        let storage = big_store(&dir);
        let prefix = [0x20u8, 0xAA];
        let mut seen = 0usize;
        let (rows, more, _) = storage.iterator_page(&prefix, Direction::Forward, false, 100, |_| {
            seen += 1;
            true
        });
        assert_eq!((rows.len(), more, seen), (100, true, 100));
    }

    #[test]
    fn repair_pending_is_true_until_the_script_marker_exists() {
        use crate::storage::consumed_repair::repair_pending;
        use crate::storage::StorageBackend;
        let (storage, _dir) = crate::tests::utils::new_storage("repair_pending");
        let script = ckb_types::packed::Script::new_builder()
            .args(vec![7u8].pack())
            .build();
        let raw = script.as_slice();
        assert!(repair_pending(&storage, raw, &storage::ScriptType::Lock));
        let key = [
            Key::Meta("CONSUMED_REPAIR_SCRIPT_V1").into_vec(),
            [raw, &[0u8]].concat(),
        ]
        .concat();
        StorageBackend::put(&storage, key, vec![1]).unwrap();
        assert!(!repair_pending(&storage, raw, &storage::ScriptType::Lock));
        // The marker is per script type.
        assert!(repair_pending(&storage, raw, &storage::ScriptType::Type));
    }

    // ---- adversarial paging tests ----
    fn r655_old_page(
        storage: &Storage,
        prefix: &[u8],
        direction: Direction,
        cursor: Option<&[u8]>,
        limit: usize,
        keep: &dyn Fn(&[u8]) -> bool,
    ) -> (Vec<Vec<u8>>, Vec<u8>) {
        let (from, skip) = match cursor {
            Some(c) => (c.to_vec(), 1),
            None if matches!(direction, Direction::Forward) => (prefix.to_vec(), 0),
            None => ([prefix, &[0xffu8; 100][..]].concat(), 0),
        };
        let items = storage.iterator_collect(IteratorMode::From(&from, direction), |(k, _)| {
            k.starts_with(prefix)
        });
        let mut out = Vec::new();
        let mut last = Vec::new();
        for (k, _) in items.into_iter().skip(skip) {
            if out.len() >= limit {
                break;
            }
            if !keep(&k) {
                continue;
            }
            last = k.clone();
            out.push(k);
        }
        (out, last)
    }

    fn r655_new_page(
        storage: &Storage,
        prefix: &[u8],
        direction: Direction,
        cursor: Option<&[u8]>,
        limit: usize,
        keep: &dyn Fn(&[u8]) -> bool,
    ) -> (Vec<Vec<u8>>, Vec<u8>) {
        let (from, exclusive) = match cursor {
            Some(c) => (c.to_vec(), true),
            None if matches!(direction, Direction::Forward) => (prefix.to_vec(), false),
            None => ([prefix, &[0xffu8; 100][..]].concat(), false),
        };
        let mut out = Vec::new();
        let mut last = Vec::new();
        scan_page(storage, prefix, direction, from, exclusive, limit, |k, _| {
            if out.len() >= limit {
                return Ok(Step::Stop);
            }
            if !keep(&k) {
                return Ok(Step::Continue);
            }
            last = k.clone();
            out.push(k);
            Ok(Step::Continue)
        })
        .unwrap();
        (out, last)
    }

    /// Kotlin-style driver: stop on a short page or an empty cursor.
    fn r655_drive(
        page: &dyn Fn(Option<&[u8]>) -> (Vec<Vec<u8>>, Vec<u8>),
        limit: usize,
    ) -> Vec<Vec<u8>> {
        let mut all = Vec::new();
        let mut cursor: Option<Vec<u8>> = None;
        for _ in 0..100_000 {
            let (rows, last) = page(cursor.as_deref());
            let n = rows.len();
            all.extend(rows);
            if n == 0 || n < limit || last.is_empty() {
                break;
            }
            cursor = Some(last);
        }
        all
    }

    fn r655_n(k: &[u8]) -> u32 {
        u32::from_be_bytes(k[2..6].try_into().unwrap())
    }

    #[test]
    fn r655_differential_with_skipped_rows_both_orders_many_limits() {
        let dir = tempfile::tempdir().unwrap();
        let storage = big_store(&dir);
        let prefix = [0x20u8, 0xAA];
        let patterns: Vec<(&str, Box<dyn Fn(&[u8]) -> bool>)> = vec![
            ("all", Box::new(|_k: &[u8]| true)),
            ("mod3", Box::new(|k: &[u8]| r655_n(k) % 3 != 0)),
            (
                "runs",
                Box::new(|k: &[u8]| {
                    let n = r655_n(k);
                    !(1000..1700).contains(&n) && !(9950..10000).contains(&n) && n >= 25
                }),
            ),
            ("sparse", Box::new(|k: &[u8]| r655_n(k) % 997 == 0)),
            ("none", Box::new(|_k: &[u8]| false)),
        ];
        for (label, keep) in &patterns {
            for direction in [Direction::Forward, Direction::Reverse] {
                for limit in [0usize, 1, 2, 7, 100, 101, 9_999, 10_000, 20_000] {
                    let mut c_old: Option<Vec<u8>> = None;
                    let mut c_new: Option<Vec<u8>> = None;
                    for _ in 0..200 {
                        let o = r655_old_page(&storage, &prefix, direction, c_old.as_deref(), limit, keep.as_ref());
                        let n = r655_new_page(&storage, &prefix, direction, c_new.as_deref(), limit, keep.as_ref());
                        assert_eq!(o, n, "{label} {direction:?} limit {limit}");
                        if n.0.is_empty() || n.1.is_empty() {
                            break;
                        }
                        c_old = Some(o.1);
                        c_new = Some(n.1);
                    }
                    if limit == 0 {
                        continue;
                    }
                    let all_new = r655_drive(
                        &|c| r655_new_page(&storage, &prefix, direction, c, limit, keep.as_ref()),
                        limit,
                    );
                    let mut expected: Vec<Vec<u8>> = (0u32..10_000)
                        .map(|i| [&prefix[..], &i.to_be_bytes()].concat())
                        .filter(|k| keep(k))
                        .collect();
                    if matches!(direction, Direction::Reverse) {
                        expected.reverse();
                    }
                    assert_eq!(all_new, expected, "full walk {label} {direction:?} limit {limit}");
                }
            }
        }
    }

    #[test]
    fn r655_deletes_between_pages_never_skip_or_duplicate() {
        use rand::{Rng, SeedableRng};
        for seed in 0u64..6 {
            for direction in [Direction::Forward, Direction::Reverse] {
                let mut rng = rand::rngs::StdRng::seed_from_u64(seed);
                let dir = tempfile::tempdir().unwrap();
                let storage = big_store(&dir);
                let prefix = [0x20u8, 0xAA];
                let keep = |k: &[u8]| r655_n(k) % 4 != 1;
                let limit = 50;
                let mut cursor: Option<Vec<u8>> = None;
                let mut seen: Vec<Vec<u8>> = Vec::new();
                let mut deleted: std::collections::HashSet<Vec<u8>> = Default::default();
                loop {
                    let (rows, last) =
                        r655_new_page(&storage, &prefix, direction, cursor.as_deref(), limit, &keep);
                    seen.extend(rows.iter().cloned());
                    if rows.len() < limit || last.is_empty() {
                        break;
                    }
                    let mut dels: Vec<Vec<u8>> = vec![last.clone()];
                    let n = r655_n(&last);
                    for d in 1..4u32 {
                        let m = match direction {
                            Direction::Forward => n.saturating_add(d),
                            Direction::Reverse => n.saturating_sub(d),
                        };
                        if m < 10_000 && rng.gen_bool(0.5) {
                            dels.push([&prefix[..], &m.to_be_bytes()].concat());
                        }
                    }
                    for _ in 0..3 {
                        let m: u32 = rng.gen_range(0..10_000);
                        dels.push([&prefix[..], &m.to_be_bytes()].concat());
                    }
                    let mut batch = storage::StorageBackend::batch(&storage);
                    for k in &dels {
                        storage::BatchWriter::delete(&mut batch, k);
                        deleted.insert(k.clone());
                    }
                    storage::BatchWriter::commit(batch).unwrap();
                    cursor = Some(last);
                }
                let set: std::collections::HashSet<_> = seen.iter().cloned().collect();
                assert_eq!(set.len(), seen.len(), "duplicate row seed {seed} {direction:?}");
                for w in seen.windows(2) {
                    match direction {
                        Direction::Forward => assert!(w[0] < w[1]),
                        Direction::Reverse => assert!(w[0] > w[1]),
                    }
                }
                for i in 0u32..10_000 {
                    let k = [&prefix[..], &i.to_be_bytes()].concat();
                    if keep(&k) && !deleted.contains(&k) {
                        assert!(set.contains(&k), "live kept row {i} skipped seed {seed} {direction:?}");
                    }
                }
            }
        }
    }

    #[test]
    fn r655_full_page_reads_no_extra_chunk() {
        let dir = tempfile::tempdir().unwrap();
        let storage = big_store(&dir);
        let prefix = [0x20u8, 0xAA];
        let mut visited = 0usize;
        scan_page(&storage, &prefix, Direction::Forward, prefix.to_vec(), false, 100, |_, _| {
            visited += 1;
            Ok(if visited >= 100 { Step::Stop } else { Step::Continue })
        })
        .unwrap();
        assert_eq!(visited, 100);
    }

    #[test]
    fn r655_undecodable_row_does_not_truncate_the_walk() {
        let dir = tempfile::tempdir().unwrap();
        let storage = big_store(&dir);
        let prefix = [0x20u8, 0xAA];
        {
            let conn = storage.conn.lock().unwrap();
            let k = [&prefix[..], &50u32.to_be_bytes()].concat();
            conn.execute("UPDATE kv SET value = 'text' WHERE key = ?1", rusqlite::params![k])
                .unwrap();
        }
        let keep = |_: &[u8]| true;
        let old = r655_drive(
            &|c| r655_old_page(&storage, &prefix, Direction::Forward, c, 100, &keep),
            100,
        );
        let new = r655_drive(
            &|c| r655_new_page(&storage, &prefix, Direction::Forward, c, 100, &keep),
            100,
        );
        println!("r655: old walk {} rows, new walk {} rows", old.len(), new.len());
        assert_eq!(old.len(), new.len(), "paged walk truncated by one undecodable row");
    }

    #[test]
    fn r655_from_key_for_cursor_forms() {
        let prefix = [0x20u8, 0xAA];
        let (k, excl) = from_key_for(&prefix, Direction::Reverse, "0x");
        assert!(k.is_empty() && excl);
        let (k, excl) = from_key_for(&prefix, Direction::Forward, "0x20aa00000001");
        assert_eq!(k, vec![0x20, 0xAA, 0, 0, 0, 1]);
        assert!(excl);
        let (k, excl) = from_key_for(&prefix, Direction::Forward, "garbage");
        assert_eq!(k, prefix.to_vec());
        assert!(!excl);
    }
}
