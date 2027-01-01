//! Bounded checkpoint windows, bound to both canonical epoch and checkpoint values.
use crate::storage::scan::ScanIdentity;
use crate::types::{Duration, Instant};
use crate::utils::scans::Match;
use ckb_network::PeerIndex;
use ckb_types::packed;
use std::{collections::HashMap, collections::VecDeque, sync::Arc};
#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct Window {
    pub epoch: [u8; 16],
    pub index: u32,
    pub parent: packed::Byte32,
    pub end: packed::Byte32,
    pub hashes: Vec<packed::Byte32>,
}
/// One script sharing a partly received window.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct Member {
    pub identity: ScanIdentity,
    /// The script's first unsettled block.
    pub start: u64,
    pub matches: Vec<Match>,
}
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
    /// Matches of a store without per-script scan states.
    pub matches: Vec<Match>,
    /// Scripts sharing the window, the one asking for it included, each with
    /// its own matches. Empty without per-script scan states.
    pub members: Vec<Member>,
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

#[derive(Default)]
pub(crate) struct FilterWindows {
    entries: VecDeque<Arc<Window>>,
}
impl FilterWindows {
    pub fn insert(
        &mut self,
        epoch: [u8; 16],
        index: u32,
        parent: packed::Byte32,
        end: packed::Byte32,
        hashes: Vec<packed::Byte32>,
        interval: usize,
    ) -> bool {
        if hashes.len() != interval || hashes.last() != Some(&end) {
            return false;
        }
        self.entries
            .retain(|entry| entry.epoch == epoch && entry.index != index);
        self.entries.push_back(Arc::new(Window {
            epoch,
            index,
            parent,
            end,
            hashes,
        }));
        while self.entries.len() > 8 {
            self.entries.pop_front();
        }
        true
    }
    pub fn remove(&mut self, index: u32) {
        self.entries.retain(|entry| entry.index != index);
    }
    pub fn get(
        &self,
        epoch: [u8; 16],
        index: u32,
        parent: &packed::Byte32,
        end: &packed::Byte32,
    ) -> Option<std::sync::Arc<Window>> {
        self.entries
            .iter()
            .find(|e| e.epoch == epoch && e.index == index && e.parent == *parent && e.end == *end)
            .map(Arc::clone)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use ckb_types::prelude::*;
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
    #[test]
    fn partial_windows_survive_more_than_32_registered_scopes() {
        let mut downloads = HashDownloads::default();
        let parent = packed::Byte32::new([1; 32]);
        let end = packed::Byte32::new([2; 32]);
        for index in 0..40 {
            downloads.remember(Window {
                epoch: [7; 16],
                index,
                parent: parent.clone(),
                end: end.clone(),
                hashes: vec![packed::Byte32::new([index as u8; 32])],
            });
        }
        assert_eq!(
            downloads.restore([7; 16], 0, &parent, &end, 0),
            vec![packed::Byte32::new([0; 32])]
        );
        downloads.retain([7; 16], &[(0, parent.clone(), end.clone())]);
        assert_eq!(downloads.entries.len(), 1);
        assert!(downloads.restore([7; 16], 0, &end, &parent, 0).is_empty());
        downloads.retain([8; 16], &[(0, parent, end)]);
        assert!(downloads.entries.is_empty());
    }
    #[test]
    fn windows_are_independent_and_stale_anchors_are_rejected() {
        let mut cache = FilterWindows::default();
        let a = packed::Byte32::from_slice(&[1; 32]).unwrap();
        let b = packed::Byte32::from_slice(&[2; 32]).unwrap();
        assert!(!cache.insert([7; 16], 0, a.clone(), b.clone(), vec![a.clone()], 2));
        assert!(!cache.insert(
            [7; 16],
            0,
            a.clone(),
            b.clone(),
            vec![a.clone(), a.clone()],
            2
        ));
        assert!(cache.insert(
            [7; 16],
            0,
            a.clone(),
            b.clone(),
            vec![a.clone(), b.clone()],
            2
        ));
        assert!(cache.insert(
            [7; 16],
            1,
            b.clone(),
            a.clone(),
            vec![b.clone(), a.clone()],
            2
        ));
        let first = cache.get([7; 16], 0, &a, &b).unwrap();
        let second = cache.get([7; 16], 0, &a, &b).unwrap();
        assert!(std::sync::Arc::ptr_eq(&first, &second));
        assert!(cache.get([7; 16], 1, &b, &a).is_some());
        assert!(cache.get([8; 16], 0, &a, &b).is_none());
        assert!(cache.get([7; 16], 0, &a, &a).is_none());
        for index in 2..20 {
            cache.insert(
                [7; 16],
                index,
                a.clone(),
                b.clone(),
                vec![a.clone(), b.clone()],
                2,
            );
        }
        assert!(cache.get([7; 16], 0, &a, &b).is_none());
        assert_eq!(cache.entries.len(), 8);
    }
}

/// Incomplete windows survive a turn switch, with the same epoch/anchor binding
/// as completed windows. Retention is bounded by the currently registered
/// checkpoint windows, so rotating many scopes never discards unfinished work.
#[derive(Default)]
pub(crate) struct HashDownloads {
    entries: VecDeque<Window>,
    progress: Option<(u32, usize, u64)>,
}
impl HashDownloads {
    pub fn remember(&mut self, window: Window) {
        self.entries
            .retain(|w| w.epoch == window.epoch && w.index != window.index);
        self.entries.push_back(window);
    }

    pub fn forget(&mut self, index: u32) {
        self.entries.retain(|window| window.index != index);
    }

    pub fn retain(&mut self, epoch: [u8; 16], needed: &[(u32, packed::Byte32, packed::Byte32)]) {
        self.entries.retain(|window| {
            window.epoch == epoch
                && needed.iter().any(|(index, parent, end)| {
                    window.index == *index && window.parent == *parent && window.end == *end
                })
        });
    }

    pub fn next(&mut self, active: u32, length: usize, missing: &[u32], now: u64) -> Option<u32> {
        let since = match self.progress {
            Some((index, len, since)) if index == active && len == length => since,
            _ => {
                self.progress = Some((active, length, now));
                now
            }
        };
        if missing.contains(&active) && now.saturating_sub(since) < 15_000 {
            return None;
        }
        let next = missing
            .iter()
            .copied()
            .filter(|index| *index > active)
            .min()
            .or_else(|| missing.iter().copied().min())?;
        (next != active).then_some(next)
    }

    pub fn restore(
        &mut self,
        epoch: [u8; 16],
        index: u32,
        parent: &packed::Byte32,
        end: &packed::Byte32,
        now: u64,
    ) -> Vec<packed::Byte32> {
        let hashes = self
            .entries
            .iter()
            .find(|w| w.epoch == epoch && w.index == index && w.parent == *parent && w.end == *end)
            .map(|w| w.hashes.clone())
            .unwrap_or_default();
        self.progress = Some((index, hashes.len(), now));
        hashes
    }
}
