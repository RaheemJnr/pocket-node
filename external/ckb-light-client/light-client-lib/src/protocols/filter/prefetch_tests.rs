use super::*;
use ckb_types::bytes::Bytes;

const W: u64 = 10;

fn script(n: u8) -> packed::Script {
    packed::Script::new_builder()
        .args(Bytes::from(vec![n]).pack())
        .build()
}

fn state(n: u8, settled: u64) -> ScanState {
    let suffix = [script(n).as_slice(), &[0]].concat();
    ScanState::settled(
        ScanIdentity {
            suffix,
            registration: vec![n; 24],
        },
        [7; 16],
        0,
        settled,
    )
}

fn data(block: u64) -> [u8; 32] {
    [block as u8; 32]
}

/// Checkpoint `index` of a chain whose block `n` has data hash `data(n)`.
fn checkpoint(index: u32) -> packed::Byte32 {
    (1..=u64::from(index) * W).fold(packed::Byte32::default(), |hash, n| {
        ckb_hash::blake2b_256([hash.as_slice(), &data(n)].concat()).pack()
    })
}

fn checkpoints(index: u32) -> Option<(packed::Byte32, packed::Byte32)> {
    Some((checkpoint(index), checkpoint(index + 1)))
}

fn peer(id: usize) -> PeerIndex {
    PeerIndex::new(id)
}

struct Harness {
    fetcher: WindowFetcher,
    states: Vec<ScanState>,
    peers: Vec<Peer>,
    limits: ScanLimits,
    windows: u32,
    now: u64,
}

impl Harness {
    fn new(states: Vec<ScanState>, peers: usize) -> Self {
        Self {
            fetcher: Default::default(),
            states,
            peers: (1..=peers)
                .map(|id| Peer {
                    id: peer(id),
                    tip: 1_000_000,
                    distrust: 0,
                })
                .collect(),
            limits: Default::default(),
            windows: 20,
            now: 1_000_000,
        }
    }

    fn plan(&mut self) -> Plan {
        let view = View {
            states: &self.states,
            windows: self.windows,
            interval: W,
            peers: &self.peers,
            limits: self.limits,
        };
        self.fetcher.plan(&view, checkpoints, self.now)
    }

    /// Answer the request for `start` with `count` filters, as long as they
    /// are not `forged`.
    fn answer(&mut self, peer: PeerIndex, start: u64, count: usize, forged: Option<u64>) -> Intake {
        let sender = Sender {
            source: crate::protocols::trust::Trust::default().source(peer),
            proved: Default::default(),
        };
        self.fetcher
            .intake(peer, start, count, self.now, sender, |members, take| {
                Ok::<_, ()>(Slice {
                    data: (start..start + take as u64)
                        .map(|n| if forged == Some(n) { [0; 32] } else { data(n) })
                        .collect(),
                    matches: vec![Vec::new(); members.len()],
                })
            })
            .unwrap()
    }

    fn held(&self) -> Vec<u32> {
        self.fetcher.jobs.keys().copied().collect()
    }
}

#[test]
fn plans_lowest_window_first_and_caps_lookahead() {
    let mut h = Harness::new(vec![state(1, 0)], 4);
    h.limits.lookahead = 3;
    let plan = h.plan();
    assert_eq!(h.held(), vec![0, 1, 2]);
    assert_eq!(plan.requests[0].1, 1);
    // The newest group of scripts goes first, then each group's next.
    let mut h = Harness::new(vec![state(1, 0), state(2, 10 * W)], 4);
    h.limits.windows_in_flight = 1;
    assert_eq!(h.plan().requests[0].1, 10 * W + 1);
}

#[test]
fn both_halves_go_to_one_peer() {
    let mut h = Harness::new(vec![state(1, 0)], 4);
    h.limits.lookahead = 1;
    let requests = h.plan().requests;
    assert_eq!(requests, vec![(peer(1), 1), (peer(1), 6)]);
}

