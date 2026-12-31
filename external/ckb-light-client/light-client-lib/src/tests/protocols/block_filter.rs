use std::sync::Arc;
use std::sync::RwLock;
use std::time::Instant;

use ckb_network::{bytes::Bytes, CKBProtocolHandler, PeerIndex, SupportProtocols};
use ckb_store::ChainStore as _;
use ckb_types::{
    core::{EpochNumberWithFraction, HeaderBuilder},
    packed::{self, Script},
    prelude::*,
    utilities::merkle_mountain_range::VerifiableHeader,
    H256, U256,
};

use crate::storage::{LightClientStorage, SetScriptsCommand};
use crate::storage::{ScriptStatus, ScriptType};
use crate::{
    protocols::{
        light_client::constant::REFRESH_PEERS_TOKEN, BAD_MESSAGE_BAN_TIME, CHECK_POINT_INTERVAL,
        GET_BLOCK_FILTERS_TOKEN, GET_BLOCK_FILTER_HASHES_TOKEN,
    },
    tests::{
        prelude::*,
        utils::{setup, MockChain, MockNetworkContext},
    },
};

// Regression: selecting only the minimum freezes a caught-up wallet until a
// different script has replayed its entire history (849 minutes in the fixture).
#[tokio::test]
async fn live_wallet_is_serviced_while_history_lags() {
    let chain = MockChain::new_with_dummy_pow("fair-live-and-history");
    let live = Script::new_builder()
        .args(Bytes::from_static(b"live").pack())
        .build();
    let historical = Script::new_builder()
        .args(Bytes::from_static(b"history").pack())
        .build();
    chain.client_storage().update_filter_scripts(
        vec![
            ScriptStatus {
                script: historical,
                script_type: ScriptType::Lock,
                block_number: 10,
            },
            ScriptStatus {
                script: live,
                script_type: ScriptType::Lock,
                block_number: 1100,
            },
        ],
        SetScriptsCommand::All,
    );
    use crate::storage::scan::{ScanIdentity, ScanState, ScanStorage};
    let storage = chain.client_storage();
    let states = storage
        .get_filter_scripts()
        .into_iter()
        .map(|status| {
            let id = ScanIdentity::registered(storage, &status.script, status.script_type).unwrap();
            ScanState::settled(id, [7; 16], status.block_number, status.block_number)
        })
        .collect();
    storage.install_scan_states([7; 16], states).unwrap();
    let peer = PeerIndex::new(3);
    let peers = chain.create_peers();
    peers.add_peer(peer);
    peers
        .mock_prove_state(
            peer,
            VerifiableHeader::new(
                HeaderBuilder::default()
                    .epoch(EpochNumberWithFraction::new(0, 0, 1000).full_value())
                    .number(1101u64)
                    .build(),
                Default::default(),
                None,
                Default::default(),
            ),
        )
        .unwrap();
    let mut filter_data = Vec::new();
    golomb_coded_set::GCSFilterWriter::new(
        &mut filter_data,
        golomb_coded_set::SipHasher24Builder::new(0, 0),
        golomb_coded_set::M,
        golomb_coded_set::P,
    )
    .finish()
    .unwrap();
    let filter_data = Bytes::from(filter_data).pack();
    let mut parent = storage.get_last_check_point().1;
    let hashes: Vec<packed::Byte32> = (0..1103)
        .map(|_| {
            parent = ckb_types::utilities::calc_filter_hash(&parent, &filter_data).pack();
            parent.clone()
        })
        .collect();
    peers.mock_latest_block_filter_hashes(peer, 0, hashes[..1101].to_vec());
    let nc = MockNetworkContext::new(SupportProtocols::Filter);
    let mut protocol = chain.create_filter_protocol(peers.clone());
    protocol.notify(nc.context(), GET_BLOCK_FILTERS_TOKEN).await;
    let requests: Vec<u64> = nc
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
    assert!(
        requests.contains(&1101),
        "live wallet must be serviced before historical catch-up; requested {requests:?}"
    );
    protocol.notify(nc.context(), GET_BLOCK_FILTERS_TOKEN).await;
    let requests: Vec<u64> = nc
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
        requests,
        vec![1101, 11],
        "pending live response must not block historical service"
    );
    assert_eq!(
        chain
            .client_storage()
            .get_filter_scripts()
            .iter()
            .map(|s| s.block_number)
            .min(),
        Some(10),
        "requesting the live range must not promote historical coverage"
    );
    for height in 1101u64..=1103 {
        if height > 1101 {
            peers
                .mock_prove_state(
                    peer,
                    VerifiableHeader::new(
                        HeaderBuilder::default()
                            .epoch(EpochNumberWithFraction::new(0, 0, 1000).full_value())
                            .number(height)
                            .build(),
                        Default::default(),
                        None,
                        Default::default(),
                    ),
                )
                .unwrap();
            peers.mock_latest_block_filter_hashes(peer, 0, hashes[..height as usize].to_vec());
            protocol.notify(nc.context(), GET_BLOCK_FILTERS_TOKEN).await;
        }
        let response = packed::BlockFilters::new_builder()
            .start_number(height)
            .block_hashes(vec![packed::Byte32::default()])
            .filters(vec![filter_data.clone()])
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
        let cursors = storage.get_filter_scripts();
        assert_eq!(cursors.iter().map(|s| s.block_number).max(), Some(height));
        assert_eq!(cursors.iter().map(|s| s.block_number).min(), Some(10));
    }
    let response = packed::BlockFilters::new_builder()
        .start_number(11u64)
        .block_hashes(vec![packed::Byte32::default(); 10])
        .filters(vec![filter_data; 10])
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
    assert_eq!(
        storage
            .get_filter_scripts()
            .iter()
            .map(|s| s.block_number)
            .min(),
        Some(20)
    );
    assert_eq!(
        storage
            .get_filter_scripts()
            .iter()
            .map(|s| s.block_number)
            .max(),
        Some(1103)
    );
}

#[tokio::test]
async fn shorter_finalized_filter_reply_preserves_cache_and_next_request() {
    check_finalized_filter_reply(10, 3, false, 10, Some(11)).await;
}

#[tokio::test]
async fn conflicting_shorter_finalized_filter_reply_restarts_the_window() {
    check_finalized_filter_reply(10, 3, true, 0, None).await;
}

#[tokio::test]
async fn finalized_filter_requests_stop_at_checkpoint() {
    let boundary = CHECK_POINT_INTERVAL as usize;
    check_finalized_filter_reply(
        boundary - 1,
        3,
        false,
        boundary - 1,
        Some(CHECK_POINT_INTERVAL),
    )
    .await;
    check_finalized_filter_reply(boundary, 3, false, boundary, None).await;
    check_finalized_filter_reply(10, boundary + 3, false, boundary, None).await;
}

