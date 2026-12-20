//! `get_sync_state`: the per-script sync record (`SYNC_V1`) next to what the
//! older keys say, through the existing `call_rpc` passthrough.
//!
//! Request (the `call_rpc` method string):
//! - `get_sync_state`: every registered script.
//! - `{"method":"get_sync_state","params":[script]}` or
//!   `{"method":"get_sync_state","params":[script,"type"]}`: one script, by the
//!   same Script JSON `get_scripts` returns; the kind defaults to `"lock"`.
//!
//! Result: `{ "scripts": [...], "divergences": { kind: count } }`.
//! - `scripts`: one object per script:
//!   `{ script, script_type, floor, synced_to, tip, ready_for_send, legacy_cursor, legacy_floor }`.
//!   Block numbers are hex strings, as in `get_scripts`. `floor`/`synced_to`
//!   are null when the script has no record (unseeded, or never registered).
//! - `divergences`: per-process counts of `data_removed`, `rewind_kept`, `stale_rebuilt` and
//!   `registration_gap` (see `storage::sync_record`), as plain integers.
//!
//! A record is reported only while its anchor matches the old keys read in
//! the same hold (`SyncRecord::proven_by`: cursor, registration and epoch for
//! a registered script, the epoch for one that is not). Otherwise `floor` and
//! `synced_to` are null, as for no record; `ready_for_send` does not depend on
//! the record. The RPC never writes.
//!
//! Consistency: the script list, the tip, each record, the old keys and
//! `ready_for_send` are read under one hold of the store's connection lock
//! (`history::cells_ready_in` runs on the held connection). Every batch
//! commit takes that lock for its whole transaction, so no commit lands
//! between these reads and they describe one state of the store. When the
//! node is running, that hold is also taken under the matched-work read guard
//! and the chain snapshot (see `cell_read::acquire`).
use super::error::BridgeError;
use crate::protocols::{light_client::recovery::ChainSnapshot, Peers};
use crate::service::ScriptType;
use crate::storage::{
    self,
    sync_record::{divergence_counts, Anchor, SyncRecord, SYNC_RECORD},
    Key, KeyPrefix, Storage,
};
use ckb_jsonrpc_types::{Script as JsonScript, Uint64};
use ckb_types::{packed, prelude::*};
use rusqlite::{Connection, OptionalExtension};
use serde_json::{json, Value};
use std::sync::Arc;

/// Parse the optional params of `get_sync_state`: `[script]` or `[script, kind]`.
pub(crate) fn parse_params(
    params: Option<&Value>,
) -> Result<Option<(packed::Script, storage::ScriptType)>, String> {
    let Some(params) = params.filter(|p| !p.is_null()) else {
        return Ok(None);
    };
    let list = params.as_array().ok_or("params must be an array")?;
    let Some(script) = list.first() else {
        return Ok(None);
    };
    let script: JsonScript =
        serde_json::from_value(script.clone()).map_err(|e| format!("invalid script: {e}"))?;
    let kind = match list.get(1) {
        None => ScriptType::Lock,
        Some(kind) => {
            serde_json::from_value(kind.clone()).map_err(|e| format!("invalid script_type: {e}"))?
        }
    };
    Ok(Some((script.into(), to_storage_kind(&kind))))
}

fn to_storage_kind(kind: &ScriptType) -> storage::ScriptType {
    match kind {
        ScriptType::Lock => storage::ScriptType::Lock,
        ScriptType::Type => storage::ScriptType::Type,
    }
}

/// One script as the store described it in a single observation.
struct Observed {
    script: packed::Script,
    /// 0 lock, 1 type (the per-script key suffix byte).
    kind: u8,
    record: Option<SyncRecord>,
    legacy_cursor: Option<u64>,
    legacy_floor: Option<u64>,
}

