//! Scan cohorts: scripts whose next blocks fall inside one filter batch share
//! one GetBlockFilters request and one verified reply.
use std::sync::Arc;

use ckb_network::{bytes::Bytes, CKBProtocolHandler, PeerIndex, SupportProtocols};
use ckb_types::{
    core::{EpochNumberWithFraction, HeaderBuilder},
    packed::{self, Script},
    prelude::*,
    utilities::merkle_mountain_range::VerifiableHeader,
};
use rand::{rngs::StdRng, Rng, SeedableRng};

use crate::protocols::{FilterProtocol, Peers, GET_BLOCK_FILTERS_TOKEN};
use crate::storage::scan::{ScanIdentity, ScanState, ScanStorage};
use crate::storage::{LightClientStorage, ScriptStatus, ScriptType, SetScriptsCommand};
use crate::tests::{
    prelude::*,
    utils::{MockChain, MockNetworkContext},
};

fn script(n: usize) -> Script {
    Script::new_builder()
        .args(Bytes::from((n as u32).to_be_bytes().to_vec()).pack())
        .build()
}

fn block_hash(number: u64) -> packed::Byte32 {
    let mut hash = [0u8; 32];
    hash[..8].copy_from_slice(&number.to_be_bytes());
    hash[31] = 0xcc;
    packed::Byte32::new(hash)
}

fn filter_with(hashes: &[packed::Byte32]) -> packed::Bytes {
    let mut data = Vec::new();
    let mut writer = golomb_coded_set::GCSFilterWriter::new(
        &mut data,
        golomb_coded_set::SipHasher24Builder::new(0, 0),
        golomb_coded_set::M,
        golomb_coded_set::P,
    );
    for hash in hashes {
        writer.add_element(hash.as_slice());
    }
    writer.finish().unwrap();
    Bytes::from(data).pack()
}

struct Cohort {
    chain: MockChain,
    protocol: FilterProtocol,
    nc: MockNetworkContext,
    filters: Vec<packed::Bytes>,
    scripts: Vec<Script>,
    /// Start of every GetBlockFilters request sent so far.
    requests: Vec<u64>,
}

impl Cohort {
    /// Scripts settled at `positions`, two proved peers at `tip` and filters
    /// for blocks 1..=tip; `hits(number)` lists the scripts block `number`
    /// matches.
    fn new(name: &str, positions: &[u64], tip: u64, hits: impl Fn(u64) -> Vec<usize>) -> Self {
        let chain = MockChain::new_with_dummy_pow(name);
        let storage = chain.client_storage();
        let scripts: Vec<_> = (0..positions.len()).map(script).collect();
        storage.update_filter_scripts(
            scripts
                .iter()
                .zip(positions)
                .map(|(script, n)| ScriptStatus {
                    script: script.clone(),
                    script_type: ScriptType::Lock,
                    block_number: *n,
                })
                .collect(),
            SetScriptsCommand::All,
        );
        let states = storage
            .get_filter_scripts()
            .into_iter()
            .map(|s| {
                ScanState::settled(
                    ScanIdentity::registered(storage, &s.script, s.script_type).unwrap(),
                    [7; 16],
                    s.block_number,
                    s.block_number,
                )
            })
            .collect();
        storage.install_scan_states([7; 16], states).unwrap();
        let empty = filter_with(&[]);
        let filters: Vec<_> = (1..=tip)
            .map(|number| {
                let hit = hits(number);
                if hit.is_empty() {
                    empty.clone()
                } else {
                    filter_with(
                        &hit.iter()
                            .map(|i| scripts[*i].calc_script_hash())
                            .collect::<Vec<_>>(),
                    )
                }
            })
            .collect();
        let mut parent = storage.get_last_check_point().1;
        let hashes: Vec<packed::Byte32> = filters
            .iter()
            .map(|data| {
                parent = ckb_types::utilities::calc_filter_hash(&parent, data).pack();
                parent.clone()
            })
            .collect();
        let peers: Arc<Peers> = chain.create_peers();
        for id in [3, 4] {
            let peer = PeerIndex::new(id);
            peers.add_peer(peer);
            peers
                .mock_prove_state(
                    peer,
                    VerifiableHeader::new(
                        HeaderBuilder::default()
                            .epoch(EpochNumberWithFraction::new(0, 0, 1000).full_value())
                            .number(tip)
                            .build(),
                        Default::default(),
                        None,
                        Default::default(),
                    ),
                )
                .unwrap();
            peers.mock_latest_block_filter_hashes(peer, 0, hashes.clone());
        }
        let protocol = chain.create_filter_protocol(peers);
        Self {
            chain,
            protocol,
            nc: MockNetworkContext::new(SupportProtocols::Filter),
            filters,
            scripts,
            requests: Vec::new(),
        }
    }

