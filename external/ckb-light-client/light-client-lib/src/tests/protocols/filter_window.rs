//! Filter progress below the last checkpoint is saved one whole window at a
//! time. Every message here answers a request the protocol actually sent.
//!
//! A store with per-script scan states verifies each window against the stored
//! checkpoints. A store without them still checks filters against a hash list,
//! so the tests about who supplied the hashes use that store.
use std::{collections::HashMap, sync::Arc};

use ckb_network::{bytes::Bytes, CKBProtocolHandler, PeerIndex, SupportProtocols};
use ckb_types::{
    core::{BlockBuilder, EpochNumberWithFraction, HeaderBuilder, TransactionBuilder},
    packed::{self, Script},
    prelude::*,
    utilities::{calc_filter_hash, merkle_mountain_range::VerifiableHeader},
};
use golomb_coded_set::{GCSFilterWriter, SipHasher24Builder, M, P};

use crate::{
    protocols::{
        FilterProtocol, Peers, CHECK_POINT_INTERVAL, GET_BLOCK_FILTERS_TOKEN,
        GET_BLOCK_FILTER_HASHES_TOKEN,
    },
    storage::{
        scan::{ScanIdentity, ScanState, ScanStorage},
        LightClientStorage, ScriptStatus, ScriptType, SetScriptsCommand,
    },
    tests::{
        prelude::*,
        utils::{MockChain, MockNetworkContext},
    },
};

const INTERVAL: usize = CHECK_POINT_INTERVAL as usize;
/// Block whose genuine filter contains the wallet script, in the first half.
const FIRST: u64 = 500;
/// The same, in the second half.
const SECOND: u64 = 1500;

fn filter(element: &[u8]) -> packed::Bytes {
    let mut data = Vec::new();
    let mut writer = GCSFilterWriter::new(&mut data, SipHasher24Builder::new(0, 0), M, P);
    writer.add_element(element);
    writer.finish().unwrap();
    Bytes::from(data).pack()
}

fn chain_hashes(parent: &packed::Byte32, filters: &[packed::Bytes]) -> Vec<packed::Byte32> {
    let mut parent = parent.clone();
    filters
        .iter()
        .map(|data| {
            parent = calc_filter_hash(&parent, data).pack();
            parent.clone()
        })
        .collect()
}

fn block_hash(number: u64) -> packed::Byte32 {
    let mut hash = [0u8; 32];
    hash[..8].copy_from_slice(&number.to_be_bytes());
    packed::Byte32::new(hash)
}

fn message<T: Into<packed::BlockFilterMessageUnion>>(content: T) -> Bytes {
    packed::BlockFilterMessage::new_builder()
        .set(content)
        .build()
        .as_bytes()
}

struct Fixture {
    chain: MockChain,
    genesis: packed::Byte32,
    genuine: Vec<packed::Bytes>,
    other: Vec<packed::Bytes>,
}

impl Fixture {
    /// One checkpoint window behind a stored checkpoint, one registered script
    /// scanned through `settled`. `scoped == false` leaves the pre-scoped store.
    fn new(name: &str, settled: u64, scoped: bool) -> Self {
        let chain = MockChain::new_with_dummy_pow(name);
        let script = Script::new_builder()
            .args(Bytes::from_static(b"wallet").pack())
            .build();
        let other = vec![filter(b"unrelated"); INTERVAL];
        let mut genuine = other.clone();
        for number in [FIRST, SECOND] {
            genuine[number as usize - 1] = filter(script.calc_script_hash().as_slice());
        }
        let storage = chain.client_storage();
        let genesis = storage.get_last_check_point().1;
        let end = chain_hashes(&genesis, &genuine).pop().unwrap();
        storage.update_check_points(1, &[end]);
        storage.update_max_check_point_index(1);
        storage.update_filter_scripts(
            vec![ScriptStatus {
                script: script.clone(),
                script_type: ScriptType::Lock,
                block_number: settled,
            }],
            SetScriptsCommand::All,
        );
        if scoped {
            let id = ScanIdentity::registered(storage, &script, ScriptType::Lock).unwrap();
            storage
                .install_scan_states(
                    [7; 16],
                    vec![ScanState::settled(id, [7; 16], settled, settled)],
                )
                .unwrap();
        } else {
            storage.update_min_filtered_block_number(settled);
        }
        Self {
            chain,
            genesis,
            genuine,
            other,
        }
    }

    fn genuine_hashes(&self) -> Vec<packed::Byte32> {
        chain_hashes(&self.genesis, &self.genuine)
    }

    /// A list that must not verify as a whole window.
    fn forged_hashes(&self) -> Vec<packed::Byte32> {
        let mut hashes = chain_hashes(&self.genesis, &self.other);
        *hashes.last_mut().unwrap() = self.genuine_hashes().pop().unwrap();
        hashes
    }

    fn state(&self) -> ScanState {
        self.chain
            .client_storage()
            .scan_states()
            .unwrap()
            .unwrap()
            .remove(0)
    }

    fn connect(&self, peers: &Peers, peer: PeerIndex, tip: u64) {
        peers.add_peer(peer);
        peers
            .mock_prove_state(
                peer,
                VerifiableHeader::new(
                    HeaderBuilder::default()
                        .epoch(EpochNumberWithFraction::new(0, 0, 10000).full_value())
                        .number(tip)
                        .build(),
                    Default::default(),
                    None,
                    Default::default(),
                ),
            )
            .unwrap();
    }
}

struct Session {
    nc: MockNetworkContext,
    peers: Arc<Peers>,
    protocol: FilterProtocol,
    /// Block hash sent for a position, where it is not the synthetic one.
    named: HashMap<u64, packed::Byte32>,
}

impl Session {
    fn new(fixture: &Fixture) -> Self {
        let peers = fixture.chain.create_peers();
        let protocol = fixture.chain.create_filter_protocol(Arc::clone(&peers));
        Self {
            nc: MockNetworkContext::new(SupportProtocols::Filter),
            peers,
            protocol,
            named: HashMap::new(),
        }
    }

    fn last_request(&self, hashes: bool) -> (PeerIndex, u64) {
        self.nc
            .sent_messages()
            .borrow()
            .iter()
            .rev()
            .find_map(|(_, peer, data)| {
                let start = match packed::BlockFilterMessageReader::from_slice(data)
                    .ok()?
                    .to_enum()
                {
                    // Only the window below the checkpoint, not the tail.
                    packed::BlockFilterMessageUnionReader::GetBlockFilterHashes(r)
                        if hashes && Unpack::<u64>::unpack(&r.start_number()) == 1 =>
                    {
                        1
                    }
                    packed::BlockFilterMessageUnionReader::GetBlockFilters(r) if !hashes => {
                        r.start_number().unpack()
                    }
                    _ => return None,
                };
                Some((*peer, start))
            })
            .expect("request sent")
    }