/// The tip, every queried script (or every registered one) and each
/// script's `ready_for_send`, read under one hold of the connection lock.
/// `ready` gets the held connection and must not lock it again. An absent
/// key reads as absent; a failed read is an error, never an empty store.
fn observe(
    storage: &Storage,
    query: Option<(&packed::Script, &storage::ScriptType)>,
    ready: impl FnOnce(&Connection, &[Observed]) -> Result<Vec<Option<bool>>, String>,
) -> Result<Observation, String> {
    let conn = storage
        .conn
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner);
    let get = |key: Vec<u8>| -> Result<Option<Vec<u8>>, String> {
        conn.query_row("SELECT value FROM kv WHERE key = ?1", [key], |row| {
            row.get(0)
        })
        .optional()
        .map_err(|e| format!("sync state read failed: {e}"))
    };
    let tip = match get(Key::Meta("LAST_STATE").into_vec())? {
        None => 0,
        Some(raw) => raw
            .get(32..)
            .and_then(|header| packed::Header::from_slice(header).ok())
            .map(|header| header.raw().number().unpack())
            .ok_or("sync state read failed: unreadable tip")?,
    };
    let scripts: Vec<(packed::Script, u8)> = match query {
        Some((script, kind)) => vec![(
            script.clone(),
            match kind {
                storage::ScriptType::Lock => 0,
                storage::ScriptType::Type => 1,
            },
        )],
        None => registered(&conn)?,
    };
    let epoch = get(Key::Meta(storage::scan::SCAN_EPOCH).into_vec())?;
    let observed = scripts
        .into_iter()
        .map(|(script, kind)| {
            let suffix = [script.as_slice(), &[kind]].concat();
            let meta = |name: &str| get([Key::Meta(name).into_vec(), suffix.clone()].concat());
            let u64_at = |raw: Option<Vec<u8>>| {
                raw.and_then(|r| r.get(0..8)?.try_into().ok().map(u64::from_be_bytes))
            };
            let cursor = meta("FILTER_SCRIPTS")?;
            let registration = meta("HISTORY_REGISTRATION_V1")?;
            // A record is reported only if the old keys of this same read
            // still prove it (a stale one the open could not repair yet,
            // for example after a failed commit, reads as unknown).
            let registered = cursor.is_some();
            let committed = Anchor::from_raw(cursor.clone(), registration.clone(), epoch.clone());
            let record = meta(SYNC_RECORD)?
                .as_deref()
                .and_then(SyncRecord::decode)
                .filter(|record| record.proven_by(&committed, registered));
            Ok(Observed {
                record,
                // Temporary (sync diet step 2 compares these in the field;
                // removed with the old keys): what FILTER_SCRIPTS and
                // HISTORY_REGISTRATION_V1 say.
                legacy_cursor: u64_at(cursor),
                legacy_floor: u64_at(registration),
                script,
                kind,
            })
        })
        .collect::<Result<Vec<_>, String>>()?;
    let ready = ready(&conn, &observed)?;
    Ok((tip, observed, ready))
}

/// The tip, each script and its `ready_for_send`.
type Observation = (u64, Vec<Observed>, Vec<Option<bool>>);

/// Every registered script (FILTER_SCRIPTS), skipping keys that do not parse
/// as a script. A failed read is an error.
fn registered(conn: &Connection) -> Result<Vec<(packed::Script, u8)>, String> {
    let prefix = Key::Meta("FILTER_SCRIPTS").into_vec();
    let mut upper = prefix.clone();
    if let Some(last) = upper.last_mut() {
        *last += 1;
    }
    let failed = |e: rusqlite::Error| format!("sync state read failed: {e}");
    let mut statement = conn
        .prepare("SELECT key FROM kv WHERE key >= ?1 AND key < ?2 ORDER BY key")
        .map_err(failed)?;
    let keys = statement
        .query_map([prefix.clone(), upper], |row| row.get::<_, Vec<u8>>(0))
        .map_err(failed)?
        .collect::<Result<Vec<_>, _>>()
        .map_err(failed)?;
    Ok(keys
        .into_iter()
        .filter_map(|key| {
            let (&kind, script) = key.get(prefix.len()..)?.split_last()?;
            (kind <= 1).then_some(())?;
            Some((packed::Script::from_slice(script).ok()?, kind))
        })
        .collect())
}

fn cell_prefix(script: &packed::Script, kind: u8) -> Vec<u8> {
    [
        vec![if kind == 0 {
            KeyPrefix::CellLockScript as u8
        } else {
            KeyPrefix::CellTypeScript as u8
        }],
        storage::extract_raw_data(script),
    ]
    .concat()
}