    fn storage(&self) -> &crate::storage::Storage {
        self.chain.client_storage()
    }

    async fn notify(&mut self) {
        self.protocol
            .notify(self.nc.context(), GET_BLOCK_FILTERS_TOKEN)
            .await;
    }

    /// Take the GetBlockFilters requests sent since the last call.
    fn take_requests(&mut self) -> Vec<(PeerIndex, u64)> {
        let sent: Vec<_> = self.nc.sent_messages().borrow_mut().drain(..).collect();
        let requests: Vec<_> = sent
            .into_iter()
            .filter_map(|(_, peer, data)| {
                match packed::BlockFilterMessageReader::from_slice(&data)
                    .ok()?
                    .to_enum()
                {
                    packed::BlockFilterMessageUnionReader::GetBlockFilters(req) => {
                        Some((peer, req.start_number().unpack()))
                    }
                    _ => None,
                }
            })
            .collect();
        self.requests.extend(requests.iter().map(|(_, s)| *s));
        requests
    }

    async fn reply(&mut self, peer: PeerIndex, start: u64, count: u64) {
        let end = (start - 1 + count).min(self.filters.len() as u64);
        let response = packed::BlockFilters::new_builder()
            .start_number(start)
            .block_hashes((start..=end).map(block_hash).collect::<Vec<_>>())
            .filters(self.filters[start as usize - 1..end as usize].to_vec())
            .build();
        self.protocol
            .received(
                self.nc.context(),
                peer,
                packed::BlockFilterMessage::new_builder()
                    .set(response)
                    .build()
                    .as_bytes(),
            )
            .await;
    }

    /// Answer every request with up to 1000 filters until none is sent.
    async fn run(&mut self) {
        self.notify().await;
        loop {
            let requests = self.take_requests();
            if requests.is_empty() {
                break;
            }
            for (peer, start) in requests {
                self.reply(peer, start, 1000).await;
            }
        }
    }

    /// Scan states in script order.
    fn states(&self) -> Vec<ScanState> {
        let order: Vec<_> = self
            .scripts
            .iter()
            .map(|s| {
                ScanIdentity::registered(self.storage(), s, ScriptType::Lock)
                    .unwrap()
                    .suffix
            })
            .collect();
        let mut states = self.storage().scan_states().unwrap().unwrap();
        states.sort_by_key(|s| order.iter().position(|o| *o == s.identity.suffix));
        states
    }
}

fn hash32(number: u64) -> [u8; 32] {
    block_hash(number).as_slice().try_into().unwrap()
}

async fn count_requests(name: &str, positions: &[u64], tip: u64) -> usize {
    let mut cohort = Cohort::new(name, positions, tip, |_| vec![]);
    cohort.run().await;
    assert!(
        cohort
            .states()
            .iter()
            .all(|s| s.settled == tip && s.pending.is_none()),
        "{name}: every script settles at the tip"
    );
    cohort.requests.len()
}

#[tokio::test]
async fn scoped_scan_request_count_is_per_cohort() {
    let m = 10_000u64;
    let bound = m.div_ceil(1000) as usize + 1;
    let same = count_requests("cohort-same", &[10; 49], 10 + m).await;
    println!("cohort requests: 49 scripts at block 10, {m} blocks: {same}");
    assert!(same <= bound, "same start: {same} requests > {bound}");
    // Staggered inside one batch: one cohort from the first reply on.
    let staggered: Vec<u64> = (0..49).map(|i| 10 + i * 20).collect();
    let stagger = count_requests("cohort-staggered", &staggered, 10 + m).await;
    println!("cohort requests: staggered within one batch: {stagger}");
    assert!(stagger <= bound, "staggered: {stagger} requests > {bound}");
    // One script far behind: it catches up alone, then joins the rest.
    let mut behind = vec![10 + m - 5; 48];
    behind.push(10);
    let far = count_requests("cohort-far-behind", &behind, 10 + m).await;
    println!("cohort requests: one script far behind: {far}");
    assert!(
        far <= bound + 1,
        "far behind: {far} requests > {}",
        bound + 1
    );
}

#[tokio::test]
async fn cohort_matches_each_script_only_in_its_own_range() {
    let s = 10;
    // Block s+100 matches B below B's start; block s+500 matches both.
    let mut cohort = Cohort::new("cohort-own-range", &[s, s + 300], s + 1000, |n| {
        if n == s + 100 {
            vec![1]
        } else if n == s + 500 {
            vec![0, 1]
        } else {
            vec![]
        }
    });
    cohort.notify().await;
    let requests = cohort.take_requests();
    assert_eq!(
        requests.iter().map(|r| r.1).collect::<Vec<_>>(),
        vec![s + 1]
    );
    cohort.reply(requests[0].0, s + 1, 1000).await;
    let states = cohort.states();
    let a = states[0].pending.as_ref().expect("A matched");
    let b = states[1].pending.as_ref().expect("B matched");
    assert_eq!((a.start, a.end), (s + 1, s + 1000));
    assert_eq!((b.start, b.end), (s + 301, s + 1000));
    assert_eq!(a.matches, vec![hash32(s + 500)]);
    assert_eq!(
        b.matches,
        vec![hash32(s + 500)],
        "a hit below B's start is not B's"
    );
    assert_eq!((states[0].settled, states[1].settled), (s, s + 300));
}