#[test]
fn spreads_windows_over_peers_within_the_limits() {
    let mut h = Harness::new(vec![state(1, 0)], 8);
    let requests = h.plan().requests;
    assert_eq!(h.fetcher.in_flight(), 6);
    assert_eq!(h.fetcher.len(), 8);
    assert_eq!(requests.len(), 12);
    let outstanding = h.fetcher.outstanding();
    assert_eq!(outstanding.len(), 6, "the least loaded peer goes first");
    assert!(outstanding.values().all(|n| *n == 2), "{outstanding:?}");
    assert!(h.plan().requests.is_empty(), "nothing is asked twice");
    // Two peers cannot take more than two windows each.
    let mut h = Harness::new(vec![state(1, 0)], 2);
    h.plan();
    assert_eq!(h.fetcher.in_flight(), 4);
    assert!(h.fetcher.outstanding().values().all(|n| *n == 4));
}

#[test]
fn cut_short_part_asks_the_same_peer_for_the_gap() {
    let mut h = Harness::new(vec![state(1, 0)], 2);
    h.limits.lookahead = 1;
    let first = h.plan().requests[0].0;
    assert_eq!(h.answer(first, 1, 2, None), Intake::Partial);
    assert_eq!(h.plan().requests, vec![(first, 3)]);
    assert_eq!(
        h.answer(first, 1, 2, None),
        Intake::Stale,
        "already have it"
    );
    // Filters past the half's end are left to the other request.
    assert_eq!(h.answer(first, 3, 100, None), Intake::Partial);
    assert_eq!(h.answer(first, 6, 100, None), Intake::Verified);
}

#[test]
fn out_of_order_parts_verify_only_when_complete() {
    let mut h = Harness::new(vec![state(1, 0)], 2);
    h.limits.lookahead = 1;
    let first = h.plan().requests[0].0;
    assert_eq!(h.answer(first, 6, 5, None), Intake::Partial);
    assert!(h.fetcher.verified().is_empty());
    assert!(h.fetcher.settle(0, &h.states, W, checkpoints).is_none());
    assert_eq!(h.answer(first, 1, 5, None), Intake::Verified);
    assert_eq!(h.fetcher.verified(), vec![0]);
}

#[test]
fn verified_window_keeps_no_data_hashes() {
    let mut h = Harness::new(vec![state(1, 0)], 2);
    h.limits.lookahead = 1;
    let first = h.plan().requests[0].0;
    h.answer(first, 1, 5, None);
    h.answer(first, 6, 5, None);
    assert!(h.fetcher.jobs[&0]
        .parts
        .iter()
        .all(|p| p.data.capacity() == 0));
}

#[test]
fn window_failing_checkpoint_chain_is_discarded_and_its_peer_named() {
    let mut h = Harness::new(vec![state(1, 0)], 2);
    h.limits.lookahead = 1;
    let first = h.plan().requests[0].0;
    h.answer(first, 1, 5, Some(3));
    assert!(matches!(h.answer(first, 6, 5, None), Intake::Failed(_)));
    assert!(h.fetcher.verified().is_empty());
    let again = h.plan().requests;
    assert!(again.iter().all(|(p, _)| *p != first), "{again:?}");
    assert_eq!(again.len(), 2);
    // Not even when it is the only peer left, until the exclusion runs out.
    h.peers.retain(|p| p.id == first);
    h.now += EXCLUDE_MS - 200_000;
    assert!(h.plan().requests.is_empty());
    h.now += 200_000;
    assert_eq!(h.plan().requests, vec![(first, 1), (first, 6)]);
    assert_eq!(h.answer(first, 1, 5, None), Intake::Partial);
    assert_eq!(h.answer(first, 6, 5, None), Intake::Verified);
}