async fn check_finalized_filter_reply(
    cached_len: usize,
    response_len: usize,
    conflicting: bool,
    expected_len: usize,
    expected_next: Option<u64>,
) {
    let chain = MockChain::new_with_dummy_pow("short-filter-reply");
    let nc = MockNetworkContext::new(SupportProtocols::Filter);
    let peers = chain.create_peers();
    let peer = PeerIndex::new(1);
    peers.add_peer(peer);
    let tip = VerifiableHeader::new(
        HeaderBuilder::default()
            .epoch(EpochNumberWithFraction::new(0, 0, 100).full_value())
            .number(CHECK_POINT_INTERVAL * 2)
            .build(),
        Default::default(),
        None,
        Default::default(),
    );
    peers.mock_prove_state(peer, tip).unwrap();
    let storage = chain.client_storage();
    let (_, checkpoint) = storage.get_last_check_point();
    storage.update_check_points(1, &[packed::Byte32::default()]);
    storage.update_max_check_point_index(1);
    let cached = vec![packed::Byte32::default(); cached_len];
    peers
        .update_cached_block_filter_hashes(cached.clone())
        .await;
    let mut response = vec![packed::Byte32::default(); response_len];
    if conflicting {
        response[1] = packed::Byte32::from_slice(&[1; 32]).unwrap();
    }
    let content = packed::BlockFilterHashes::new_builder()
        .start_number(1u64)
        .parent_block_filter_hash(checkpoint)
        .block_filter_hashes(response)
        .build();
    let message = packed::BlockFilterMessage::new_builder()
        .set(content)
        .build();
    let mut protocol = chain.create_filter_protocol(Arc::clone(&peers));
    protocol.requested_hashes.write().unwrap().insert((peer, 1));
    protocol
        .received(nc.context(), peer, message.as_bytes())
        .await;
    assert_eq!(
        peers.get_cached_block_filter_hashes().await,
        (0, vec![packed::Byte32::default(); expected_len])
    );
    assert!(nc.not_banned(peer));
    let sent = nc.sent_messages().borrow();
    let requests = sent
        .iter()
        .filter_map(|(_, _, bytes)| {
            match packed::BlockFilterMessageReader::from_slice(bytes)
                .unwrap()
                .to_enum()
            {
                packed::BlockFilterMessageUnionReader::GetBlockFilterHashes(request) => {
                    Some(request.start_number().unpack())
                }
                _ => None,
            }
        })
        .collect::<Vec<u64>>();
    assert_eq!(requests, expected_next.into_iter().collect::<Vec<_>>());
}

#[tokio::test]
async fn test_block_filter_malformed_message() {
    let chain = MockChain::new_with_dummy_pow("test-block-filter");
    let nc = MockNetworkContext::new(SupportProtocols::Filter);

    let peers = chain.create_peers();
    let mut protocol = chain.create_filter_protocol(peers);

    let peer_index = PeerIndex::new(3);
    let data = Bytes::from(vec![2, 3, 4, 5]);
    protocol.received(nc.context(), peer_index, data).await;

    assert_eq!(
        nc.has_banned(peer_index).map(|(duration, _)| duration),
        Some(BAD_MESSAGE_BAN_TIME)
    );
}

#[tokio::test]
async fn test_block_filter_ignore_start_number() {
    let chain = MockChain::new_with_dummy_pow("test-block-filter");
    let nc = MockNetworkContext::new(SupportProtocols::Filter);

    let min_filtered_block_number = 3;
    chain.client_storage().update_filter_scripts(
        vec![ScriptStatus {
            script: Script::default(),
            script_type: ScriptType::Lock,
            block_number: min_filtered_block_number,
        }],
        Default::default(),
    );

    let peer_index = PeerIndex::new(3);
    let peers = {
        let tip_header = VerifiableHeader::new(
            HeaderBuilder::default()
                .epoch(EpochNumberWithFraction::new(0, 0, 100).full_value())
                .number(min_filtered_block_number + 1)
                .build(),
            Default::default(),
            None,
            Default::default(),
        );
        let peers = chain.create_peers();
        peers.add_peer(peer_index);
        peers.mock_prove_state(peer_index, tip_header).unwrap();
        peers
    };
    let mut protocol = chain.create_filter_protocol(peers);
    let content = packed::BlockFilters::new_builder()
        .start_number(min_filtered_block_number - 1)
        .block_hashes(vec![H256(rand::random()).pack(), H256(rand::random()).pack()].pack())
        .filters(vec![Bytes::from("abc").pack(), Bytes::from("def").pack()].pack())
        .build();
    let message = packed::BlockFilterMessage::new_builder()
        .set(content)
        .build();

    protocol
        .requested_filters
        .write()
        .unwrap()
        .insert((peer_index, min_filtered_block_number - 1));
    protocol
        .received(nc.context(), peer_index, message.as_bytes())
        .await;

    assert!(nc.not_banned(peer_index));
    assert!(nc.sent_messages().borrow().is_empty());
}

#[tokio::test]
async fn test_block_filter_empty_filters() {
    let chain = MockChain::new_with_dummy_pow("test-block-filter");
    let nc = MockNetworkContext::new(SupportProtocols::Filter);

    let min_filtered_block_number = 3;
    chain.client_storage().update_filter_scripts(
        vec![ScriptStatus {
            script: Script::default(),
            script_type: ScriptType::Lock,
            block_number: min_filtered_block_number,
        }],
        Default::default(),
    );

    let peer_index = PeerIndex::new(3);
    let peers = {
        let tip_header = VerifiableHeader::new(
            HeaderBuilder::default()
                .epoch(EpochNumberWithFraction::new(0, 0, 100).full_value())
                .number(min_filtered_block_number + 1)
                .build(),
            Default::default(),
            None,
            Default::default(),
        );
        let peers = chain.create_peers();
        peers.add_peer(peer_index);
        peers.mock_prove_state(peer_index, tip_header).unwrap();
        peers
    };
    let mut protocol = chain.create_filter_protocol(peers);
    let content = packed::BlockFilters::new_builder()
        .start_number(min_filtered_block_number + 1)
        .block_hashes(vec![])
        .filters(vec![])
        .build();
    let message = packed::BlockFilterMessage::new_builder()
        .set(content)
        .build();

    protocol
        .requested_filters
        .write()
        .unwrap()
        .insert((peer_index, min_filtered_block_number + 1));
    protocol
        .received(nc.context(), peer_index, message.as_bytes())
        .await;

    assert!(nc.not_banned(peer_index));
    assert!(nc.sent_messages().borrow().is_empty());
}

#[tokio::test]
async fn test_block_filter_invalid_filters_count() {
    let chain = MockChain::new_with_dummy_pow("test-block-filter");
    let nc = MockNetworkContext::new(SupportProtocols::Filter);
    let bad_message_allowed_each_hour = 5;

    let min_filtered_block_number = 3;
    chain.client_storage().update_filter_scripts(
        vec![ScriptStatus {
            script: Script::default(),
            script_type: ScriptType::Lock,
            block_number: min_filtered_block_number,
        }],
        Default::default(),
    );

    let peer_index = PeerIndex::new(3);
    let peers = {
        let tip_header = VerifiableHeader::new(
            HeaderBuilder::default()
                .epoch(EpochNumberWithFraction::new(0, 0, 100).full_value())
                .number(min_filtered_block_number + 1)
                .build(),
            Default::default(),
            None,
            Default::default(),
        );
        let peers = chain.create_peers_with_parameters(bad_message_allowed_each_hour);
        peers.add_peer(peer_index);
        peers.mock_prove_state(peer_index, tip_header).unwrap();
        peers
    };
    let mut protocol = chain.create_filter_protocol(peers);
    let content = packed::BlockFilters::new_builder()
        .start_number(min_filtered_block_number + 1)
        .block_hashes(vec![H256(rand::random()).pack(), H256(rand::random()).pack()].pack())
        .filters(vec![])
        .build();
    let message = packed::BlockFilterMessage::new_builder()
        .set(content)
        .build();

    protocol
        .requested_filters
        .write()
        .unwrap()
        .insert((peer_index, min_filtered_block_number + 1));
    protocol
        .received(nc.context(), peer_index, message.as_bytes())
        .await;
    assert_eq!(
        nc.has_banned(peer_index).map(|(duration, _)| duration),
        Some(BAD_MESSAGE_BAN_TIME)
    );
    assert!(nc.sent_messages().borrow().is_empty());
}