#[tokio::test]
async fn matched_member_stalls_others_advance() {
    let mut cohort = Cohort::new("cohort-stall", &[10, 10, 400], 1010, |n| {
        if n == 600 {
            vec![1]
        } else {
            vec![]
        }
    });
    cohort.notify().await;
    let requests = cohort.take_requests();
    assert_eq!(requests.len(), 1);
    cohort.reply(requests[0].0, 11, 1000).await;
    let states = cohort.states();
    assert_eq!(states[0].settled, 1010);
    assert!(states[0].pending.is_none());
    assert_eq!(states[1].settled, 10, "matched script keeps its debt");
    assert_eq!(
        states[1].pending.as_ref().unwrap().matches,
        vec![hash32(600)]
    );
    assert_eq!(states[2].settled, 1010);
    assert!(states[2].pending.is_none());
    let cursors: Vec<u64> = cohort
        .storage()
        .get_filter_scripts()
        .iter()
        .map(|s| s.block_number)
        .collect();
    assert_eq!(cursors.iter().filter(|n| **n == 1010).count(), 2);
}

#[tokio::test]
async fn partial_reply_leaves_uncovered_members() {
    let mut cohort = Cohort::new("cohort-partial", &[10, 500], 2000, |_| vec![]);
    cohort.notify().await;
    let requests = cohort.take_requests();
    assert_eq!(requests.iter().map(|r| r.1).collect::<Vec<_>>(), vec![11]);
    cohort.reply(requests[0].0, 11, 100).await;
    let states = cohort.states();
    assert_eq!(states[0].settled, 110);
    assert_eq!(states[1].settled, 500, "B lies past the shortened reply");
    assert!(states[1].pending.is_none());
    // The next request starts where the shorter reply stopped and still
    // carries B.
    let next = cohort.take_requests();
    assert_eq!(next.iter().map(|r| r.1).collect::<Vec<_>>(), vec![111]);
    cohort.reply(next[0].0, 111, 1000).await;
    let states = cohort.states();
    assert_eq!((states[0].settled, states[1].settled), (1110, 1110));
}

#[tokio::test]
async fn late_registration_joins_covered_reply() {
    let mut cohort = Cohort::new("cohort-late", &[10], 1010, |_| vec![]);
    cohort.notify().await;
    let requests = cohort.take_requests();
    assert_eq!(requests.iter().map(|r| r.1).collect::<Vec<_>>(), vec![11]);
    // B registers while the request is on the wire, inside its range.
    let late = script(7);
    cohort.storage().update_filter_scripts(
        vec![ScriptStatus {
            script: late.clone(),
            script_type: ScriptType::Lock,
            block_number: 300,
        }],
        SetScriptsCommand::Partial,
    );
    cohort.scripts.push(late);
    let states = cohort.states();
    assert_eq!(states[1].settled, 300);
    cohort.reply(requests[0].0, 11, 1000).await;
    let states = cohort.states();
    assert_eq!(states[0].settled, 1010);
    assert_eq!(states[1].settled, 1010, "late script rides the reply");
    assert!(states.iter().all(|s| s.pending.is_none()));
}

#[tokio::test]
async fn per_script_match_equals_single_hash_match() {
    let mut rng = StdRng::seed_from_u64(0x5ca7);
    let chain = MockChain::new_with_dummy_pow("cohort-match-equivalence");
    let protocol = chain.create_filter_protocol(chain.create_peers());
    for round in 0..20 {
        let start = rng.gen_range(1..1_000_000u64);
        let count = rng.gen_range(1..200u64);
        let pool: Vec<_> = (0..rng.gen_range(1..12))
            .map(|n| script(round * 100 + n))
            .collect();
        // Some scripts never appear in any filter.
        let filters: Vec<_> = (0..count)
            .map(|_| {
                let hit: Vec<_> = pool
                    .iter()
                    .filter(|_| rng.gen_bool(0.15))
                    .map(|s| s.calc_script_hash())
                    .collect();
                filter_with(&hit)
            })
            .collect();
        let block_filters = packed::BlockFilters::new_builder()
            .start_number(start)
            .block_hashes((start..start + count).map(block_hash).collect::<Vec<_>>())
            .filters(filters)
            .build();
        let limit = rng.gen_range(1..=count as usize);
        let members: Vec<_> = pool
            .iter()
            .map(|s| (start + rng.gen_range(0..count + 5), s.calc_script_hash()))
            .collect();
        let per_script = protocol
            .check_filters_per_script(block_filters.clone(), limit, &members)
            .unwrap();
        for ((first, hash), got) in members.iter().zip(&per_script) {
            let expected: Vec<_> = protocol
                .check_filters_for_hashes(block_filters.clone(), limit, std::slice::from_ref(hash))
                .unwrap()
                .into_iter()
                .filter(|h| {
                    let n = u64::from_be_bytes(h.as_slice()[..8].try_into().unwrap());
                    n >= *first
                })
                .collect();
            let got: Vec<_> = got.iter().map(|(_, hash)| hash.clone()).collect();
            assert_eq!(got, expected, "round {round}");
        }
    }
}

