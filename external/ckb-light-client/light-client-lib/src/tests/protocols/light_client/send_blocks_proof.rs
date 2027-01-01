use ckb_network::{CKBProtocolHandler, PeerIndex, SupportProtocols};
use ckb_types::{
    core::BlockNumber, h256, packed, prelude::*, utilities::merkle_mountain_range::VerifiableHeader,
};

use crate::{
    protocols::{LastState, ProveRequest, ProveState, StatusCode},
    tests::{
        prelude::*,
        utils::{MockChain, MockNetworkContext},
    },
};

#[tokio::test]
async fn peer_state_is_not_found() {
    let chain = MockChain::new_with_dummy_pow("test-light-client");
    let nc = MockNetworkContext::new(SupportProtocols::LightClient);

    let peers = chain.create_peers();
    let mut protocol = chain.create_light_client_protocol(peers);

    let data = {
        let content = packed::SendBlocksProof::new_builder().build();
        packed::LightClientMessage::new_builder()
            .set(content)
            .build()
    }
    .as_bytes();

    let peer_index = PeerIndex::new(1);
    protocol.received(nc.context(), peer_index, data).await;

    assert!(nc.banned_since(peer_index, StatusCode::PeerIsNotFound));
}

#[tokio::test]
async fn unsolicited_reply_without_a_request_is_penalized() {
    let chain = MockChain::new_with_dummy_pow("test-light-client");
    let nc = MockNetworkContext::new(SupportProtocols::LightClient);

    let peer_index = PeerIndex::new(1);
    let peers = {
        let peers = chain.create_peers();
        peers.add_peer(peer_index);
        peers.request_last_state(peer_index).unwrap();
        peers
    };
    let mut protocol = chain.create_light_client_protocol(peers);

    let data = {
        let content = packed::SendBlocksProof::new_builder().build();
        packed::LightClientMessage::new_builder()
            .set(content)
            .build()
    }
    .as_bytes();

    protocol.received(nc.context(), peer_index, data).await;

    assert!(nc.banned_since(peer_index, StatusCode::PeerIsNotOnProcess));
    assert!(protocol
        .get_peer(&peer_index)
        .unwrap()
        .get_blocks_proof_request()
        .is_none());
    assert!(nc.sent_messages().borrow().is_empty());
}

#[tokio::test(flavor = "multi_thread")]
async fn changed_last_state_hint_releases_request() {
    let chain = MockChain::new_with_dummy_pow("test-light-client").start();
    let nc = MockNetworkContext::new(SupportProtocols::LightClient);

    let peer_index = PeerIndex::new(1);
    let peers = {
        let peers = chain.create_peers();
        peers.add_peer(peer_index);
        peers.request_last_state(peer_index).unwrap();
        peers
    };
    let mut protocol = chain.create_light_client_protocol(peers);

    let mut num = 12;
    chain.mine_to(12 + 1);

    let snapshot = chain.shared().snapshot();

    let block_numbers = vec![3, 5, 8];

    // Setup the test fixture.
    {
        let peer_state = protocol
            .get_peer_state(&peer_index)
            .expect("has peer state");
        let prove_request = {
            let last_header: VerifiableHeader = snapshot
                .get_verifiable_header_by_number(num)
                .expect("block stored")
                .into();
            let content = protocol
                .build_prove_request_content(&peer_state, &last_header)
                .await
                .expect("build prove request content");
            let last_state = LastState::new(last_header);
            ProveRequest::new(last_state, content)
        };
        let last_state = LastState::new(prove_request.get_last_header().to_owned());
        let prove_state = {
            let last_n_blocks_start_number = if num > protocol.last_n_blocks() + 1 {
                num - protocol.last_n_blocks()
            } else {
                1
            };
            let last_n_headers = (last_n_blocks_start_number..num)
                .map(|num| snapshot.get_header_by_number(num).expect("block stored"))
                .collect::<Vec<_>>();
            ProveState::new_from_request(prove_request.clone(), Vec::new(), last_n_headers)
        };
        let content = chain.build_blocks_proof_content(num, &block_numbers, &[]);
        protocol
            .peers()
            .update_last_state(peer_index, last_state)
            .unwrap();
        protocol
            .peers()
            .update_prove_request(peer_index, prove_request)
            .unwrap();
        protocol
            .commit_prove_state(peer_index, prove_state)
            .await
            .unwrap();
        protocol
            .peers()
            .update_blocks_proof_request(peer_index, Some(content), true);
    }

    num += 1;

    // Run the test.
    {
        let last_header = snapshot
            .get_verifiable_header_by_number(num)
            .expect("block stored");
        let data = {
            let content = packed::SendBlocksProof::new_builder()
                .last_header(last_header.clone())
                .build();
            packed::LightClientMessage::new_builder()
                .set(content)
                .build()
        }
        .as_bytes();

        protocol.received(nc.context(), peer_index, data).await;

        assert!(nc.not_banned(peer_index));

        let peer = protocol.get_peer(&peer_index).expect("has peer");
        assert!(peer.get_blocks_proof_request().is_none());
    }
}

