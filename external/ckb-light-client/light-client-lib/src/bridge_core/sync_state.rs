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
use super::error::BridgeError;
use crate::protocols::Peers;
use crate::service::ScriptType;
use crate::storage::{
    self,
    sync_record::{divergence_counts, script_suffix, SyncRecordStorage},
    Key, KeyPrefix, LightClientStorage, Storage, StorageBackend,
};
use ckb_jsonrpc_types::{Script as JsonScript, Uint64};
use ckb_types::{packed, prelude::*};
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

fn u64_at(raw: Option<Vec<u8>>, range: std::ops::Range<usize>) -> Option<u64> {
    raw.and_then(|r| r.get(range)?.try_into().ok().map(u64::from_be_bytes))
}

/// The existing send rule (`history::cells_ready`, SCOPED_FILTER_LAG), for
/// each script's own cell prefix, under one lock acquisition for all of them.
/// `Some(false)` when the node is not running or a script is not ready;
/// `None` (unknown) for every script when the locks could not be taken.
fn ready_for_send(
    storage: &Storage,
    peers: Option<&Arc<Peers>>,
    scripts: &[(packed::Script, storage::ScriptType)],
) -> Vec<Option<bool>> {
    let Some(peers) = peers else {
        return vec![Some(false); scripts.len()];
    };
    let prefixes: Vec<Vec<u8>> = scripts
        .iter()
        .map(|(script, kind)| {
            [
                vec![match kind {
                    storage::ScriptType::Lock => KeyPrefix::CellLockScript as u8,
                    storage::ScriptType::Type => KeyPrefix::CellTypeScript as u8,
                }],
                storage::extract_raw_data(script),
            ]
            .concat()
        })
        .collect();
    let mut ready = Vec::new();
    let acquired = super::cell_read::acquire(peers.matched_blocks(), peers.recovery(), |chain| {
        ready = prefixes
            .iter()
            .map(|prefix| Some(super::history::cells_ready(storage, prefix, chain).is_ok()))
            .collect();
        Ok(())
    });
    match acquired {
        Ok(_guard) => ready,
        Err(_) => vec![None; scripts.len()],
    }
}

fn entry(
    storage: &Storage,
    script: packed::Script,
    kind: storage::ScriptType,
    tip: u64,
    ready: Option<bool>,
) -> Value {
    let suffix = script_suffix(&script, &kind);
    let read = |name: &str| {
        StorageBackend::get(
            storage,
            [Key::Meta(name).into_vec(), suffix.clone()].concat(),
        )
        .ok()
        .flatten()
    };
    let record = storage.sync_record_by_suffix(&suffix);
    // Temporary (sync diet step 2 compares these in the field; removed with
    // the old keys): what FILTER_SCRIPTS and HISTORY_REGISTRATION_V1 say.
    let legacy_cursor = u64_at(read("FILTER_SCRIPTS"), 0..8);
    let legacy_floor = u64_at(read("HISTORY_REGISTRATION_V1"), 0..8);
    let hex = |n: Option<u64>| n.map(Uint64::from);
    json!({
        "script": JsonScript::from(script),
        "script_type": match kind {
            storage::ScriptType::Lock => ScriptType::Lock,
            storage::ScriptType::Type => ScriptType::Type,
        },
        "floor": hex(record.as_ref().map(|r| r.floor)),
        "synced_to": hex(record.as_ref().map(|r| r.synced_to)),
        "tip": Uint64::from(tip),
        "ready_for_send": ready,
        "legacy_cursor": hex(legacy_cursor),
        "legacy_floor": hex(legacy_floor),
    })
}

/// Sync state for one script, or for every registered script.
pub(crate) fn sync_state(
    storage: &Storage,
    peers: Option<&Arc<Peers>>,
    query: Option<(packed::Script, storage::ScriptType)>,
) -> Value {
    let tip: u64 = storage.get_tip_header().raw().number().unpack();
    let scripts = match query {
        Some(one) => vec![one],
        None => storage
            .get_filter_scripts()
            .into_iter()
            .map(|s| (s.script, s.script_type))
            .collect(),
    };
    let divergences: serde_json::Map<String, Value> = divergence_counts()
        .into_iter()
        .map(|(kind, count)| (kind.name().to_owned(), json!(count)))
        .collect();
    let ready = ready_for_send(storage, peers, &scripts);
    json!({
        "scripts": scripts
            .into_iter()
            .zip(ready)
            .map(|((script, kind), ready)| entry(storage, script, kind, tip, ready))
            .collect::<Vec<_>>(),
        "divergences": divergences,
    })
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
    use crate::storage::{ScriptStatus, SetScriptsCommand};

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
        let all = sync_state(&store, None, None);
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
        let one = sync_state(&store, None, parse_params(params.as_ref()).unwrap());
        assert_eq!(one["scripts"].as_array().unwrap().len(), 1);
        assert_eq!(one["scripts"][0]["synced_to"], json!("0xa"));
        let other = parse_params(Some(&json!([JsonScript::from(script(2)), "type"]))).unwrap();
        let unknown = sync_state(&store, None, other);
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
}