#[tokio::test]
async fn live_script_settles_from_shared_reply_when_history_lags_within_batch() {
    // History lags the live script by less than one batch: one request from
    // the lagging script also settles the live one.
    let mut cohort = Cohort::new("cohort-live-shared", &[10, 900], 901, |_| vec![]);
    cohort.run().await;
    assert_eq!(cohort.requests, vec![11], "one shared request");
    let states = cohort.states();
    assert_eq!((states[0].settled, states[1].settled), (901, 901));
}

#[tokio::test]
async fn live_script_is_requested_when_lagging_lead_has_no_window() {
    use crate::protocols::CHECK_POINT_INTERVAL;
    let chain = MockChain::new_with_dummy_pow("cohort-lead-without-window");
    let storage = chain.client_storage();
    let finalized = CHECK_POINT_INTERVAL;
    // Lagging script below the last finalized checkpoint (needs a window that
    // is not cached); live script 900 blocks above it, past the checkpoint.
    let (lagging, live) = (finalized - 500, finalized + 400);
    let tip = live + 10;
    let scripts: Vec<_> = (0..2).map(script).collect();
    storage.update_filter_scripts(
        scripts
            .iter()
            .zip([lagging, live])
            .map(|(script, block_number)| ScriptStatus {
                script: script.clone(),
                script_type: ScriptType::Lock,
                block_number,
            })
            .collect(),
        SetScriptsCommand::All,
    );
    let states = storage
        .get_filter_scripts()
        .into_iter()
        .map(|s| {
            ScanState::settled(
                ScanIdentity::registered(storage, &s.script, s.script_type).unwrap(),
                [7; 16],
                s.block_number,
                s.block_number,
            )
        })
        .collect();
    storage.install_scan_states([7; 16], states).unwrap();
    let checkpoint = packed::Byte32::new([5; 32]);
    storage.update_check_points(1, std::slice::from_ref(&checkpoint));
    storage.update_max_check_point_index(1);
    let empty = filter_with(&[]);
    let mut parent = checkpoint;
    let hashes: Vec<packed::Byte32> = (finalized + 1..=tip)
        .map(|_| {
            parent = ckb_types::utilities::calc_filter_hash(&parent, &empty).pack();
            parent.clone()
        })
        .collect();
    let peers: Arc<Peers> = chain.create_peers();
    let peer = PeerIndex::new(3);
    peers.add_peer(peer);
    peers
        .mock_prove_state(
            peer,
            VerifiableHeader::new(
                HeaderBuilder::default()
                    .epoch(EpochNumberWithFraction::new(0, 0, 1000).full_value())
                    .number(tip)
                    .build(),
                Default::default(),
                None,
                Default::default(),
            ),
        )
        .unwrap();
    peers.mock_latest_block_filter_hashes(peer, finalized, hashes);
    let mut protocol = chain.create_filter_protocol(peers);
    let nc = MockNetworkContext::new(SupportProtocols::Filter);
    protocol.notify(nc.context(), GET_BLOCK_FILTERS_TOKEN).await;
    let starts: Vec<u64> = nc
        .sent_messages()
        .borrow()
        .iter()
        .filter_map(|(_, _, data)| {
            match packed::BlockFilterMessageReader::from_slice(data)
                .ok()?
                .to_enum()
            {
                packed::BlockFilterMessageUnionReader::GetBlockFilters(req) => {
                    Some(req.start_number().unpack())
                }
                _ => None,
            }
        })
        .collect();
    assert_eq!(
        starts,
        vec![live + 1],
        "the live script leads its own request while the lagging window is missing"
    );
    let response = packed::BlockFilters::new_builder()
        .start_number(live + 1)
        .block_hashes((live + 1..=tip).map(block_hash).collect::<Vec<_>>())
        .filters(vec![empty; (tip - live) as usize])
        .build();
    protocol
        .received(
            nc.context(),
            peer,
            packed::BlockFilterMessage::new_builder()
                .set(response)
                .build()
                .as_bytes(),
        )
        .await;
    let cursors: Vec<u64> = storage
        .get_filter_scripts()
        .iter()
        .map(|s| s.block_number)
        .collect();
    assert!(cursors.contains(&tip), "live script settles: {cursors:?}");
    assert!(
        cursors.contains(&lagging),
        "lagging script waits: {cursors:?}"
    );
}

