//! Shared body cache consumption. The caller holds the matched-work write
//! guard, also used by registration and canonical-chain transitions.
use crate::error::Result;
use crate::protocols::trust::Source;
use crate::storage::{
    scan::{ScanState, ScanStorage},
    LightClientStorage, Storage,
};
use ckb_types::{packed, prelude::*, H256};
use log::warn;
use std::collections::{HashMap, HashSet};

/// A matched filter: the block hash sent with it, the block number its
/// position in the reply stands for, and who sent it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct Match {
    pub hash: packed::Byte32,
    pub number: u64,
    pub source: Source,
}

/// Two matches naming one block, as the peers that sent them.
pub(crate) fn repeated(matches: &[Match]) -> Option<(Source, Source)> {
    let mut seen = HashMap::new();
    matches.iter().find_map(|m| {
        seen.insert(m.hash.clone(), m.source.clone())
            .map(|first| (first, m.source.clone()))
    })
}

fn number_of(block: &packed::Block) -> u64 {
    block.header().raw().number().unpack()
}

/// Forget block numbers of ranges without per-script state that are no longer
/// queued, because they were indexed or removed.
pub(crate) fn prune_unscoped(storage: &Storage, peers: &crate::protocols::Peers) {
    let earliest = storage
        .get_earliest_matched_blocks()
        .map(|d| d.start_number);
    crate::write_lock!(peers.unscoped_matches)
        .retain(|start, _| earliest.is_some_and(|earliest| *start >= earliest));
}

/// Judge the bodies of a range without per-script state before it is indexed.
/// `Ok` leaves the decision to indexing. `Err` means the range must be scanned
/// again, naming the peer whose block number did not hold, if one did not.
pub(crate) fn check_unscoped(
    peers: &crate::protocols::Peers,
    start_number: u64,
    expected: &[packed::Byte32],
    blocks: &[packed::Block],
) -> std::result::Result<(), Option<Source>> {
    let numbers: HashMap<_, _> = blocks
        .iter()
        .map(|block| (block.calc_header_hash(), number_of(block)))
        .collect();
    if numbers.len() != expected.len() || !expected.iter().all(|h| numbers.contains_key(h)) {
        // Bodies of some other range.
        return Ok(());
    }
    let recorded = crate::read_lock!(peers.unscoped_matches)
        .get(&start_number)
        .cloned()
        .ok_or(None)?;
    if !expected
        .iter()
        .all(|h| recorded.iter().any(|m| m.hash == *h))
    {
        return Err(None);
    }
    match recorded
        .iter()
        .find(|m| numbers.get(&m.hash) != Some(&m.number))
    {
        Some(wrong) => Err(Some(wrong.source.clone())),
        None => Ok(()),
    }
}

/// Called under the same work guard as settlement and registration. Missing
/// responses must lead to a new filter range, never cursor promotion or a global
/// reset. Collect all affected scopes before resetting shared fetch flags.
/// Takes the caller's snapshot and returns it, re-read only if a range was
/// invalidated.
pub(crate) fn retry_missing(
    storage: &Storage,
    peers: &crate::protocols::Peers,
    states: Vec<ScanState>,
) -> Result<Vec<ScanState>> {
    let mut missing = Vec::new();
    for state in &states {
        let Some(range) = &state.pending else {
            continue;
        };
        let hashes: Vec<_> = range
            .matches
            .iter()
            .map(|h| H256::from(*h).pack())
            .filter(|hash| {
                peers
                    .get_header_fetch_info(hash)
                    .is_some_and(|(_, _, absent)| absent)
            })
            .collect();
        if !hashes.is_empty() {
            match storage.invalidate_scan_range(&state.identity, state.epoch, range.id) {
                Ok(()) => missing.extend(hashes),
                Err(error) => warn!("could not invalidate scan range: {}", error),
            }
        }
    }
    peers.retry_missing_headers(&missing);
    if missing.is_empty() {
        return Ok(states);
    }
    reread(storage)
}

fn reread(storage: &Storage) -> Result<Vec<ScanState>> {
    Ok(storage
        .scan_states()?
        .expect("scan epoch cannot disappear under work guard"))
}