#[test]
fn part_timeout_moves_the_window_and_doubles_the_wait() {
    let mut h = Harness::new(vec![state(1, 0)], 3);
    h.limits.lookahead = 1;
    let first = h.plan().requests[0].0;
    h.now += PART_TIMEOUT_MS - 1;
    assert!(h.plan().requests.is_empty());
    h.now += 1;
    let moved = h.plan();
    assert_eq!(moved.silent, vec![first]);
    let second = moved.requests[0].0;
    assert_ne!(second, first);
    h.now += PART_TIMEOUT_MS;
    assert!(h.plan().silent.is_empty(), "waits twice as long");
    h.now += MAX_TIMEOUT_MS.min(PART_TIMEOUT_MS * 2) - PART_TIMEOUT_MS;
    assert_eq!(h.plan().silent, vec![second]);
}

#[test]
fn a_peer_still_answering_is_given_more_time_but_not_without_end() {
    let mut h = Harness::new(vec![state(1, 0)], 2);
    h.limits.lookahead = 1;
    let first = h.plan().requests[0].0;
    h.now += PART_TIMEOUT_MS - 1;
    assert_eq!(h.answer(first, 1, 5, None), Intake::Partial);
    h.now += PART_TIMEOUT_MS - 1;
    assert!(h.plan().silent.is_empty());
    h.now += PART_TIMEOUT_MS * 4;
    assert_eq!(h.plan().silent, vec![first]);
}

#[test]
fn late_reply_is_taken_only_while_the_window_holds_nothing() {
    let mut h = Harness::new(vec![state(1, 0)], 2);
    h.limits.lookahead = 1;
    let first = h.plan().requests[0].0;
    h.now += PART_TIMEOUT_MS;
    let second = h.plan().requests[0].0;
    assert_eq!(h.answer(second, 1, 5, None), Intake::Partial);
    assert_eq!(h.answer(first, 6, 5, None), Intake::Stale);
    // With nothing received, the earlier peer's reply is as good as any.
    let mut h = Harness::new(vec![state(1, 0)], 2);
    h.limits.lookahead = 1;
    let first = h.plan().requests[0].0;
    h.now += PART_TIMEOUT_MS;
    h.plan();
    assert_eq!(h.answer(first, 1, 5, None), Intake::Partial);
    assert_eq!(h.answer(first, 6, 5, None), Intake::Verified);
}

#[test]
fn peer_gone_requeues_its_windows() {
    let mut h = Harness::new(vec![state(1, 0)], 2);
    h.limits.lookahead = 2;
    h.limits.windows_per_peer = 1;
    let requests = h.plan().requests;
    let gone = requests[0].0;
    h.answer(gone, 1, 5, None);
    h.fetcher.peer_gone(gone);
    h.peers.retain(|p| p.id != gone);
    assert_eq!(h.answer(gone, 6, 5, None), Intake::Stale);
    h.limits.windows_per_peer = 2;
    let again = h.plan().requests;
    assert_eq!(again.len(), 2, "both halves again: {again:?}");
    assert!(again.iter().all(|(p, _)| *p != gone));
}

#[test]
fn request_limit_moves_the_window_and_doubles() {
    let mut h = Harness::new(vec![state(1, 0)], 2);
    h.limits.lookahead = 1;
    h.limits.requests_per_job = 4;
    let first = h.plan().requests[0].0;
    h.answer(first, 1, 1, None);
    h.plan();
    h.answer(first, 2, 1, None);
    h.plan();
    h.answer(first, 3, 1, None);
    let fifth = h.plan();
    assert!(fifth.requests.is_empty() && fifth.silent.is_empty());
    let moved = h.plan().requests;
    assert_ne!(moved[0].0, first);
}

#[test]
fn a_waiting_script_holds_at_most_two_windows() {
    let mut waiting = state(1, 0);
    waiting.pending = Some(crate::storage::scan::ScanRange {
        id: [1; 16],
        start: 1,
        end: W,
        anchor: [0; 32],
        matches: vec![[1; 32]],
    });
    let mut h = Harness::new(vec![waiting], 4);
    h.plan();
    assert_eq!(h.held(), vec![1, 2]);
}

