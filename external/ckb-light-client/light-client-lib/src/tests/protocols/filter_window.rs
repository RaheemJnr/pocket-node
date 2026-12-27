//! Filter progress below the last checkpoint is saved one whole window at a
//! time. Every message here answers a request the protocol actually sent.
use std::sync::Arc;

use ckb_network::{bytes::Bytes, CKBProtocolHandler, PeerIndex, SupportProtocols};
use ckb_types::{
    core::{EpochNumberWithFraction, HeaderBuilder},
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
}

impl Session {
    fn new(fixture: &Fixture) -> Self {
        let peers = fixture.chain.create_peers();
        let protocol = fixture.chain.create_filter_protocol(Arc::clone(&peers));
        Self {
            nc: MockNetworkContext::new(SupportProtocols::Filter),
            peers,
            protocol,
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

    /// Ask for filters and answer the request with `filters[start-1..][..count]`.
    async fn supply_filters(&mut self, filters: &[packed::Bytes], start: u64, count: u64) {
        self.protocol
            .notify(self.nc.context(), GET_BLOCK_FILTERS_TOKEN)
            .await;
        let (peer, requested) = self.last_request(false);
        assert_eq!(requested, start);
        let range = start..start + count;
        let content = packed::BlockFilters::new_builder()
            .start_number(start)
            .block_hashes(range.clone().map(block_hash).collect::<Vec<_>>())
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

    async fn cached_len(&self) -> usize {
        self.peers.get_cached_block_filter_hashes().await.1.len()
    }
}

fn assert_nothing_saved(fixture: &Fixture, settled: u64) {
    let state = fixture.state();
    assert_eq!(state.settled, settled, "scan position moved");
    assert!(state.pending.is_none(), "matched bookkeeping saved");
    let storage = fixture.chain.client_storage();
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
    let fixture = Fixture::new("window-forged", 0, true);
    let mut session = Session::new(&fixture);
    let clock = ckb_systemtime::faketime();
    clock.set_faketime(100_000);
    split_peers(&fixture, &mut session, fixture.forged_hashes()).await;
    assert_eq!(session.cached_len().await, INTERVAL);
    session.supply_filters(&fixture.other, 1, 1000).await;
    assert_nothing_saved(&fixture, 0);
    session.supply_filters(&fixture.other, 1001, 999).await;
    assert_nothing_saved(&fixture, 0);
    // The last block is never delivered.
    clock.set_faketime(116_000);
    session
        .protocol
        .notify(session.nc.context(), GET_BLOCK_FILTERS_TOKEN)
        .await;
    assert_nothing_saved(&fixture, 0);
    assert!(session.nc.has_banned(SUPPLIER()).is_some());
    assert_eq!(session.cached_len().await, 0);
}

#[tokio::test]
async fn forged_window_ending_at_checkpoint_is_rejected() {
    let fixture = Fixture::new("window-forged-end", 0, true);
    let mut session = Session::new(&fixture);
    split_peers(&fixture, &mut session, fixture.forged_hashes()).await;
    session.supply_filters(&fixture.other, 1, 1000).await;
    session.supply_filters(&fixture.other, 1001, 1000).await;
    assert_nothing_saved(&fixture, 0);
    assert!(session.nc.has_banned(SUPPLIER()).is_some());
    assert!(session.nc.has_banned(SENDER()).is_some());
    assert_eq!(session.cached_len().await, 0);
}

#[tokio::test]
async fn empty_continuation_discards_the_window() {
    let fixture = Fixture::new("window-empty-continuation", 0, true);
    let mut session = Session::new(&fixture);
    split_peers(&fixture, &mut session, fixture.forged_hashes()).await;
    session.supply_filters(&fixture.other, 1, 1000).await;
    session.supply_filters(&fixture.other, 1001, 0).await;
    assert_nothing_saved(&fixture, 0);
    assert!(session.nc.has_banned(SUPPLIER()).is_some());
    assert_eq!(session.cached_len().await, 0);
}

#[tokio::test]
async fn honest_window_settles_once_after_both_replies() {
    let fixture = Fixture::new("window-honest", 0, true);
    let mut session = Session::new(&fixture);
    split_peers(&fixture, &mut session, fixture.genuine_hashes()).await;
    session.supply_filters(&fixture.genuine, 1, 1000).await;
    assert_nothing_saved(&fixture, 0);
    session.supply_filters(&fixture.genuine, 1001, 1000).await;
    let state = fixture.state();
    assert_eq!(state.settled, 0, "bodies are not indexed yet");
    let range = state.pending.expect("one range for the whole window");
    assert_eq!((range.start, range.end), (1, 2000));
    assert_eq!(
        range.matches,
        [FIRST, SECOND]
            .map(|n| <[u8; 32]>::try_from(block_hash(n).as_slice()).unwrap())
            .to_vec()
    );
    assert!(session.nc.not_banned(SUPPLIER()));
    assert!(session.nc.not_banned(SENDER()));
}

#[tokio::test]
async fn window_registered_midway_settles_at_the_window_end() {
    let fixture = Fixture::new("window-midway", 1600, true);
    let mut session = Session::new(&fixture);
    split_peers(&fixture, &mut session, fixture.genuine_hashes()).await;
    session.supply_filters(&fixture.genuine, 1601, 100).await;
    assert_nothing_saved(&fixture, 1600);
    session.supply_filters(&fixture.genuine, 1701, 300).await;
    assert_eq!(fixture.state().settled, 2000);
}

#[tokio::test]
async fn second_half_mismatch_discards_first_half() {
    let fixture = Fixture::new("window-mismatch", 0, true);
    let mut session = Session::new(&fixture);
    split_peers(&fixture, &mut session, fixture.genuine_hashes()).await;
    session.supply_filters(&fixture.genuine, 1, 1000).await;
    // `other` differs from `genuine` at SECOND.
    session.supply_filters(&fixture.other, 1001, 1000).await;
    assert_nothing_saved(&fixture, 0);
    assert!(session.nc.has_banned(SUPPLIER()).is_some());
    assert!(session.nc.has_banned(SENDER()).is_some());
    // Hashes again, from another peer, then filters from the window start.
    let replacement = PeerIndex::new(5);
    session.peers.remove_peer(SENDER()).await;
    fixture.connect(&session.peers, replacement, 0);
    assert_eq!(
        session
            .supply_hashes(&fixture, fixture.genuine_hashes())
            .await,
        replacement,
        "a peer that did not supply the rejected hashes is preferred"
    );
    session.peers.remove_peer(replacement).await;
    fixture.connect(&session.peers, PeerIndex::new(6), 4000);
    session.supply_filters(&fixture.genuine, 1, 1000).await;
    assert_nothing_saved(&fixture, 0);
}

#[tokio::test]
async fn restart_between_replies_rescans_the_window() {
    let fixture = Fixture::new("window-restart", 0, true);
    let mut session = Session::new(&fixture);
    split_peers(&fixture, &mut session, fixture.genuine_hashes()).await;
    session.supply_filters(&fixture.genuine, 1, 1000).await;
    drop(session);
    assert_nothing_saved(&fixture, 0);
    let mut session = Session::new(&fixture);
    split_peers(&fixture, &mut session, fixture.genuine_hashes()).await;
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