#[tokio::test(flavor = "multi_thread")]
async fn different_hash_set_preserves_request() {
    let chain = MockChain::new_with_dummy_pow("test-light-client").start();
    let nc = MockNetworkContext::new(SupportProtocols::LightClient);

    let peer_index = PeerIndex::new(1);
    let peers = {
        let peers = chain.create_peers();
        peers.add_peer(peer_index);
        peers.request_last_state(peer_index).unwrap();
        peers
    };
    let mut protocol = chain.create_light_client_protocol(peers);

    let num = 20;
    chain.mine_to(20);

    let snapshot = chain.shared().snapshot();

    let block_numbers = vec![3, 5, 8, 11, 16, 18];
    let bad_block_numbers = vec![3, 5, 7, 11, 16, 18];

    // Setup the test fixture.
    {
        let peer_state = protocol
            .get_peer_state(&peer_index)
            .expect("has peer state");
        let prove_request = {
            let last_header: VerifiableHeader = snapshot
                .get_verifiable_header_by_number(num)
                .expect("block stored")
                .into();
            let content = protocol
                .build_prove_request_content(&peer_state, &last_header)
                .await
                .expect("build prove request content");
            let last_state = LastState::new(last_header);
            ProveRequest::new(last_state, content)
        };
        let last_state = LastState::new(prove_request.get_last_header().to_owned());
        let prove_state = {
            let last_n_blocks_start_number = if num > protocol.last_n_blocks() + 1 {
                num - protocol.last_n_blocks()
            } else {
                1
            };
            let last_n_headers = (last_n_blocks_start_number..num)
                .map(|num| snapshot.get_header_by_number(num).expect("block stored"))
                .collect::<Vec<_>>();
            ProveState::new_from_request(prove_request.clone(), Vec::new(), last_n_headers)
        };
        let content = chain.build_blocks_proof_content(num, &block_numbers, &[]);
        protocol
            .peers()
            .update_last_state(peer_index, last_state)
            .unwrap();
        protocol
            .peers()
            .update_prove_request(peer_index, prove_request)
            .unwrap();
        protocol
            .commit_prove_state(peer_index, prove_state)
            .await
            .unwrap();
        protocol
            .peers()
            .update_blocks_proof_request(peer_index, Some(content), true);
    }

    // Run the test.
    {
        let last_header = snapshot
            .get_verifiable_header_by_number(num)
            .expect("block stored");
        let data = {
            let headers = bad_block_numbers
                .iter()
                .map(|n| *n as BlockNumber)
                .map(|n| {
                    snapshot
                        .get_header_by_number(n)
                        .expect("block stored")
                        .data()
                })
                .collect::<Vec<_>>();
            let last_number: BlockNumber = last_header.header().raw().number().unpack();
            let proof = chain.build_proof_by_numbers(last_number, &bad_block_numbers);
            let content = packed::SendBlocksProof::new_builder()
                .last_header(last_header)
                .proof(proof)
                .headers(headers.pack())
                .build();
            packed::LightClientMessage::new_builder()
                .set(content)
                .build()
        }
        .as_bytes();

        assert!(nc.sent_messages().borrow().is_empty());

        protocol.received(nc.context(), peer_index, data).await;

        assert!(nc.banned_since(peer_index, StatusCode::UnexpectedResponse));
        assert!(nc.sent_messages().borrow().is_empty());
        let peer = protocol.get_peer(&peer_index).unwrap();
        let request = peer
            .get_blocks_proof_request()
            .expect("unmatched reply preserves request");
        assert_eq!(
            request.last_hash(),
            snapshot.get_header_by_number(num).unwrap().hash()
        );
        assert_eq!(
            request.block_hashes(),
            block_numbers
                .iter()
                .map(|n| snapshot.get_header_by_number(*n).unwrap().hash().unpack())
                .collect::<Vec<ckb_types::H256>>()
        );
    }
}