#[test]
fn window_missing_a_needed_script_is_rebuilt() {
    let mut h = Harness::new(vec![state(1, 0)], 2);
    h.limits.lookahead = 1;
    let first = h.plan().requests[0].0;
    h.answer(first, 1, 5, None);
    h.states.push(state(2, 3));
    let again = h.plan().requests;
    assert_eq!(
        again,
        vec![(first, 1)],
        "the received half is fetched again"
    );
    assert_eq!(h.fetcher.jobs[&0].members.len(), 2);
    assert_eq!(h.answer(first, 6, 5, None), Intake::Partial);
    assert_eq!(h.answer(first, 1, 5, None), Intake::Verified);
    let settle = h.fetcher.settle(0, &h.states, W, checkpoints).unwrap();
    assert_eq!(
        settle.items.iter().map(|i| i.start).collect::<Vec<_>>(),
        vec![1, 4]
    );
    assert!(settle.done);
}

#[test]
fn epoch_or_checkpoint_change_drops_windows() {
    let mut h = Harness::new(vec![state(1, 0)], 2);
    h.plan();
    let held = h.fetcher.len();
    let view = View {
        states: &h.states,
        windows: h.windows,
        interval: W,
        peers: &[],
        limits: h.limits,
    };
    h.fetcher.plan(&view, checkpoints, h.now);
    assert_eq!(h.fetcher.len(), held);
    let other = |index| Some((checkpoint(index + 1), checkpoint(index + 2)));
    h.fetcher.plan(&view, other, h.now);
    assert!(h.fetcher.jobs.values().all(|j| j.parent != checkpoint(0)));
    h.states[0].epoch = [8; 16];
    h.plan();
    assert!(h.fetcher.jobs.values().all(|j| j.epoch == [8; 16]));
}

#[test]
fn a_full_buffer_still_serves_a_new_group_of_scripts() {
    let mut h = Harness::new(vec![state(1, 10 * W)], 4);
    h.limits.jobs_in_memory = 2;
    h.limits.windows_in_flight = 2;
    h.plan();
    assert_eq!(h.held(), vec![10, 11]);
    // Both are downloading: neither is dropped for the newcomer.
    h.states.push(state(2, 15 * W));
    h.plan();
    assert_eq!(h.held(), vec![10, 11]);
    for index in [10, 11] {
        let peer = h.fetcher.jobs[&index].peer.unwrap();
        let first = u64::from(index) * W + 1;
        h.answer(peer, first, 5, None);
        h.answer(peer, first + 5, 5, None);
    }
    // The window fetched ahead makes room for the group's next one.
    h.states.push(state(3, 0));
    h.plan();
    assert!(
        h.held().contains(&15) || h.held().contains(&0),
        "{:?}",
        h.held()
    );
    assert!(h.held().contains(&10));
}

#[test]
fn requested_limits_are_held_within_the_bounds() {
    assert_eq!(
        ScanLimits::from_requested(0, 0, 0, 0, 0),
        ScanLimits::default()
    );
    let m = u32::MAX;
    assert_eq!(ScanLimits::from_requested(m, m, m, m, m), ScanLimits::MAX);
    assert_eq!(ScanLimits::from_requested(1, 1, 1, 1, 1), ScanLimits::MIN);
}

#[test]
fn raised_limits_take_effect_on_the_next_pass_within_the_bounds() {
    let mut h = Harness::new(vec![state(1, 0)], 8);
    h.windows = 100;
    h.plan();
    assert_eq!((h.fetcher.in_flight(), h.fetcher.len()), (6, 8));
    let m = u32::MAX;
    h.limits = ScanLimits::from_requested(m, m, m, m, m);
    h.plan();
    assert_eq!((h.fetcher.in_flight(), h.fetcher.len()), (16, 40));
    assert!(h.fetcher.outstanding().values().all(|n| *n <= 12));
}

