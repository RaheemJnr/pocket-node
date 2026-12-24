use crate::protocols::FilterProtocol;
use crate::protocols::{Status, StatusCode};
use crate::storage::scan::ScanStorage;
use crate::storage::LightClientStorage;
use crate::utils::network::prove_or_download_matched_blocks;
use crate::{read_lock, write_lock};
use ckb_constant::sync::INIT_BLOCKS_IN_TRANSIT_PER_PEER;
use ckb_network::{BoxedCKBProtocolContext, PeerIndex};
use ckb_types::core::BlockNumber;
use ckb_types::utilities::calc_filter_hash;
use ckb_types::{packed, prelude::*};
use log::{debug, info, trace, warn};
use rand::seq::SliceRandom;
use std::{cmp, sync::Arc};

pub struct BlockFiltersProcess<'a> {
    message: packed::BlockFiltersReader<'a>,
    filter: &'a FilterProtocol,
    nc: BoxedCKBProtocolContext,
    peer: PeerIndex,
}

impl<'a> BlockFiltersProcess<'a> {
    pub fn new(
        message: packed::BlockFiltersReader<'a>,
        filter: &'a FilterProtocol,
        nc: BoxedCKBProtocolContext,
        peer: PeerIndex,
    ) -> Self {
        Self {
            message,
            nc,
            filter,
            peer,
        }
    }