#[tokio::test]
async fn test_block_filter_start_number_greater_then_proved_number() {
    let chain = MockChain::new_with_dummy_pow("test-block-filter");
    let nc = MockNetworkContext::new(SupportProtocols::Filter);

    let min_filtered_block_number = 3;
    let proved_number = min_filtered_block_number;
    let start_number = min_filtered_block_number + 1;
    chain.client_storage().update_filter_scripts(
        vec![ScriptStatus {
            script: Script::default(),
            script_type: ScriptType::Lock,
            block_number: min_filtered_block_number,
        }],
        Default::default(),
    );

    let peer_index = PeerIndex::new(3);
    let peers = {
        let tip_header = VerifiableHeader::new(
            HeaderBuilder::default()
                .epoch(EpochNumberWithFraction::new(0, 0, 100).full_value())
                .number(proved_number)
                .build(),
            Default::default(),
            None,
            Default::default(),
        );
        let peers = chain.create_peers();
        peers.add_peer(peer_index);
        peers.mock_prove_state(peer_index, tip_header).unwrap();
        peers
    };
    let mut protocol = chain.create_filter_protocol(Arc::clone(&peers));
    let content = packed::BlockFilters::new_builder()
        .start_number(start_number)
        .block_hashes(vec![H256(rand::random()).pack(), H256(rand::random()).pack()].pack())
        .filters(vec![Bytes::from("abc").pack(), Bytes::from("def").pack()].pack())
        .build();
    let message = packed::BlockFilterMessage::new_builder()
        .set(content)
        .build();

    peers.mock_latest_block_filter_hashes(
        peer_index,
        0,
        vec![Default::default(); proved_number as usize],
    );
    protocol
        .requested_filters
        .write()
        .unwrap()
        .insert((peer_index, start_number));
    protocol
        .received(nc.context(), peer_index, message.as_bytes())
        .await;

    assert!(nc.not_banned(peer_index));
    assert!(nc.sent_messages().borrow().is_empty());
}

#[tokio::test(flavor = "multi_thread")]
async fn test_block_filter_ok_with_blocks_not_matched() {
    setup();

    let chain = MockChain::new_with_dummy_pow("test-block-filter").start();
    let nc = MockNetworkContext::new(SupportProtocols::Filter);

    let min_filtered_block_number = 30;
    let proved_number = min_filtered_block_number + 3;
    let start_number = min_filtered_block_number + 1;
    chain.client_storage().update_filter_scripts(
        vec![ScriptStatus {
            script: Script::default(),
            script_type: ScriptType::Lock,
            block_number: min_filtered_block_number,
        }],
        Default::default(),
    );

    chain.mine_to(proved_number);

    let snapshot = chain.shared().snapshot();

    let peer_index = PeerIndex::new(3);
    let peers = {
        let tip_header: VerifiableHeader = snapshot
            .get_verifiable_header_by_number(proved_number)
            .expect("block stored")
            .into();
        let peers = chain.create_peers();
        peers.add_peer(peer_index);
        peers.mock_prove_state(peer_index, tip_header).unwrap();
        peers
    };

    let mut protocol = chain.create_filter_protocol(Arc::clone(&peers));

    let block_hashes = {
        let block_hash_1 = snapshot.get_block_hash(start_number).unwrap();
        let block_hash_2 = snapshot.get_block_hash(start_number + 1).unwrap();
        vec![block_hash_1, block_hash_2]
    };
    let filters = {
        let filter_data_1 = snapshot.get_block_filter_data(start_number).unwrap();
        let filter_data_2 = snapshot.get_block_filter_data(start_number + 1).unwrap();
        vec![filter_data_1, filter_data_2]
    };
    let filter_hashes = {
        let mut filter_hashes = snapshot
            .get_block_filter_hashes_until(proved_number)
            .unwrap();
        filter_hashes.remove(0);
        filter_hashes
    };

    let blocks_count = block_hashes.len();
    let content = packed::BlockFilters::new_builder()
        .start_number(start_number)
        .block_hashes(block_hashes.pack())
        .filters(filters.pack())
        .build();
    let message = packed::BlockFilterMessage::new_builder()
        .set(content)
        .build();

    peers.mock_latest_block_filter_hashes(peer_index, 0, filter_hashes);
    protocol
        .requested_filters
        .write()
        .unwrap()
        .insert((peer_index, start_number));
    protocol
        .received(nc.context(), peer_index, message.as_bytes())
        .await;

    let filtered_block_number = start_number - 1 + blocks_count as u64;
    assert!(nc.not_banned(peer_index));
    assert_eq!(
        chain.client_storage().get_filter_scripts()[0].block_number,
        filtered_block_number
    );
    let message = {
        let content = packed::GetBlockFilters::new_builder()
            .start_number(filtered_block_number + 1)
            .build();
        packed::BlockFilterMessage::new_builder()
            .set(content)
            .build()
    };
    assert_eq!(
        nc.sent_messages().borrow().clone(),
        vec![(
            SupportProtocols::Filter.protocol_id(),
            peer_index,
            message.as_bytes()
        )]
    );
}

#[tokio::test(flavor = "multi_thread")]
async fn test_block_filter_ok_with_blocks_matched() {
    setup();

    let chain = MockChain::new_with_dummy_pow("test-block-filter").start();
    let nc = MockNetworkContext::new(SupportProtocols::Filter);

    let min_filtered_block_number = 30;
    let start_number = min_filtered_block_number + 1;
    let proved_number = start_number + 5;
    let script = Script::new_builder()
        .code_hash(H256(rand::random()).pack())
        .build();
    chain.client_storage().update_filter_scripts(
        vec![ScriptStatus {
            script: script.clone(),
            script_type: ScriptType::Lock,
            block_number: 0,
        }],
        SetScriptsCommand::All,
    );
    chain
        .client_storage()
        .update_min_filtered_block_number(min_filtered_block_number);

    chain.mine_to(start_number - 3);

    {
        let tx = {
            let tx = chain.get_cellbase_as_input(start_number - 5);
            let output = tx.output(0).unwrap().as_builder().lock(script).build();
            tx.as_advanced_builder().set_outputs(vec![output]).build()
        };
        chain.mine_block(|block| {
            let ids = vec![tx.proposal_short_id()];
            block.as_advanced_builder().proposals(ids).build()
        });
        chain.mine_blocks(1);
        chain.mine_block(|block| block.as_advanced_builder().transaction(tx.clone()).build());
        chain.mine_blocks(1);
    }

    chain.mine_to(proved_number);

    let snapshot = chain.shared().snapshot();

    let tip_header: VerifiableHeader = snapshot
        .get_verifiable_header_by_number(proved_number)
        .expect("block stored")
        .into();
    chain
        .client_storage()
        .update_last_state(&U256::one(), &tip_header.header().data(), &[]);

    let peer_index = PeerIndex::new(3);
    let (peers, prove_state_block_hash) = {
        let prove_state_block_hash = tip_header.header().hash();
        let peers = chain.create_peers();
        peers.add_peer(peer_index);
        peers.mock_prove_state(peer_index, tip_header).unwrap();
        (peers, prove_state_block_hash)
    };

    let filter_data_1 = snapshot.get_block_filter_data(start_number).unwrap();
    let filter_data_2 = snapshot.get_block_filter_data(start_number + 1).unwrap();
    let block_hash_1 = snapshot.get_block_hash(start_number).unwrap();
    let block_hash_2 = snapshot.get_block_hash(start_number + 1).unwrap();
    let filter_hashes = {
        let mut filter_hashes = snapshot
            .get_block_filter_hashes_until(start_number + 3)
            .unwrap();
        filter_hashes.remove(0);
        filter_hashes
    };

    let content = packed::BlockFilters::new_builder()
        .start_number(start_number)
        .block_hashes(vec![block_hash_1.clone(), block_hash_2].pack())
        .filters(vec![filter_data_1, filter_data_2].pack())
        .build();
    let message = packed::BlockFilterMessage::new_builder()
        .set(content)
        .build()
        .as_bytes();

    let mut protocol = chain.create_filter_protocol(Arc::clone(&peers));
    peers.mock_latest_block_filter_hashes(peer_index, 0, filter_hashes);
    protocol
        .requested_filters
        .write()
        .unwrap()
        .insert((peer_index, start_number));
    protocol.received(nc.context(), peer_index, message).await;
    assert!(nc.not_banned(peer_index));

    let get_blocks_proof_message = {
        let content = packed::GetBlocksProof::new_builder()
            .block_hashes(vec![block_hash_1].pack())
            .last_hash(prove_state_block_hash)
            .build();
        packed::LightClientMessage::new_builder()
            .set(content)
            .build()
            .as_bytes()
    };
    let get_block_filters_message = {
        let blocks_count = 2;
        let new_start_number = start_number - 1 + blocks_count + 1;
        let content = packed::GetBlockFilters::new_builder()
            .start_number(new_start_number)
            .build();
        packed::BlockFilterMessage::new_builder()
            .set(content)
            .build()
            .as_bytes()
    };
    assert_eq!(
        nc.sent_messages().borrow().clone(),
        vec![
            (
                SupportProtocols::LightClient.protocol_id(),
                peer_index,
                get_blocks_proof_message
            ),
            (
                SupportProtocols::Filter.protocol_id(),
                peer_index,
                get_block_filters_message
            )
        ]
    );
}