#[tokio::test]
async fn cohort_shares_a_checkpoint_window_received_in_parts() {
    use crate::protocols::CHECK_POINT_INTERVAL;
    let end = CHECK_POINT_INTERVAL;
    // Block 200 matches B below B's start; C joins in the second part.
    let mut cohort = Cohort::new(
        "cohort-held-window",
        &[10, 300, 1500],
        end + 10,
        |n| match n {
            200 => vec![1],
            600 => vec![0, 1],
            1600 => vec![0, 2],
            _ => vec![],
        },
    );
    let genesis = cohort.storage().get_last_check_point().1;
    let mut parent = genesis.clone();
    let hashes: Vec<packed::Byte32> = cohort.filters[..end as usize]
        .iter()
        .map(|data| {
            parent = ckb_types::utilities::calc_filter_hash(&parent, data).pack();
            parent.clone()
        })
        .collect();
    cohort
        .storage()
        .update_check_points(1, std::slice::from_ref(&parent));
    cohort.storage().update_max_check_point_index(1);
    let count = hashes.len();
    cohort.protocol.windows.write().unwrap().insert(
        [7; 16],
        0,
        genesis,
        parent.clone(),
        hashes,
        count,
    );

    // C leaves for now and registers again between the two parts.
    let c = cohort.scripts.pop().unwrap();
    let status = || ScriptStatus {
        script: c.clone(),
        script_type: ScriptType::Lock,
        block_number: 1500,
    };
    cohort
        .storage()
        .update_filter_scripts(vec![status()], SetScriptsCommand::Delete);

    cohort.notify().await;
    let requests = cohort.take_requests();
    assert_eq!(requests.iter().map(|r| r.1).collect::<Vec<_>>(), vec![11]);
    cohort.reply(requests[0].0, 11, 1000).await;
    cohort
        .storage()
        .update_filter_scripts(vec![status()], SetScriptsCommand::Partial);
    cohort.scripts.push(c);
    assert!(
        cohort.states().iter().all(|s| s.pending.is_none()),
        "nothing is saved before the window verifies"
    );
    assert_eq!(
        cohort
            .states()
            .iter()
            .map(|s| s.settled)
            .collect::<Vec<_>>(),
        vec![10, 300, 1500]
    );
    let next = cohort.take_requests();
    assert_eq!(
        next.iter().map(|r| r.1).collect::<Vec<_>>(),
        vec![1011],
        "members of the held window ask for nothing themselves"
    );
    cohort.reply(next[0].0, 1011, 1000).await;
    let states = cohort.states();
    let ranges: Vec<_> = states
        .iter()
        .map(|s| {
            let pending = s.pending.as_ref().expect("matched");
            (pending.start, pending.end, pending.matches.clone())
        })
        .collect();
    assert_eq!(
        ranges,
        vec![
            (11, end, vec![hash32(600), hash32(1600)]),
            (301, end, vec![hash32(600)]),
            (1501, end, vec![hash32(1600)]),
        ]
    );
}

/// A held window shared by several scripts, when something goes wrong or a
/// second window is held beside it.
mod held_window {
    use super::*;
    use crate::protocols::CHECK_POINT_INTERVAL;
    use std::collections::HashMap;

    const END: u64 = CHECK_POINT_INTERVAL;

    fn chain_from(parent: &packed::Byte32, filters: &[packed::Bytes]) -> Vec<packed::Byte32> {
        let mut parent = parent.clone();
        filters
            .iter()
            .map(|d| {
                parent = ckb_types::utilities::calc_filter_hash(&parent, d).pack();
                parent.clone()
            })
            .collect()
    }

