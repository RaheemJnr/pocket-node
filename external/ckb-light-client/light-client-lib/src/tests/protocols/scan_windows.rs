//! Checkpoint windows: scripts at or below the last checkpoint are scanned one
//! whole window at a time, verified against the stored checkpoints, and saved
//! in block order.
use std::{
    collections::{BTreeSet, HashMap},
    sync::Arc,
};

use ckb_network::{bytes::Bytes, CKBProtocolHandler, PeerIndex, SupportProtocols};
use ckb_types::{
    core::{BlockBuilder, EpochNumberWithFraction, HeaderBuilder, TransactionBuilder},
    packed::{self, Script},
    prelude::*,
    utilities::{calc_filter_hash, merkle_mountain_range::VerifiableHeader},
};
use rand::{rngs::StdRng, Rng, SeedableRng};

use crate::protocols::{
    FilterProtocol, Peers, ScanLimits, CHECK_POINT_INTERVAL, GET_BLOCK_FILTERS_TOKEN,
};
use crate::storage::scan::{ScanIdentity, ScanState, ScanStorage};
use crate::storage::{LightClientStorage, ScriptStatus, ScriptType, SetScriptsCommand};
use crate::tests::{
    prelude::*,
    utils::{MockChain, MockNetworkContext},
};

const W: u64 = CHECK_POINT_INTERVAL;

fn script(n: usize) -> Script {
    Script::new_builder()
        .args(Bytes::from((n as u32).to_be_bytes().to_vec()).pack())
        .build()
}