#[tokio::test]
async fn test_block_filter_notify_ask_filters() {
    let chain = MockChain::new_with_dummy_pow("test-block-filter");
    let nc = MockNetworkContext::new(SupportProtocols::Filter);

    let min_filtered_block_number = 3;
    // for should_ask() return true
    chain.client_storage().update_filter_scripts(
        vec![ScriptStatus {
            script: Script::default(),
            script_type: ScriptType::Lock,
            block_number: min_filtered_block_number,
        }],
        Default::default(),
    );

    let peer_index = PeerIndex::new(3);
    let peers = {
        let tip_header = VerifiableHeader::new(
            HeaderBuilder::default()
                .epoch(EpochNumberWithFraction::new(0, 0, 100).full_value())
                .number(min_filtered_block_number + 1)
                .build(),
            Default::default(),
            None,
            Default::default(),
        );
        let peers = chain.create_peers();
        peers.add_peer(peer_index);
        peers.mock_prove_state(peer_index, tip_header).unwrap();
        peers
    };
    let mut protocol = chain.create_filter_protocol(Arc::clone(&peers));

    peers.mock_latest_block_filter_hashes(
        peer_index,
        0,
        vec![Default::default(); min_filtered_block_number as usize + 1],
    );
    protocol.notify(nc.context(), GET_BLOCK_FILTERS_TOKEN).await;
    let message = {
        let start_number: u64 = min_filtered_block_number + 1;
        let content = packed::GetBlockFilters::new_builder()
            .start_number(start_number)
            .build();
        packed::BlockFilterMessage::new_builder()
            .set(content)
            .build()
    };

    assert_eq!(
        nc.sent_messages().borrow().clone(),
        vec![(
            SupportProtocols::Filter.protocol_id(),
            peer_index,
            message.as_bytes()
        )]
    );
}

#[tokio::test]
async fn test_filter_hash_request_after_checkpoint_quorum_loss() {
    let chain = MockChain::new_with_dummy_pow("test-block-filter");
    let light_client_network_context = MockNetworkContext::new(SupportProtocols::LightClient);
    let filter_network_context = MockNetworkContext::new(SupportProtocols::Filter);

    let storage = chain.client_storage();
    let (initial_check_point_index, initial_check_point) = storage.get_last_check_point();
    assert_eq!(initial_check_point_index, 0);

    let next_check_point = H256(rand::random()).pack();
    let proved_number = CHECK_POINT_INTERVAL * 2;
    let tip_header = VerifiableHeader::new(
        HeaderBuilder::default()
            .epoch(EpochNumberWithFraction::new(0, 0, 100).full_value())
            .number(proved_number)
            .build(),
        Default::default(),
        None,
        Default::default(),
    );
    let peer_indexes = (1..=4).map(PeerIndex::new).collect::<Vec<_>>();
    let peers = chain.create_peers();
    peers.set_max_outbound_peers(8);
    for peer_index in &peer_indexes {
        peers.add_peer(*peer_index);
        peers
            .mock_prove_state(*peer_index, tip_header.clone())
            .unwrap();
        let next_start_number = peers
            .add_check_points(
                *peer_index,
                proved_number,
                0,
                &[initial_check_point.clone(), next_check_point.clone()],
            )
            .unwrap();
        assert!(next_start_number.is_none());
    }

    let mut light_client_protocol = chain.create_light_client_protocol(Arc::clone(&peers));
    light_client_protocol
        .notify(light_client_network_context.context(), REFRESH_PEERS_TOKEN)
        .await;
    assert_eq!(storage.get_last_check_point(), (1, next_check_point));

    peers.remove_peer(peer_indexes[3]).await;
    light_client_protocol
        .notify(light_client_network_context.context(), REFRESH_PEERS_TOKEN)
        .await;

    let mut filter_protocol = chain.create_filter_protocol(peers);
    filter_protocol
        .notify(
            filter_network_context.context(),
            GET_BLOCK_FILTER_HASHES_TOKEN,
        )
        .await;

    let expected_message = packed::BlockFilterMessage::new_builder()
        .set(
            packed::GetBlockFilterHashes::new_builder()
                .start_number(1u64)
                .build(),
        )
        .build()
        .as_bytes();
    let sent_messages = filter_network_context.sent_messages().borrow();
    assert_eq!(sent_messages.len(), 1);
    let (protocol_id, peer_index, message) = &sent_messages[0];
    assert_eq!(*protocol_id, SupportProtocols::Filter.protocol_id());
    assert!(peer_indexes[..3].contains(peer_index));
    assert_eq!(message, &expected_message);
}

#[tokio::test]
async fn test_block_filter_notify_no_proved_peers() {
    let chain = MockChain::new_with_dummy_pow("test-block-filter");
    let nc = MockNetworkContext::new(SupportProtocols::Filter);

    let peer_index = PeerIndex::new(3);
    let peers = {
        let peers = chain.create_peers();
        peers.add_peer(peer_index);
        peers.request_last_state(peer_index).unwrap();
        peers
    };
    let mut protocol = chain.create_filter_protocol(peers);

    protocol.notify(nc.context(), GET_BLOCK_FILTERS_TOKEN).await;

    assert!(nc.sent_messages().borrow().is_empty());
}