    impl Cohort {
        fn genesis(&self) -> packed::Byte32 {
            self.storage().get_check_points(0, 1)[0].clone()
        }
        fn install_checkpoint(&self) {
            let end = chain_from(&self.genesis(), &self.filters[..END as usize])
                .pop()
                .unwrap();
            self.storage()
                .update_check_points(1, std::slice::from_ref(&end));
            self.storage().update_max_check_point_index(1);
        }
        fn genuine_list(&self) -> Vec<packed::Byte32> {
            chain_from(&self.genesis(), &self.filters[..END as usize])
        }
        fn hold(&self, list: Vec<packed::Byte32>) -> bool {
            let genesis = self.genesis();
            let end = self.storage().get_check_points(1, 1)[0].clone();
            let n = list.len();
            self.protocol
                .windows
                .write()
                .unwrap()
                .insert([7; 16], 0, genesis, end, list, n)
        }
        async fn reply_with(
            &mut self,
            peer: PeerIndex,
            filters: &[packed::Bytes],
            start: u64,
            count: u64,
            named: &HashMap<u64, packed::Byte32>,
        ) {
            let end = (start - 1 + count).min(filters.len() as u64);
            let response = packed::BlockFilters::new_builder()
                .start_number(start)
                .block_hashes(
                    (start..=end)
                        .map(|n| named.get(&n).cloned().unwrap_or_else(|| block_hash(n)))
                        .collect::<Vec<_>>(),
                )
                .filters(filters[start as usize - 1..end as usize].to_vec())
                .build();
            self.protocol
                .received(
                    self.nc.context(),
                    peer,
                    packed::BlockFilterMessage::new_builder()
                        .set(response)
                        .build()
                        .as_bytes(),
                )
                .await;
        }
        async fn drain_honest(&mut self, rounds: usize) {
            for _ in 0..rounds {
                self.notify().await;
                let requests = self.take_requests();
                if requests.is_empty() {
                    break;
                }
                for (peer, start) in requests {
                    self.reply(peer, start, 1000).await;
                }
            }
        }
        fn ranges(&self) -> Vec<(u64, Option<(u64, u64, Vec<[u8; 32]>)>)> {
            self.states()
                .iter()
                .map(|s| {
                    (
                        s.settled,
                        s.pending
                            .as_ref()
                            .map(|p| (p.start, p.end, p.matches.clone())),
                    )
                })
                .collect()
        }
    }

    impl Cohort {
        /// C (script 2, at 1500) leaves, A's part 1 (11..=1010) is answered by
        /// `filters`/`named`, C registers again: it can only join part 2.
        /// Returns the part-2 request.
        async fn part_one(
            &mut self,
            filters: &[packed::Bytes],
            named: &HashMap<u64, packed::Byte32>,
        ) -> (PeerIndex, u64) {
            let c = self.scripts.pop().unwrap();
            let status = || ScriptStatus {
                script: c.clone(),
                script_type: ScriptType::Lock,
                block_number: 1500,
            };
            self.storage()
                .update_filter_scripts(vec![status()], SetScriptsCommand::Delete);
            self.notify().await;
            let r = self.take_requests();
            assert_eq!(r.iter().map(|r| r.1).collect::<Vec<_>>(), vec![11]);
            self.reply_with(r[0].0, filters, 11, 1000, named).await;
            self.storage()
                .update_filter_scripts(vec![status()], SetScriptsCommand::Partial);
            self.scripts.push(c);
            let next = self.take_requests();
            assert_eq!(
                next.iter().map(|r| r.1).collect::<Vec<_>>(),
                vec![1011],
                "part 2 request"
            );
            next[0]
        }
    }

    async fn assert_untouched(cohort: &Cohort, settled: &[u64]) {
        let states = cohort.states();
        assert_eq!(states.len(), settled.len());
        for (s, n) in states.iter().zip(settled) {
            assert_eq!(s.settled, *n, "scan position moved");
            assert!(s.pending.is_none(), "matched range saved: {:?}", s.pending);
        }
        let mut cursors: Vec<u64> = cohort
            .storage()
            .get_filter_scripts()
            .iter()
            .map(|s| s.block_number)
            .collect();
        cursors.sort();
        let mut want = settled.to_vec();
        want.sort();
        assert_eq!(cursors, want, "filter script cursor moved");
        assert!(
            cohort
                .protocol
                .peers
                .scoped_matches
                .read()
                .unwrap()
                .is_empty(),
            "block numbers recorded"
        );
        assert!(
            cohort
                .protocol
                .peers
                .matched_blocks()
                .read()
                .await
                .is_empty(),
            "matched blocks queued"
        );
        let scheduler = cohort.protocol.scheduler.read().unwrap();
        for s in &states {
            assert!(!scheduler.holds_window(&s.identity), "partial window kept");
        }
    }

    fn assert_untouched_partial(cohort: &Cohort) {
        for s in cohort.states() {
            assert!(s.pending.is_none(), "saved before the window verified");
        }
        assert!(cohort
            .protocol
            .peers
            .scoped_matches
            .read()
            .unwrap()
            .is_empty());
    }

    fn hits(n: u64) -> Vec<usize> {
        match n {
            600 => vec![0, 1],
            1600 => vec![0, 2],
            1900 => vec![1],
            _ => vec![],
        }
    }

    fn honest_ranges() -> Vec<(u64, Option<(u64, u64, Vec<[u8; 32]>)>)> {
        vec![
            (10, Some((11, END, vec![hash32(600), hash32(1600)]))),
            (300, Some((301, END, vec![hash32(600), hash32(1900)]))),
            (1500, Some((1501, END, vec![hash32(1600)]))),
        ]
    }