    /// Ask for the window's hashes and answer with `hashes`.
    async fn supply_hashes(&mut self, fixture: &Fixture, hashes: Vec<packed::Byte32>) -> PeerIndex {
        self.protocol
            .notify(self.nc.context(), GET_BLOCK_FILTER_HASHES_TOKEN)
            .await;
        let (peer, start) = self.last_request(true);
        let content = packed::BlockFilterHashes::new_builder()
            .start_number(start)
            .parent_block_filter_hash(fixture.genesis.clone())
            .block_filter_hashes(hashes)
            .build();
        self.protocol
            .received(self.nc.context(), peer, message(content))
            .await;
        peer
    }

    /// The peer last asked for filters from `start`.
    fn asked(&self, start: u64) -> PeerIndex {
        self.window_requests()
            .into_iter()
            .rev()
            .find(|(_, from)| *from == start)
            .map(|(peer, _)| peer)
            .expect("request sent")
    }

    fn window_requests(&self) -> Vec<(PeerIndex, u64)> {
        self.nc
            .sent_messages()
            .borrow()
            .iter()
            .filter_map(|(_, peer, data)| {
                match packed::BlockFilterMessageReader::from_slice(data)
                    .ok()?
                    .to_enum()
                {
                    packed::BlockFilterMessageUnionReader::GetBlockFilters(r) => {
                        Some((*peer, r.start_number().unpack()))
                    }
                    _ => None,
                }
            })
            .collect()
    }

    /// One timer tick, as long after the last as a quiet scan waits.
    async fn tick(&mut self) {
        self.protocol.wake();
        self.protocol
            .notify(self.nc.context(), GET_BLOCK_FILTERS_TOKEN)
            .await;
    }

    /// Ask for filters and answer the request with `filters[start-1..][..count]`.
    async fn supply_filters(&mut self, filters: &[packed::Bytes], start: u64, count: u64) {
        self.tick().await;
        let peer = self.asked(start);
        self.reply(peer, filters, start, count).await;
    }

    /// Both halves of the window.
    async fn supply_window(&mut self, filters: &[packed::Bytes]) {
        self.supply_filters(filters, 1, 1000).await;
        self.supply_filters(filters, 1001, 1000).await;
    }

    async fn reply(&mut self, peer: PeerIndex, filters: &[packed::Bytes], start: u64, count: u64) {
        let range = start..start + count;
        let content = packed::BlockFilters::new_builder()
            .start_number(start)
            .block_hashes(
                range
                    .clone()
                    .map(|n| self.named.get(&n).cloned().unwrap_or_else(|| block_hash(n)))
                    .collect::<Vec<_>>(),
            )
            .filters(
                range
                    .map(|n| filters[n as usize - 1].clone())
                    .collect::<Vec<_>>(),
            )
            .build();
        self.protocol
            .received(self.nc.context(), peer, message(content))
            .await;
    }

    fn expire(&self) {
        self.protocol.scheduler.write().unwrap().expire();
        self.protocol.fetcher.write().unwrap().age();
    }

    /// A session whose peers ban on the first bad message.
    fn strict(fixture: &Fixture) -> Self {
        let storage = fixture.chain.client_storage();
        let peers = Arc::new(Peers::new(
            1,
            CHECK_POINT_INTERVAL,
            storage.get_last_check_point(),
            0,
        ));
        let protocol = fixture.chain.create_filter_protocol(Arc::clone(&peers));
        Self {
            nc: MockNetworkContext::new(SupportProtocols::Filter),
            peers,
            protocol,
            named: HashMap::new(),
        }
    }

    async fn cached_len(&self) -> usize {
        self.peers.get_cached_block_filter_hashes().await.1.len()
    }
}

/// Whether matches of the window were saved, waiting for their blocks.
fn matched(fixture: &Fixture) -> bool {
    let storage = fixture.chain.client_storage();
    if storage.scan_states().unwrap().is_some() {
        fixture.state().pending.is_some()
    } else {
        storage.get_earliest_matched_blocks().is_some()
    }
}

fn assert_nothing_saved(fixture: &Fixture, settled: u64) {
    let storage = fixture.chain.client_storage();
    if storage.scan_states().unwrap().is_some() {
        let state = fixture.state();
        assert_eq!(state.settled, settled, "scan position moved");
        assert!(state.pending.is_none(), "matched bookkeeping saved");
    } else {
        assert_eq!(storage.get_min_filtered_block_number(), settled);
        assert!(storage.get_earliest_matched_blocks().is_none());
    }
    assert_eq!(storage.get_filter_scripts()[0].block_number, settled);
}

const SUPPLIER: fn() -> PeerIndex = || PeerIndex::new(1);
const SENDER: fn() -> PeerIndex = || PeerIndex::new(2);

/// One peer supplies the hashes and leaves, another serves the filters. The
/// supplier proves too low a tip to be asked for filters meanwhile.
async fn split_peers(fixture: &Fixture, session: &mut Session, hashes: Vec<packed::Byte32>) {
    fixture.connect(&session.peers, SUPPLIER(), 0);
    assert_eq!(session.supply_hashes(fixture, hashes).await, SUPPLIER());
    session.peers.remove_peer(SUPPLIER()).await;
    fixture.connect(&session.peers, SENDER(), 4000);
}

#[tokio::test]
async fn forged_window_is_rejected() {
    let fixture = Fixture::new("window-forged", 0, false);
    let mut session = Session::new(&fixture);
    split_peers(&fixture, &mut session, fixture.forged_hashes()).await;
    assert_eq!(session.cached_len().await, INTERVAL);
    session.supply_filters(&fixture.other, 1, 1000).await;
    assert_nothing_saved(&fixture, 0);
    session.supply_filters(&fixture.other, 1001, 999).await;
    assert_nothing_saved(&fixture, 0);
    // The last block is never delivered, so another peer is asked for it.
    fixture.connect(&session.peers, PeerIndex::new(3), 4000);
    session.expire();
    session.supply_filters(&fixture.genuine, 2000, 1).await;
    assert_eq!(session.last_request(false).1, 2000);
    assert_nothing_saved(&fixture, 0);
    assert_eq!(session.cached_len().await, 0);
}

#[tokio::test]
async fn forged_window_ending_at_checkpoint_is_rejected() {
    let fixture = Fixture::new("window-forged-end", 0, false);
    let mut session = Session::new(&fixture);
    split_peers(&fixture, &mut session, fixture.forged_hashes()).await;
    session.supply_filters(&fixture.other, 1, 1000).await;
    session.supply_filters(&fixture.other, 1001, 1000).await;
    assert_nothing_saved(&fixture, 0);
    // Which side was wrong is unknown, so neither is penalised.
    assert!(session.nc.not_banned(SUPPLIER()));
    assert!(session.nc.not_banned(SENDER()));
    assert_eq!(session.cached_len().await, 0);
}