fn synthetic(number: u64) -> packed::Byte32 {
    let mut hash = [0u8; 32];
    hash[..8].copy_from_slice(&number.to_be_bytes());
    hash[31] = 0xaa;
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

/// A block paying every script that matches it.
fn block(number: u64, scripts: &[Script]) -> packed::Block {
    let tx = scripts
        .iter()
        .fold(TransactionBuilder::default(), |tx, lock| {
            tx.output(packed::CellOutput::new_builder().lock(lock.clone()).build())
                .output_data(Bytes::from(number.to_be_bytes().to_vec()).pack())
        })
        .build();
    BlockBuilder::default()
        .epoch(EpochNumberWithFraction::new(0, 0, 10000).full_value())
        .number(number)
        .transaction(tx)
        .build()
        .data()
}

struct Scan {
    chain: MockChain,
    protocol: FilterProtocol,
    peers: Arc<Peers>,
    nc: MockNetworkContext,
    filters: Vec<packed::Bytes>,
    hashes: Vec<packed::Byte32>,
    scripts: Vec<Script>,
    /// Blocks some script matches.
    blocks: HashMap<u64, packed::Block>,
    tip: u64,
    /// Block numbers each script's saved ranges named, in script order.
    found: Vec<BTreeSet<u64>>,
    /// Every filter request sent so far.
    sent: Vec<(PeerIndex, u64)>,
    hash_requests: Vec<u64>,
}

impl Scan {
    /// Scripts settled at `positions`, `peers` proved at `tip`, checkpoints for
    /// `windows` windows and filters for blocks 1..=tip.
    fn new(
        name: &str,
        positions: &[u64],
        tip: u64,
        windows: u32,
        peers: usize,
        hits: impl Fn(u64) -> Vec<usize>,
    ) -> Self {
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
        let mut blocks = HashMap::new();
        let filters: Vec<_> = (1..=tip)
            .map(|number| {
                let hit = hits(number);
                if hit.is_empty() {
                    return empty.clone();
                }
                let matched: Vec<_> = hit.iter().map(|i| scripts[*i].clone()).collect();
                blocks.insert(number, block(number, &matched));
                filter_with(
                    &matched
                        .iter()
                        .map(|s| s.calc_script_hash())
                        .collect::<Vec<_>>(),
                )
            })
            .collect();
        let mut parent = storage.get_last_check_point().1;
        let hashes: Vec<packed::Byte32> = filters
            .iter()
            .map(|data| {
                parent = calc_filter_hash(&parent, data).pack();
                parent.clone()
            })
            .collect();
        let peer_set: Arc<Peers> = chain.create_peers();
        let protocol = chain.create_filter_protocol(Arc::clone(&peer_set));
        let found = vec![BTreeSet::new(); scripts.len()];
        let mut scan = Self {
            chain,
            protocol,
            peers: peer_set,
            nc: MockNetworkContext::new(SupportProtocols::Filter),
            filters,
            hashes,
            scripts,
            blocks,
            tip,
            found,
            sent: Vec::new(),
            hash_requests: Vec::new(),
        };
        scan.move_line(windows);
        for id in 0..peers {
            scan.connect(PeerIndex::new(id + 3));
        }
        scan
    }

    /// Store checkpoints for the first `windows` windows.
    fn move_line(&mut self, windows: u32) {
        if windows > 0 {
            let points: Vec<_> = (1..=u64::from(windows))
                .map(|n| self.hashes[(n * W) as usize - 1].clone())
                .collect();
            self.storage().update_check_points(1, &points);
            self.storage().update_max_check_point_index(windows);
        }
    }

    fn connect(&mut self, peer: PeerIndex) {
        self.peers.add_peer(peer);
        self.peers
            .mock_prove_state(
                peer,
                VerifiableHeader::new(
                    HeaderBuilder::default()
                        .epoch(EpochNumberWithFraction::new(0, 0, 10000).full_value())
                        .number(self.tip)
                        .build(),
                    Default::default(),
                    None,
                    Default::default(),
                ),
            )
            .unwrap();
        self.tail_hashes(peer);
    }

    fn tail_hashes(&self, peer: PeerIndex) {
        let line = u64::from(self.storage().get_last_check_point().0) * W;
        self.peers.mock_latest_block_filter_hashes(
            peer,
            line,
            self.hashes[line as usize..].to_vec(),
        );
    }

    /// A new protocol over the same store, as after a restart.
    fn restart(&mut self) {
        let connected: Vec<_> = self
            .peers
            .get_all_prove_states()
            .into_iter()
            .map(|(peer, _)| peer)
            .collect();
        self.peers = self.chain.create_peers();
        self.protocol = self.chain.create_filter_protocol(Arc::clone(&self.peers));
        self.nc = MockNetworkContext::new(SupportProtocols::Filter);
        for peer in connected {
            self.connect(peer);
        }
    }

    fn storage(&self) -> &crate::storage::Storage {
        self.chain.client_storage()
    }

    fn states(&self) -> Vec<ScanState> {
        let mut states = self.storage().scan_states().unwrap().unwrap();
        states.sort_by_key(|s| self.index_of(s));
        states
    }

    fn index_of(&self, state: &ScanState) -> usize {
        self.scripts
            .iter()
            .position(|s| state.identity.suffix.starts_with(s.as_slice()))
            .expect("a known script")
    }

    /// No script has passed a block that matches it without naming it, and
    /// every saved range names exactly its matches.
    fn check_saved(&mut self, expected: &[BTreeSet<u64>], positions: &[u64], case: &str) {
        for state in self.states() {
            let at = self.index_of(&state);
            if let Some(range) = &state.pending {
                let named: BTreeSet<_> = range.matches.clone().into_iter().collect();
                let wanted: BTreeSet<[u8; 32]> = expected[at]
                    .range(range.start..=range.end)
                    .map(|n| self.hash_of(*n).as_slice().try_into().unwrap())
                    .collect();
                assert_eq!(named, wanted, "{case}: {}..={}", range.start, range.end);
                self.found[at].extend(expected[at].range(range.start..=range.end));
            }
            let passed = expected[at]
                .iter()
                .filter(|n| **n > positions[at] && **n <= state.settled);
            for number in passed {
                assert!(self.found[at].contains(number), "{case}: passed {number}");
            }
        }
    }

    fn settled(&self) -> Vec<u64> {
        self.states().iter().map(|s| s.settled).collect()
    }

    fn hash_of(&self, number: u64) -> packed::Byte32 {
        self.blocks
            .get(&number)
            .map_or_else(|| synthetic(number), |b| b.header().calc_header_hash())
    }

    /// One timer tick, as long after the last as a quiet scan waits.
    async fn tick(&mut self) {
        self.protocol.wake();
        self.protocol
            .notify(self.nc.context(), GET_BLOCK_FILTERS_TOKEN)
            .await;
    }

    /// Take the filter requests sent since the last call.
    fn take(&mut self) -> Vec<(PeerIndex, u64)> {
        let messages: Vec<_> = self.nc.sent_messages().borrow_mut().drain(..).collect();
        let mut requests = Vec::new();
        for (_, peer, data) in messages {
            let Ok(message) = packed::BlockFilterMessageReader::from_slice(&data) else {
                continue;
            };
            match message.to_enum() {
                packed::BlockFilterMessageUnionReader::GetBlockFilters(r) => {
                    requests.push((peer, r.start_number().unpack()))
                }
                packed::BlockFilterMessageUnionReader::GetBlockFilterHashes(r) => {
                    self.hash_requests.push(r.start_number().unpack())
                }
                _ => {}
            }
        }
        self.sent.extend(requests.iter().cloned());
        requests
    }

    async fn reply_filters(
        &mut self,
        peer: PeerIndex,
        start: u64,
        count: u64,
        filters: &[packed::Bytes],
    ) {
        let end = (start - 1 + count).min(filters.len() as u64);
        let response = packed::BlockFilters::new_builder()
            .start_number(start)
            .block_hashes((start..=end).map(|n| self.hash_of(n)).collect::<Vec<_>>())
            .filters(filters[start as usize - 1..end as usize].to_vec())
            .build();
        let message = packed::BlockFilterMessage::new_builder()
            .set(response)
            .build()
            .as_bytes();
        self.protocol
            .received(self.nc.context(), peer, message)
            .await;
    }

    async fn reply(&mut self, peer: PeerIndex, start: u64, count: u64) {
        let filters = self.filters.clone();
        self.reply_filters(peer, start, count, &filters).await;
    }

    /// Note what the saved ranges name, then prove and deliver their blocks.
    async fn deliver(&mut self) {
        let mut wanted = Vec::new();
        for (at, state) in self.states().iter().enumerate() {
            let Some(range) = &state.pending else {
                continue;
            };
            for hash in &range.matches {
                let (number, block) = self
                    .blocks
                    .iter()
                    .find(|(_, b)| b.header().calc_header_hash().as_slice() == hash)
                    .expect("matched block");
                assert!(*number >= range.start && *number <= range.end);
                self.found[at].insert(*number);
                wanted.push(block.clone());
            }
        }
        if wanted.is_empty() {
            return;
        }
        let mut matched = self.peers.matched_blocks().write().await;
        let hashes: Vec<_> = wanted
            .iter()
            .map(|b| b.header().calc_header_hash())
            .collect();
        self.peers.mark_matched_blocks_proved(&mut matched, &hashes);
        for block in wanted {
            self.peers.add_block(&mut matched, block);
        }
    }

    fn done(&self) -> bool {
        self.states()
            .iter()
            .all(|s| s.settled == self.tip && s.pending.is_none())
    }

    /// Answer every request with up to `count` filters until the tip.
    async fn run(&mut self, count: u64) {
        for _ in 0..10_000 {
            self.tick().await;
            let requests = self.take();
            for (peer, start) in requests {
                self.reply(peer, start, count).await;
            }
            self.deliver().await;
            if self.done() {
                return;
            }
        }
        panic!("scan did not finish: {:?}", self.settled());
    }

    /// Blocks from each script's start on that the filters match for it alone,
    /// checked one script and one block at a time.
    fn expected(&self, positions: &[u64]) -> Vec<BTreeSet<u64>> {
        self.scripts
            .iter()
            .zip(positions)
            .map(|(script, start)| {
                (start + 1..=self.tip)
                    .filter(|n| {
                        let one = packed::BlockFilters::new_builder()
                            .start_number(*n)
                            .block_hashes(vec![self.hash_of(*n)])
                            .filters(vec![self.filters[*n as usize - 1].clone()])
                            .build();
                        !self
                            .protocol
                            .check_filters_for_hashes(one, 1, &[script.calc_script_hash()])
                            .unwrap()
                            .is_empty()
                    })
                    .collect()
            })
            .collect()
    }
}

fn no_hits(_: u64) -> Vec<usize> {
    Vec::new()
}

#[tokio::test]
async fn no_hash_requests_below_the_line() {
    let mut scan = Scan::new("windows-no-hashes", &[0], 6 * W, 5, 2, no_hits);
    scan.run(1000).await;
    assert!(
        scan.hash_requests.iter().all(|start| *start > 5 * W),
        "{:?}",
        scan.hash_requests
    );
    assert_eq!(scan.settled(), vec![6 * W]);
}

#[tokio::test]
async fn cut_short_replies_settle_every_window() {
    let mut scan = Scan::new("windows-cut-short", &[0], 3 * W, 3, 2, no_hits);
    scan.run(300).await;
    for window in 0..3 {
        let requests = scan
            .sent
            .iter()
            .filter(|(_, start)| (start - 1) / W == window)
            .count();
        assert!(requests as u64 <= W.div_ceil(300) + 1, "{requests}");
    }
}

#[tokio::test]
async fn replies_too_short_for_the_request_limit_still_complete() {
    let mut scan = Scan::new("windows-tiny-replies", &[0], W, 1, 2, no_hits);
    scan.run(60).await;
}

#[tokio::test]
async fn disconnect_mid_window_finishes_on_another_peer() {
    let mut scan = Scan::new("windows-disconnect", &[0], 2 * W, 2, 2, |n| {
        if n % 700 == 0 {
            vec![0]
        } else {
            vec![]
        }
    });
    scan.tick().await;
    let first = scan.take();
    scan.reply(first[0].0, first[0].1, 1000).await;
    let gone = first[0].0;
    scan.protocol.disconnected(scan.nc.context(), gone).await;
    scan.peers.remove_peer(gone).await;
    // The other peer still answers what it was asked before.
    for (peer, start) in first.into_iter().filter(|(peer, _)| *peer != gone) {
        scan.reply(peer, start, 1000).await;
    }
    scan.run(1000).await;
    assert_eq!(scan.found, scan.expected(&[0]));
}

#[tokio::test]
async fn slow_peer_window_finishes_elsewhere_and_its_late_reply_is_ignored() {
    let mut scan = Scan::new("windows-slow", &[0], W, 1, 2, no_hits);
    scan.tick().await;
    let slow = scan.take();
    scan.protocol.fetcher.write().unwrap().age();
    scan.run(1000).await;
    assert!(scan.sent.iter().any(|(peer, _)| *peer != slow[0].0));
    scan.reply(slow[0].0, slow[0].1, 1000).await;
    assert!(scan.nc.not_banned(slow[0].0));
    assert_eq!(scan.settled(), vec![W]);
}

#[tokio::test]
async fn scripts_at_different_heights_match_only_in_their_own_range() {
    let positions = [300, 2_500, 7_000];
    let mut scan = Scan::new("windows-heights", &positions, 4 * W + 100, 4, 3, |n| {
        match n {
            // In each script's range and below it.
            200 | 400 => vec![0],
            2_400 | 2_600 => vec![1],
            6_900 | 7_100 => vec![2],
            8_050 => vec![0, 1, 2],
            _ => vec![],
        }
    });
    scan.run(1000).await;
    assert_eq!(scan.found, scan.expected(&positions));
    assert_eq!(scan.found[0], BTreeSet::from([400, 8_050]));
    assert_eq!(scan.found[1], BTreeSet::from([2_600, 8_050]));
    assert_eq!(scan.found[2], BTreeSet::from([7_100, 8_050]));
}

#[tokio::test]
async fn matched_window_goes_through_proofs() {
    let mut scan = Scan::new("windows-proofs", &[0], 3 * W, 3, 2, |n| {
        if n == 100 {
            vec![0]
        } else {
            vec![]
        }
    });
    scan.tick().await;
    for (peer, start) in scan.take() {
        scan.reply(peer, start, 1000).await;
    }
    let state = &scan.states()[0];
    assert_eq!(state.settled, 0);
    assert_eq!(
        state.pending.as_ref().map(|r| (r.start, r.end)),
        Some((1, W))
    );
    assert!(scan
        .peers
        .matched_blocks()
        .read()
        .await
        .contains_key(&scan.hash_of(100).unpack()));
    // The next windows verify meanwhile, and are saved once the block is in.
    assert_eq!(scan.protocol.fetcher.read().unwrap().verified(), vec![1, 2]);
    assert_eq!(scan.settled(), vec![0]);
    scan.deliver().await;
    scan.tick().await;
    assert_eq!(scan.settled(), vec![3 * W]);
}

#[tokio::test]
async fn late_registration_is_scanned_from_its_own_start() {
    let mut scan = Scan::new(
        "windows-late-registration",
        &[0, 1_000],
        2 * W,
        2,
        2,
        |n| match n {
            500 | 1_500 => vec![1],
            _ => vec![],
        },
    );
    let status = || ScriptStatus {
        script: script(1),
        script_type: ScriptType::Lock,
        block_number: 1_000,
    };
    // Registered only after the first window was asked for.
    scan.storage()
        .update_filter_scripts(vec![status()], SetScriptsCommand::Delete);
    scan.tick().await;
    let first = scan.take();
    scan.storage()
        .update_filter_scripts(vec![status()], SetScriptsCommand::Partial);
    for (peer, start) in first {
        scan.reply(peer, start, 1000).await;
    }
    scan.run(1000).await;
    assert_eq!(scan.found[1], BTreeSet::from([1_500]));
}

#[tokio::test]
async fn line_moves_up_mid_run() {
    let positions = [0, W];
    let tip = 4 * W + 50;
    let mut scan = Scan::new("windows-line-moves", &positions, tip, 2, 2, |n| {
        if n % 900 == 0 {
            vec![0, 1]
        } else {
            vec![]
        }
    });
    scan.tick().await;
    let first = scan.take();
    assert!(!first.is_empty() && first.iter().all(|(_, start)| *start <= 2 * W));
    scan.move_line(4);
    for peer in [3, 4] {
        scan.tail_hashes(PeerIndex::new(peer));
    }
    for (peer, start) in first {
        scan.reply(peer, start, 1000).await;
    }
    scan.run(1000).await;
    assert_eq!(scan.found, scan.expected(&positions));
}

#[tokio::test]
async fn several_peers_get_windows_on_the_first_pass() {
    let mut scan = Scan::new("windows-first-pass", &[0], 10 * W, 10, 4, no_hits);
    scan.tick().await;
    let requests = scan.take();
    assert_eq!(requests.len(), 12, "six windows, both halves of each");
    let peers: BTreeSet<_> = requests.iter().map(|(p, _)| p.value()).collect();
    assert!(peers.len() >= 3, "{peers:?}");
}

#[tokio::test]
async fn out_of_order_replies_settle_in_block_order() {
    let mut scan = Scan::new("windows-out-of-order", &[0], 3 * W, 3, 4, no_hits);
    scan.tick().await;
    let requests = scan.take();
    assert_eq!(requests.len(), 6);
    for (peer, start) in requests.iter().rev() {
        assert_eq!(scan.settled(), vec![0], "nothing before the first window");
        scan.reply(*peer, *start, 1000).await;
    }
    assert_eq!(scan.settled(), vec![3 * W]);
}

#[tokio::test]
async fn a_silent_window_does_not_hold_up_the_others() {
    let mut scan = Scan::new("windows-one-silent", &[0], 4 * W, 4, 4, no_hits);
    scan.tick().await;
    let requests = scan.take();
    for (peer, start) in requests.iter().filter(|(_, start)| *start > W) {
        scan.reply(*peer, *start, 1000).await;
    }
    assert_eq!(scan.protocol.fetcher.read().unwrap().verified().len(), 3);
    assert_eq!(scan.settled(), vec![0]);
    // The delayed replies are still good after all the others.
    for (peer, start) in requests.iter().filter(|(_, start)| *start <= W) {
        scan.reply(*peer, *start, 1000).await;
    }
    assert_eq!(scan.settled(), vec![4 * W]);
}

#[tokio::test]
async fn crash_between_verify_and_settle_loses_only_unsaved_windows() {
    let mut scan = Scan::new("windows-crash", &[0], 4 * W, 4, 4, |n| {
        if n % 1_500 == 0 {
            vec![0]
        } else {
            vec![]
        }
    });
    scan.tick().await;
    for (peer, start) in scan.take() {
        scan.reply(peer, start, 1000).await;
    }
    // The first window waits for its block; later ones verified behind it.
    let state = scan.states().remove(0);
    assert_eq!(state.settled, 0);
    assert_eq!(state.pending.map(|r| r.end), Some(W));
    for (peer, start) in scan.take() {
        scan.reply(peer, start, 1000).await;
    }
    assert_eq!(
        scan.protocol.fetcher.read().unwrap().verified(),
        vec![1, 2, 3]
    );
    scan.restart();
    assert_eq!(scan.settled(), vec![0]);
    scan.run(1000).await;
    assert_eq!(scan.found, scan.expected(&[0]));
}

#[tokio::test]
async fn randomized_equivalence() {
    for seed in 0..8u64 {
        let mut rng = StdRng::seed_from_u64(seed);
        let tip = 4 * W + 300;
        let positions: Vec<u64> = (0..5).map(|_| rng.gen_range(0..3 * W)).collect();
        let hits: HashMap<u64, Vec<usize>> = (0..25)
            .map(|_| {
                let scripts = (0..positions.len()).filter(|_| rng.gen_bool(0.3)).collect();
                (rng.gen_range(1..=tip), scripts)
            })
            .collect();
        let mut scan = Scan::new(
            &format!("windows-random-{seed}"),
            &positions,
            tip,
            4,
            4,
            |n| hits.get(&n).cloned().unwrap_or_default(),
        );
        let mut waiting = Vec::new();
        let mut steps = 0;
        while !scan.done() {
            steps += 1;
            assert!(steps < 5_000, "seed {seed}: {:?}", scan.settled());
            if waiting.is_empty() || rng.gen_bool(0.05) {
                scan.tick().await;
            }
            waiting.extend(scan.take());
            if !waiting.is_empty() {
                let (peer, start) = waiting.swap_remove(rng.gen_range(0..waiting.len()));
                let count = if rng.gen_bool(0.3) {
                    rng.gen_range(100..1000)
                } else {
                    1000
                };
                scan.reply(peer, start, count).await;
            }
            if rng.gen_bool(0.3) || waiting.is_empty() {
                scan.deliver().await;
            }
        }
        assert_eq!(scan.found, scan.expected(&positions), "seed {seed}");
    }
}

#[tokio::test]
async fn a_wallet_at_the_tip_passes_less_often() {
    let mut scan = Scan::new("windows-idle", &[0], W, 1, 2, no_hits);
    scan.run(1000).await;
    scan.tick().await;
    scan.take();
    // Something to do again, right after a pass that found nothing.
    let status = ScriptStatus {
        script: script(0),
        script_type: ScriptType::Lock,
        block_number: 0,
    };
    scan.storage()
        .update_filter_scripts(vec![status], SetScriptsCommand::All);
    scan.protocol
        .notify(scan.nc.context(), GET_BLOCK_FILTERS_TOKEN)
        .await;
    assert_eq!(scan.take(), vec![], "waits for the slower cadence");
    scan.tick().await;
    assert!(!scan.take().is_empty());
    // With windows outstanding every tick passes.
    scan.protocol.fetcher.write().unwrap().age();
    scan.protocol
        .notify(scan.nc.context(), GET_BLOCK_FILTERS_TOKEN)
        .await;
    assert!(!scan.take().is_empty());
}

#[tokio::test]
async fn a_clock_moved_backwards_does_not_stop_the_idle_pass() {
    let mut scan = Scan::new("windows-idle-clock", &[0], W, 1, 2, no_hits);
    scan.run(1000).await;
    scan.tick().await;
    scan.take();
    let status = ScriptStatus {
        script: script(0),
        script_type: ScriptType::Lock,
        block_number: 0,
    };
    scan.storage()
        .update_filter_scripts(vec![status], SetScriptsCommand::All);
    // The last pass looks an hour ahead of the clock.
    scan.protocol.set_last_pass_ahead(3_600_000);
    scan.protocol
        .notify(scan.nc.context(), GET_BLOCK_FILTERS_TOKEN)
        .await;
    assert!(!scan.take().is_empty(), "passes despite the clock going back");
}

#[tokio::test]
async fn unasked_replies_cannot_stall_a_window() {
    let mut scan = Scan::new("windows-unasked", &[0], W, 1, 2, no_hits);
    scan.tick().await;
    let quiet = scan.take()[0].0;
    for _ in 0..40 {
        scan.protocol.fetcher.write().unwrap().age();
        scan.tick().await;
        let honest: Vec<_> = scan.take().into_iter().filter(|r| r.0 != quiet).collect();
        // The other peer never answers what it is asked, but keeps sending.
        scan.reply(quiet, 1, 1).await;
        scan.reply(quiet, W / 2 + 1, 1).await;
        for (peer, start) in honest {
            scan.reply(peer, start, 1000).await;
        }
        if scan.done() {
            return;
        }
    }
    panic!("the window never settled: {:?}", scan.settled());
}

/// Random runs against a peer that never answers, one that serves filters
/// with the matches left out, replies that are lost or late or were never
/// asked for, a script registered part way and checkpoints that move up.
#[tokio::test]
async fn randomized_equivalence_with_unreliable_peers() {
    for seed in 0..32u64 {
        let case = format!("seed {seed}");
        let mut rng = StdRng::seed_from_u64(1_000 + seed);
        let tip = 4 * W + 300;
        let positions: Vec<u64> = (0..4).map(|_| rng.gen_range(0..2 * W)).collect();
        let hits: HashMap<u64, Vec<usize>> = (0..60)
            .map(|_| {
                let scripts = (0..positions.len()).filter(|_| rng.gen_bool(0.3)).collect();
                (rng.gen_range(1..=tip), scripts)
            })
            .collect();
        let mut scan = Scan::new(
            &format!("windows-unreliable-{seed}"),
            &positions,
            tip,
            2,
            4,
            |n| hits.get(&n).cloned().unwrap_or_default(),
        );
        let expected = scan.expected(&positions);
        let forged = vec![filter_with(&[]); tip as usize];
        let (silent, liar) = (PeerIndex::new(3), PeerIndex::new(4));
        let late_one = || ScriptStatus {
            script: script(3),
            script_type: ScriptType::Lock,
            block_number: positions[3],
        };
        scan.storage()
            .update_filter_scripts(vec![late_one()], SetScriptsCommand::Delete);
        let register_at = rng.gen_range(1..60);
        let line_moves_at = rng.gen_range(1..60);
        let mut waiting = Vec::new();
        let mut old = Vec::new();
        let mut step = 0;
        while step <= register_at || step <= line_moves_at || !scan.done() {
            step += 1;
            assert!(step < 5_000, "{case}: {:?}", scan.settled());
            if step == register_at {
                scan.storage()
                    .update_filter_scripts(vec![late_one()], SetScriptsCommand::Partial);
            }
            if step == line_moves_at {
                scan.move_line(4);
                for peer in 3..7 {
                    scan.tail_hashes(PeerIndex::new(peer));
                }
            }
            if waiting.is_empty() || rng.gen_bool(0.1) {
                scan.tick().await;
                scan.check_saved(&expected, &positions, &case);
            }
            waiting.extend(scan.take());
            if waiting.is_empty() || rng.gen_bool(0.08) {
                // Time passes: what is outstanding is now overdue.
                scan.protocol.fetcher.write().unwrap().age();
                scan.protocol.scheduler.write().unwrap().expire();
                scan.protocol
                    .requested_hashes
                    .write()
                    .unwrap()
                    .age(crate::types::Duration::from_secs(60));
            }
            let reply = if !old.is_empty() && rng.gen_bool(0.1) {
                // Lost, or late.
                Some(old.swap_remove(rng.gen_range(0..old.len())))
            } else if rng.gen_bool(0.1) {
                // Never asked for.
                let peer = PeerIndex::new(rng.gen_range(3..7));
                Some((peer, rng.gen_range(0..8) * (W / 2) + 1))
            } else if !waiting.is_empty() {
                let next = waiting.swap_remove(rng.gen_range(0..waiting.len()));
                if next.0 == silent || rng.gen_bool(0.1) {
                    old.push(next);
                    None
                } else {
                    Some(next)
                }
            } else {
                None
            };
            if let Some((peer, start)) = reply.filter(|(peer, _)| *peer != silent) {
                let count = if rng.gen_bool(0.3) {
                    rng.gen_range(100..1000)
                } else {
                    1000
                };
                // Below the line only. Above it a forged reply gets its peer
                // banned, and this mock network would keep it connected.
                let line = u64::from(scan.storage().get_last_check_point().0) * W;
                if peer == liar && start <= line {
                    scan.reply_filters(peer, start, count, &forged).await;
                } else {
                    scan.reply(peer, start, count).await;
                }
                scan.check_saved(&expected, &positions, &case);
            }
            if rng.gen_bool(0.3) || waiting.is_empty() {
                scan.deliver().await;
                scan.tick().await;
                scan.check_saved(&expected, &positions, &case);
            }
        }
        assert_eq!(scan.found, expected, "{case}");
        assert!(scan.nc.not_banned(PeerIndex::new(5)), "{case}");
        assert!(scan.nc.not_banned(PeerIndex::new(6)), "{case}");
    }
}

#[tokio::test]
async fn limits_changed_mid_run_lose_and_repeat_nothing() {
    let mut scan = Scan::new("windows-limits", &[0], 20 * W, 20, 8, |n| {
        if n % 3_100 == 0 {
            vec![0]
        } else {
            vec![]
        }
    });
    let limits = Arc::new(std::sync::RwLock::new(ScanLimits::default()));
    let (peers, storage) = (Arc::clone(&scan.peers), scan.storage().clone());
    scan.protocol = FilterProtocol::new(storage, peers).with_limits(Arc::clone(&limits));
    scan.tick().await;
    let mut waiting = scan.take();
    assert_eq!(waiting.len(), 12);
    *limits.write().unwrap() = ScanLimits::from_requested(16, 6, 40, 40, 0);
    scan.tick().await;
    waiting.extend(scan.take());
    assert_eq!(waiting.len(), 32, "raised limits are used at once");
    *limits.write().unwrap() = ScanLimits::MIN;
    for (peer, start) in waiting {
        scan.reply(peer, start, 1000).await;
    }
    scan.run(1000).await;
    assert_eq!(scan.found, scan.expected(&[0]));
    let mut asked: Vec<_> = scan.sent.iter().map(|(_, start)| *start).collect();
    asked.retain(|start| *start <= 20 * W);
    asked.sort_unstable();
    let total = asked.len();
    asked.dedup();
    assert_eq!(asked.len(), total, "no window is fetched twice");
}