#[tokio::test(flavor = "multi_thread")]
async fn get_blocks_with_chunks() {
    let chain = MockChain::new_with_dummy_pow("test-light-client").start();
    let nc = MockNetworkContext::new(SupportProtocols::LightClient);

    let peer_index = PeerIndex::new(1);
    let peers = {
        let peers = chain.create_peers();
        peers.add_peer(peer_index);
        peers.request_last_state(peer_index).unwrap();
        peers
    };
    let mut protocol = chain.create_light_client_protocol(peers);
    let chunk_size = 3;
    protocol.set_init_blocks_in_transit_per_peer(chunk_size);

    let num = 20;
    chain.mine_to(20);

    let snapshot = chain.shared().snapshot();

    let block_numbers = vec![3, 5, 8, 11, 13, 16, 18];

    // Setup the test fixture.
    {
        let peer_state = protocol
            .get_peer_state(&peer_index)
            .expect("has peer state");
        let prove_request = {
            let last_header: VerifiableHeader = snapshot
                .get_verifiable_header_by_number(num)
                .expect("block stored")
                .into();
            let content = protocol
                .build_prove_request_content(&peer_state, &last_header)
                .await
                .expect("build prove request content");
            let last_state = LastState::new(last_header);
            ProveRequest::new(last_state, content)
        };
        let last_state = LastState::new(prove_request.get_last_header().to_owned());
        let prove_state = {
            let last_n_blocks_start_number = if num > protocol.last_n_blocks() + 1 {
                num - protocol.last_n_blocks()
            } else {
                1
            };
            let last_n_headers = (last_n_blocks_start_number..num)
                .map(|num| snapshot.get_header_by_number(num).expect("block stored"))
                .collect::<Vec<_>>();
            ProveState::new_from_request(prove_request.clone(), Vec::new(), last_n_headers)
        };
        let content = chain.build_blocks_proof_content(num, &block_numbers, &[]);
        protocol
            .peers()
            .update_last_state(peer_index, last_state)
            .unwrap();
        protocol
            .peers()
            .update_prove_request(peer_index, prove_request)
            .unwrap();
        protocol
            .commit_prove_state(peer_index, prove_state)
            .await
            .unwrap();
        protocol
            .peers()
            .update_blocks_proof_request(peer_index, Some(content), true);
    }

    // Run the test.
    {
        let last_header = snapshot
            .get_verifiable_header_by_number(num)
            .expect("block stored");
        let headers = block_numbers
            .iter()
            .map(|n| *n as BlockNumber)
            .map(|n| snapshot.get_header_by_number(n).expect("block stored"))
            .collect::<Vec<_>>();
        let block_hashes = headers.iter().map(|h| h.hash()).collect::<Vec<_>>();
        let data = {
            let headers = headers.iter().map(|h| h.data()).collect::<Vec<_>>();
            let last_number: BlockNumber = last_header.header().raw().number().unpack();
            let proof = chain.build_proof_by_numbers(last_number, &block_numbers);
            let uncles_hashes = headers
                .iter()
                .map(|h| {
                    snapshot
                        .get_block_by_number(h.raw().number().unpack())
                        .expect("block stored")
                        .calc_uncles_hash()
                })
                .collect::<Vec<_>>();
            let extensions = headers
                .iter()
                .map(|h| {
                    packed::BytesOpt::new_builder()
                        .set(
                            snapshot
                                .get_block_by_number(h.raw().number().unpack())
                                .expect("block stored")
                                .extension(),
                        )
                        .build()
                })
                .collect::<Vec<_>>();
            let content = packed::SendBlocksProofV1::new_builder()
                .last_header(last_header)
                .proof(proof)
                .headers(headers.pack())
                .blocks_uncles_hash(uncles_hashes.pack())
                .blocks_extension(extensions)
                .build();
            packed::LightClientMessage::new_builder()
                .set(content)
                .build()
        }
        .as_bytes();

        assert!(nc.sent_messages().borrow().is_empty());

        protocol.received(nc.context(), peer_index, data).await;

        assert!(nc.not_banned(peer_index));

        let msg_count = if block_numbers.len() % chunk_size == 0 {
            0
        } else {
            1
        } + block_numbers.len() / chunk_size;
        assert_eq!(nc.sent_messages().borrow().len(), msg_count);

        let actual_block_hashes = nc
            .sent_messages()
            .borrow()
            .iter()
            .enumerate()
            .flat_map(|(idx, msg)| {
                let data = &msg.2;
                let message = packed::SyncMessageReader::new_unchecked(data);
                let hashes =
                    if let packed::SyncMessageUnionReader::GetBlocks(content) = message.to_enum() {
                        content.block_hashes().to_entity().into_iter()
                    } else {
                        panic!("unexpected message");
                    };
                if idx < msg_count - 1 {
                    assert_eq!(hashes.len(), chunk_size);
                } else {
                    assert_eq!(hashes.len(), block_numbers.len() % chunk_size);
                }
                hashes
            })
            .collect::<Vec<_>>();
        assert_eq!(actual_block_hashes.as_slice(), block_hashes.as_slice());

        let peer = protocol.get_peer(&peer_index).expect("has peer");
        assert!(peer.get_blocks_proof_request().is_none());
    }
}

#[tokio::test(flavor = "multi_thread")]
async fn valid_proof() {
    let last_block_number = 20;
    let block_numbers = vec![3, 5, 8, 11, 16, 18];
    let param = TestParameter {
        last_block_number,
        block_numbers: block_numbers.clone(),
        proved_block_numbers: block_numbers.clone(),
        returned_headers: block_numbers,
        ..Default::default()
    };
    test_send_blocks_proof(param).await;
}