const OTHER: fn() -> PeerIndex = || PeerIndex::new(3);

fn pair(number: u64) -> [u8; 32] {
    block_hash(number).as_slice().try_into().unwrap()
}

#[tokio::test]
async fn window_failing_checkpoint_chain_is_discarded() {
    let fixture = Fixture::new("checkpoint-chain", 0, true);
    let mut session = Session::strict(&fixture);
    fixture.connect(&session.peers, SENDER(), 4000);
    // `other` differs from `genuine` at both matching blocks.
    session.supply_filters(&fixture.other, 1, 1000).await;
    assert_nothing_saved(&fixture, 0);
    session.supply_filters(&fixture.other, 1001, 1000).await;
    assert_nothing_saved(&fixture, 0);
    assert!(session.nc.banned_since(
        SENDER(),
        crate::protocols::StatusCode::BlockFilterDataIsUnexpected
    ));
    assert!(session.distrust(SENDER()) > 0);
    // The same peer is not asked for this window again.
    let asked = session.window_requests().len();
    session.tick().await;
    assert_eq!(session.window_requests().len(), asked);
    fixture.connect(&session.peers, OTHER(), 4000);
    session.supply_window(&fixture.genuine).await;
    assert!(session.asked(1) == OTHER() && matched(&fixture));
}

#[tokio::test]
async fn nothing_of_a_first_half_is_used_before_the_window_verifies() {
    let fixture = Fixture::new("first-half", 0, true);
    let mut session = Session::new(&fixture);
    fixture.connect(&session.peers, SENDER(), 4000);
    // The first half hides its match; the second half is genuine.
    session.supply_filters(&fixture.other, 1, 1000).await;
    assert_nothing_saved(&fixture, 0);
    assert!(session.peers.matched_blocks().read().await.is_empty());
    session.supply_filters(&fixture.genuine, 1001, 1000).await;
    assert_nothing_saved(&fixture, 0);
    assert!(session.peers.matched_blocks().read().await.is_empty());
    fixture.connect(&session.peers, OTHER(), 4000);
    session.supply_window(&fixture.genuine).await;
    assert_eq!(
        fixture.state().pending.unwrap().matches,
        vec![pair(FIRST), pair(SECOND)]
    );
}

/// The first half from `SENDER`, which then stops; `OTHER` is connected too.
async fn half_received(fixture: &Fixture, session: &mut Session) {
    fixture.connect(&session.peers, SENDER(), 4000);
    session.supply_filters(&fixture.genuine, 1, 1000).await;
    fixture.connect(&session.peers, OTHER(), 4000);
}

async fn complete_from_other(fixture: &Fixture, session: &mut Session) {
    assert!(session.nc.not_banned(SENDER()));
    assert_nothing_saved(fixture, 0);
    // A window comes whole from one peer, so both halves are asked again.
    session.supply_window(&fixture.genuine).await;
    assert_eq!((session.asked(1), session.asked(1001)), (OTHER(), OTHER()));
    assert!(matched(fixture));
    assert!(session.nc.not_banned(SENDER()));
}

#[tokio::test]
async fn unanswered_half_moves_the_window_to_another_peer() {
    let fixture = Fixture::new("window-timeout", 0, true);
    let mut session = Session::new(&fixture);
    half_received(&fixture, &mut session).await;
    session.expire();
    complete_from_other(&fixture, &mut session).await;
    assert!(session.distrust(SENDER()) > 0);
}

#[tokio::test]
async fn empty_half_moves_the_window_to_another_peer() {
    let fixture = Fixture::new("window-empty-half", 0, true);
    let mut session = Session::new(&fixture);
    half_received(&fixture, &mut session).await;
    session.reply(SENDER(), &fixture.genuine, 1001, 0).await;
    complete_from_other(&fixture, &mut session).await;
}

#[tokio::test]
async fn replies_slower_than_the_retry_time_still_complete_the_window() {
    let fixture = Fixture::new("window-slow", 0, true);
    let mut session = Session::new(&fixture);
    fixture.connect(&session.peers, SENDER(), 4000);
    fixture.connect(&session.peers, OTHER(), 4000);
    session.tick().await;
    let first = session.asked(1);
    session.expire();
    session.tick().await;
    assert_ne!(session.asked(1), first, "asked elsewhere");
    // Nothing else arrived, so the late replies are still good.
    session.reply(first, &fixture.genuine, 1, 1000).await;
    session.reply(first, &fixture.genuine, 1001, 1000).await;
    assert!(matched(&fixture));
}

#[tokio::test]
async fn late_reply_is_ignored_once_the_next_peer_has_answered() {
    let fixture = Fixture::new("window-late", 0, true);
    let mut session = Session::new(&fixture);
    fixture.connect(&session.peers, SENDER(), 4000);
    fixture.connect(&session.peers, OTHER(), 4000);
    session.tick().await;
    let first = session.asked(1);
    session.expire();
    session.tick().await;
    let second = session.asked(1);
    session.reply(second, &fixture.genuine, 1, 1000).await;
    // Wrong filters from the earlier peer change nothing.
    session.reply(first, &fixture.other, 1001, 1000).await;
    assert_nothing_saved(&fixture, 0);
    assert!(session.nc.not_banned(first));
    session.reply(second, &fixture.genuine, 1001, 1000).await;
    assert!(matched(&fixture));
}

#[tokio::test]
async fn one_block_named_twice_discards_the_window() {
    let fixture = Fixture::new("named-twice", 0, true);
    let mut session = Session::strict(&fixture);
    fixture.connect(&session.peers, SENDER(), 4000);
    session.named.insert(FIRST, block_hash(SECOND));
    session.supply_window(&fixture.genuine).await;
    assert_nothing_saved(&fixture, 0);
    assert!(session.nc.banned_since(
        SENDER(),
        crate::protocols::StatusCode::BlockFilterDataIsUnexpected
    ));
}

#[tokio::test]
async fn honest_window_settles_once_after_both_replies() {
    let fixture = Fixture::new("window-honest", 0, true);
    let mut session = Session::new(&fixture);
    fixture.connect(&session.peers, SENDER(), 4000);
    session.supply_filters(&fixture.genuine, 1, 1000).await;
    assert_nothing_saved(&fixture, 0);
    session.supply_filters(&fixture.genuine, 1001, 1000).await;
    let state = fixture.state();
    assert_eq!(state.settled, 0, "bodies are not indexed yet");
    let range = state.pending.expect("one range for the whole window");
    assert_eq!((range.start, range.end), (1, 2000));
    assert_eq!(range.matches, vec![pair(FIRST), pair(SECOND)]);
    assert!(session.nc.not_banned(SENDER()));
}