#[test]
fn lowered_limits_keep_what_is_in_flight_and_start_nothing_new() {
    let mut h = Harness::new(vec![state(1, 0)], 8);
    let requests = h.plan().requests;
    let (first, held) = (h.fetcher.in_flight(), h.held());
    h.limits = ScanLimits::MIN;
    assert!(h.plan().requests.is_empty());
    assert_eq!((h.fetcher.in_flight(), h.held()), (first, held));
    // Every reply still counts, and each window is handed over once.
    for (peer, start) in requests {
        assert!(matches!(
            h.answer(peer, start, 5, None),
            Intake::Partial | Intake::Verified
        ));
    }
    let verified = h.fetcher.verified();
    assert_eq!(verified, (0..6).collect::<Vec<_>>());
    for index in verified {
        let settle = h.fetcher.settle(index, &h.states, W, checkpoints).unwrap();
        assert_eq!(settle.items.len(), 1);
        h.states[0].settled = settle.end;
        h.fetcher.remove(index, settle.serial);
    }
    assert!(h.plan().requests.len() <= 2, "one window at a time now");
    assert_eq!(h.fetcher.in_flight(), 1);
}

#[test]
fn a_lowered_request_limit_spares_windows_already_in_flight() {
    let mut h = Harness::new(vec![state(1, 0)], 2);
    h.limits.lookahead = 1;
    let first = h.plan().requests[0].0;
    h.limits.requests_per_job = ScanLimits::MIN.requests_per_job;
    for start in 1..=4 {
        assert_eq!(h.answer(first, start, 1, None), Intake::Partial);
        assert_eq!(h.plan().requests, vec![(first, start + 1)]);
    }
}

#[test]
fn replies_for_requests_never_sent_are_ignored() {
    let mut h = Harness::new(vec![state(1, 0)], 3);
    h.limits.lookahead = 2;
    h.limits.windows_per_peer = 1;
    assert_eq!(
        h.plan().requests,
        vec![(peer(1), 1), (peer(1), 6), (peer(2), 11), (peer(2), 16)]
    );
    // Peers that were asked for something else, or for nothing.
    for (from, start) in [(3, 1), (3, 6), (2, 1), (1, 11)] {
        assert_eq!(h.answer(peer(from), start, 5, None), Intake::Stale);
    }
    assert!(h.fetcher.jobs.values().all(Job::empty));
    assert_eq!(h.fetcher.jobs[&0].peer, Some(peer(1)));
}

#[test]
fn unasked_replies_cannot_keep_a_window_from_another_peer() {
    let mut h = Harness::new(vec![state(1, 0)], 2);
    h.limits.lookahead = 1;
    let quiet = h.plan().requests[0].0;
    let honest = peer(3 - quiet.value());
    let mut asked = Vec::new();
    let mut taken = 0;
    for _ in 0..50 {
        h.now += PART_TIMEOUT_MS;
        asked.extend(h.plan().requests.into_iter().filter(|r| r.0 == honest));
        // One filter at a time, at both halves, whenever it likes.
        for start in [1, 6] {
            if h.answer(quiet, start, 1, None) != Intake::Stale {
                taken += 1;
            }
        }
        asked.extend(h.plan().requests.into_iter().filter(|r| r.0 == honest));
        for (from, start) in asked.drain(..) {
            h.answer(from, start, 5, None);
        }
        if !h.fetcher.verified().is_empty() {
            assert!(taken <= 2, "one takeover, of at most two halves: {taken}");
            return;
        }
    }
    panic!("the window never verified");
}

#[test]
fn a_peer_takes_a_window_over_only_once() {
    let mut h = Harness::new(vec![state(1, 0)], 2);
    h.limits.lookahead = 1;
    let first = h.plan().requests[0].0;
    h.now += PART_TIMEOUT_MS;
    h.plan();
    assert_eq!(h.answer(first, 1, 1, None), Intake::Partial);
    h.now += MAX_TIMEOUT_MS;
    h.plan();
    assert_ne!(h.fetcher.jobs[&0].peer, Some(first));
    assert_eq!(h.answer(first, 6, 1, None), Intake::Stale);
}