#[tokio::test]
async fn test_block_filter_notify_not_reach_ask() {
    let chain = MockChain::new_with_dummy_pow("test-block-filter");
    let nc = MockNetworkContext::new(SupportProtocols::Filter);

    let min_filtered_block_number = 3;
    chain.client_storage().update_filter_scripts(
        vec![ScriptStatus {
            script: Script::default(),
            script_type: ScriptType::Lock,
            block_number: min_filtered_block_number,
        }],
        Default::default(),
    );

    let peer_index = PeerIndex::new(3);
    let peers = {
        let tip_header = VerifiableHeader::new(
            HeaderBuilder::default()
                .epoch(EpochNumberWithFraction::new(0, 0, 100).full_value())
                .number(5u64)
                .build(),
            Default::default(),
            None,
            Default::default(),
        );
        let peers = chain.create_peers();
        peers.add_peer(peer_index);
        peers.mock_prove_state(peer_index, tip_header).unwrap();
        peers
    };
    let mut protocol = chain.create_filter_protocol(peers);
    protocol.last_ask_time = Arc::new(RwLock::new(Some(Instant::now())));

    protocol.notify(nc.context(), GET_BLOCK_FILTERS_TOKEN).await;

    assert!(nc.sent_messages().borrow().is_empty());
}

#[tokio::test]
async fn test_block_filter_notify_proved_number_not_big_enough() {
    let chain = MockChain::new_with_dummy_pow("test-block-filter");
    let nc = MockNetworkContext::new(SupportProtocols::Filter);

    let min_filtered_block_number = 3;
    // for should_ask() return true
    chain.client_storage().update_filter_scripts(
        vec![ScriptStatus {
            script: Script::default(),
            script_type: ScriptType::Lock,
            block_number: min_filtered_block_number,
        }],
        Default::default(),
    );

    let peer_index = PeerIndex::new(3);
    let peers = {
        let tip_header = VerifiableHeader::new(
            HeaderBuilder::default()
                .epoch(EpochNumberWithFraction::new(0, 0, 100).full_value())
                .number(min_filtered_block_number)
                .build(),
            Default::default(),
            None,
            Default::default(),
        );
        let peers = chain.create_peers();
        peers.add_peer(peer_index);
        peers.mock_prove_state(peer_index, tip_header).unwrap();
        peers
    };
    let mut protocol = chain.create_filter_protocol(peers);

    protocol.notify(nc.context(), GET_BLOCK_FILTERS_TOKEN).await;

    assert!(nc.sent_messages().borrow().is_empty());
}

#[tokio::test]
async fn test_block_filter_notify_recover_matched_blocks() {
    let chain = MockChain::new_with_dummy_pow("test-block-filter");
    let nc = MockNetworkContext::new(SupportProtocols::Filter);

    let min_filtered_block_number = 3;
    chain
        .client_storage()
        .update_min_filtered_block_number(min_filtered_block_number);

    let peer_index = PeerIndex::new(3);
    let tip_header = VerifiableHeader::new(
        HeaderBuilder::default()
            .epoch(EpochNumberWithFraction::new(0, 0, 100).full_value())
            .number(min_filtered_block_number + 2)
            .build(),
        Default::default(),
        None,
        Default::default(),
    );
    let tip_hash = tip_header.header().hash();
    chain
        .client_storage()
        .update_last_state(&U256::one(), &tip_header.header().data(), &[]);
    let peers = {
        let peers = chain.create_peers();
        peers.add_peer(peer_index);
        peers.mock_prove_state(peer_index, tip_header).unwrap();
        peers
    };
    let unproved_block_hash = H256(rand::random()).pack();
    let proved_block_hash = H256(rand::random()).pack();
    let matched_blocks = vec![
        (unproved_block_hash.clone(), false),
        (proved_block_hash.clone(), true),
    ];
    chain
        .client_storage()
        .add_matched_blocks(2, 2, matched_blocks);
    let mut protocol = chain.create_filter_protocol(Arc::clone(&peers));

    peers.mock_latest_block_filter_hashes(
        peer_index,
        0,
        vec![Default::default(); min_filtered_block_number as usize + 2],
    );
    protocol.notify(nc.context(), GET_BLOCK_FILTERS_TOKEN).await;

    let get_blocks_proof_message = {
        let content = packed::GetBlocksProof::new_builder()
            .block_hashes(vec![unproved_block_hash].pack())
            .last_hash(tip_hash.clone())
            .build();
        packed::LightClientMessage::new_builder()
            .set(content.clone())
            .build()
            .as_bytes()
    };
    let get_blocks_message = {
        let content = packed::GetBlocks::new_builder()
            .block_hashes(vec![proved_block_hash].pack())
            .build();
        packed::SyncMessage::new_builder()
            .set(content.clone())
            .build()
            .as_bytes()
    };
    let get_block_filters_message = {
        let start_number: u64 = min_filtered_block_number + 1;
        let content = packed::GetBlockFilters::new_builder()
            .start_number(start_number)
            .build();
        packed::BlockFilterMessage::new_builder()
            .set(content)
            .build()
            .as_bytes()
    };
    assert_eq!(
        nc.sent_messages().borrow().clone(),
        vec![
            (
                SupportProtocols::LightClient.protocol_id(),
                peer_index,
                get_blocks_proof_message,
            ),
            (
                SupportProtocols::Sync.protocol_id(),
                peer_index,
                get_blocks_message,
            ),
            (
                SupportProtocols::Filter.protocol_id(),
                peer_index,
                get_block_filters_message,
            ),
        ]
    );
}

#[tokio::test(flavor = "multi_thread")]
async fn test_block_filter_without_enough_hashes() {
    setup();

    let chain = MockChain::new_with_dummy_pow("test-block-filter").start();
    let nc = MockNetworkContext::new(SupportProtocols::Filter);

    let min_filtered_block_number = 30;
    let start_number = min_filtered_block_number + 1;
    let proved_number = start_number + 5;
    let script = Script::new_builder()
        .code_hash(H256(rand::random()).pack())
        .build();
    chain.client_storage().update_filter_scripts(
        vec![ScriptStatus {
            script: script.clone(),
            script_type: ScriptType::Lock,
            block_number: 0,
        }],
        SetScriptsCommand::All,
    );
    chain
        .client_storage()
        .update_min_filtered_block_number(min_filtered_block_number);

    chain.mine_to(start_number - 3);

    {
        let tx = {
            let tx = chain.get_cellbase_as_input(start_number - 5);
            let output = tx.output(0).unwrap().as_builder().lock(script).build();
            tx.as_advanced_builder().set_outputs(vec![output]).build()
        };
        chain.mine_block(|block| {
            let ids = vec![tx.proposal_short_id()];
            block.as_advanced_builder().proposals(ids).build()
        });
        chain.mine_blocks(1);
        chain.mine_block(|block| block.as_advanced_builder().transaction(tx.clone()).build());
        chain.mine_blocks(1);
    }

    chain.mine_to(proved_number);

    let snapshot = chain.shared().snapshot();

    let tip_header: VerifiableHeader = snapshot
        .get_verifiable_header_by_number(proved_number)
        .expect("block stored")
        .into();
    chain
        .client_storage()
        .update_last_state(&U256::one(), &tip_header.header().data(), &[]);

    let peer_index = PeerIndex::new(3);
    let peers = {
        let peers = chain.create_peers();
        peers.add_peer(peer_index);
        peers.mock_prove_state(peer_index, tip_header).unwrap();
        peers.set_max_outbound_peers(3);
        peers
    };

    let filter_data_1 = snapshot.get_block_filter_data(start_number).unwrap();
    let filter_data_2 = snapshot.get_block_filter_data(start_number + 1).unwrap();
    let block_hash_1 = snapshot.get_block_hash(start_number).unwrap();
    let block_hash_2 = snapshot.get_block_hash(start_number + 1).unwrap();
    let filter_hashes = {
        let mut filter_hashes = snapshot
            .get_block_filter_hashes_until(start_number + 3)
            .unwrap();
        filter_hashes.remove(0);
        filter_hashes
    };

    let content = packed::BlockFilters::new_builder()
        .start_number(start_number)
        .block_hashes(vec![block_hash_1.clone(), block_hash_2].pack())
        .filters(vec![filter_data_1, filter_data_2].pack())
        .build();
    let message = packed::BlockFilterMessage::new_builder()
        .set(content)
        .build()
        .as_bytes();

    let mut protocol = chain.create_filter_protocol(Arc::clone(&peers));
    peers.mock_latest_block_filter_hashes(peer_index, 0, filter_hashes);
    protocol
        .requested_filters
        .write()
        .unwrap()
        .insert((peer_index, start_number));
    protocol.received(nc.context(), peer_index, message).await;
    assert!(nc.not_banned(peer_index));

    assert!(nc.sent_messages().borrow().is_empty());
}