#[tokio::test]
async fn window_registered_midway_settles_at_the_window_end() {
    let fixture = Fixture::new("window-midway", 1600, true);
    let mut session = Session::new(&fixture);
    fixture.connect(&session.peers, SENDER(), 4000);
    session.supply_filters(&fixture.genuine, 1, 1000).await;
    assert_nothing_saved(&fixture, 1600);
    session.supply_filters(&fixture.genuine, 1001, 1000).await;
    assert_eq!(fixture.state().settled, 2000);
}

#[tokio::test]
async fn second_half_mismatch_discards_first_half() {
    let fixture = Fixture::new("window-mismatch", 0, true);
    let mut session = Session::new(&fixture);
    fixture.connect(&session.peers, SENDER(), 4000);
    session.supply_filters(&fixture.genuine, 1, 1000).await;
    // `other` differs from `genuine` at SECOND.
    session.supply_filters(&fixture.other, 1001, 1000).await;
    assert_nothing_saved(&fixture, 0);
    fixture.connect(&session.peers, OTHER(), 4000);
    session.supply_filters(&fixture.genuine, 1, 1000).await;
    assert_eq!(session.asked(1), OTHER());
    assert_nothing_saved(&fixture, 0);
}

#[tokio::test]
async fn restart_between_replies_rescans_the_window() {
    let fixture = Fixture::new("window-restart", 0, true);
    let mut session = Session::new(&fixture);
    fixture.connect(&session.peers, SENDER(), 4000);
    session.supply_filters(&fixture.genuine, 1, 1000).await;
    drop(session);
    assert_nothing_saved(&fixture, 0);
    let mut session = Session::new(&fixture);
    fixture.connect(&session.peers, SENDER(), 4000);
    session.supply_filters(&fixture.genuine, 1, 1000).await;
    assert_nothing_saved(&fixture, 0);
}

#[tokio::test]
async fn unscoped_window_is_saved_only_when_complete() {
    let fixture = Fixture::new("window-unscoped", 0, false);
    let storage = fixture.chain.client_storage();
    let mut session = Session::new(&fixture);
    fixture.connect(&session.peers, SENDER(), 4000);
    session
        .supply_hashes(&fixture, fixture.genuine_hashes())
        .await;
    session.supply_filters(&fixture.genuine, 1, 1000).await;
    assert_eq!(storage.get_min_filtered_block_number(), 0);
    assert_eq!(storage.get_filter_scripts()[0].block_number, 0);
    assert!(storage.get_earliest_matched_blocks().is_none());
    // The continuation was requested as soon as the first reply arrived.
    assert_eq!(session.last_request(false).1, 1001);
    let content = packed::BlockFilters::new_builder()
        .start_number(1001u64)
        .block_hashes((1001..2001).map(block_hash).collect::<Vec<_>>())
        .filters(fixture.genuine[1000..].to_vec())
        .build();
    let peer = session.last_request(false).0;
    session
        .protocol
        .received(session.nc.context(), peer, message(content))
        .await;
    assert_eq!(storage.get_min_filtered_block_number(), 2000);
    let matched = storage.get_earliest_matched_blocks().unwrap();
    assert_eq!((matched.start_number, matched.blocks_count), (1, 2000));
    assert_eq!(matched.blocks.len(), 2);
}

#[tokio::test]
async fn unsolicited_replies_are_ignored() {
    let fixture = Fixture::new("window-unsolicited", 0, false);
    let storage = fixture.chain.client_storage();
    let mut session = Session::new(&fixture);
    fixture.connect(&session.peers, SENDER(), 4000);
    let content = packed::BlockFilterHashes::new_builder()
        .start_number(1u64)
        .parent_block_filter_hash(fixture.genesis.clone())
        .block_filter_hashes(fixture.genuine_hashes())
        .build();
    session
        .protocol
        .received(session.nc.context(), SENDER(), message(content))
        .await;
    assert_eq!(session.cached_len().await, 0);
    session
        .peers
        .update_cached_block_filter_hashes(fixture.genuine_hashes())
        .await;
    let content = packed::BlockFilters::new_builder()
        .start_number(1u64)
        .block_hashes((1..2001).map(block_hash).collect::<Vec<_>>())
        .filters(fixture.genuine.clone())
        .build();
    session
        .protocol
        .received(session.nc.context(), SENDER(), message(content))
        .await;
    assert_eq!(storage.get_min_filtered_block_number(), 0);
    assert!(storage.get_earliest_matched_blocks().is_none());
    assert!(session.nc.not_banned(SENDER()));
}

#[tokio::test]
async fn tail_above_last_checkpoint_settles_each_reply() {
    let fixture = Fixture::new("window-tail", 2000, true);
    let mut session = Session::new(&fixture);
    fixture.connect(&session.peers, SENDER(), 2100);
    let end = fixture.genuine_hashes().pop().unwrap();
    let tail = vec![filter(b"unrelated"); 100];
    session
        .peers
        .mock_latest_block_filter_hashes(SENDER(), 2000, chain_hashes(&end, &tail));
    let mut filters = fixture.genuine.clone();
    filters.extend(tail);
    session.supply_filters(&filters, 2001, 10).await;
    assert_eq!(fixture.state().settled, 2010);
}

const A: &[u8] = b"a";
const B: &[u8] = b"b";

fn wallet(args: &'static [u8]) -> Script {
    Script::new_builder()
        .args(Bytes::from_static(args).pack())
        .build()
}

/// A block holding one output of `lock`.
fn block(number: u64, lock: Script) -> packed::Block {
    let tx = TransactionBuilder::default()
        .output(packed::CellOutput::new_builder().lock(lock).build())
        .output_data(packed::Bytes::default())
        .build();
    BlockBuilder::default()
        .epoch(EpochNumberWithFraction::new(0, 0, 10000).full_value())
        .number(number)
        .transaction(tx)
        .build()
        .data()
}

fn hash_of(block: &packed::Block) -> packed::Byte32 {
    block.header().calc_header_hash()
}

fn found(fixture: &Fixture, block: &packed::Block) -> bool {
    let tx = block.transactions().get(0).unwrap().calc_tx_hash();
    fixture
        .chain
        .client_storage()
        .get_transaction(&tx)
        .is_some()
}

/// Scripts scanned through 1000, so that one reply ends the window. Each has
/// one block of its own in it.
struct Labelled {
    fixture: Fixture,
    mine: Vec<packed::Block>,
}