    #[tokio::test]
    async fn failed_window_saves_no_member_then_recovers() {
        let mut cohort = Cohort::new("held-fail-members", &[10, 300, 1500], END, hits);
        cohort.install_checkpoint();
        assert!(cohort.hold(cohort.genuine_list()));
        let filters = cohort.filters.clone();
        let next = vec![cohort.part_one(&filters, &HashMap::new()).await];
        assert_untouched_partial(&cohort);
        let mut forged = cohort.filters.clone();
        forged[1599] = filter_with(&[]);
        cohort
            .reply_with(next[0].0, &forged, 1011, 1000, &HashMap::new())
            .await;
        assert_untouched(&cohort, &[10, 300, 1500]).await;
        assert!(cohort.hold(cohort.genuine_list()));
        cohort.protocol.scheduler.write().unwrap().expire();
        cohort.drain_honest(10).await;
        assert_eq!(cohort.ranges(), honest_ranges());
    }

    #[tokio::test]
    async fn forged_list_held_for_members_is_discarded() {
        let mut cohort = Cohort::new("held-forged-list-members", &[10, 300, 1500], END, hits);
        cohort.install_checkpoint();
        let mut forged = cohort.filters.clone();
        forged[599] = filter_with(&[]);
        let mut list = chain_from(&cohort.genesis(), &forged[..END as usize]);
        *list.last_mut().unwrap() = cohort.genuine_list().pop().unwrap();
        assert!(cohort.hold(list));
        let next = vec![cohort.part_one(&forged, &HashMap::new()).await];
        assert_untouched_partial(&cohort);
        assert!(cohort
            .protocol
            .scheduler
            .read()
            .unwrap()
            .holds_window(&cohort.states()[0].identity));
        cohort
            .reply_with(next[0].0, &forged, 1011, 1000, &HashMap::new())
            .await;
        assert_untouched(&cohort, &[10, 300, 1500]).await;
        assert!(cohort.hold(cohort.genuine_list()));
        cohort.protocol.scheduler.write().unwrap().expire();
        cohort.drain_honest(10).await;
        assert_eq!(cohort.ranges(), honest_ranges());
    }

    #[tokio::test]
    async fn lead_removed_mid_window() {
        let mut cohort = Cohort::new("held-lead-removed", &[10, 300, 1500], END, hits);
        cohort.install_checkpoint();
        assert!(cohort.hold(cohort.genuine_list()));
        let filters = cohort.filters.clone();
        let next = vec![cohort.part_one(&filters, &HashMap::new()).await];
        let lead = cohort.scripts[0].clone();
        cohort.storage().update_filter_scripts(
            vec![ScriptStatus {
                script: lead,
                script_type: ScriptType::Lock,
                block_number: 10,
            }],
            SetScriptsCommand::Delete,
        );
        cohort.scripts.remove(0);
        cohort.reply(next[0].0, 1011, 1000).await;
        assert_untouched(&cohort, &[300, 1500]).await;
        cohort.drain_honest(10).await;
        assert_eq!(cohort.ranges(), honest_ranges()[1..].to_vec());
    }

    #[tokio::test]
    async fn lead_reregistered_later_mid_window() {
        let mut cohort = Cohort::new("held-lead-rereg", &[10, 300, 1500], END, hits);
        cohort.install_checkpoint();
        assert!(cohort.hold(cohort.genuine_list()));
        let filters = cohort.filters.clone();
        let next = vec![cohort.part_one(&filters, &HashMap::new()).await];
        let lead = cohort.scripts[0].clone();
        let status = |n| ScriptStatus {
            script: lead.clone(),
            script_type: ScriptType::Lock,
            block_number: n,
        };
        cohort
            .storage()
            .update_filter_scripts(vec![status(10)], SetScriptsCommand::Delete);
        cohort
            .storage()
            .update_filter_scripts(vec![status(1200)], SetScriptsCommand::Partial);
        cohort.reply(next[0].0, 1011, 1000).await;
        assert!(cohort.states().iter().all(|s| s.pending.is_none()));
        cohort.drain_honest(10).await;
        assert_eq!(
            cohort.ranges(),
            vec![
                (1200, Some((1201, END, vec![hash32(1600)]))),
                (300, Some((301, END, vec![hash32(600), hash32(1900)]))),
                (1500, Some((1501, END, vec![hash32(1600)]))),
            ]
        );
    }