#[tokio::test(flavor = "multi_thread")]
async fn valid_proof_without_any_proof_items() {
    let last_block_number = 20;
    let block_numbers = (0..last_block_number).collect::<Vec<_>>();
    let param = TestParameter {
        last_block_number,
        block_numbers: block_numbers.clone(),
        proved_block_numbers: block_numbers.clone(),
        returned_headers: block_numbers,
        ..Default::default()
    };
    test_send_blocks_proof(param).await;
}

#[tokio::test(flavor = "multi_thread")]
async fn empty_proof_since_all_blocks_are_missing() {
    let last_block_number = 20;
    let block_numbers = vec![];
    let missing_block_hashes = vec![h256!("0x1").pack(), h256!("0x2").pack()];
    let param = TestParameter {
        last_block_number,
        block_numbers: block_numbers.clone(),
        proved_block_numbers: block_numbers.clone(),
        returned_headers: block_numbers,
        missing_block_hashes: missing_block_hashes.clone(),
        returned_missing_block_hashes: missing_block_hashes,
        ..Default::default()
    };
    test_send_blocks_proof(param).await;
}

#[tokio::test(flavor = "multi_thread")]
async fn legacy_proof_with_extension_block_is_rejected() {
    // Every block mined by the mock chain carries an extension, so a legacy
    // (v0) message which withholds the V1 fields must be rejected.
    let last_block_number = 20;
    let block_numbers = vec![3, 5, 8, 11, 16, 18];
    let param = TestParameter {
        last_block_number,
        block_numbers: block_numbers.clone(),
        proved_block_numbers: block_numbers.clone(),
        returned_headers: block_numbers,
        use_legacy_message: true,
        expected_status: Some(StatusCode::InvalidProof),
        ..Default::default()
    };
    test_send_blocks_proof(param).await;
}

#[tokio::test(flavor = "multi_thread")]
async fn v1_proof_with_incorrect_extension_is_rejected() {
    let last_block_number = 20;
    let block_numbers = vec![3, 5, 8, 11, 16, 18];
    let returned_uncles_hashes = block_numbers
        .iter()
        .map(|_| packed::Byte32::zero())
        .collect::<Vec<_>>();
    // The headers commit to the real block extensions, but the message
    // carries different extension bytes, so the V1 extra-hash verification
    // must reject it.
    let incorrect_extension = packed::Bytes::new_builder().push(2u8).build();
    let returned_extensions = block_numbers
        .iter()
        .map(|_| {
            packed::BytesOpt::new_builder()
                .set(Some(incorrect_extension.clone()))
                .build()
        })
        .collect::<Vec<_>>();
    let param = TestParameter {
        last_block_number,
        block_numbers: block_numbers.clone(),
        proved_block_numbers: block_numbers.clone(),
        returned_headers: block_numbers,
        returned_uncles_hashes: Some(returned_uncles_hashes),
        returned_extensions: Some(returned_extensions),
        expected_status: Some(StatusCode::InvalidProof),
        ..Default::default()
    };
    test_send_blocks_proof(param).await;
}

#[tokio::test(flavor = "multi_thread")]
async fn rejects_v1_fields_when_all_blocks_are_missing() {
    let missing_block_hashes = vec![h256!("0x1").pack(), h256!("0x2").pack()];
    let param = TestParameter {
        last_block_number: 20,
        missing_block_hashes: missing_block_hashes.clone(),
        returned_missing_block_hashes: missing_block_hashes,
        returned_uncles_hashes: Some(vec![packed::Byte32::default()]),
        expected_status: Some(StatusCode::MalformedProtocolMessage),
        ..Default::default()
    };
    test_send_blocks_proof(param).await;
}

#[tokio::test(flavor = "multi_thread")]
async fn unrequested_header_when_all_blocks_are_missing_preserves_request() {
    let last_block_number = 20;
    let block_numbers = vec![];
    let returned_headers = vec![9];
    let missing_block_hashes = vec![h256!("0x1").pack(), h256!("0x2").pack()];
    let param = TestParameter {
        last_block_number,
        block_numbers: block_numbers.clone(),
        proved_block_numbers: block_numbers.clone(),
        returned_headers,
        missing_block_hashes: missing_block_hashes.clone(),
        returned_missing_block_hashes: missing_block_hashes,
        expect_rejected_preserving_owner: true,
        ..Default::default()
    };
    test_send_blocks_proof(param).await;
}

#[tokio::test(flavor = "multi_thread")]
async fn valid_proof_with_missing_block_hashes() {
    let last_block_number = 20;
    let block_numbers = vec![3, 5, 8, 11, 16, 18];
    let missing_block_hashes = vec![h256!("0x1").pack(), h256!("0x2").pack()];
    let param = TestParameter {
        last_block_number,
        block_numbers: block_numbers.clone(),
        proved_block_numbers: block_numbers.clone(),
        returned_headers: block_numbers,
        missing_block_hashes: missing_block_hashes.clone(),
        returned_missing_block_hashes: missing_block_hashes,
        ..Default::default()
    };
    test_send_blocks_proof(param).await;
}

