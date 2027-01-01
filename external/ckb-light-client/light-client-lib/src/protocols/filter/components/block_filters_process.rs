use crate::protocols::filter::prefetch::{Intake, Sender, Slice};
use crate::protocols::filter::scheduler::ScanRequest;
use crate::protocols::filter::windows::WindowProgress;
use crate::protocols::trust::Failure;
use crate::protocols::FilterProtocol;
use crate::protocols::{Status, StatusCode};
use crate::storage::scan::{ScanState, ScanStorage};
use crate::storage::LightClientStorage;
use crate::utils::network::prove_or_download_matched_blocks;
use crate::utils::scans::{prune_unscoped, repeated, Match};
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

    fn other_best_peer(&self, tip_header: &packed::Header) -> PeerIndex {
        let others = self
            .filter
            .peers
            .get_best_proved_peers(tip_header)
            .into_iter()
            .filter(|peer| *peer != self.peer)
            .collect();
        self.filter
            .least_distrusted(others)
            .choose(&mut rand::thread_rng())
            .cloned()
            .unwrap_or(self.peer)
    }

    /// A reply that will not be used no longer holds its request's slot, so
    /// the next pass asks again instead of waiting for the timeout.
    fn free_slot(&self, request: &Option<(ScanRequest, Vec<ScanState>)>) {
        if let Some((request, _)) = request {
            write_lock!(self.filter.scheduler).completed(request);
        }
    }

    /// A reply to part of a checkpoint window. Nothing of it is used until the
    /// whole window chains between the two stored checkpoints.
    async fn window_reply(
        self,
        block_filters: packed::BlockFilters,
        proved: packed::Byte32,
    ) -> Status {
        let start_number: BlockNumber = block_filters.start_number().unpack();
        let filters_count = block_filters.filters().len();
        let blocks_count = block_filters.block_hashes().len();
        if filters_count != blocks_count {
            write_lock!(self.filter.fetcher).reject(self.peer, start_number);
            let error_message = format!(
                "filters length ({}) not equal to block_hashes length ({})",
                filters_count, blocks_count
            );
            return StatusCode::MalformedProtocolMessage.with_context(error_message);
        }
        let sender = Sender {
            source: read_lock!(self.filter.peers.trust).source(self.peer),
            proved,
        };
        let outcome = write_lock!(self.filter.fetcher).intake(
            self.peer,
            start_number,
            filters_count,
            ckb_systemtime::unix_time_as_millis(),
            sender,
            |members, take| -> Result<Slice, Status> {
                let data = block_filters
                    .filters()
                    .into_iter()
                    .take(take)
                    .map(|filter| ckb_hash::blake2b_256(filter.raw_data()))
                    .collect();
                let hashes: Vec<_> = members.iter().map(|m| (0, m.script_hash.clone())).collect();
                let matches =
                    self.filter
                        .check_filters_per_script(block_filters.clone(), take, &hashes)?;
                Ok(Slice { data, matches })
            },
        );
        match outcome {
            Err(status) => status,
            Ok(Intake::Stale) => StatusCode::Ignore.with_context("unsolicited window reply"),
            Ok(Intake::Empty) => {
                write_lock!(self.filter.peers.trust).distrust(self.peer);
                info!("no new filters, ignore peer: {}", self.peer);
                Status::ok()
            }
            Ok(Intake::Partial | Intake::Verified) => {
                self.filter.try_send_get_block_filters(self.nc, true).await;
                Status::ok()
            }
            Ok(Intake::Failed(reason)) => {
                write_lock!(self.filter.peers.trust).distrust(self.peer);
                self.filter
                    .try_send_get_block_filters(Arc::clone(&self.nc), true)
                    .await;
                StatusCode::BlockFilterDataIsUnexpected.with_context(reason)
            }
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
        let requested =
            write_lock!(self.filter.requested_filters).remove(&(self.peer, start_number));
        let scoped_request = match self.filter.storage.scan_states() {
            Ok(Some(states)) => {
                if read_lock!(self.filter.fetcher).expects(self.peer, start_number) {
                    drop(matched_blocks);
                    return self
                        .window_reply(block_filters, prove_state_block_hash)
                        .await;
                }
                write_lock!(self.filter.fetcher).arrived(self.peer, start_number);
                let Some(request) =
                    read_lock!(self.filter.scheduler).binding(self.peer, start_number, &states)
                else {
                    return StatusCode::Ignore
                        .with_context("unsolicited or stale scoped filter response");
                };
                let (checkpoint, _) = self.filter.storage.get_last_check_point();
                if request.start <= self.filter.peers.calc_check_point_number(checkpoint) {
                    // The checkpoint moved past it: it is part of a window now.
                    write_lock!(self.filter.scheduler).completed(&request);
                    return StatusCode::Ignore
                        .with_context("tail request is below the last checkpoint");
                }
                Some((request, states))
            }
            Err(error) => return StatusCode::InternalError.with_context(error.to_string()),
            Ok(None) => None,
        };
        // What the earlier replies for this checkpoint window held, if any.
        let progress = match &scoped_request {
            Some(_) => None,
            None => self.filter.unscoped_progress(),
        };
        if scoped_request.is_none() {
            if !requested {
                return StatusCode::Ignore.with_context("unsolicited block filters");
            }
            let min_filtered_block_number = self.filter.storage.get_min_filtered_block_number();
            debug!("current min filtered block number: {min_filtered_block_number}");
            let Some(expected_start_number) = min_filtered_block_number.checked_add(1) else {
                info!(
                    "ignoring, min_filtered_block_number overflow: {}",
                    min_filtered_block_number
                );
                return Status::ok();
            };
            let expected_start_number = progress
                .as_ref()
                .map_or(expected_start_number, |progress| progress.next);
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
            // What was received stays good; the rest is asked for again, from
            // others first.
            write_lock!(self.filter.peers.trust).distrust(self.peer);
            info!("no new filters, ignore peer: {}", self.peer);
            return Status::ok();
        }

        let (finalized_check_point_index, finalized_check_point_hash) =
            self.filter.storage.get_last_check_point();
        let finalized_check_point_number = self
            .filter
            .peers
            .calc_check_point_number(finalized_check_point_index);

        // Set for a reply at or below the last checkpoint, with its hash list.
        let mut window_index = None;
        let mut list = Vec::new();
        let (mut parent_block_filter_hash, expected_block_filter_hashes) =
            if start_number <= finalized_check_point_number {
                // Use cached block filter hashes to check the block filters.
                let (cached_check_point_index, mut cached_block_filter_hashes) =
                    self.filter.peers.get_cached_block_filter_hashes().await;
                list = cached_block_filter_hashes.clone();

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
                window_index = Some(cached_check_point_index);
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

        if let Some(progress) = &progress {
            // Continue the chain of the filters actually received.
            parent_block_filter_hash = progress.hash.clone();
        }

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
                if let Some(window) = window_index {
                    drop(matched_blocks);
                    let source = read_lock!(self.filter.peers.trust).source(self.peer);
                    write_lock!(self.filter.peers.trust).failed(Failure {
                        window,
                        source,
                        block: start_number + index as BlockNumber,
                        parent: parent_block_filter_hash,
                        expected: expected_hash,
                    });
                    self.filter
                        .discard_window(window, &[self.peer], &list)
                        .await;
                    self.filter.try_send_get_block_filter_hashes(self.nc).await;
                    return StatusCode::Ignore.with_context(errmsg);
                }
                return StatusCode::BlockFilterDataIsUnexpected.with_context(errmsg);
            }
            parent_block_filter_hash = current_hash;
        }

        if limit == 0 {
            self.free_slot(&scoped_request);
            return StatusCode::Ignore.with_context("no authenticated filter coverage");
        }
        write_lock!(self.filter.requested_filters).forget_start(start_number);
        let source = read_lock!(self.filter.peers.trust).source(self.peer);
        let possible_match_blocks: Vec<_> = if scoped_request.is_some() {
            Vec::new()
        } else {
            let script_hashes = self
                .filter
                .storage
                .get_scripts_hash(start_number + limit as BlockNumber);
            return_if_failed!(self.filter.matched_positions(
                block_filters.clone(),
                limit,
                &script_hashes
            ))
            .into_iter()
            .map(|(index, hash)| Match {
                hash,
                number: start_number + index as BlockNumber,
                source: source.clone(),
            })
            .collect()
        };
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

        // Every idle script of this epoch whose next block lies inside the
        // verified range shares it.
        let mut members = Vec::new();
        if let Some((request, states)) = &scoped_request {
            let mut hashes = Vec::new();
            for state in states {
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
                hashes.push((next, script.calc_script_hash()));
                members.push((state.identity.clone(), next, Vec::<Match>::new()));
            }
            let per_script = return_if_failed!(self.filter.check_filters_per_script(
                block_filters,
                limit,
                &hashes
            ));
            for (member, matched) in members.iter_mut().zip(per_script) {
                member
                    .2
                    .extend(matched.into_iter().map(|(index, hash)| Match {
                        hash,
                        number: start_number + index as BlockNumber,
                        source: source.clone(),
                    }));
            }
        }
        trace!(
            "peer {}, range {start_number}..={filtered_block_number}, \
             scripts: {}, matched: {}",
            self.peer,
            members.len(),
            possible_match_blocks.len() + members.iter().map(|m| m.2.len()).sum::<usize>()
        );

        // At or below the last checkpoint, hold results until the chain reaches
        // the window end, where it has matched the stored checkpoint.
        // Listed hashes are proved by the filters compared with them. The list
        // may have changed between the parts of a window: then only the hashes
        // this reply was compared with are.
        let checked_from = start_number;
        let digest = window_index.map(|_| {
            let bytes: Vec<u8> = list.iter().flat_map(|h| h.as_slice().to_vec()).collect();
            ckb_hash::blake2b_256(bytes)
        });
        let mut same_list = true;
        let mut start_number = start_number;
        let mut actual_blocks_count = actual_blocks_count;
        let mut possible_match_blocks = possible_match_blocks;
        if let Some(window) = window_index {
            let mut matches = Vec::new();
            if let Some(progress) = progress {
                start_number = progress.base;
                matches = progress.matches;
                same_list = progress.list == digest;
            }
            matches.append(&mut possible_match_blocks);
            let next = filtered_block_number + 1;
            if filtered_block_number < self.filter.peers.calc_check_point_number(window + 1) {
                let progress = WindowProgress {
                    base: start_number,
                    next,
                    hash: parent_block_filter_hash,
                    matches,
                    list: digest.filter(|_| same_list),
                };
                // Read the cursors before registration can change them.
                let scripts = self.filter.unscoped_scripts();
                drop(matched_blocks);
                self.filter.set_unscoped_progress(Some((scripts, progress)));
                let best_peer = self.other_best_peer(&tip_header);
                self.filter.send_get_block_filters(self.nc, best_peer, next);
                return Status::ok();
            }
            let end = self.filter.storage.get_check_points(window + 1, 1);
            if end.first() != Some(&parent_block_filter_hash) {
                drop(matched_blocks);
                self.filter
                    .discard_window(window, &[self.peer], &list)
                    .await;
                self.filter.try_send_get_block_filter_hashes(self.nc).await;
                return StatusCode::Ignore
                    .with_context("filters do not reach the stored checkpoint");
            }
            // The window verified, which shows who was wrong about it before.
            let checkpoint = self.filter.peers.calc_check_point_number(window);
            let parent = self.filter.storage.get_check_points(window, 1);
            if let Some(parent) = parent.first() {
                let mut involved: Vec<_> = write_lock!(self.filter.hash_suppliers)
                    .remove(&window)
                    .unwrap_or_default()
                    .into_iter()
                    .map(|range| range.source)
                    .collect();
                involved.push(read_lock!(self.filter.peers.trust).source(self.peer));
                let (suppliers, senders) = write_lock!(self.filter.peers.trust).verified(
                    window,
                    checkpoint,
                    parent,
                    &list,
                    if same_list {
                        start_number - 1
                    } else {
                        checked_from
                    },
                    involved,
                );
                for (peers, code) in [
                    (suppliers, StatusCode::BlockFilterHashesIsUnexpected),
                    (senders, StatusCode::BlockFilterDataIsUnexpected),
                ] {
                    for peer in peers {
                        code.with_context(format!("checkpoint window {window} showed it wrong"))
                            .process(
                                Arc::clone(&self.nc),
                                &self.filter.peers,
                                peer,
                                "BlockFilter",
                                "BlockFilters",
                            )
                            .await;
                    }
                }
            }
            possible_match_blocks = matches;
            actual_blocks_count = (next - start_number) as usize;
            self.filter.set_unscoped_progress(None);
        }
        // Scripts may match the same block; one block named at two positions
        // is wrong whichever scripts matched them.
        if scoped_request.is_some() {
            possible_match_blocks = members.iter().flat_map(|m| m.2.iter().cloned()).collect();
            possible_match_blocks
                .sort_by(|a, b| (a.number, a.hash.as_slice()).cmp(&(b.number, b.hash.as_slice())));
            possible_match_blocks.dedup_by(|a, b| a.number == b.number && a.hash == b.hash);
        }
        let possible_match_blocks_len = possible_match_blocks.len();

        if let Some((first, second)) = repeated(&possible_match_blocks) {
            {
                let mut trust = write_lock!(self.filter.peers.trust);
                if first == second {
                    trust.proven(first.clone());
                } else {
                    trust.distrust_all([source, first.clone(), second.clone()]);
                }
            }
            if let Some(window) = window_index {
                self.filter.discard_window(window, &[], &list).await;
            }
            let (first, second) = (first.peer, second.peer);
            self.free_slot(&scoped_request);
            let errmsg = "one block named for two filters";
            // Across two peers nothing tells which one named it wrongly.
            if first != second {
                return StatusCode::Ignore.with_context(errmsg);
            }
            let status = StatusCode::BlockFilterDataIsUnexpected.with_context(errmsg);
            if first == self.peer {
                return status;
            }
            status
                .process(
                    self.nc,
                    &self.filter.peers,
                    first,
                    "BlockFilter",
                    "BlockFilters",
                )
                .await;
            return Status::ok();
        }

        if let Some((request, _)) = scoped_request {
            let items = members
                .iter()
                .map(|(identity, start, matches)| {
                    let hashes = matches
                        .iter()
                        .map(|m| m.hash.as_slice().try_into().expect("hash length"))
                        .collect();
                    (identity.clone(), *start, hashes)
                })
                .collect();
            match self.filter.storage.begin_scan_ranges(
                request.epoch,
                filtered_block_number,
                tip_header
                    .calc_header_hash()
                    .as_slice()
                    .try_into()
                    .expect("hash length"),
                items,
            ) {
                Ok(ranges) => {
                    let mut recorded = write_lock!(self.filter.peers.scoped_matches);
                    for (range, (_, _, matches)) in ranges.into_iter().zip(members) {
                        if !matches.is_empty() {
                            recorded.insert(range.id, matches);
                        }
                    }
                }
                Err(error) => {
                    write_lock!(self.filter.scheduler).completed(&request);
                    return StatusCode::Ignore.with_context(error.to_string());
                }
            }
            // Keep already validated bodies when different scan ranges share a hash.
            for Match { hash, .. } in possible_match_blocks {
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

        if possible_match_blocks_len != 0 {
            let blocks = possible_match_blocks
                .iter()
                .map(|m| (m.hash.clone(), m.hash == prove_state_block_hash))
                .collect::<Vec<_>>();
            write_lock!(self.filter.peers.unscoped_matches)
                .insert(start_number, possible_match_blocks);
            self.filter.storage.add_matched_blocks(
                start_number,
                actual_blocks_count as u64,
                blocks,
            );
            prune_unscoped(&self.filter.storage, &self.filter.peers);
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
            let best_peer = self.other_best_peer(&tip_header);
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