/// The observation including the existing send rule (`history::cells_ready`,
/// SCOPED_FILTER_LAG) for each script's own cell prefix, all under one
/// acquisition of the matched-work guard and the chain snapshot and one hold
/// of the connection lock.
/// `ready_for_send` is `Some(false)` when the node is not running or a script
/// is not ready; `None` (unknown) for every script when the guards could not
/// be taken, in which case the observation is still one consistent read.
fn observe_with_readiness(
    storage: &Storage,
    peers: Option<&Arc<Peers>>,
    query: Option<(&packed::Script, &storage::ScriptType)>,
) -> Result<Observation, String> {
    let Some(peers) = peers else {
        return observe(storage, query, |_, observed| {
            Ok(vec![Some(false); observed.len()])
        });
    };
    let mut seen = None;
    let acquired = super::cell_read::acquire(peers.matched_blocks(), peers.recovery(), |chain| {
        seen = Some(observe(storage, query, |conn, observed| {
            readiness(conn, chain, observed)
        }));
        Ok(())
    });
    match (acquired, seen) {
        (Ok(_guard), Some(seen)) => seen,
        _ => observe(storage, query, |_, observed| Ok(vec![None; observed.len()])),
    }
}

/// `ready_for_send` for each script on the held connection: the registered
/// scripts are listed once for all of them. Not ready is `Some(false)`; a
/// failed store read is an error.
fn readiness(
    conn: &Connection,
    chain: &ChainSnapshot,
    observed: &[Observed],
) -> Result<Vec<Option<bool>>, String> {
    use super::history::{cells_ready_in, is_read_failure, registered_scripts};
    let failed = |error: BridgeError| error.to_string();
    // A listing that is merely not usable (over its cap) is left to each
    // check, which then reports not ready as before.
    let scripts = match registered_scripts(conn) {
        Ok(scripts) => Some(scripts),
        Err(error) if is_read_failure(&error) => return Err(failed(error)),
        Err(_) => None,
    };
    observed
        .iter()
        .map(|o| {
            match cells_ready_in(
                conn,
                &cell_prefix(&o.script, o.kind),
                chain,
                scripts.as_deref(),
            ) {
                Ok(_) => Ok(Some(true)),
                Err(error) if is_read_failure(&error) => Err(failed(error)),
                Err(_) => Ok(Some(false)),
            }
        })
        .collect()
}

fn entry(observed: Observed, tip: u64, ready: Option<bool>) -> Value {
    let hex = |n: Option<u64>| n.map(Uint64::from);
    let record = observed.record.as_ref();
    json!({
        "script": JsonScript::from(observed.script),
        "script_type": if observed.kind == 0 { ScriptType::Lock } else { ScriptType::Type },
        "floor": hex(record.map(|r| r.floor)),
        "synced_to": hex(record.map(|r| r.synced_to)),
        "tip": Uint64::from(tip),
        "ready_for_send": ready,
        "legacy_cursor": hex(observed.legacy_cursor),
        "legacy_floor": hex(observed.legacy_floor),
    })
}

/// Sync state for one script, or for every registered script. A failed
/// store read is an error, never an empty or zero state.
pub(crate) fn sync_state(
    storage: &Storage,
    peers: Option<&Arc<Peers>>,
    query: Option<(packed::Script, storage::ScriptType)>,
) -> Result<Value, String> {
    let divergences: serde_json::Map<String, Value> = divergence_counts()
        .into_iter()
        .map(|(kind, count)| (kind.name().to_owned(), json!(count)))
        .collect();
    let (tip, observed, ready) =
        observe_with_readiness(storage, peers, query.as_ref().map(|(s, k)| (s, k)))?;
    Ok(json!({
        "scripts": observed
            .into_iter()
            .zip(ready)
            .map(|(observed, ready)| entry(observed, tip, ready))
            .collect::<Vec<_>>(),
        "divergences": divergences,
    }))
}