#[tokio::test(flavor = "multi_thread")]
async fn insufficient_missing_block_hashes_preserve_request() {
    let last_block_number = 20;
    let block_numbers = vec![3, 5, 8, 11, 16, 18];
    let missing_block_hashes = vec![h256!("0x1").pack(), h256!("0x2").pack()];
    let returned_missing_block_hashes = vec![h256!("0x1").pack()];
    let param = TestParameter {
        last_block_number,
        block_numbers: block_numbers.clone(),
        proved_block_numbers: block_numbers.clone(),
        returned_headers: block_numbers,
        missing_block_hashes,
        returned_missing_block_hashes,
        expect_rejected_preserving_owner: true,
        ..Default::default()
    };
    test_send_blocks_proof(param).await;
}

#[tokio::test(flavor = "multi_thread")]
async fn redundant_missing_block_hashes_preserve_request() {
    let last_block_number = 20;
    let block_numbers = vec![3, 5, 8, 11, 16, 18];
    let missing_block_hashes = vec![h256!("0x1").pack()];
    let returned_missing_block_hashes = vec![h256!("0x1").pack(), h256!("0x2").pack()];
    let param = TestParameter {
        last_block_number,
        block_numbers: block_numbers.clone(),
        proved_block_numbers: block_numbers.clone(),
        returned_headers: block_numbers,
        missing_block_hashes,
        returned_missing_block_hashes,
        expect_rejected_preserving_owner: true,
        ..Default::default()
    };
    test_send_blocks_proof(param).await;
}

#[tokio::test(flavor = "multi_thread")]
async fn invalid_proof_with_duplicate_missing_block_hashes() {
    let last_block_number = 20;
    let block_numbers = vec![3, 5, 8, 11, 16, 18];
    let missing_block_hashes = vec![h256!("0x1").pack()];
    let returned_missing_block_hashes = vec![h256!("0x1").pack(), h256!("0x1").pack()];
    let param = TestParameter {
        last_block_number,
        block_numbers: block_numbers.clone(),
        proved_block_numbers: block_numbers.clone(),
        returned_headers: block_numbers,
        missing_block_hashes,
        returned_missing_block_hashes,
        ..Default::default()
    };
    test_send_blocks_proof(param).await;
}

#[tokio::test(flavor = "multi_thread")]
async fn invalid_proof_with_insufficient_proved_blocks() {
    let last_block_number = 20;
    let block_numbers = vec![3, 5, 8, 11, 16, 18];
    let proved_block_numbers = vec![3, 5, 11, 16, 18];
    let param = TestParameter {
        last_block_number,
        block_numbers: block_numbers.clone(),
        proved_block_numbers,
        returned_headers: block_numbers,
        ..Default::default()
    };
    test_send_blocks_proof(param).await;
}

#[tokio::test(flavor = "multi_thread")]
async fn invalid_proof_with_redundant_proved_blocks() {
    let last_block_number = 20;
    let block_numbers = vec![3, 5, 8, 11, 16, 18];
    let proved_block_numbers = vec![3, 5, 7, 8, 11, 16, 18];
    let param = TestParameter {
        last_block_number,
        block_numbers: block_numbers.clone(),
        proved_block_numbers,
        returned_headers: block_numbers,
        ..Default::default()
    };
    test_send_blocks_proof(param).await;
}

#[tokio::test(flavor = "multi_thread")]
async fn insufficient_returned_headers_preserve_request() {
    let last_block_number = 20;
    let block_numbers = vec![3, 5, 8, 11, 16, 18];
    let returned_headers = vec![3, 5, 11, 16, 18];
    let param = TestParameter {
        last_block_number,
        block_numbers: block_numbers.clone(),
        proved_block_numbers: block_numbers,
        returned_headers,
        expect_rejected_preserving_owner: true,
        ..Default::default()
    };
    test_send_blocks_proof(param).await;
}

#[tokio::test(flavor = "multi_thread")]
async fn redundant_returned_headers_preserve_request() {
    let last_block_number = 20;
    let block_numbers = vec![3, 5, 8, 11, 16, 18];
    let returned_headers = vec![3, 5, 7, 8, 11, 16, 18];
    let param = TestParameter {
        last_block_number,
        block_numbers: block_numbers.clone(),
        proved_block_numbers: block_numbers,
        returned_headers,
        expect_rejected_preserving_owner: true,
        ..Default::default()
    };
    test_send_blocks_proof(param).await;
}