    pub async fn execute(self) -> Status {
        debug!("block filters process execute");

        if self.filter.storage.is_filter_scripts_empty() {
            info!("ignoring, filter scripts may have been cleared during syncing");
            return Status::ok();
        }
        let peer_state_opt = self.filter.peers.get_state(&self.peer);
        if peer_state_opt.is_none() {
            info!("ignoring, peer {} is disconnected", self.peer);
            return Status::ok();
        }
        let peer_state = peer_state_opt.expect("checked Some");

        let prove_state_block_hash = if let Some(header) = peer_state
            .get_prove_state()
            .map(|prove_state| prove_state.get_last_header().header())
        {
            header.hash()
        } else {
            warn!("ignoring, peer {} prove state is none", self.peer);
            return Status::ok();
        };
        let mut matched_blocks = self.filter.peers.matched_blocks().write().await;

        let block_filters = self.message.to_entity();
        let start_number: BlockNumber = block_filters.start_number().unpack();
        let filters_count = block_filters.filters().len();
        let blocks_count = block_filters.block_hashes().len();

        debug!(
            "recieved block filters: start number: {start_number}, \
            filters count: {filters_count}, blocks count: {blocks_count}."
        );

        // Read under the matched-work guard that registration also takes, so
        // this snapshot stays current until the commit below.
        let scoped_request = match self.filter.storage.scan_states() {
            Ok(Some(states)) => {
                let Some(request) =
                    read_lock!(self.filter.scheduler).binding(self.peer, start_number, &states)
                else {
                    return StatusCode::Ignore
                        .with_context("unsolicited or stale scoped filter response");
                };
                Some((request, states))
            }
            Err(error) => return StatusCode::InternalError.with_context(error.to_string()),
            Ok(None) => None,
        };
        if scoped_request.is_none() {
            let min_filtered_block_number = self.filter.storage.get_min_filtered_block_number();
            debug!("current min filtered block number: {min_filtered_block_number}");
            let Some(expected_start_number) = min_filtered_block_number.checked_add(1) else {
                info!(
                    "ignoring, min_filtered_block_number overflow: {}",
                    min_filtered_block_number
                );
                return Status::ok();
            };
            if expected_start_number != start_number {
                info!(
                "ignoring, the start_number of block_filters message {} is not continuous with min_filtered_block_number: {}",
                start_number,
                min_filtered_block_number
            );
                // Get matched blocks finished, update filter scripts block number
                if self.filter.storage.get_earliest_matched_blocks().is_none() {
                    self.filter
                        .storage
                        .update_block_number(min_filtered_block_number);
                }
                return Status::ok();
            }
        }

        if filters_count != blocks_count {
            let error_message = format!(
                "filters length ({}) not equal to block_hashes length ({})",
                filters_count, blocks_count
            );
            return StatusCode::MalformedProtocolMessage.with_context(error_message);
        }

        if filters_count == 0 {
            info!("no new filters, ignore peer: {}", self.peer);
            return Status::ok();
        }

        let (finalized_check_point_index, finalized_check_point_hash) =
            self.filter.storage.get_last_check_point();
        let finalized_check_point_number = self
            .filter
            .peers
            .calc_check_point_number(finalized_check_point_index);

        let (mut parent_block_filter_hash, expected_block_filter_hashes) = if start_number
            <= finalized_check_point_number
        {
            // Use cached block filter hashes to check the block filters.
            let (cached_check_point_index, mut cached_block_filter_hashes) =
                if let Some((request, _)) = &scoped_request {
                    let Some(window) = &request.window else {
                        return StatusCode::Ignore
                            .with_context("scoped checkpoint window unavailable");
                    };
                    let index =
                        ((start_number - 1) / self.filter.peers.calc_check_point_number(1)) as u32;
                    let anchors = self.filter.storage.get_check_points(index, 2);
                    if window.epoch != request.epoch
                        || window.index != index
                        || anchors.as_slice() != [window.parent.clone(), window.end.clone()]
                    {
                        return StatusCode::Ignore
                            .with_context("scoped checkpoint anchors changed");
                    }
                    (index, window.hashes.clone())
                } else {
                    self.filter.peers.get_cached_block_filter_hashes().await
                };

            let cached_check_point_number = self
                .filter
                .peers
                .calc_check_point_number(cached_check_point_index);
            let next_cached_check_point_number = self
                .filter
                .peers
                .calc_check_point_number(cached_check_point_index + 1);
            trace!(
                "check block filters (start: {}, len: {}), \
                     with cached block filter hashes: ({},{}]",
                start_number,
                filters_count,
                cached_check_point_number,
                next_cached_check_point_number
            );
            if start_number <= cached_check_point_number
                || start_number > next_cached_check_point_number
            {
                let errmsg = format!(
                    "first block filter (number: {}) could not be checked \
                         with cached block filter hashes ({},{}]",
                    start_number, cached_check_point_number, next_cached_check_point_number
                );
                return StatusCode::Ignore.with_context(errmsg);
            }
            if cached_block_filter_hashes.is_empty() {
                let errmsg = "cached block filter hashes is empty";
                return StatusCode::Ignore.with_context(errmsg);
            }
            if start_number == cached_check_point_number + 1 {
                let Some(cached_check_point) = self
                    .filter
                    .storage
                    .get_check_points(cached_check_point_index, 1)
                    .first()
                    .cloned()
                else {
                    let error_message =
                        format!("check point at index {cached_check_point_index} is missing");
                    return StatusCode::InternalError.with_context(error_message);
                };
                (cached_check_point, cached_block_filter_hashes)
            } else {
                let start_index = (start_number - cached_check_point_number) as usize - 2;
                if start_index >= cached_block_filter_hashes.len() {
                    let errmsg = format!(
                        "cached block filter hashes index {start_index} out of bounds, \
                             len: {}",
                        cached_block_filter_hashes.len()
                    );
                    return StatusCode::Ignore.with_context(errmsg);
                }
                let parent_hash = cached_block_filter_hashes[start_index].clone();
                cached_block_filter_hashes.drain(..=start_index);
                (parent_hash, cached_block_filter_hashes)
            }
        } else {
            // Use latest block filter hashes to check the block filters.
            let mut latest_block_filter_hashes = self
                .filter
                .peers
                .get_latest_block_filter_hashes(finalized_check_point_index);
            if start_number == finalized_check_point_number + 1 {
                (finalized_check_point_hash, latest_block_filter_hashes)
            } else {
                let start_index = (start_number - finalized_check_point_number) as usize - 2;
                if start_index >= latest_block_filter_hashes.len() {
                    info!(
                        "ignoring, no enough data for block filter hashes, \
                            finalized number: {finalized_check_point_number}, \
                            finalized index: {finalized_check_point_index}, \
                            start number: {start_number}, start index: {start_index}, \
                            filter hashes length {}",
                        latest_block_filter_hashes.len()
                    );
                    return Status::ok();
                }
                let parent_hash = latest_block_filter_hashes[start_index].clone();
                latest_block_filter_hashes.drain(..=start_index);
                (parent_hash, latest_block_filter_hashes)
            }
        };

        let limit = cmp::min(filters_count, expected_block_filter_hashes.len());
        let limit = if scoped_request.is_some() {
            limit.min(crate::protocols::filter::scheduler::BATCH as usize)
        } else {
            limit
        };

        for (index, (filter, expected_hash)) in block_filters
            .filters()
            .into_iter()
            .take(limit)
            .zip(expected_block_filter_hashes)
            .enumerate()
        {
            let current_hash = calc_filter_hash(&parent_block_filter_hash, &filter).pack();
            if current_hash != expected_hash {
                let errmsg = format!(
                    "peer {}: block filter hash for block {} expect {:#x} but got {:#x}",
                    self.peer,
                    start_number + index as BlockNumber,
                    expected_hash,
                    current_hash,
                );
                return StatusCode::BlockFilterDataIsUnexpected.with_context(errmsg);
            }
            parent_block_filter_hash = current_hash;
        }

        if limit == 0 {
            return StatusCode::Ignore.with_context("no authenticated filter coverage");
        }
        let actual_blocks_count = blocks_count.min(limit);
        let tip_header = self.filter.storage.get_tip_header();
        let Some(filtered_block_number) = start_number
            .checked_sub(1)
            .and_then(|n| n.checked_add(actual_blocks_count as BlockNumber))
        else {
            let errmsg = format!(
                "overflow computing filtered_block_number: \
                 start_number={start_number}, actual_blocks_count={actual_blocks_count}"
            );
            return StatusCode::Ignore.with_context(errmsg);
        };

        if let Some((request, states)) = scoped_request {
            // Every idle script of this epoch whose next block lies inside the
            // verified range shares it; the lead's next block is `start_number`.
            let mut identities = Vec::new();
            let mut starts = Vec::new();
            let mut members = Vec::new();
            for state in &states {
                let Some(next) = state.settled.checked_add(1) else {
                    continue;
                };
                if state.pending.is_some()
                    || state.epoch != request.epoch
                    || next < start_number
                    || next > filtered_block_number
                {
                    continue;
                }
                let Ok(script) = packed::Script::from_slice(
                    &state.identity.suffix[..state.identity.suffix.len() - 1],
                ) else {
                    return StatusCode::InternalError
                        .with_context("invalid registered scan script");
                };
                identities.push(state.identity.clone());
                starts.push(next);
                members.push((next, script.calc_script_hash()));
            }
            let per_script = return_if_failed!(self.filter.check_filters_per_script(
                block_filters,
                limit,
                &members
            ));
            trace!(
                "peer {}, scoped range {start_number}..={filtered_block_number}, \
                 scripts: {}, matched: {}",
                self.peer,
                members.len(),
                per_script.iter().map(Vec::len).sum::<usize>()
            );
            let items = identities
                .into_iter()
                .zip(starts)
                .zip(per_script.iter())
                .map(|((identity, start), matched)| {
                    let hashes = matched
                        .iter()
                        .map(|h| h.as_slice().try_into().expect("hash length"))
                        .collect();
                    (identity, start, hashes)
                })
                .collect();
            if let Err(error) = self.filter.storage.begin_scan_ranges(
                request.epoch,
                filtered_block_number,
                tip_header
                    .calc_header_hash()
                    .as_slice()
                    .try_into()
                    .expect("hash length"),
                items,
            ) {
                return StatusCode::Ignore.with_context(error.to_string());
            }
            // Keep already validated bodies when different scan ranges share a hash.
            for hash in per_script.into_iter().flatten() {
                matched_blocks
                    .entry(hash.unpack())
                    .or_insert((hash == prove_state_block_hash, None));
            }
            write_lock!(self.filter.scheduler).completed(&request);
            // The fair service loop handles proof requests after this guard is released.
            drop(matched_blocks);
            self.filter.try_send_get_block_filters(self.nc, true).await;
            return Status::ok();
        }

        let possible_match_blocks =
            return_if_failed!(self.filter.check_filters_data(block_filters, limit));
        let possible_match_blocks_len = possible_match_blocks.len();
        trace!(
            "peer {}, matched blocks: {}",
            self.peer,
            possible_match_blocks_len
        );

        if possible_match_blocks_len != 0 {
            let blocks = possible_match_blocks
                .iter()
                .map(|block_hash| (block_hash.clone(), block_hash == &prove_state_block_hash))
                .collect::<Vec<_>>();
            self.filter.storage.add_matched_blocks(
                start_number,
                actual_blocks_count as u64,
                blocks,
            );
            let option = matched_blocks.is_empty();
            if option {
                if let Some(db_matched_blocks) = self.filter.storage.get_earliest_matched_blocks() {
                    self.filter.peers.add_matched_blocks(
                        &mut matched_blocks,
                        db_matched_blocks
                            .blocks
                            .into_iter()
                            .map(|b| (b.hash, b.proved))
                            .collect(),
                    );
                    prove_or_download_matched_blocks(
                        Arc::clone(&self.filter.peers),
                        &tip_header,
                        &matched_blocks,
                        self.nc.as_ref(),
                        INIT_BLOCKS_IN_TRANSIT_PER_PEER,
                    );
                }
            }
        } else if matched_blocks.is_empty() {
            self.filter
                .storage
                .update_block_number(filtered_block_number)
        }
        self.filter
            .update_min_filtered_block_number(filtered_block_number)
            .await;

        let could_request_more_block_filters = self
            .filter
            .peers
            .could_request_more_block_filters(finalized_check_point_index, filtered_block_number)
            .await;
        if could_request_more_block_filters {
            // send next batch GetBlockFilters message to a random best peer
            let best_peer = self
                .filter
                .peers
                .get_best_proved_peers(&tip_header)
                .into_iter()
                .filter(|peer| *peer != self.peer)
                .collect::<Vec<_>>()
                .choose(&mut rand::thread_rng())
                .cloned()
                .unwrap_or(self.peer);
            self.filter
                .send_get_block_filters(self.nc, best_peer, filtered_block_number + 1);
        } else {
            // if couldn't request more block filters,
            // check if could request more block filter hashes.
            self.filter.try_send_get_block_filter_hashes(self.nc).await;
        }

        Status::ok()
    }
}