    #[tokio::test]
    async fn lead_reregistered_same_block_mid_window() {
        let mut cohort = Cohort::new("held-lead-rereg-same", &[10, 300, 1500], END, hits);
        cohort.install_checkpoint();
        assert!(cohort.hold(cohort.genuine_list()));
        let filters = cohort.filters.clone();
        let next = vec![cohort.part_one(&filters, &HashMap::new()).await];
        let lead = cohort.scripts[0].clone();
        let status = || ScriptStatus {
            script: lead.clone(),
            script_type: ScriptType::Lock,
            block_number: 10,
        };
        let before = cohort.states()[0].identity.clone();
        cohort
            .storage()
            .update_filter_scripts(vec![status()], SetScriptsCommand::Delete);
        cohort
            .storage()
            .update_filter_scripts(vec![status()], SetScriptsCommand::Partial);
        cohort.reply(next[0].0, 1011, 1000).await;
        cohort.drain_honest(10).await;
        assert_eq!(cohort.ranges(), honest_ranges());
    }

    #[tokio::test]
    async fn late_member_inside_received_part_scans_its_own_range() {
        let mut cohort = Cohort::new("held-late-inside", &[10, 300, 1500], END, hits);
        cohort.install_checkpoint();
        assert!(cohort.hold(cohort.genuine_list()));
        let filters = cohort.filters.clone();
        let next = vec![cohort.part_one(&filters, &HashMap::new()).await];
        let d = script(9);
        cohort.storage().update_filter_scripts(
            vec![ScriptStatus {
                script: d.clone(),
                script_type: ScriptType::Lock,
                block_number: 500,
            }],
            SetScriptsCommand::Partial,
        );
        cohort.scripts.push(d);
        for (peer, start) in next {
            cohort.reply(peer, start, 1000).await;
        }
        let d_state = cohort.states()[3].clone();
        assert_eq!(d_state.settled, 500, "D must not skip 501..1010");
        cohort.drain_honest(10).await;
        let ranges = cohort.ranges();
        assert_eq!(ranges[..3].to_vec(), honest_ranges());
        assert_eq!(ranges[3], (END, None));
    }

    #[tokio::test]
    async fn one_hash_named_for_two_members_in_part_two() {
        let mut cohort = Cohort::new("held-dup-across", &[10, 300, 1500], END, hits);
        cohort.install_checkpoint();
        assert!(cohort.hold(cohort.genuine_list()));
        let filters = cohort.filters.clone();
        let next = vec![cohort.part_one(&filters, &HashMap::new()).await];
        let mut named = HashMap::new();
        named.insert(1600, block_hash(1900));
        let filters = cohort.filters.clone();
        cohort
            .reply_with(next[0].0, &filters, 1011, 1000, &named)
            .await;
        assert_untouched(&cohort, &[10, 300, 1500]).await;
    }

    #[tokio::test]
    async fn one_hash_named_for_two_members_across_parts() {
        let mut cohort = Cohort::new("held-dup-peers", &[10, 300, 1500], END, hits);
        cohort.install_checkpoint();
        assert!(cohort.hold(cohort.genuine_list()));
        let mut named = HashMap::new();
        named.insert(600, block_hash(1900));
        let filters = cohort.filters.clone();
        let next = vec![cohort.part_one(&filters, &named).await];
        cohort.reply(next[0].0, 1011, 1000).await;
        assert_untouched(&cohort, &[10, 300, 1500]).await;
    }

    #[tokio::test]
    async fn script_carried_in_one_window_does_not_join_another() {
        // B is too far ahead of A to share its request; C sits above B.
        let mut cohort = Cohort::new("held-twice", &[10, 1200, 1500], END + 10, |n| {
            if n == 1600 {
                vec![0, 2]
            } else {
                vec![]
            }
        });
        cohort.install_checkpoint();
        assert!(cohort.hold(cohort.genuine_list()));
        cohort.notify().await;
        let requests = cohort.take_requests();
        assert_eq!(
            requests.iter().map(|r| r.1).collect::<Vec<_>>(),
            vec![1201, 11]
        );
        cohort.reply(requests[1].0, 11, 1000).await;
        let a_next = cohort.take_requests();
        assert_eq!(a_next.iter().map(|r| r.1).collect::<Vec<_>>(), vec![1011]);
        // B's short part reaches C, so B's window carries it.
        cohort.reply(requests[0].0, 1201, 400).await;
        assert!(cohort.take_requests().is_empty(), "A's request covers B");
        // A's window completes over C's next block and leaves C to B.
        cohort.reply(a_next[0].0, 1011, 1000).await;
        assert_eq!(
            cohort.ranges(),
            vec![
                (10, Some((11, END, vec![hash32(1600)]))),
                (1200, None),
                (1500, None),
            ]
        );
        let b_next = cohort.take_requests();
        assert_eq!(b_next.iter().map(|r| r.1).collect::<Vec<_>>(), vec![1601]);
        cohort.reply(b_next[0].0, 1601, 1000).await;
        assert_eq!(
            cohort.ranges()[2],
            (1500, Some((1501, END, vec![hash32(1600)])))
        );
        assert_eq!(cohort.states()[1].settled, END);
    }
}