#[tokio::test(flavor = "multi_thread")]
async fn invalid_proof_with_duplicate_returned_headers() {
    let last_block_number = 20;
    let block_numbers = vec![3, 5, 8, 11, 16, 18];
    let returned_headers = vec![3, 5, 8, 11, 16, 18, 8];
    let param = TestParameter {
        last_block_number,
        block_numbers: block_numbers.clone(),
        proved_block_numbers: block_numbers,
        returned_headers,
        ..Default::default()
    };
    test_send_blocks_proof(param).await;
}

#[derive(Default)]
struct TestParameter {
    scoped_missing: bool,
    last_block_number: BlockNumber,
    block_numbers: Vec<BlockNumber>,
    proved_block_numbers: Vec<BlockNumber>,
    returned_headers: Vec<BlockNumber>,
    missing_block_hashes: Vec<packed::Byte32>,
    returned_missing_block_hashes: Vec<packed::Byte32>,
    returned_uncles_hashes: Option<Vec<packed::Byte32>>,
    returned_extensions: Option<Vec<packed::BytesOpt>>,
    use_legacy_message: bool,
    expected_status: Option<StatusCode>,
    expect_rejected_preserving_owner: bool,
}

async fn test_send_blocks_proof(param: TestParameter) {
    let chain = MockChain::new_with_dummy_pow("test-light-client").start();
    let nc = MockNetworkContext::new(SupportProtocols::LightClient);

    let peer_index = PeerIndex::new(1);
    let peers = {
        let peers = chain.create_peers();
        peers.add_peer(peer_index);
        peers.request_last_state(peer_index).unwrap();
        peers
    };
    let mut protocol = chain.create_light_client_protocol(peers.clone());

    let num = param.last_block_number;
    chain.mine_to(num);

    let snapshot = chain.shared().snapshot();

    // Setup the test fixture.
    {
        let peer_state = protocol
            .get_peer_state(&peer_index)
            .expect("has peer state");
        let prove_request = {
            let last_header: VerifiableHeader = snapshot
                .get_verifiable_header_by_number(num)
                .expect("block stored")
                .into();
            let content = protocol
                .build_prove_request_content(&peer_state, &last_header)
                .await
                .expect("build prove request content");
            let last_state = LastState::new(last_header);
            ProveRequest::new(last_state, content)
        };
        let last_state = LastState::new(prove_request.get_last_header().to_owned());
        let prove_state = {
            let last_n_blocks_start_number = if num > protocol.last_n_blocks() + 1 {
                num - protocol.last_n_blocks()
            } else {
                1
            };
            let last_n_headers = (last_n_blocks_start_number..num)
                .map(|num| snapshot.get_header_by_number(num).expect("block stored"))
                .collect::<Vec<_>>();
            ProveState::new_from_request(prove_request.clone(), Vec::new(), last_n_headers)
        };
        let content = chain.build_blocks_proof_content(
            num,
            &param.block_numbers,
            &param.missing_block_hashes,
        );
        protocol
            .peers()
            .update_last_state(peer_index, last_state)
            .unwrap();
        protocol
            .peers()
            .update_prove_request(peer_index, prove_request)
            .unwrap();
        protocol
            .commit_prove_state(peer_index, prove_state)
            .await
            .unwrap();
        protocol
            .peers()
            .update_blocks_proof_request(peer_index, Some(content), true);
    }

    if param.scoped_missing {
        use crate::storage::{
            scan::{ScanIdentity, ScanStorage},
            LightClientStorage, ScriptStatus, ScriptType,
        };
        let storage = chain.client_storage();
        storage.update_filter_scripts(
            vec![
                ScriptStatus {
                    script: packed::Script::default(),
                    script_type: ScriptType::Lock,
                    block_number: 10,
                },
                ScriptStatus {
                    script: packed::Script::new_builder().args(vec![1u8].pack()).build(),
                    script_type: ScriptType::Lock,
                    block_number: 19,
                },
            ],
            Default::default(),
        );
        storage.update_min_filtered_block_number(19);
        storage.prepare_scoped_scans().unwrap();
        let id = ScanIdentity::registered(storage, &packed::Script::default(), ScriptType::Lock)
            .unwrap();
        let state = storage.scan_state(&id).unwrap().unwrap();
        storage
            .begin_scan_range(
                &id,
                state.epoch,
                11,
                20,
                [9; 32],
                param
                    .missing_block_hashes
                    .iter()
                    .map(|h| h.as_slice().try_into().unwrap())
                    .collect(),
            )
            .unwrap();
        protocol.peers().mock_latest_block_filter_hashes(
            peer_index,
            0,
            vec![packed::Byte32::default(); 20],
        );
    }

    // Run the test.
    {
        let last_header = snapshot
            .get_verifiable_header_by_number(num)
            .expect("block stored");
        let headers = param
            .returned_headers
            .iter()
            .map(|n| snapshot.get_header_by_number(*n).expect("block stored"))
            .collect::<Vec<_>>();
        let block_hashes = headers.iter().map(|h| h.hash()).collect::<Vec<_>>().pack();
        let data = {
            let headers = headers.iter().map(|h| h.data()).collect::<Vec<_>>();
            let last_number: BlockNumber = last_header.header().raw().number().unpack();
            let proof = chain.build_proof_by_numbers(last_number, &param.proved_block_numbers);
            let all_block_numbers = (0..last_number).collect::<Vec<_>>();
            if param.proved_block_numbers == all_block_numbers {
                assert!(proof.is_empty());
            }
            let content = if param.use_legacy_message {
                // A legacy (v0) message which withholds the V1 fields. Only
                // valid for blocks committing to no uncles/extensions.
                let content = packed::SendBlocksProof::new_builder()
                    .last_header(last_header)
                    .proof(proof)
                    .headers(headers.pack())
                    .missing_block_hashes(param.returned_missing_block_hashes.clone().pack())
                    .build();
                packed::LightClientMessage::new_builder()
                    .set(content)
                    .build()
            } else if let Some(uncles_hashes) = &param.returned_uncles_hashes {
                // A V1 message with explicitly crafted uncles/extensions.
                let mut builder = packed::SendBlocksProofV1::new_builder()
                    .last_header(last_header)
                    .proof(proof)
                    .headers(headers.pack())
                    .missing_block_hashes(param.returned_missing_block_hashes.clone().pack())
                    .blocks_uncles_hash(uncles_hashes.to_owned().pack());
                if let Some(extensions) = &param.returned_extensions {
                    let extensions = packed::BytesOptVec::new_builder()
                        .set(extensions.clone())
                        .build();
                    builder = builder.blocks_extension(extensions);
                }
                let content = builder.build();
                packed::LightClientMessage::new_builder()
                    .set(content)
                    .build()
            } else {
                // A V1 message carrying the real uncles hashes and extensions
                // from the snapshot, like an honest server would send.
                let uncles_hashes = headers
                    .iter()
                    .map(|h| {
                        snapshot
                            .get_block_by_number(h.raw().number().unpack())
                            .expect("block stored")
                            .calc_uncles_hash()
                    })
                    .collect::<Vec<_>>();
                let extensions = headers
                    .iter()
                    .map(|h| {
                        packed::BytesOpt::new_builder()
                            .set(
                                snapshot
                                    .get_block_by_number(h.raw().number().unpack())
                                    .expect("block stored")
                                    .extension(),
                            )
                            .build()
                    })
                    .collect::<Vec<_>>();
                let content = packed::SendBlocksProofV1::new_builder()
                    .last_header(last_header)
                    .proof(proof)
                    .headers(headers.pack())
                    .missing_block_hashes(param.returned_missing_block_hashes.clone().pack())
                    .blocks_uncles_hash(uncles_hashes.pack())
                    .blocks_extension(extensions)
                    .build();
                packed::LightClientMessage::new_builder()
                    .set(content)
                    .build()
            };
            content
        }
        .as_bytes();

        assert!(nc.sent_messages().borrow().is_empty());

        let request_before = protocol
            .get_peer(&peer_index)
            .unwrap()
            .get_blocks_proof_request()
            .unwrap()
            .clone();
        protocol.received(nc.context(), peer_index, data).await;

        if param.expect_rejected_preserving_owner {
            assert!(nc.banned_since(peer_index, StatusCode::UnexpectedResponse));
            assert!(nc.sent_messages().borrow().is_empty());
            let peer = protocol.get_peer(&peer_index).unwrap();
            let request = peer
                .get_blocks_proof_request()
                .expect("unmatched reply preserves request");
            assert_eq!(request.last_hash(), request_before.last_hash());
            assert_eq!(request.block_hashes(), request_before.block_hashes());
            assert_eq!(
                request.should_get_blocks(),
                request_before.should_get_blocks()
            );
        } else if let Some(expected_status) = param.expected_status {
            assert!(nc.banned_since(peer_index, expected_status));
            assert!(nc.sent_messages().borrow().is_empty());
        } else if param.block_numbers == param.proved_block_numbers
            && param.block_numbers == param.returned_headers
            && param.missing_block_hashes == param.returned_missing_block_hashes
        {
            assert!(nc.not_banned(peer_index));

            if param.block_numbers.is_empty() {
                assert!(nc.sent_messages().borrow().is_empty());
            } else {
                assert_eq!(nc.sent_messages().borrow().len(), 1);

                let data = &nc.sent_messages().borrow()[0].2;
                let message = packed::SyncMessageReader::new_unchecked(data);
                let content =
                    if let packed::SyncMessageUnionReader::GetBlocks(content) = message.to_enum() {
                        content
                    } else {
                        panic!("unexpected message");
                    };
                assert_eq!(content.block_hashes().as_slice(), block_hashes.as_slice());
            }

            let peer = protocol.get_peer(&peer_index).expect("has peer");
            assert!(peer.get_blocks_proof_request().is_none());
        } else {
            if param.missing_block_hashes != param.returned_missing_block_hashes
                || param.block_numbers != param.returned_headers
            {
                assert!(nc.banned_since(peer_index, StatusCode::UnexpectedResponse));
            } else if param.block_numbers != param.proved_block_numbers {
                assert!(nc.banned_since(peer_index, StatusCode::InvalidProof));
            } else {
                panic!("unhandled failed tests");
            }

            assert!(nc.sent_messages().borrow().is_empty());
        }
    }
    if param.scoped_missing {
        use crate::storage::{
            scan::{ScanIdentity, ScanStorage},
            LightClientStorage, ScriptType,
        };
        let storage = chain.client_storage();
        let id = ScanIdentity::registered(storage, &packed::Script::default(), ScriptType::Lock)
            .unwrap();
        let mut filter = chain.create_filter_protocol(peers.clone());
        let filter_nc = MockNetworkContext::new(SupportProtocols::Filter);
        filter
            .notify(
                filter_nc.context(),
                crate::protocols::GET_BLOCK_FILTERS_TOKEN,
            )
            .await;
        assert!(
            storage.scan_state(&id).unwrap().unwrap().pending.is_none(),
            "missing wire response must trigger scoped refilter"
        );
        assert_eq!(storage.scan_state(&id).unwrap().unwrap().settled, 10);
        filter
            .notify(
                filter_nc.context(),
                crate::protocols::GET_BLOCK_FILTERS_TOKEN,
            )
            .await;
        let starts: Vec<u64> = filter_nc
            .sent_messages()
            .borrow()
            .iter()
            .filter_map(|(_, _, data)| packed::BlockFilterMessageReader::from_slice(data).ok())
            .filter_map(|m| match m.to_enum() {
                packed::BlockFilterMessageUnionReader::GetBlockFilters(r) => {
                    Some(r.start_number().unpack())
                }
                _ => None,
            })
            .collect();
        // Both lanes sit inside one filter batch, so one request from the
        // missing range's start also carries the healthy lane's next block.
        assert!(
            starts.iter().any(|s| *s <= 20 && 20 - s < 1000),
            "healthy lane remains serviced"
        );
        assert!(
            starts.contains(&11),
            "missing range is refiltered without genesis reset"
        );
        assert_eq!(
            storage
                .get_filter_scripts()
                .iter()
                .map(|s| s.block_number)
                .max(),
            Some(19)
        );
        // Answer the shared request: the healthy lane settles past 20 too.
        let peer = filter_nc
            .sent_messages()
            .borrow()
            .iter()
            .find_map(|(_, peer, data)| {
                match packed::BlockFilterMessageReader::from_slice(data)
                    .ok()?
                    .to_enum()
                {
                    packed::BlockFilterMessageUnionReader::GetBlockFilters(r)
                        if Unpack::<u64>::unpack(&r.start_number()) == 11 =>
                    {
                        Some(*peer)
                    }
                    _ => None,
                }
            })
            .expect("request at 11");
        let mut empty = Vec::new();
        golomb_coded_set::GCSFilterWriter::new(
            &mut empty,
            golomb_coded_set::SipHasher24Builder::new(0, 0),
            golomb_coded_set::M,
            golomb_coded_set::P,
        )
        .finish()
        .unwrap();
        let empty = ckb_network::bytes::Bytes::from(empty).pack();
        let mut parent = storage.get_last_check_point().1;
        let hashes: Vec<packed::Byte32> = (1..=20)
            .map(|_| {
                parent = ckb_types::utilities::calc_filter_hash(&parent, &empty).pack();
                parent.clone()
            })
            .collect();
        peers.mock_latest_block_filter_hashes(peer, 0, hashes);
        let response = packed::BlockFilters::new_builder()
            .start_number(11u64)
            .block_hashes(vec![packed::Byte32::default(); 10])
            .filters(vec![empty; 10])
            .build();
        filter
            .received(
                filter_nc.context(),
                peer,
                packed::BlockFilterMessage::new_builder()
                    .set(response)
                    .build()
                    .as_bytes(),
            )
            .await;
        let healthy = packed::Script::new_builder().args([1u8].pack()).build();
        assert_eq!(
            storage
                .get_filter_scripts()
                .iter()
                .find(|s| s.script == healthy)
                .map(|s| s.block_number),
            Some(20),
            "healthy lane settles from the shared reply"
        );
    }
}

#[tokio::test(flavor = "multi_thread")]
async fn scoped_missing_wire_response_refilters_without_blocking_healthy_lane() {
    test_send_blocks_proof(TestParameter {
        scoped_missing: true,
        last_block_number: 20,
        missing_block_hashes: vec![h256!("0x1").pack()],
        returned_missing_block_hashes: vec![h256!("0x1").pack()],
        ..Default::default()
    })
    .await;
}
