//! Request bookkeeping, and the partly received window of a store without
//! per-script scan states.
use crate::types::{Duration, Instant};
use crate::utils::scans::Match;
use ckb_network::PeerIndex;
use ckb_types::packed;
use std::collections::HashMap;
/// Filters of one checkpoint window received so far. Held in memory only:
/// nothing is saved until the chain of filter hashes reaches the window end.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct WindowProgress {
    /// First block not yet saved.
    pub base: u64,
    /// First block not yet received.
    pub next: u64,
    /// Filter hash computed for block `next - 1`.
    pub hash: packed::Byte32,
    pub matches: Vec<Match>,
    /// Digest of the hash list the latest part was checked against, or `None`
    /// once parts were checked against different lists.
    pub list: Option<[u8; 32]>,
}
const MAX_REQUESTS: usize = 64;

/// Requests awaiting a reply, as `(peer, start number)`, each with the time it
/// was sent until it is overdue. An overdue request can still be answered.
#[derive(Default)]
pub(crate) struct Requests(HashMap<(PeerIndex, u64), Option<Instant>>);
impl Requests {
    /// Asking again does not move the deadline of a request still in time.
    pub fn insert(&mut self, key: (PeerIndex, u64)) {
        if self.0.len() >= MAX_REQUESTS && !self.0.contains_key(&key) {
            // Overdue first, then the oldest.
            let oldest = self.0.iter().min_by_key(|(_, sent)| **sent);
            if let Some(oldest) = oldest.map(|(key, _)| *key) {
                self.0.remove(&oldest);
            }
        }
        self.0
            .entry(key)
            .or_default()
            .get_or_insert_with(Instant::now);
    }
    /// Whether `key` was asked and is still within its deadline.
    pub fn in_time(&self, key: &(PeerIndex, u64)) -> bool {
        matches!(self.0.get(key), Some(Some(_)))
    }
    pub fn remove(&mut self, key: &(PeerIndex, u64)) -> bool {
        self.0.remove(key).is_some()
    }
    pub fn forget_peer(&mut self, peer: PeerIndex) {
        self.0.retain(|(asked, _), _| *asked != peer);
    }
    /// The work from `start` is done, whoever else was asked for it.
    pub fn forget_start(&mut self, start: u64) {
        self.0.retain(|(_, asked), _| *asked != start);
    }
    /// The peers whose requests just became overdue.
    pub fn overdue(&mut self, timeout: Duration) -> Vec<PeerIndex> {
        let mut peers = Vec::new();
        for ((peer, _), sent) in &mut self.0 {
            if sent.is_some_and(|at| at.elapsed() > timeout) {
                *sent = None;
                peers.push(*peer);
            }
        }
        peers
    }
    /// Let every request reach its deadline, without a clock.
    #[cfg(test)]
    pub fn age(&mut self, timeout: Duration) {
        for sent in self.0.values_mut().flatten() {
            *sent = sent.checked_sub(timeout * 2).expect("uptime");
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn requests_are_bounded_and_overdue_once() {
        let mut requests = Requests::default();
        for n in 0..MAX_REQUESTS + 10 {
            requests.insert((PeerIndex::new(n), 1));
        }
        assert_eq!(requests.0.len(), MAX_REQUESTS);
        requests.age(Duration::from_secs(60));
        assert_eq!(
            requests.overdue(Duration::from_secs(60)).len(),
            MAX_REQUESTS
        );
        assert!(requests.overdue(Duration::from_secs(60)).is_empty());
        requests.forget_start(1);
        assert!(requests.0.is_empty());
    }
}
