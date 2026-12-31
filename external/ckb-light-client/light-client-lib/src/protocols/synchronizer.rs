use crate::protocols::trust::Source;
use std::sync::Arc;

use ckb_constant::sync::INIT_BLOCKS_IN_TRANSIT_PER_PEER;
use ckb_network::{
    async_trait, bytes::Bytes, BoxedCKBProtocolContext, CKBProtocolHandler, PeerIndex,
};
use ckb_types::{core::BlockView, packed, prelude::*};
use log::{info, trace, warn};

use super::BAD_MESSAGE_BAN_TIME;
use crate::protocols::{Peers, StatusCode};
use crate::storage::{LightClientStorage, Storage};
use crate::utils::network::prove_or_download_matched_blocks;

pub(crate) async fn penalise_wrong_number(
    nc: &BoxedCKBProtocolContext,
    peers: &Peers,
    sender: Source,
) {
    let peer = sender.peer;
    crate::write_lock!(peers.trust).proven(sender);
    StatusCode::BlockFilterDataIsUnexpected
        .with_context("matched block has another number")
        .process(Arc::clone(nc), peers, peer, "BlockFilter", "BlockFilters")
        .await;
}

pub struct SyncProtocol {
    storage: Storage,
    peers: Arc<Peers>,
}

fn block_body_matches_header(block: &BlockView) -> bool {
    block.transactions_root() == block.calc_transactions_root()
        && block.proposals_hash() == block.calc_proposals_hash()
        && block.extra_hash() == block.calc_extra_hash().extra_hash()
        && block
            .uncles()
            .into_iter()
            .all(|uncle| uncle.proposals_hash() == uncle.calc_proposals_hash())
}

impl SyncProtocol {
    pub fn new(storage: Storage, peers: Arc<Peers>) -> Self {
        Self { storage, peers }
    }
}

#[async_trait]
impl CKBProtocolHandler for SyncProtocol {
    async fn init(&mut self, _nc: BoxedCKBProtocolContext) {}

    async fn connected(&mut self, _nc: BoxedCKBProtocolContext, peer: PeerIndex, version: &str) {
        info!("SyncProtocol({}).connected peer={}", version, peer);
    }

    async fn disconnected(&mut self, _nc: BoxedCKBProtocolContext, peer: PeerIndex) {
        info!("SyncProtocol.disconnected peer={}", peer);
    }

    async fn received(&mut self, nc: BoxedCKBProtocolContext, peer: PeerIndex, data: Bytes) {
        let message = match packed::SyncMessageReader::from_compatible_slice(&data) {
            Ok(msg) => msg.to_enum(),
            _ => {
                warn!(
                    "SyncProtocol.received a malformed message from Peer({})",
                    peer
                );
                nc.ban_peer(
                    peer,
                    BAD_MESSAGE_BAN_TIME,
                    String::from("send us a malformed message"),
                );
                return;
            }
        };

        trace!(
            "SyncProtocol.received peer={}, message={}",
            peer,
            message.item_name()
        );
        match message {
            packed::SyncMessageUnionReader::SendBlock(reader) => {
                let new_block = reader.to_entity().block();
                let block_hash = new_block.header().calc_header_hash();
                let block_hash_key = block_hash.unpack();
                let mut body_validated = false;
                // The proof state can change after releasing the read lock. Recheck it
                // under the write lock and validate before caching if it became proved.
                let mut matched_blocks = loop {
                    let should_validate = self
                        .peers
                        .matched_blocks()
                        .read()
                        .await
                        .get(&block_hash_key)
                        .is_some_and(|(proved, _)| *proved);
                    if should_validate && !body_validated {
                        let block = new_block.clone().into_view_without_reset_header();
                        if !block_body_matches_header(&block) {
                            warn!(
                                "SyncProtocol received a block whose body does not match \
                                 the proved header from peer={}",
                                peer
                            );
                            nc.ban_peer(
                                peer,
                                BAD_MESSAGE_BAN_TIME,
                                String::from("block body does not match header"),
                            );
                            return;
                        }
                        body_validated = true;
                    }

                    let matched_blocks = self.peers.matched_blocks().write().await;
                    let is_proved = matched_blocks
                        .get(&block_hash_key)
                        .is_some_and(|(proved, _)| *proved);
                    if is_proved && !body_validated {
                        drop(matched_blocks);
                        continue;
                    }
                    break matched_blocks;
                };
                self.peers.add_block(&mut matched_blocks, new_block);
                let mut wrong = Vec::new();
                let settled = crate::storage::scan::ScanStorage::scan_states(&self.storage)
                    .and_then(|states| {
                        states
                            .map(|states| {
                                crate::utils::scans::settle_ready(
                                    &self.storage,
                                    &self.peers,
                                    &mut matched_blocks,
                                    &mut wrong,
                                    states,
                                )
                            })
                            .transpose()
                    });
                for sender in wrong {
                    penalise_wrong_number(&nc, &self.peers, sender).await;
                }
                match settled {
                    Ok(Some(_)) => return,
                    Err(error) => {
                        warn!("scoped body settlement unavailable: {}", error);
                        return;
                    }
                    Ok(None) => {}
                }
                if !matched_blocks.is_empty()
                    && self.peers.all_matched_blocks_downloaded(&matched_blocks)
                {
                    let blocks = self.peers.clear_matched_blocks(&mut matched_blocks);
                    if let Some(debt) = self.storage.get_earliest_matched_blocks() {
                        let expected: Vec<_> = debt.blocks.iter().map(|b| b.hash.clone()).collect();
                        if let Err(sender) = crate::utils::scans::check_unscoped(
                            &self.peers,
                            debt.start_number,
                            &expected,
                            &blocks,
                        ) {
                            warn!("matched bodies cannot be trusted; scan the range again");
                            self.storage.remove_matched_blocks(debt.start_number);
                            if let Some(sender) = sender {
                                penalise_wrong_number(&nc, &self.peers, sender).await;
                            }
                        } else if !self.storage.index_matched_range(
                            debt.start_number,
                            debt.blocks_count,
                            blocks,
                        ) {
                            warn!("discarded stale or out-of-order matched bodies; reload durable debt");
                        }
                    }
                    crate::utils::scans::prune_unscoped(&self.storage, &self.peers);
                    // Stale in-memory bodies are cleared even if their durable
                    // range was invalidated. Reload only the current earliest debt.

                    // send more GetBlocksProof/GetBlocks requests
                    if let Some(db_matched_blocks) = self.storage.get_earliest_matched_blocks() {
                        self.peers.add_matched_blocks(
                            &mut matched_blocks,
                            db_matched_blocks
                                .blocks
                                .into_iter()
                                .map(|b| (b.hash, b.proved))
                                .collect(),
                        );
                        let tip_header = self.storage.get_tip_header();
                        prove_or_download_matched_blocks(
                            Arc::clone(&self.peers),
                            &tip_header,
                            &matched_blocks,
                            nc.as_ref(),
                            INIT_BLOCKS_IN_TRANSIT_PER_PEER,
                        );
                    }
                }
            }
            _ => {
                let content = packed::InIBD::new_builder().build();
                let msg = packed::SyncMessage::new_builder().set(content).build();
                if let Err(err) = nc.send_message_to(peer, msg.as_bytes()) {
                    warn!(
                        "SyncProtocol.received failed to send InIBD message to peer={} since {:?}",
                        peer, err
                    );
                }
            }
        }
    }
}