/// Index every pending range whose bodies are here. A range that cannot be
/// trusted or indexed is dropped for rescanning; it never holds up another
/// script. Peers whose block numbers did not hold are added to `wrong`.
/// Takes the caller's snapshot; re-reads only if a range changed.
pub(crate) fn settle_ready(
    storage: &Storage,
    peers: &crate::protocols::Peers,
    matched: &mut HashMap<H256, (bool, Option<packed::Block>)>,
    wrong: &mut Vec<Source>,
    states: Vec<ScanState>,
) -> Result<Vec<ScanState>> {
    let mut changed = false;
    for state in &states {
        let Some(range) = &state.pending else {
            continue;
        };
        let body = |hash: &H256| {
            matched
                .get(hash)
                .and_then(|(proved, body)| if *proved { body.as_ref() } else { None })
        };
        // Block numbers are only held in memory: without them, as after a
        // restart, the range is scanned again.
        let recorded = crate::read_lock!(peers.scoped_matches)
            .get(&range.id)
            .cloned();
        let trusted = recorded.is_some_and(|recorded| {
            let mismatch = recorded
                .iter()
                .find(|m| body(&m.hash.unpack()).is_some_and(|block| number_of(block) != m.number));
            wrong.extend(mismatch.map(|m| m.source.clone()));
            mismatch.is_none()
        });
        if trusted {
            let bodies: Option<Vec<_>> = range
                .matches
                .iter()
                .map(|hash| body(&H256::from(*hash)).cloned())
                .collect();
            let Some(bodies) = bodies else {
                continue;
            };
            changed = true;
            match storage.index_scan_range(&state.identity, state.epoch, range.id, bodies) {
                Ok(()) => continue,
                Err(error) => warn!("could not index scan range: {}", error),
            }
        }
        changed = true;
        if let Err(error) = storage.invalidate_scan_range(&state.identity, state.epoch, range.id) {
            warn!("could not invalidate scan range: {}", error);
        }
    }
    let states = if changed { reread(storage)? } else { states };
    let required: HashSet<_> = states
        .iter()
        .filter_map(|s| s.pending.as_ref())
        .flat_map(|r| r.matches.iter())
        .map(|h| H256::from(*h))
        .collect();
    let ranges: HashSet<_> = states
        .iter()
        .filter_map(|s| s.pending.as_ref())
        .map(|r| r.id)
        .collect();
    crate::write_lock!(peers.scoped_matches).retain(|id, _| ranges.contains(id));
    matched.retain(|hash, _| required.contains(hash));
    // Durable pending work is sufficient to refetch proof and bodies, never to
    // restore the in-memory proved bit across process or canonical transitions.
    for hash in required {
        matched.entry(hash).or_insert((false, None));
    }
    Ok(states)
}

/// Rotate only after actually issuing work; busy peers do not consume another
/// script's turn. Existing proof/body validation and timeout handling are reused.
pub(crate) async fn service_proofs(
    states: &[ScanState],
    peers: std::sync::Arc<crate::protocols::Peers>,
    tip: &packed::Header,
    matched: &HashMap<H256, (bool, Option<packed::Block>)>,
    nc: ckb_network::BoxedCKBProtocolContext,
    limit: usize,
) {
    use crate::{read_lock, write_lock};
    let mut pending: Vec<_> = states
        .iter()
        .filter(|state| state.pending.is_some())
        .collect();
    pending.sort_by(|a, b| {
        b.settled
            .cmp(&a.settled)
            .then_with(|| a.identity.suffix.cmp(&b.identity.suffix))
    });
    let last = read_lock!(peers.scoped_proof_turn).clone();
    if let Some(index) = pending
        .iter()
        .position(|state| Some(&state.identity.suffix) == last.as_ref())
    {
        let length = pending.len();
        pending.rotate_left((index + 1) % length);
    }
    loop {
        let mut queued = false;
        for state in &pending {
            let hashes: HashSet<_> = state
                .pending
                .as_ref()
                .expect("pending state")
                .matches
                .iter()
                .map(|h| H256::from(*h))
                .collect();
            let subset: HashMap<_, _> = matched
                .iter()
                .filter(|(h, _)| hashes.contains(*h))
                .map(|(h, v)| (h.clone(), v.clone()))
                .collect();
            if super::network::prove_or_download_matched_blocks_budgeted(
                peers.clone(),
                tip,
                &subset,
                nc.as_ref(),
                limit,
                1,
            ) {
                *write_lock!(peers.scoped_proof_turn) = Some(state.identity.suffix.clone());
                queued = true;
            }
        }
        if !queued {
            break;
        }
    }
}