#[test]
fn a_takeover_asks_again_only_for_what_the_peer_does_not_owe() {
    // Both halves still owed: nothing is asked twice.
    let mut h = Harness::new(vec![state(1, 0)], 2);
    h.limits.lookahead = 1;
    let first = h.plan().requests[0].0;
    h.now += PART_TIMEOUT_MS;
    h.plan();
    assert_eq!(h.answer(first, 1, 5, None), Intake::Partial);
    assert!(h.plan().requests.is_empty());
    assert_eq!(h.fetcher.jobs[&0].requests, 2);
    // The other half was received and then thrown away.
    let mut h = Harness::new(vec![state(1, 0)], 2);
    h.limits.lookahead = 1;
    let first = h.plan().requests[0].0;
    assert_eq!(h.answer(first, 6, 5, None), Intake::Partial);
    h.now += PART_TIMEOUT_MS;
    h.plan();
    assert_eq!(h.answer(first, 1, 5, None), Intake::Partial);
    assert_eq!(h.plan().requests, vec![(first, 6)]);
    assert_eq!(h.answer(first, 6, 5, None), Intake::Verified);
}

#[test]
fn requests_left_unanswered_stay_within_the_wire_bound() {
    let mut h = Harness::new(vec![state(1, 0)], 1);
    h.windows = 100;
    let bound = h.limits.wire_per_peer();
    let mut sent = Vec::new();
    for _ in 0..600 {
        for _ in h.plan().requests {
            sent.push(h.now);
        }
        let recent = sent.iter().filter(|at| h.now - **at < MAX_TIMEOUT_MS);
        assert!(recent.count() <= bound);
        h.now += 500;
    }
    assert!(sent.len() > bound, "asking resumes once requests are old");
}

#[test]
fn new_scripts_restart_a_window_at_most_once_per_timeout() {
    let mut h = Harness::new(vec![state(1, 0)], 2);
    h.limits.lookahead = 1;
    let first = h.plan().requests[0].0;
    h.answer(first, 1, 5, None);
    h.states.push(state(2, 1));
    assert_eq!(h.plan().requests, vec![(first, 1)]);
    h.answer(first, 1, 5, None);
    h.states.push(state(3, 2));
    assert!(h.plan().requests.is_empty(), "held back");
    h.now += PART_TIMEOUT_MS;
    let later = h.plan();
    assert!(
        later.requests.iter().any(|(_, start)| *start == 1),
        "{:?}",
        later.requests
    );
}

#[test]
fn a_script_that_cannot_be_read_holds_nothing_up() {
    let mut broken = state(2, 3);
    broken.identity.suffix = vec![1, 2, 3];
    let mut h = Harness::new(vec![state(1, 0), broken], 2);
    h.limits.lookahead = 1;
    let first = h.plan().requests[0].0;
    assert_eq!(h.answer(first, 1, 5, None), Intake::Partial);
    assert!(h.plan().requests.is_empty(), "not started over");
    assert_eq!(h.answer(first, 6, 5, None), Intake::Verified);
    let settle = h.fetcher.settle(0, &h.states, W, checkpoints).unwrap();
    assert_eq!(settle.items.len(), 1);
    assert!(settle.done);
}

#[test]
fn remove_leaves_a_newer_window_of_the_same_index() {
    let mut h = Harness::new(vec![state(1, 0)], 2);
    h.limits.lookahead = 1;
    let first = h.plan().requests[0].0;
    h.answer(first, 1, 5, None);
    h.answer(first, 6, 5, None);
    let old = h.fetcher.settle(0, &h.states, W, checkpoints).unwrap();
    h.states[0].epoch = [8; 16];
    h.plan();
    h.fetcher.remove(0, old.serial);
    assert_eq!(h.held(), vec![0]);
}
