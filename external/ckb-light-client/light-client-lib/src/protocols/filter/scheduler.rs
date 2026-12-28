//! Bounded fair selection of independently settled script scans.
use super::windows::WindowProgress;
use crate::storage::scan::{ScanIdentity, ScanState};
use ckb_network::PeerIndex;
use std::collections::VecDeque;

const REQUEST_TIMEOUT_MS: u64 = 15_000;
const MAX_OUTSTANDING: usize = 32;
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
    pub fn select(&mut self, states: &[ScanState], tip: u64, now_ms: u64) -> Option<ScanRequest> {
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
        for _ in 0..self.queue.len() {
            let id = self.queue.pop_front()?;
            self.queue.push_back(id.clone());
            let Some(state) = states.iter().find(|s| s.identity == id) else {
                continue;
            };
            if state.pending.is_some()
                || state.settled >= tip
                || self.in_flight.iter().any(|f| {
                    f.request.identity == id
                        && now_ms.saturating_sub(f.sent_ms) < REQUEST_TIMEOUT_MS
                })
            {
                continue;
            }
            let Some(base) = state.settled.checked_add(1) else {
                continue;
            };
            let start = self
                .partial
                .iter()
                .find(|(partial, ..)| *partial == id)
                .map_or(base, |(.., progress)| progress.next);
            return Some(ScanRequest {
                identity: id,
                epoch: state.epoch,
                base,
                start,
                window: None,
            });
        }
        None
    }
    fn current(request: &ScanRequest, state: &ScanState) -> bool {
        request.identity == state.identity
            && request.epoch == state.epoch
            && state.pending.is_none()
            && state.settled.checked_add(1) == Some(request.base)
    }
    pub fn choose_peer(&self, request: &ScanRequest, eligible: &[PeerIndex]) -> Option<PeerIndex> {
        let previous = self
            .in_flight
            .iter()
            .rev()
            .find(|f| f.request.identity == request.identity)
            .map(|f| f.peer);
        eligible
            .iter()
            .copied()
            .find(|peer| Some(*peer) != previous)
            .or_else(|| eligible.first().copied())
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
        assert_eq!(scheduler.choose_peer(&request, &[best, other]), Some(best));
        scheduler.sent(&request, best, 0);
        let retry = scheduler.select(&states, 100, REQUEST_TIMEOUT_MS).unwrap();
        assert_eq!(scheduler.choose_peer(&retry, &[best, other]), Some(other));
        assert_eq!(scheduler.choose_peer(&retry, &[best]), Some(best));
        scheduler.sent(&retry, other, REQUEST_TIMEOUT_MS);
        let again = scheduler
            .select(&states, 100, REQUEST_TIMEOUT_MS * 2)
            .unwrap();
        assert_eq!(scheduler.choose_peer(&again, &[best, other]), Some(best));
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
            scheduler
                .binding(PeerIndex::new(3), 11, &states)
                .is_some(),
            "a late reply still binds"
        );
    }
    #[test]
    fn newest_first_then_round_robin_despite_timeout() {
        let mut scheduler = ScanScheduler::default();
        let states = vec![state(1, 10), state(2, 100)];
        let live = scheduler.select(&states, 101, 0).unwrap();
        assert_eq!(live.identity, states[1].identity);
        scheduler.sent(&live, PeerIndex::new(3), 0);
        let history = scheduler.select(&states, 101, 1).unwrap();
        assert_eq!(history.identity, states[0].identity);
        scheduler.sent(&history, PeerIndex::new(3), 1);
        assert!(scheduler.select(&states, 101, 2).is_none());
        assert_eq!(
            scheduler.select(&states, 101, 15000).unwrap().identity,
            live.identity
        );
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