impl Labelled {
    fn new(name: &str, args: &[&'static [u8]], scoped: bool) -> Self {
        let mut fixture = Fixture::new(name, 1000, scoped);
        let storage = fixture.chain.client_storage();
        let mine: Vec<_> = args
            .iter()
            .zip([SECOND, 1700])
            .map(|(args, number)| block(number, wallet(args)))
            .collect();
        let mut genuine = fixture.other.clone();
        for (args, number) in args.iter().zip([SECOND, 1700]) {
            genuine[number as usize - 1] = filter(wallet(args).calc_script_hash().as_slice());
        }
        let end = chain_hashes(&fixture.genesis, &genuine).pop().unwrap();
        storage.update_check_points(1, &[end]);
        storage.update_filter_scripts(
            args.iter()
                .map(|args| ScriptStatus {
                    script: wallet(args),
                    script_type: ScriptType::Lock,
                    block_number: 1000,
                })
                .collect(),
            SetScriptsCommand::All,
        );
        if scoped {
            let states = args
                .iter()
                .map(|args| {
                    let id =
                        ScanIdentity::registered(storage, &wallet(args), ScriptType::Lock).unwrap();
                    ScanState::settled(id, [7; 16], 1000, 1000)
                })
                .collect();
            storage.install_scan_states([7; 16], states).unwrap();
        }
        fixture.genuine = genuine;
        Self { fixture, mine }
    }

    async fn session(&self) -> Session {
        let mut session = Session::new(&self.fixture);
        let storage = self.fixture.chain.client_storage();
        if storage.scan_states().unwrap().is_some() {
            self.fixture.connect(&session.peers, SENDER(), 4000);
        } else {
            split_peers(&self.fixture, &mut session, self.fixture.genuine_hashes()).await;
        }
        for block in &self.mine {
            let number: u64 = block.header().raw().number().unpack();
            session.named.insert(number, hash_of(block));
        }
        session
    }

    fn settled(&self) -> Vec<u64> {
        self.fixture
            .chain
            .client_storage()
            .get_filter_scripts()
            .iter()
            .map(|s| s.block_number)
            .collect()
    }
}

/// Every block asked for is proved and arrives.
async fn deliver(session: &mut Session, blocks: &[packed::Block]) {
    let mut matched = session.peers.matched_blocks().write().await;
    let hashes: Vec<_> = blocks.iter().map(hash_of).collect();
    session
        .peers
        .mark_matched_blocks_proved(&mut matched, &hashes);
    for block in blocks {
        session.peers.add_block(&mut matched, block.clone());
    }
    drop(matched);
    session
        .protocol
        .notify(session.nc.context(), GET_BLOCK_FILTERS_TOKEN)
        .await;
}

#[tokio::test]
async fn block_named_with_another_number_is_rescanned() {
    let labelled = Labelled::new("label-inside", &[A], true);
    let mut session = labelled.session().await;
    let elsewhere = block(1200, wallet(B));
    session.named.insert(SECOND, hash_of(&elsewhere));
    session.supply_window(&labelled.fixture.genuine).await;
    deliver(&mut session, &[elsewhere]).await;
    assert_eq!(labelled.settled(), vec![1000]);
    assert!(session.nc.has_banned(SENDER()).is_some());
    assert!(session.distrust(SENDER()) > 0);

    session.named.insert(SECOND, hash_of(&labelled.mine[0]));
    session.peers.remove_peer(SENDER()).await;
    labelled
        .fixture
        .connect(&session.peers, PeerIndex::new(3), 4000);
    session.expire();
    session.supply_window(&labelled.fixture.genuine).await;
    deliver(&mut session, &labelled.mine).await;
    assert_eq!(labelled.settled(), vec![2000]);
    assert!(found(&labelled.fixture, &labelled.mine[0]));
}

#[tokio::test]
async fn block_outside_the_range_does_not_hold_up_other_scripts() {
    let labelled = Labelled::new("label-outside", &[A, B], true);
    let mut session = labelled.session().await;
    let outside = block(5000, wallet(B));
    session.named.insert(SECOND, hash_of(&outside));
    session.supply_window(&labelled.fixture.genuine).await;
    deliver(&mut session, &[outside, labelled.mine[1].clone()]).await;
    assert_eq!(labelled.settled(), vec![1000, 2000]);
    assert!(found(&labelled.fixture, &labelled.mine[1]));
    assert!(session.nc.has_banned(SENDER()).is_some());
    assert!(labelled
        .fixture
        .chain
        .client_storage()
        .scan_states()
        .unwrap()
        .unwrap()
        .iter()
        .all(|state| state.pending.is_none()));
}

#[tokio::test]
async fn pending_range_without_block_numbers_is_rescanned_after_restart() {
    let labelled = Labelled::new("label-restart", &[A], true);
    let mut session = labelled.session().await;
    session.supply_window(&labelled.fixture.genuine).await;
    assert!(labelled.fixture.state().pending.is_some());
    drop(session);
    let mut session = labelled.session().await;
    deliver(&mut session, &labelled.mine).await;
    assert_nothing_saved(&labelled.fixture, 1000);
    assert!(session.nc.not_banned(SENDER()));
}

#[tokio::test]
async fn unscoped_bodies_must_have_the_named_numbers() {
    for restart in [false, true] {
        let labelled = Labelled::new("label-unscoped", &[A], false);
        let storage = labelled.fixture.chain.client_storage();
        let mut session = labelled.session().await;
        let elsewhere = block(1200, wallet(B));
        if !restart {
            session.named.insert(SECOND, hash_of(&elsewhere));
        }
        session
            .supply_filters(&labelled.fixture.genuine, 1001, 1000)
            .await;
        assert!(storage.get_earliest_matched_blocks().is_some());
        let body = if restart {
            labelled.mine[0].clone()
        } else {
            elsewhere
        };
        let peers = if restart {
            let peers = labelled.fixture.chain.create_peers();
            let mut matched = peers.matched_blocks().write().await;
            peers.add_matched_blocks(&mut matched, vec![(hash_of(&body), true)]);
            drop(matched);
            peers
        } else {
            let mut matched = session.peers.matched_blocks().write().await;
            session
                .peers
                .mark_matched_blocks_proved(&mut matched, &[hash_of(&body)]);
            drop(matched);
            Arc::clone(&session.peers)
        };
        let mut sync = labelled.fixture.chain.create_sync_protocol(peers);
        let nc = MockNetworkContext::new(SupportProtocols::Sync);
        let message = packed::SyncMessage::new_builder()
            .set(packed::SendBlock::new_builder().block(body).build())
            .build();
        sync.received(nc.context(), SENDER(), message.as_bytes())
            .await;
        assert!(storage.get_earliest_matched_blocks().is_none());
        assert_eq!(storage.get_min_filtered_block_number(), 1000);
        assert_eq!(labelled.settled(), vec![1000]);
        assert_eq!(nc.has_banned(SENDER()).is_some(), !restart);
        assert!(session.peers.unscoped_matches.read().unwrap().is_empty() || restart);
    }
}

impl Session {
    /// The latest hash request for a block inside the first window.
    fn window_hash_request(&self) -> (PeerIndex, u64) {
        self.nc
            .sent_messages()
            .borrow()
            .iter()
            .rev()
            .find_map(|(_, peer, data)| {
                match packed::BlockFilterMessageReader::from_slice(data)
                    .ok()?
                    .to_enum()
                {
                    packed::BlockFilterMessageUnionReader::GetBlockFilterHashes(r) => {
                        let start: u64 = r.start_number().unpack();
                        (start <= CHECK_POINT_INTERVAL).then_some((*peer, start))
                    }
                    _ => None,
                }
            })
            .expect("request sent")
    }

