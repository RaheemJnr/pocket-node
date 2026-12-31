//! Bounded fair selection of independently settled script scans.
use super::windows::WindowProgress;
use crate::storage::scan::{ScanIdentity, ScanState};
use ckb_network::PeerIndex;
use std::collections::VecDeque;

const REQUEST_TIMEOUT_MS: u64 = 15_000;
const MAX_OUTSTANDING: usize = 32;
/// Blocks one GetBlockFilters reply is cut to; every script whose next block
/// falls in [start, start + BATCH) shares the request.
pub(crate) const BATCH: u64 = 1000;
/// Peers whose reply to one script's request is still accepted.
const MAX_ASKED: usize = 8;

#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct ScanRequest {
    pub identity: ScanIdentity,
    pub epoch: [u8; 16],
    /// First unsettled block of the script.
    pub base: u64,
    /// First block asked for; above `base` while a window is partly received.
    pub start: u64,
    pub window: Option<std::sync::Arc<super::windows::Window>>,
}
struct InFlight {
    request: ScanRequest,
    peer: PeerIndex,
    sent_ms: u64,
    timed_out: bool,
}
#[derive(Default)]
pub(crate) struct ScanScheduler {
    queue: VecDeque<ScanIdentity>,
    in_flight: Vec<InFlight>,
    partial: Vec<(ScanIdentity, [u8; 16], WindowProgress)>,
    /// Peers that let a request for the rest of a window time out.
    silent: Vec<PeerIndex>,
}
impl ScanScheduler {
    /// No storage/network waits occur here. Reconcile membership each selection;
    /// replacements and reorgs invalidate local outstanding request bindings.
    #[cfg(test)]
    pub fn select(&mut self, states: &[ScanState], tip: u64, now_ms: u64) -> Option<ScanRequest> {
        self.select_with_fallback(states, tip, now_ms)
            .map(|(request, _)| request)
    }
    /// The group request, plus the script whose turn it is as its own lead
    /// when that differs. The caller sends the fallback if the group's lead
    /// cannot be requested yet (no checkpoint window), so a lagging script
    /// below never holds back the one whose turn it is.
    pub fn select_with_fallback(
        &mut self,
        states: &[ScanState],
        tip: u64,
        now_ms: u64,
    ) -> Option<(ScanRequest, Option<ScanRequest>)> {
        self.queue
            .retain(|id| states.iter().any(|s| s.identity == *id));
        self.in_flight
            .retain(|f| states.iter().any(|s| Self::current(&f.request, s)));
        // A request past the retry time stays answerable, but stops holding its
        // window: a late reply takes it from the cache again.
        for flight in &mut self.in_flight {
            if now_ms.saturating_sub(flight.sent_ms) >= REQUEST_TIMEOUT_MS {
                flight.request.window = None;
                if !flight.timed_out && flight.request.start > flight.request.base {
                    self.silent.push(flight.peer);
                }
                flight.timed_out = true;
            }
        }
        self.partial.retain(|(id, epoch, progress)| {
            states.iter().any(|s| {
                s.identity == *id
                    && s.epoch == *epoch
                    && s.pending.is_none()
                    && s.settled.checked_add(1) == Some(progress.base)
            })
        });
        let mut new: Vec<_> = states
            .iter()
            .filter(|s| !self.queue.contains(&s.identity))
            .collect();
        new.sort_by(|a, b| {
            b.settled
                .cmp(&a.settled)
                .then_with(|| a.identity.suffix.cmp(&b.identity.suffix))
        });
        self.queue
            .extend(new.into_iter().map(|s| s.identity.clone()));
        if self
            .in_flight
            .iter()
            .filter(|f| now_ms.saturating_sub(f.sent_ms) < REQUEST_TIMEOUT_MS)
            .count()
            >= MAX_OUTSTANDING
        {
            return None;
        }
        let live = |f: &&InFlight| now_ms.saturating_sub(f.sent_ms) < REQUEST_TIMEOUT_MS;
        // Eligible: idle, behind the tip and not already inside a live
        // request's range (that reply will carry it).
        let eligible: Vec<&ScanState> = states
            .iter()
            .filter(|s| {
                s.pending.is_none()
                    && s.settled < tip
                    && s.settled.checked_add(1).is_some()
                    && !self.carried(s)
                    && !self.in_flight.iter().filter(live).any(|f| {
                        f.request.identity == s.identity
                            || Self::covers(&f.request, self.next_block(s))
                    })
            })
            .collect();
        for _ in 0..self.queue.len() {
            let id = self.queue.pop_front()?;
            self.queue.push_back(id.clone());
            let Some(state) = eligible.iter().find(|s| s.identity == id) else {
                continue;
            };
            // The queue picks whose turn it is; the request starts at the
            // lowest eligible script whose batch still reaches that script,
            // so one download serves every script inside it.
            let turn = self.next_block(state);
            let lead = eligible
                .iter()
                .map(|s| (self.next_block(s), *s))
                .filter(|(from, _)| *from <= turn && turn - from < BATCH)
                .min_by(|(a_from, a), (b_from, b)| {
                    a_from
                        .cmp(b_from)
                        .then_with(|| self.partial(a).is_none().cmp(&self.partial(b).is_none()))
                        .then_with(|| a.identity.suffix.cmp(&b.identity.suffix))
                })
                .map_or(*state, |(_, s)| s);
            let request = |s: &ScanState| ScanRequest {
                identity: s.identity.clone(),
                epoch: s.epoch,
                base: s.settled + 1,
                start: self.next_block(s),
                window: None,
            };
            let fallback = (lead.identity != state.identity).then(|| request(state));
            return Some((request(lead), fallback));
        }
        None
    }
    fn partial(&self, state: &ScanState) -> Option<&WindowProgress> {
        self.partial
            .iter()
            .find(|(id, ..)| *id == state.identity)
            .map(|(.., progress)| progress)
    }
    /// First block to ask for when `state` leads a request.
    fn next_block(&self, state: &ScanState) -> u64 {
        self.partial(state)
            .map_or(state.settled + 1, |progress| progress.next)
    }
    /// Part of another script's partly received window, which that script's
    /// requests will finish.
    fn carried(&self, state: &ScanState) -> bool {
        self.carried_elsewhere(state, &state.identity)
    }
    /// Part of a held window of a script other than itself and `lead`.
    pub fn carried_elsewhere(&self, state: &ScanState, lead: &ScanIdentity) -> bool {
        self.partial.iter().any(|(owner, epoch, progress)| {
            *owner != state.identity
                && owner != lead
                && *epoch == state.epoch
                && progress.members.iter().any(|m| {
                    m.identity == state.identity && state.settled.checked_add(1) == Some(m.start)
                })
        })
    }
    /// Whether this script asks for the rest of a window itself.
    pub fn holds_window(&self, identity: &ScanIdentity) -> bool {
        self.partial.iter().any(|(id, ..)| id == identity)
    }
    /// The filter range one request can settle: a reply is cut at BATCH blocks.
    fn covers(request: &ScanRequest, next: u64) -> bool {
        request.start <= next && next - request.start < BATCH
    }
    fn current(request: &ScanRequest, state: &ScanState) -> bool {
        request.identity == state.identity
            && request.epoch == state.epoch
            && state.pending.is_none()
            && state.settled.checked_add(1) == Some(request.base)
    }
    /// Prefer a peer other than the one this lead last used, then the least
    /// distrusted, then the one carrying the fewest requests, so groups spread
    /// across peers.
    pub fn choose_peer(
        &self,
        request: &ScanRequest,
        eligible: &[PeerIndex],
        distrust: impl Fn(&PeerIndex) -> u32,
    ) -> Option<PeerIndex> {
        let previous = self
            .in_flight
            .iter()
            .rev()
            .find(|f| f.request.identity == request.identity)
            .map(|f| f.peer);
        let load = |peer: &PeerIndex| self.in_flight.iter().filter(|f| f.peer == *peer).count();
        eligible
            .iter()
            .filter(|peer| Some(**peer) != previous)
            .min_by_key(|peer| (distrust(peer), load(peer)))
            .or_else(|| eligible.first())
            .copied()
    }
    pub fn sent(&mut self, request: &ScanRequest, peer: PeerIndex, now_ms: u64) {
        // Peers asked earlier stay answerable: a slow reply is still a reply.
        self.in_flight
            .retain(|f| f.request.identity != request.identity || f.peer != peer);
        let asked = |f: &InFlight| f.request.identity == request.identity;
        if self.in_flight.iter().filter(|f| asked(f)).count() >= MAX_ASKED {
            if let Some(oldest) = self.in_flight.iter().position(asked) {
                self.in_flight.remove(oldest);
            }
        }
        self.in_flight.push(InFlight {
            request: request.clone(),
            peer,
            sent_ms: now_ms,
            timed_out: false,
        });
    }
    pub fn take_silent(&mut self) -> Vec<PeerIndex> {
        std::mem::take(&mut self.silent)
    }
    pub fn accepts(
        &self,
        request: &ScanRequest,
        peer: PeerIndex,
        start: u64,
        states: &[ScanState],
    ) -> bool {
        request.start == start
            && self
                .in_flight
                .iter()
                .any(|f| f.request == *request && f.peer == peer)
            && states.iter().any(|s| Self::current(request, s))
    }
    pub fn binding(
        &self,
        peer: PeerIndex,
        start: u64,
        states: &[ScanState],
    ) -> Option<ScanRequest> {
        self.in_flight
            .iter()
            .find(|f| f.peer == peer && self.accepts(&f.request, peer, start, states))
            .map(|f| f.request.clone())
    }
    /// Let every outstanding request reach the retry time, without a clock.
    #[cfg(test)]
    pub fn expire(&mut self) {
        for flight in &mut self.in_flight {
            flight.sent_ms = flight.sent_ms.saturating_sub(REQUEST_TIMEOUT_MS);
        }
    }
    pub fn completed(&mut self, request: &ScanRequest) {
        self.in_flight
            .retain(|f| f.request.identity != request.identity);
    }
    pub fn progress(&self, request: &ScanRequest) -> Option<WindowProgress> {
        self.partial
            .iter()
            .find(|(id, epoch, progress)| {
                *id == request.identity && *epoch == request.epoch && progress.base == request.base
            })
            .map(|(.., progress)| progress.clone())
    }
    pub fn set_progress(&mut self, request: &ScanRequest, progress: Option<WindowProgress>) {
        self.partial.retain(|(id, ..)| *id != request.identity);
        if let Some(progress) = progress {
            self.partial
                .push((request.identity.clone(), request.epoch, progress));
        }
    }
    /// Drop everything received or asked for within one checkpoint window.
    pub fn discard_window(&mut self, index: u32, interval: u64) {
        let inside = |base: u64| base.saturating_sub(1) / interval == u64::from(index);
        self.partial.retain(|(.., progress)| !inside(progress.base));
        self.in_flight.retain(|f| !inside(f.request.base));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::storage::scan::{ScanIdentity, ScanState};
    fn state(id: u8, height: u64) -> ScanState {
        ScanState::settled(
            ScanIdentity {
                suffix: vec![id],
                registration: vec![id; 24],
            },
            [7; 16],
            0,
            height,
        )
    }
    #[test]
    fn timed_out_request_prefers_another_eligible_peer() {
        let mut scheduler = ScanScheduler::default();
        let states = vec![state(1, 10)];
        let best = PeerIndex::new(3);
        let other = PeerIndex::new(4);
        let request = scheduler.select(&states, 100, 0).unwrap();
        assert_eq!(
            scheduler.choose_peer(&request, &[best, other], |_| 0),
            Some(best)
        );
        scheduler.sent(&request, best, 0);
        let retry = scheduler.select(&states, 100, REQUEST_TIMEOUT_MS).unwrap();
        assert_eq!(
            scheduler.choose_peer(&retry, &[best, other], |_| 0),
            Some(other)
        );
        assert_eq!(scheduler.choose_peer(&retry, &[best], |_| 0), Some(best));
        scheduler.sent(&retry, other, REQUEST_TIMEOUT_MS);
        let again = scheduler
            .select(&states, 100, REQUEST_TIMEOUT_MS * 2)
            .unwrap();
        assert_eq!(
            scheduler.choose_peer(&again, &[best, other], |_| 0),
            Some(best)
        );
    }
    #[test]
    fn stale_requests_do_not_hold_windows() {
        let mut scheduler = ScanScheduler::default();
        let states = vec![state(1, 10)];
        let window = std::sync::Arc::new(crate::protocols::filter::windows::Window {
            epoch: [7; 16],
            index: 0,
            parent: Default::default(),
            end: Default::default(),
            hashes: Vec::new(),
        });
        let mut request = scheduler.select(&states, 100, 0).unwrap();
        request.window = Some(window.clone());
        scheduler.sent(&request, PeerIndex::new(3), 0);
        drop(request);
        assert_eq!(std::sync::Arc::strong_count(&window), 2);
        scheduler.select(&states, 100, REQUEST_TIMEOUT_MS);
        assert_eq!(std::sync::Arc::strong_count(&window), 1);
        assert!(
            scheduler.binding(PeerIndex::new(3), 11, &states).is_some(),
            "a late reply still binds"
        );
    }
    #[test]
    fn newest_first_then_round_robin_despite_timeout() {
        // More than one batch apart, so each script is its own group.
        let mut scheduler = ScanScheduler::default();
        let states = vec![state(1, 10), state(2, 2000)];
        let live = scheduler.select(&states, 2001, 0).unwrap();
        assert_eq!(live.identity, states[1].identity);
        scheduler.sent(&live, PeerIndex::new(3), 0);
        let history = scheduler.select(&states, 2001, 1).unwrap();
        assert_eq!(history.identity, states[0].identity);
        scheduler.sent(&history, PeerIndex::new(3), 1);
        assert!(scheduler.select(&states, 2001, 2).is_none());
        assert_eq!(
            scheduler.select(&states, 2001, 15000).unwrap().identity,
            live.identity
        );
    }
    /// Send every request one round would send; return their starts.
    fn round(scheduler: &mut ScanScheduler, states: &[ScanState], tip: u64) -> Vec<u64> {
        let mut starts = Vec::new();
        for n in 0..states.len() {
            let Some(request) = scheduler.select(states, tip, 0) else {
                break;
            };
            scheduler.sent(&request, PeerIndex::new(n), 0);
            starts.push(request.start);
        }
        starts
    }
    #[test]
    fn groups_scripts_within_batch() {
        let mut scheduler = ScanScheduler::default();
        let states = vec![state(1, 10), state(2, 300), state(3, 900), state(4, 5000)];
        let mut starts = round(&mut scheduler, &states, 10_000);
        assert_eq!(starts, vec![5001, 11], "newest group first");
        starts.sort();
        assert_eq!(starts, vec![11, 5001]);
        let lead = scheduler.in_flight.iter().find(|f| f.request.start == 11);
        assert_eq!(lead.unwrap().request.identity, states[0].identity);
    }
    #[test]
    fn covered_script_not_reselected() {
        let mut scheduler = ScanScheduler::default();
        let states = vec![state(1, 10), state(2, 500)];
        let request = scheduler.select(&states, 10_000, 0).unwrap();
        assert_eq!(request.start, 11);
        scheduler.sent(&request, PeerIndex::new(3), 0);
        assert!(
            scheduler.select(&states, 10_000, 1).is_none(),
            "script 2 rides on the request at 11"
        );
        // The covering request timed out: the group is offered again.
        let retry = scheduler
            .select(&states, 10_000, REQUEST_TIMEOUT_MS)
            .unwrap();
        assert_eq!(retry.start, 11);
    }
    #[test]
    fn pending_member_excluded_lead_moves() {
        let mut scheduler = ScanScheduler::default();
        let mut states = vec![state(1, 10), state(2, 300), state(3, 900)];
        states[0].pending = Some(crate::storage::scan::ScanRange {
            id: [1; 16],
            start: 11,
            end: 20,
            anchor: [9; 32],
            matches: vec![[1; 32]],
        });
        let starts = round(&mut scheduler, &states, 10_000);
        assert_eq!(starts, vec![301], "pending script leads nothing");
        assert!(scheduler
            .in_flight
            .iter()
            .all(|f| f.request.identity == states[1].identity));
    }
    #[test]
    fn max_outstanding_still_caps_groups() {
        let mut scheduler = ScanScheduler::default();
        let states: Vec<_> = (0..40u8).map(|n| state(n, n as u64 * 2 * BATCH)).collect();
        let starts = round(&mut scheduler, &states, 100 * BATCH);
        assert_eq!(starts.len(), MAX_OUTSTANDING);
        assert!(scheduler.select(&states, 100 * BATCH, 1).is_none());
    }
    #[test]
    fn pending_history_cannot_block_new_live_tip_and_stale_reply_is_rejected() {
        let mut scheduler = ScanScheduler::default();
        let mut states = vec![state(1, 10), state(2, 100)];
        states[0].pending = Some(crate::storage::scan::ScanRange {
            id: [1; 16],
            start: 11,
            end: 20,
            anchor: [9; 32],
            matches: vec![[1; 32]],
        });
        let request = scheduler.select(&states, 101, 0).unwrap();
        scheduler.sent(&request, PeerIndex::new(3), 0);
        assert!(!scheduler.accepts(&request, PeerIndex::new(4), 101, &states));
        assert!(!scheduler.accepts(&request, PeerIndex::new(3), 102, &states));
        assert!(scheduler.accepts(&request, PeerIndex::new(3), 101, &states));
        states[1].identity.registration = vec![5; 24];
        assert!(!scheduler.accepts(&request, PeerIndex::new(3), 101, &states));
        states[1].identity = request.identity.clone();
        states[1].epoch = [8; 16];
        assert!(!scheduler.accepts(&request, PeerIndex::new(3), 101, &states));
        scheduler.completed(&request);
        states[1].settled = 101;
        assert_eq!(scheduler.select(&states, 102, 1).unwrap().start, 102);
    }
}