#[test]
fn truncated_gcs_filter_returns_protocol_error_without_advancing_progress() {
    let chain = MockChain::new_with_dummy_pow("truncated-gcs");
    chain.client_storage().update_filter_scripts(
        vec![ScriptStatus {
            script: Script::default(),
            script_type: ScriptType::Lock,
            block_number: 0,
        }],
        Default::default(),
    );
    let protocol = chain.create_filter_protocol(chain.create_peers());
    // A valid Molecule envelope containing a truncated Golomb-coded set.
    let filters = packed::BlockFilters::new_builder()
        .start_number(1u64)
        .block_hashes(vec![packed::Byte32::default()])
        .filters(vec![Bytes::from(1u64.to_le_bytes().to_vec()).pack()])
        .build();
    let error = protocol.check_filters_data(filters, 1).unwrap_err();
    assert_eq!(
        error.code(),
        crate::protocols::StatusCode::MalformedProtocolMessage
    );
    assert_eq!(chain.client_storage().get_min_filtered_block_number(), 0);
    assert!(chain
        .client_storage()
        .get_earliest_matched_blocks()
        .is_none());
}

#[tokio::test]
async fn exhausted_filter_height_does_not_wrap_or_advance() {
    let chain = MockChain::new_with_dummy_pow("filter-height-boundary");
    chain.client_storage().update_filter_scripts(
        vec![ScriptStatus {
            script: Script::default(),
            script_type: ScriptType::Lock,
            block_number: u64::MAX,
        }],
        Default::default(),
    );
    let peer = PeerIndex::new(3);
    let peers = chain.create_peers();
    peers.add_peer(peer);
    peers
        .mock_prove_state(
            peer,
            VerifiableHeader::new(
                HeaderBuilder::default()
                    .epoch(EpochNumberWithFraction::new(0, 0, 100).full_value())
                    .number(u64::MAX)
                    .build(),
                Default::default(),
                None,
                Default::default(),
            ),
        )
        .unwrap();
    let mut protocol = chain.create_filter_protocol(peers);
    let nc = MockNetworkContext::new(SupportProtocols::Filter);
    let content = packed::BlockFilters::new_builder()
        .start_number(0u64)
        .block_hashes(vec![packed::Byte32::default()])
        .filters(vec![Bytes::from_static(&[0]).pack()])
        .build();
    let message = packed::BlockFilterMessage::new_builder()
        .set(content)
        .build();
    protocol
        .requested_filters
        .write()
        .unwrap()
        .insert((peer, 0));
    protocol
        .received(nc.context(), peer, message.as_bytes())
        .await;
    assert_eq!(
        chain.client_storage().get_min_filtered_block_number(),
        u64::MAX
    );
    assert!(chain
        .client_storage()
        .get_earliest_matched_blocks()
        .is_none());
    assert!(nc.sent_messages().borrow().is_empty());
}

#[tokio::test]
async fn partially_missing_range_discards_suffix_before_reloading_work() {
    for in_memory in [false, true] {
        let chain = MockChain::new_with_dummy_pow("partial-missing-range");
        let storage = chain.client_storage();
        storage.update_filter_scripts(
            vec![ScriptStatus {
                script: Script::default(),
                script_type: ScriptType::Lock,
                block_number: 0,
            }],
            SetScriptsCommand::All,
        );
        let tip = VerifiableHeader::new(
            HeaderBuilder::default()
                .epoch(EpochNumberWithFraction::new(0, 0, 10000).full_value())
                .number(5000u64)
                .build(),
            Default::default(),
            None,
            Default::default(),
        );
        storage.update_last_state(&U256::one(), &tip.header().data(), &[]);
        storage.update_min_filtered_block_number(5000);
        let peers = chain.create_peers();
        let peer = PeerIndex::new(3);
        peers.add_peer(peer);
        peers.mock_prove_state(peer, tip).unwrap();
        let missing = packed::Byte32::new([1; 32]);
        let present = packed::Byte32::new([2; 32]);
        storage.add_matched_blocks(
            10,
            3,
            vec![(missing.clone(), false), (present.clone(), true)],
        );
        storage.add_matched_blocks(5000, 1, vec![(packed::Byte32::new([3; 32]), false)]);
        peers.mark_fetching_headers_missing(&[missing]);
        if in_memory {
            peers
                .matched_blocks()
                .write()
                .await
                .insert(present.unpack(), (true, None));
        }
        let mut protocol = chain.create_filter_protocol(peers.clone());
        let nc = MockNetworkContext::new(SupportProtocols::Filter);
        protocol.notify(nc.context(), GET_BLOCK_FILTERS_TOKEN).await;
        assert!(
            storage.get_earliest_matched_blocks().is_none(),
            "partial missing range cannot replay only its surviving subset"
        );
        assert!(peers.matched_blocks().read().await.is_empty());
        assert!(storage.get_min_filtered_block_number() < 10);
        assert!(storage
            .get_scripts_hash(11)
            .contains(&Script::default().calc_script_hash()));
    }
}

#[tokio::test]
async fn filter_hash_window_rejects_wrong_exact_checkpoint_endpoint() {
    let chain = MockChain::new_with_dummy_pow("exact-checkpoint-endpoint");
    let storage = chain.client_storage();
    let checkpoint = storage.get_last_check_point().1;
    storage.update_check_points(1, &[packed::Byte32::default()]);
    storage.update_max_check_point_index(1);
    let peer = PeerIndex::new(3);
    let peers = chain.create_peers();
    peers.add_peer(peer);
    peers
        .mock_prove_state(
            peer,
            VerifiableHeader::new(
                HeaderBuilder::default()
                    .epoch(EpochNumberWithFraction::new(0, 0, 100).full_value())
                    .number(CHECK_POINT_INTERVAL * 2)
                    .build(),
                Default::default(),
                None,
                Default::default(),
            ),
        )
        .unwrap();
    let nc = MockNetworkContext::new(SupportProtocols::Filter);
    let mut hashes = vec![packed::Byte32::default(); CHECK_POINT_INTERVAL as usize];
    *hashes.last_mut().unwrap() = packed::Byte32::from_slice(&[1; 32]).unwrap();
    let response = packed::BlockFilterHashes::new_builder()
        .start_number(1u64)
        .parent_block_filter_hash(checkpoint)
        .block_filter_hashes(hashes)
        .build();
    let mut protocol = chain.create_filter_protocol(peers.clone());
    protocol.requested_hashes.write().unwrap().insert((peer, 1));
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
    assert!(
        peers.get_cached_block_filter_hashes().await.1.is_empty(),
        "wrong checkpoint endpoint must not enter cache"
    );
}