    async fn hash_reply(
        &mut self,
        peer: PeerIndex,
        start: u64,
        parent: packed::Byte32,
        hashes: Vec<packed::Byte32>,
    ) {
        let content = packed::BlockFilterHashes::new_builder()
            .start_number(start)
            .parent_block_filter_hash(parent)
            .block_filter_hashes(hashes)
            .build();
        self.protocol
            .received(self.nc.context(), peer, message(content))
            .await;
    }

    async fn join(&mut self, fixture: &Fixture, peer: PeerIndex, tip: u64, address: &str) {
        fixture.connect(&self.peers, peer, tip);
        self.nc.set_address(peer, address);
        self.protocol.connected(self.nc.context(), peer, "3").await;
    }

    fn distrust(&self, peer: PeerIndex) -> u32 {
        self.peers.trust.read().unwrap().count(peer)
    }
}

/// After a rejection, hashes and filters from others, to the window end.
async fn verify_with(fixture: &Fixture, session: &mut Session, honest: PeerIndex) {
    fixture.connect(&session.peers, honest, 0);
    session
        .supply_hashes(fixture, fixture.genuine_hashes())
        .await;
    session.peers.remove_peer(honest).await;
    fixture.connect(&session.peers, PeerIndex::new(9), 4000);
    session.supply_filters(&fixture.genuine, 1, 1000).await;
    session.supply_filters(&fixture.genuine, 1001, 1000).await;
    assert!(matched(fixture), "window verified");
    assert!(session.nc.not_banned(PeerIndex::new(9)));
}

#[tokio::test]
async fn supplier_shown_wrong_is_penalised_once_the_window_verifies() {
    let fixture = Fixture::new("proof-supplier", 0, false);
    let mut session = Session::new(&fixture);
    split_peers(&fixture, &mut session, fixture.forged_hashes()).await;
    session.supply_filters(&fixture.genuine, 1, 1000).await;
    assert!(session.nc.not_banned(SUPPLIER()));
    session.peers.remove_peer(SENDER()).await;
    let honest = PeerIndex::new(5);
    verify_with(&fixture, &mut session, honest).await;
    assert!(session.nc.has_banned(SUPPLIER()).is_some());
    assert!(session.nc.not_banned(SENDER()));
    assert!(session.nc.not_banned(honest));
}

#[tokio::test]
async fn sender_shown_wrong_is_penalised_once_the_window_verifies() {
    let fixture = Fixture::new("proof-sender", 0, false);
    let mut session = Session::new(&fixture);
    split_peers(&fixture, &mut session, fixture.genuine_hashes()).await;
    session.supply_filters(&fixture.genuine, 1, 1000).await;
    // `other` differs from `genuine` at SECOND.
    session.supply_filters(&fixture.other, 1001, 1000).await;
    assert!(session.nc.not_banned(SENDER()));
    session.peers.remove_peer(SENDER()).await;
    let honest = PeerIndex::new(5);
    verify_with(&fixture, &mut session, honest).await;
    assert!(session.nc.has_banned(SENDER()).is_some());
    assert!(session.nc.not_banned(SUPPLIER()));
    assert!(session.nc.not_banned(honest));
}

#[tokio::test]
async fn short_hash_list_that_cannot_be_extended_is_replaced() {
    let fixture = Fixture::new("short-prefix", 0, false);
    let mut session = Session::new(&fixture);
    let genuine = fixture.genuine_hashes();
    fixture.connect(&session.peers, SUPPLIER(), 0);
    session
        .protocol
        .notify(session.nc.context(), GET_BLOCK_FILTER_HASHES_TOKEN)
        .await;
    assert_eq!(session.window_hash_request(), (SUPPLIER(), 1));
    let honest = PeerIndex::new(5);
    fixture.connect(&session.peers, honest, 0);
    session
        .hash_reply(
            SUPPLIER(),
            1,
            fixture.genesis.clone(),
            chain_hashes(&fixture.genesis, &vec![filter(b"different"); 20]),
        )
        .await;
    assert_eq!(session.window_hash_request(), (honest, 21));
    session
        .hash_reply(honest, 21, genuine[19].clone(), genuine[20..].to_vec())
        .await;
    assert_eq!(session.cached_len().await, 0);
    assert_eq!(session.window_hash_request().1, 1, "asked from the start");
    assert!(session.nc.not_banned(SUPPLIER()));
    assert!(session.nc.not_banned(honest));
    session.peers.remove_peer(SUPPLIER()).await;
    session.peers.remove_peer(honest).await;
    verify_with(&fixture, &mut session, PeerIndex::new(6)).await;
    assert!(session.nc.has_banned(SUPPLIER()).is_some());
    assert!(session.nc.not_banned(honest));
}

#[tokio::test]
async fn distrust_survives_a_reconnect() {
    let fixture = Fixture::new("reconnect", 0, true);
    let mut session = Session::new(&fixture);
    session
        .join(&fixture, SENDER(), 4000, "/ip4/10.0.0.2/tcp/1000")
        .await;
    session.supply_filters(&fixture.genuine, 1, 1000).await;
    session.supply_filters(&fixture.other, 1001, 1000).await;
    assert!(session.distrust(SENDER()) > 0);
    session
        .protocol
        .disconnected(session.nc.context(), SENDER())
        .await;
    session.peers.remove_peer(SENDER()).await;
    let again = PeerIndex::new(7);
    session
        .join(&fixture, again, 4000, "/ip4/10.0.0.2/tcp/2000")
        .await;
    let stranger = PeerIndex::new(8);
    session
        .join(&fixture, stranger, 4000, "/ip4/10.0.0.8/tcp/1000")
        .await;
    assert!(session.distrust(again) > 0);
    assert_eq!(session.distrust(stranger), 0);
    assert_eq!(
        session.protocol.preferred_hash_peer(vec![again, stranger]),
        Some(stranger)
    );
}

#[tokio::test]
async fn one_silent_peer_does_not_stop_the_window() {
    let fixture = Fixture::new("silent-peer", 0, true);
    let mut session = Session::new(&fixture);
    fixture.connect(&session.peers, SENDER(), 4000);
    let honest = PeerIndex::new(3);
    fixture.connect(&session.peers, honest, 4000);
    session.tick().await;
    if session.asked(1) != honest {
        session.expire();
        session.tick().await;
    }
    for start in [1, 1001] {
        assert_eq!(session.asked(start), honest);
        session.reply(honest, &fixture.genuine, start, 1000).await;
    }
    assert!(fixture.state().pending.is_some());
    assert!(session.nc.not_banned(SENDER()));
}

#[tokio::test]
async fn one_name_from_two_peers_lowers_both_and_the_window_completes() {
    let fixture = Fixture::new("name-across-peers", 0, false);
    let mut session = Session::new(&fixture);
    split_peers(&fixture, &mut session, fixture.genuine_hashes()).await;
    // The first peer names its match as the block matched in the other half,
    // then does not answer the continuation.
    session.named.insert(FIRST, block_hash(SECOND));
    session.supply_filters(&fixture.genuine, 1, 1000).await;
    session.named.clear();
    let other = PeerIndex::new(3);
    fixture.connect(&session.peers, other, 4000);
    session.expire();
    session
        .protocol
        .requested_filters
        .write()
        .unwrap()
        .age(LONG);
    session.supply_filters(&fixture.genuine, 1001, 1000).await;
    assert_nothing_saved(&fixture, 0);
    assert!(session.distrust(SENDER()) > session.distrust(other));
    assert!(session.distrust(other) > 0);
    assert!(session.nc.not_banned(SENDER()));
    assert!(session.nc.not_banned(other));

    assert_eq!(
        session
            .supply_hashes(&fixture, fixture.genuine_hashes())
            .await,
        other
    );
    session.supply_filters(&fixture.genuine, 1, 1000).await;
    session.supply_filters(&fixture.genuine, 1001, 1000).await;
    assert_eq!(session.last_request(false).0, other);
    assert!(matched(&fixture), "window verified");
}

#[tokio::test]
async fn hash_list_changed_between_halves_penalises_nobody_for_the_first_half() {
    let fixture = Fixture::new("list-changed", 0, false);
    let mut session = Session::new(&fixture);
    let genuine = fixture.genuine_hashes();
    split_peers(&fixture, &mut session, genuine.clone()).await;
    session.supply_filters(&fixture.genuine, 1, 1000).await;
    let earlier = PeerIndex::new(5);
    {
        let mut trust = session.peers.trust.write().unwrap();
        let source = trust.source(earlier);
        trust.claim(0, source, 1, &genuine[..999]);
    }
    let mut changed = genuine.clone();
    changed[..999].fill(packed::Byte32::default());
    session
        .peers
        .update_cached_block_filter_hashes(changed)
        .await;
    fixture.connect(&session.peers, earlier, 0);
    session.expire();
    session.supply_filters(&fixture.genuine, 1001, 1000).await;
    assert!(matched(&fixture), "window verified");
    assert!(session.nc.not_banned(earlier));
}

#[tokio::test]
async fn rewound_script_discards_the_partial_window() {
    let fixture = Fixture::new("rewound-script", 1, false);
    let storage = fixture.chain.client_storage();
    let at = |script: Script, block_number| ScriptStatus {
        script,
        script_type: ScriptType::Lock,
        block_number,
    };
    // The first half matches only the fixture's script, which is not there yet.
    storage.update_filter_scripts(
        vec![at(wallet(A), 1), at(wallet(b"wallet"), 1500)],
        SetScriptsCommand::All,
    );
    storage.update_min_filtered_block_number(1);
    let mut session = Session::new(&fixture);
    split_peers(&fixture, &mut session, fixture.genuine_hashes()).await;
    session.supply_filters(&fixture.genuine, 2, 999).await;
    storage.update_filter_scripts(vec![at(wallet(b"wallet"), 1)], SetScriptsCommand::Partial);
    for _ in 0..3 {
        if storage.get_earliest_matched_blocks().is_some() {
            break;
        }
        session.tick().await;
        let (peer, start) = session.last_request(false);
        let count = 1000.min(CHECK_POINT_INTERVAL + 1 - start);
        session.reply(peer, &fixture.genuine, start, count).await;
    }
    let stored = storage.get_earliest_matched_blocks().expect("window saved");
    assert!(
        stored.blocks.iter().any(|b| b.hash == block_hash(FIRST)),
        "the match in the first half was skipped"
    );
}

#[tokio::test]
async fn peer_proven_below_the_requested_block_is_not_asked() {
    let fixture = Fixture::new("short-tip", 1, false);
    let mut session = Session::new(&fixture);
    split_peers(&fixture, &mut session, fixture.genuine_hashes()).await;
    session.peers.trust.write().unwrap().distrust(SENDER());
    fixture.connect(&session.peers, PeerIndex::new(3), 0);
    session
        .protocol
        .notify(session.nc.context(), GET_BLOCK_FILTERS_TOKEN)
        .await;
    assert_eq!(session.last_request(false), (SENDER(), 2));
}

#[tokio::test]
async fn empty_reply_between_windows_lowers_the_peer() {
    for scoped in [true, false] {
        let fixture = Fixture::new("empty-between", 0, scoped);
        let mut session = Session::new(&fixture);
        if scoped {
            fixture.connect(&session.peers, SENDER(), 4000);
        } else {
            split_peers(&fixture, &mut session, fixture.genuine_hashes()).await;
        }
        session.supply_filters(&fixture.genuine, 1, 0).await;
        assert!(session.distrust(SENDER()) > 0);
        assert!(session.nc.not_banned(SENDER()));
    }
}

const LONG: crate::types::Duration = crate::types::Duration::from_secs(60);

#[tokio::test]
async fn unanswered_hash_request_moves_to_another_peer() {
    for name in ["silent-supplier"] {
        let fixture = Fixture::new(name, 0, false);
        let mut session = Session::new(&fixture);
        fixture.connect(&session.peers, SUPPLIER(), 0);
        session
            .protocol
            .notify(session.nc.context(), GET_BLOCK_FILTER_HASHES_TOKEN)
            .await;
        assert_eq!(session.window_hash_request(), (SUPPLIER(), 1));
        let honest = PeerIndex::new(5);
        fixture.connect(&session.peers, honest, 0);
        session.protocol.requested_hashes.write().unwrap().age(LONG);
        assert_eq!(
            session
                .supply_hashes(&fixture, fixture.genuine_hashes())
                .await,
            honest
        );
        assert!(session.distrust(SUPPLIER()) > 0);
        assert!(session.nc.not_banned(SUPPLIER()));
        session.peers.remove_peer(SUPPLIER()).await;
        session.peers.remove_peer(honest).await;
        fixture.connect(&session.peers, SENDER(), 4000);
        session.supply_filters(&fixture.genuine, 1, 1000).await;
        assert_eq!(session.cached_len().await, INTERVAL);
    }
}

#[tokio::test]
async fn retried_filter_request_has_its_own_deadline() {
    let fixture = Fixture::new("silent-retry", 0, false);
    let mut session = Session::new(&fixture);
    split_peers(&fixture, &mut session, fixture.genuine_hashes()).await;
    fixture.connect(&session.peers, PeerIndex::new(3), 4000);
    let mut asked = Vec::new();
    for _ in 0..3 {
        session.tick().await;
        asked.push(session.last_request(false).0);
        session
            .protocol
            .requested_filters
            .write()
            .unwrap()
            .age(LONG);
    }
    assert_ne!(asked[0], asked[1]);
    assert!(session.distrust(asked[0]) > 0);
    assert!(session.distrust(asked[1]) > 0);
}

#[tokio::test]
async fn peer_caught_up_in_a_rejected_window_recovers() {
    let fixture = Fixture::new("framed", 0, false);
    let mut session = Session::new(&fixture);
    split_peers(&fixture, &mut session, fixture.forged_hashes()).await;
    session.supply_filters(&fixture.genuine, 1, 1000).await;
    assert!(session.distrust(SENDER()) > 0);
    let honest = PeerIndex::new(5);
    fixture.connect(&session.peers, honest, 0);
    session
        .supply_hashes(&fixture, fixture.genuine_hashes())
        .await;
    session.peers.remove_peer(honest).await;
    session.supply_filters(&fixture.genuine, 1, 1000).await;
    session.supply_filters(&fixture.genuine, 1001, 1000).await;
    assert!(matched(&fixture), "window verified");
    assert_eq!(session.distrust(SENDER()), 0);
}

#[tokio::test]
async fn a_hash_request_is_not_repeated_while_in_time() {
    let fixture = Fixture::new("hash-request-once", 0, false);
    let mut session = Session::new(&fixture);
    fixture.connect(&session.peers, SUPPLIER(), 0);
    let asked = |session: &Session| {
        session
            .nc
            .sent_messages()
            .borrow()
            .iter()
            .filter(|(_, peer, data)| {
                *peer == SUPPLIER()
                    && matches!(
                        packed::BlockFilterMessageReader::from_slice(data)
                            .map(|m| m.to_enum()),
                        Ok(packed::BlockFilterMessageUnionReader::GetBlockFilterHashes(_))
                    )
            })
            .count()
    };
    for _ in 0..3 {
        session
            .protocol
            .notify(session.nc.context(), GET_BLOCK_FILTER_HASHES_TOKEN)
            .await;
    }
    assert_eq!(asked(&session), 1, "asked once while the request is in time");
    session.protocol.requested_hashes.write().unwrap().age(LONG);
    session
        .protocol
        .notify(session.nc.context(), GET_BLOCK_FILTER_HASHES_TOKEN)
        .await;
    assert_eq!(asked(&session), 2, "asked again once overdue");
}

#[tokio::test]
async fn empty_hash_reply_moves_to_another_peer() {
    let fixture = Fixture::new("empty-hashes", 0, false);
    let mut session = Session::new(&fixture);
    fixture.connect(&session.peers, SUPPLIER(), 0);
    session
        .protocol
        .notify(session.nc.context(), GET_BLOCK_FILTER_HASHES_TOKEN)
        .await;
    assert_eq!(session.window_hash_request(), (SUPPLIER(), 1));
    let honest = PeerIndex::new(5);
    fixture.connect(&session.peers, honest, 0);
    session
        .hash_reply(SUPPLIER(), 1, fixture.genesis.clone(), Vec::new())
        .await;
    assert!(session.distrust(SUPPLIER()) > 0);
    assert!(session.nc.not_banned(SUPPLIER()));
    session
        .protocol
        .notify(session.nc.context(), GET_BLOCK_FILTER_HASHES_TOKEN)
        .await;
    assert_eq!(session.window_hash_request(), (honest, 1));
}

/// Two members share one verified window. The sender names A's matched
/// position with a real block of A at another height. Only A is rescanned;
/// B settles; A later finds its real block.
#[tokio::test]
async fn wrong_block_number_for_one_member_rescans_only_it() {
    let labelled = Labelled::new("label-shared-one-member", &[A, B], true);
    let mut session = labelled.session().await;
    let elsewhere = block(1200, wallet(A));
    session.named.insert(SECOND, hash_of(&elsewhere));
    session.supply_window(&labelled.fixture.genuine).await;
    let states = labelled
        .fixture
        .chain
        .client_storage()
        .scan_states()
        .unwrap()
        .unwrap();
    deliver(&mut session, &[elsewhere.clone(), labelled.mine[1].clone()]).await;
    let settled = labelled.settled();
    assert!(
        !found(&labelled.fixture, &elsewhere),
        "wrong-height block indexed"
    );
    assert!(found(&labelled.fixture, &labelled.mine[1]));
    assert!(settled.contains(&1000) && settled.contains(&2000));
    assert!(session.nc.has_banned(SENDER()).is_some());

    session.named.insert(SECOND, hash_of(&labelled.mine[0]));
    session.peers.remove_peer(SENDER()).await;
    labelled
        .fixture
        .connect(&session.peers, PeerIndex::new(3), 4000);
    session.expire();
    session.supply_window(&labelled.fixture.genuine).await;
    deliver(&mut session, &labelled.mine).await;
    assert_eq!(labelled.settled(), vec![2000, 2000]);
    assert!(found(&labelled.fixture, &labelled.mine[0]));
}

/// The sender names A's position with B's block (one hash at two positions,
/// matched by different members). Nothing is saved for either.
#[tokio::test]
async fn one_hash_named_for_two_members_saves_neither() {
    let labelled = Labelled::new("label-shared-dup", &[A, B], true);
    let mut session = labelled.session().await;
    session.named.insert(SECOND, hash_of(&labelled.mine[1]));
    session.supply_window(&labelled.fixture.genuine).await;
    let states = labelled
        .fixture
        .chain
        .client_storage()
        .scan_states()
        .unwrap()
        .unwrap();
    assert!(
        states
            .iter()
            .all(|s| s.pending.is_none() && s.settled == 1000),
        "{states:?}"
    );
    assert_eq!(labelled.settled(), vec![1000, 1000]);
}