/// Split a `call_rpc` method string into the method name and its params.
/// A plain name has no params; a JSON object carries `method` and `params`.
pub(crate) fn split_request(method: &str) -> Result<(String, Option<Value>), BridgeError> {
    let trimmed = method.trim_start();
    if !trimmed.starts_with('{') {
        return Ok((method.to_owned(), None));
    }
    let mut request: Value =
        serde_json::from_str(trimmed).map_err(|e| BridgeError::Internal(e.to_string()))?;
    let name = request
        .get("method")
        .and_then(Value::as_str)
        .ok_or_else(|| BridgeError::Internal("missing method".into()))?
        .to_owned();
    Ok((name, request.get_mut("params").map(Value::take)))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::storage::{LightClientStorage, ScriptStatus, SetScriptsCommand};

    fn script(arg: u8) -> packed::Script {
        packed::Script::new_builder().args(vec![arg].pack()).build()
    }

    #[test]
    fn get_sync_state_returns_documented_shape() {
        let (store, _dir) = crate::tests::utils::new_storage("sync-state-shape");
        store.init_genesis_block(ckb_types::core::BlockBuilder::default().build().data());
        store.update_filter_scripts(
            vec![ScriptStatus {
                script: script(1),
                script_type: storage::ScriptType::Lock,
                block_number: 10,
            }],
            SetScriptsCommand::All,
        );
        let all = sync_state(&store, None, None).unwrap();
        let mut top: Vec<_> = all.as_object().unwrap().keys().cloned().collect();
        top.sort();
        assert_eq!(top, ["divergences", "scripts"]);
        let divergences = all["divergences"].as_object().unwrap();
        let mut kinds: Vec<_> = divergences.keys().cloned().collect();
        kinds.sort();
        assert_eq!(
            kinds,
            [
                "data_removed",
                "registration_gap",
                "rewind_kept",
                "stale_rebuilt"
            ]
        );
        assert!(divergences.values().all(Value::is_u64));
        let list = all["scripts"].as_array().unwrap();
        assert_eq!(list.len(), 1);
        let item = list[0].as_object().unwrap();
        let mut keys: Vec<_> = item.keys().cloned().collect();
        keys.sort();
        assert_eq!(
            keys,
            [
                "floor",
                "legacy_cursor",
                "legacy_floor",
                "ready_for_send",
                "script",
                "script_type",
                "synced_to",
                "tip",
            ]
        );
        assert_eq!(item["floor"], json!("0xa"));
        assert_eq!(item["synced_to"], json!("0xa"));
        assert_eq!(item["legacy_cursor"], json!("0xa"));
        assert_eq!(item["legacy_floor"], json!("0xa"));
        assert_eq!(item["tip"], json!("0x0"));
        assert_eq!(item["script_type"], json!("lock"));
        // No running node: never ready.
        assert_eq!(item["ready_for_send"], json!(false));
        assert_eq!(
            item["script"],
            serde_json::to_value(JsonScript::from(script(1))).unwrap()
        );

        // One script by params; an unknown one has nulls.
        let request = json!({
            "method": "get_sync_state",
            "params": [JsonScript::from(script(1))],
        })
        .to_string();
        let (name, params) = split_request(&request).unwrap();
        assert_eq!(name, "get_sync_state");
        let one = sync_state(&store, None, parse_params(params.as_ref()).unwrap()).unwrap();
        assert_eq!(one["scripts"].as_array().unwrap().len(), 1);
        assert_eq!(one["scripts"][0]["synced_to"], json!("0xa"));
        let other = parse_params(Some(&json!([JsonScript::from(script(2)), "type"]))).unwrap();
        let unknown = sync_state(&store, None, other).unwrap();
        assert_eq!(unknown["scripts"][0]["floor"], Value::Null);
        assert_eq!(unknown["scripts"][0]["legacy_cursor"], Value::Null);
        assert_eq!(unknown["scripts"][0]["script_type"], json!("type"));

        assert_eq!(
            split_request("get_sync_state").unwrap(),
            ("get_sync_state".to_owned(), None)
        );
        assert!(parse_params(Some(&json!({}))).is_err());
        assert!(parse_params(Some(&Value::Null)).unwrap().is_none());
        let (_, null_params) =
            split_request(r#"{"method":"get_sync_state","params":null}"#).unwrap();
        assert!(parse_params(null_params.as_ref()).unwrap().is_none());
    }

    #[test]
    fn a_failed_store_read_is_an_error_not_an_empty_state() {
        let (store, _dir) = crate::tests::utils::new_storage("sync-state-read-error");
        store.init_genesis_block(ckb_types::core::BlockBuilder::default().build().data());
        store.update_filter_scripts(
            vec![ScriptStatus {
                script: script(1),
                script_type: storage::ScriptType::Lock,
                block_number: 10,
            }],
            SetScriptsCommand::All,
        );
        let rename = |from: &str, to: &str| {
            store
                .conn
                .lock()
                .unwrap()
                .execute_batch(&format!("ALTER TABLE {from} RENAME TO {to}"))
                .unwrap();
        };
        // Every read now fails as SQL, as a real I/O or corruption error would.
        rename("kv", "kv_hidden");
        assert!(sync_state(&store, None, None).is_err());
        let one = Some((script(1), storage::ScriptType::Lock));
        assert!(sync_state(&store, None, one).is_err());
        rename("kv_hidden", "kv");
        let all = sync_state(&store, None, None).unwrap();
        assert_eq!(all["scripts"][0]["synced_to"], json!("0xa"));
        assert_eq!(all["scripts"][0]["tip"], json!("0x0"));
    }

    /// A record the old keys no longer prove (a build without the record
    /// moved the cursor, and no open has repaired it, here because the
    /// repair's commit failed) is reported as unknown; a proven one, and an
    /// unregistered one of the current epoch, keep their values.
    #[test]
    fn a_record_the_old_keys_no_longer_prove_is_reported_as_unknown() {
        use crate::storage::{sync_record::SyncRecordStorage, BatchWriter, StorageBackend};
        let (store, _dir) = crate::tests::utils::new_storage("sync-state-stale");
        store.init_genesis_block(ckb_types::core::BlockBuilder::default().build().data());
        let register = |arg: u8, block_number: u64, command| {
            store.update_filter_scripts(
                vec![ScriptStatus {
                    script: script(arg),
                    script_type: storage::ScriptType::Lock,
                    block_number,
                }],
                command,
            )
        };
        register(1, 10, SetScriptsCommand::Partial);
        register(2, 20, SetScriptsCommand::Partial);
        register(3, 30, SetScriptsCommand::Partial);
        register(3, 30, SetScriptsCommand::Delete);
        store.update_block_number(40);

        // What a downgrade writes: the old cursor only, never the record.
        let mut batch = StorageBackend::batch(&store);
        batch.put(
            &[
                Key::Meta("FILTER_SCRIPTS").into_vec(),
                crate::storage::sync_record::script_suffix(&script(1), &storage::ScriptType::Lock),
            ]
            .concat(),
            &5u64.to_be_bytes(),
        );
        batch.commit().unwrap();
        // The repair is not run here (an open whose commit failed leaves the
        // same store): the stored record is still the stale one.
        assert_eq!(
            store
                .sync_record(&script(1), &storage::ScriptType::Lock)
                .map(|r| r.synced_to),
            Some(40)
        );

        let state = sync_state(&store, None, None).unwrap();
        let scripts = state["scripts"].as_array().unwrap();
        assert_eq!(scripts.len(), 2);
        assert_eq!(scripts[0]["legacy_cursor"], json!("0x5"));
        assert_eq!(scripts[0]["floor"], Value::Null);
        assert_eq!(scripts[0]["synced_to"], Value::Null);
        assert_eq!(scripts[0]["ready_for_send"], json!(false));
        assert_eq!(scripts[1]["floor"], json!("0x14"));
        assert_eq!(scripts[1]["synced_to"], json!("0x28"));
        let gone = Some((script(3), storage::ScriptType::Lock));
        let gone = sync_state(&store, None, gone).unwrap();
        assert_eq!(gone["scripts"][0]["legacy_cursor"], Value::Null);
        assert_eq!(gone["scripts"][0]["floor"], json!("0x1e"));
        assert_eq!(gone["scripts"][0]["synced_to"], json!("0x1e"));
    }

    /// A failed store read during the readiness check is an error, not
    /// `ready_for_send: false`; a script that is merely not ready stays false.
    #[test]
    fn a_readiness_read_failure_is_an_error() {
        let (store, _dir) = crate::tests::utils::new_storage("sync-state-ready-error");
        let genesis = ckb_types::core::BlockBuilder::default().build().data();
        store.init_genesis_block(genesis.clone());
        store.update_filter_scripts(
            vec![ScriptStatus {
                script: script(1),
                script_type: storage::ScriptType::Lock,
                block_number: 0,
            }],
            SetScriptsCommand::All,
        );
        let chain = ChainSnapshot {
            anchor: genesis.header(),
        };
        let (_, _, ready) = observe(&store, None, |conn, observed| {
            readiness(conn, &chain, observed)
        })
        .unwrap();
        assert_eq!(ready, vec![Some(false)], "genesis is not ready for send");
        let failed = observe(&store, None, |conn, observed| {
            conn.execute_batch("ALTER TABLE kv RENAME TO kv_hidden")
                .unwrap();
            let ready = readiness(conn, &chain, observed);
            conn.execute_batch("ALTER TABLE kv_hidden RENAME TO kv")
                .unwrap();
            ready
        });
        assert!(failed.is_err());
    }
}