#[tokio::test]
async fn scoped_proof_service_rotates_after_busy_peer_releases_request() {
    use crate::storage::scan::{ScanIdentity, ScanRange, ScanState};
    let chain = MockChain::new_with_dummy_pow("scoped-proof-turns");
    let peer = PeerIndex::new(3);
    let peers = chain.create_peers();
    peers.add_peer(peer);
    let header = HeaderBuilder::default()
        .epoch(EpochNumberWithFraction::new(0, 0, 1000).full_value())
        .number(101u64)
        .build();
    peers
        .mock_prove_state(
            peer,
            VerifiableHeader::new(header.clone(), Default::default(), None, Default::default()),
        )
        .unwrap();
    let states: Vec<_> = [(1u8, 100), (2u8, 10)]
        .into_iter()
        .map(|(id, height)| {
            let mut state = ScanState::settled(
                ScanIdentity {
                    suffix: vec![id],
                    registration: vec![id; 24],
                },
                [7; 16],
                0,
                height,
            );
            state.pending = Some(ScanRange {
                id: [id; 16],
                start: height + 1,
                end: height + 1,
                anchor: [9; 32],
                matches: vec![[id; 32]],
            });
            state
        })
        .collect();
    let matched = std::collections::HashMap::from([
        (H256::from([1; 32]), (false, None)),
        (H256::from([2; 32]), (false, None)),
    ]);
    let nc = MockNetworkContext::new(SupportProtocols::Filter);
    for expected in [1u8, 2, 1] {
        crate::utils::scans::service_proofs(
            &states,
            peers.clone(),
            &header.data(),
            &matched,
            nc.context(),
            16,
        )
        .await;
        let messages = nc.sent_messages().borrow();
        let requests: Vec<_> = messages
            .iter()
            .filter_map(|(_, _, data)| packed::LightClientMessageReader::from_slice(data).ok())
            .filter_map(|m| match m.to_enum() {
                packed::LightClientMessageUnionReader::GetBlocksProof(p) => Some(p.to_entity()),
                _ => None,
            })
            .collect();
        assert_eq!(
            requests.last().unwrap().block_hashes().get(0).unwrap(),
            packed::Byte32::from_slice(&[expected; 32]).unwrap()
        );
        let count = requests.len();
        drop(messages);
        crate::utils::scans::service_proofs(
            &states,
            peers.clone(),
            &header.data(),
            &matched,
            nc.context(),
            16,
        )
        .await;
        assert_eq!(
            nc.sent_messages().borrow().len(),
            count,
            "busy peer must not consume next scan turn"
        );
        peers.update_blocks_proof_request(peer, None, true);
    }
}

#[tokio::test]
async fn scoped_delayed_response_retains_window_beyond_cache_capacity() {
    use crate::storage::scan::{ScanIdentity, ScanState, ScanStorage};
    let chain = MockChain::new_with_dummy_pow("pinned-window-response");
    let storage = chain.client_storage();
    let interval = CHECK_POINT_INTERVAL as usize;
    let scripts: Vec<_> = (0..9)
        .map(|n| ScriptStatus {
            script: Script::new_builder().args(vec![n as u8].pack()).build(),
            script_type: ScriptType::Lock,
            block_number: (n * interval) as u64,
        })
        .collect();
    storage.update_filter_scripts(scripts, SetScriptsCommand::All);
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
    let mut data = Vec::new();
    golomb_coded_set::GCSFilterWriter::new(
        &mut data,
        golomb_coded_set::SipHasher24Builder::new(0, 0),
        golomb_coded_set::M,
        golomb_coded_set::P,
    )
    .finish()
    .unwrap();
    let data = Bytes::from(data).pack();
    let genesis = storage.get_last_check_point().1;
    let mut parent = genesis.clone();
    let hashes: Vec<packed::Byte32> = (0..9 * interval)
        .map(|_| {
            parent = ckb_types::utilities::calc_filter_hash(&parent, &data).pack();
            parent.clone()
        })
        .collect();
    let cps: Vec<_> = (1..=9).map(|n| hashes[n * interval - 1].clone()).collect();
    storage.update_check_points(1, &cps);
    storage.update_max_check_point_index(9);
    let peer = PeerIndex::new(3);
    let peers = chain.create_peers();
    peers.add_peer(peer);
    peers
        .mock_prove_state(
            peer,
            VerifiableHeader::new(
                HeaderBuilder::default()
                    .epoch(EpochNumberWithFraction::new(0, 0, 1000).full_value())
                    .number((9 * interval + 1) as u64)
                    .build(),
                Default::default(),
                None,
                Default::default(),
            ),
        )
        .unwrap();
    let nc = MockNetworkContext::new(SupportProtocols::Filter);
    let mut protocol = chain.create_filter_protocol(peers);
    for n in (0..9).rev() {
        let parent = if n == 0 {
            genesis.clone()
        } else {
            cps[n - 1].clone()
        };
        assert!(protocol.windows.write().unwrap().insert(
            [7; 16],
            n as u32,
            parent,
            cps[n].clone(),
            hashes[n * interval..(n + 1) * interval].to_vec(),
            interval
        ));
        protocol.notify(nc.context(), GET_BLOCK_FILTERS_TOKEN).await;
    }
    let start = (8 * interval + 1) as u64;
    let response = packed::BlockFilters::new_builder()
        .start_number(start)
        .block_hashes(vec![packed::Byte32::default()])
        .filters(vec![data])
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
    let continued = nc.sent_messages().borrow().iter().any(|(_, _, data)| {
        matches!(
            packed::BlockFilterMessageReader::from_slice(data).map(|m| m.to_enum()),
            Ok(packed::BlockFilterMessageUnionReader::GetBlockFilters(req))
                if Unpack::<u64>::unpack(&req.start_number()) == start + 1
        )
    });
    assert!(
        continued,
        "valid delayed response survives unrelated cache churn"
    );
    assert_eq!(
        storage
            .get_filter_scripts()
            .iter()
            .map(|s| s.block_number)
            .max(),
        Some(start - 1),
        "a partly received window is not saved"
    );
}

#[tokio::test]
async fn scoped_wire_reply_is_rejected_after_registration_or_epoch_changes() {
    use crate::storage::scan::{ScanIdentity, ScanState, ScanStorage};
    for reorg in [false, true] {
        let chain = MockChain::new_with_dummy_pow("stale-scoped-wire");
        let storage = chain.client_storage();
        // A three-script cohort shares the one request.
        let statuses = || -> Vec<ScriptStatus> {
            (0..3u8)
                .map(|n| ScriptStatus {
                    script: Script::new_builder().args([n].pack()).build(),
                    script_type: ScriptType::Lock,
                    block_number: 10,
                })
                .collect()
        };
        storage.update_filter_scripts(statuses(), SetScriptsCommand::All);
        let states = statuses()
            .iter()
            .map(|status| {
                let id =
                    ScanIdentity::registered(storage, &status.script, ScriptType::Lock).unwrap();
                ScanState::settled(id, [7; 16], 10, 10)
            })
            .collect();
        storage.install_scan_states([7; 16], states).unwrap();
        let peer = PeerIndex::new(3);
        let peers = chain.create_peers();
        peers.add_peer(peer);
        peers
            .mock_prove_state(
                peer,
                VerifiableHeader::new(
                    HeaderBuilder::default()
                        .epoch(EpochNumberWithFraction::new(0, 0, 1000).full_value())
                        .number(11u64)
                        .build(),
                    Default::default(),
                    None,
                    Default::default(),
                ),
            )
            .unwrap();
        let mut data = Vec::new();
        golomb_coded_set::GCSFilterWriter::new(
            &mut data,
            golomb_coded_set::SipHasher24Builder::new(0, 0),
            golomb_coded_set::M,
            golomb_coded_set::P,
        )
        .finish()
        .unwrap();
        let data = Bytes::from(data).pack();
        let mut parent = storage.get_last_check_point().1;
        let hashes: Vec<packed::Byte32> = (0..11)
            .map(|_| {
                parent = ckb_types::utilities::calc_filter_hash(&parent, &data).pack();
                parent.clone()
            })
            .collect();
        peers.mock_latest_block_filter_hashes(peer, 0, hashes);
        let nc = MockNetworkContext::new(SupportProtocols::Filter);
        let mut protocol = chain.create_filter_protocol(peers);
        protocol.notify(nc.context(), GET_BLOCK_FILTERS_TOKEN).await;
        assert_eq!(
            nc.sent_messages().borrow().len(),
            1,
            "one request per cohort"
        );
        if reorg {
            storage.rollback_to_block(11);
        } else {
            storage.update_filter_scripts(statuses(), SetScriptsCommand::All);
        }
        let response = packed::BlockFilters::new_builder()
            .start_number(11u64)
            .block_hashes(vec![packed::Byte32::default()])
            .filters(vec![data])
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
        let states = storage.scan_states().unwrap().unwrap();
        assert_eq!(states.len(), 3);
        for state in states {
            assert_eq!(
                state.settled, 10,
                "stale wire response cannot settle replacement or reorg epoch"
            );
            assert!(state.pending.is_none());
        }
    }
}

#[tokio::test]
async fn scoped_capacity_is_shared_between_scopes_for_proofs_and_bodies() {
    use crate::storage::scan::{ScanIdentity, ScanRange, ScanState};
    for proved in [false, true] {
        let chain = MockChain::new_with_dummy_pow("scoped-capacity-budget");
        let peers = chain.create_peers();
        let header = HeaderBuilder::default()
            .epoch(EpochNumberWithFraction::new(0, 0, 1000).full_value())
            .number(101u64)
            .build();
        for id in [3, 4] {
            let peer = PeerIndex::new(id);
            peers.add_peer(peer);
            peers
                .mock_prove_state(
                    peer,
                    VerifiableHeader::new(
                        header.clone(),
                        Default::default(),
                        None,
                        Default::default(),
                    ),
                )
                .unwrap();
        }
        let mut matched = std::collections::HashMap::new();
        let states: Vec<_> = [(1u8, 100), (2u8, 10)]
            .into_iter()
            .map(|(id, height)| {
                let hashes: Vec<_> = (0..crate::protocols::GET_BLOCKS_PROOF_LIMIT * 2 + 1)
                    .map(|n| {
                        let mut hash = [id; 32];
                        hash[..8].copy_from_slice(&(n as u64).to_be_bytes());
                        matched.insert(H256::from(hash), (proved, None));
                        hash
                    })
                    .collect();
                let mut state = ScanState::settled(
                    ScanIdentity {
                        suffix: vec![id],
                        registration: vec![id; 24],
                    },
                    [7; 16],
                    0,
                    height,
                );
                state.pending = Some(ScanRange {
                    id: [id; 16],
                    start: height + 1,
                    end: height + 1,
                    anchor: [9; 32],
                    matches: hashes,
                });
                state
            })
            .collect();
        // Put recovery first, as happens after the active scope's previous turn.
        *peers.scoped_proof_turn.write().unwrap() = Some(vec![1]);
        let nc = MockNetworkContext::new(SupportProtocols::Filter);
        crate::utils::scans::service_proofs(
            &states,
            peers.clone(),
            &header.data(),
            &matched,
            nc.context(),
            16,
        )
        .await;
        let mut owners: Vec<_> = nc
            .sent_messages()
            .borrow()
            .iter()
            .map(|(_, _, data)| {
                let hash = if proved {
                    match packed::SyncMessageReader::from_slice(data)
                        .unwrap()
                        .to_enum()
                    {
                        packed::SyncMessageUnionReader::GetBlocks(p) => {
                            p.to_entity().block_hashes().get(0).unwrap()
                        }
                        _ => panic!("expected body request"),
                    }
                } else {
                    match packed::LightClientMessageReader::from_slice(data)
                        .unwrap()
                        .to_enum()
                    {
                        packed::LightClientMessageUnionReader::GetBlocksProof(p) => {
                            p.to_entity().block_hashes().get(0).unwrap()
                        }
                        _ => panic!("expected proof request"),
                    }
                };
                hash.as_slice()[31]
            })
            .collect();
        owners.sort();
        assert_eq!(
            owners,
            vec![1, 2],
            "one scope must not consume both idle slots"
        );
        for id in [3, 4] {
            let peer = PeerIndex::new(id);
            peers.update_blocks_proof_request(peer, None, true);
            peers.update_blocks_request(peer, None);
        }
        nc.sent_messages().borrow_mut().clear();
        crate::utils::scans::service_proofs(
            &states[..1],
            peers.clone(),
            &header.data(),
            &matched,
            nc.context(),
            16,
        )
        .await;
        assert_eq!(
            nc.sent_messages().borrow().len(),
            2,
            "one eligible scope should fill spare capacity"
        );
    }
}

#[tokio::test]
async fn stalled_historical_hash_window_rotates_and_restores_partial_hashes() {
    use crate::storage::scan::{ScanIdentity, ScanState, ScanStorage};
    let chain = MockChain::new_with_dummy_pow("stalled-hash-window");
    let storage = chain.client_storage();
    let registrations: Vec<_> = [10, CHECK_POINT_INTERVAL + 10]
        .into_iter()
        .enumerate()
        .map(|(id, block_number)| ScriptStatus {
            script: Script::new_builder()
                .args(Bytes::from(vec![id as u8]).pack())
                .build(),
            script_type: ScriptType::Lock,
            block_number,
        })
        .collect();
    storage.update_filter_scripts(registrations, SetScriptsCommand::All);
    let registrations = storage.get_filter_scripts();
    let states = registrations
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
    storage.update_check_points(
        1,
        &[packed::Byte32::new([1; 32]), packed::Byte32::new([2; 32])],
    );
    storage.update_max_check_point_index(2);
    let peers = chain.create_peers();
    let partial = vec![packed::Byte32::new([9; 32]); 20];
    peers
        .update_cached_block_filter_hashes(partial.clone())
        .await;
    let mut protocol = chain.create_filter_protocol(peers.clone());
    let nc = MockNetworkContext::new(SupportProtocols::Filter);
    let clock = ckb_systemtime::faketime();
    clock.set_faketime(100_000);
    protocol
        .notify(nc.context(), GET_BLOCK_FILTER_HASHES_TOKEN)
        .await;
    assert_eq!(
        peers.get_cached_block_filter_hashes().await,
        (0, partial.clone())
    );
    clock.set_faketime(116_000);
    protocol
        .notify(nc.context(), GET_BLOCK_FILTER_HASHES_TOKEN)
        .await;
    assert_eq!(
        peers.get_cached_block_filter_hashes().await.0,
        1,
        "stalled history cannot hold the active finalized window"
    );
    clock.set_faketime(132_000);
    protocol
        .notify(nc.context(), GET_BLOCK_FILTER_HASHES_TOKEN)
        .await;
    assert_eq!(peers.get_cached_block_filter_hashes().await, (0, partial));
}
