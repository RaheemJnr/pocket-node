//! How far each peer is trusted below the last checkpoint. Peers are ordered by
//! distrust, kept per network address so it outlives a reconnect. What a
//! rejected window was built from is kept until the window verifies, which
//! shows who was wrong. Everything here is bounded and held in memory only.
use ckb_network::PeerIndex;
use ckb_types::packed;
use std::collections::{HashMap, HashSet, VecDeque};

const MAX_ADDRESSES: usize = 256;
/// Each claim holds at most one window of hashes (about 64 KB).
const MAX_CLAIMS: usize = 8;
const MAX_FAILURES: usize = 32;

/// Filter hashes a peer gave for blocks `from..` of a window.
struct Claim {
    window: u32,
    peer: PeerIndex,
    key: String,
    from: u64,
    hashes: Vec<packed::Byte32>,
}

/// A filter that did not produce the hash expected of it.
pub(crate) struct Failure {
    pub window: u32,
    pub peer: PeerIndex,
    pub block: u64,
    pub parent: packed::Byte32,
    pub expected: packed::Byte32,
}

#[derive(Default)]
pub(crate) struct Trust {
    addresses: HashMap<PeerIndex, String>,
    /// Least recently distrusted first.
    counts: VecDeque<(String, u32)>,
    claims: VecDeque<Claim>,
    failures: VecDeque<(String, Failure)>,
}

impl Trust {
    pub fn connected(&mut self, peer: PeerIndex, address: String) {
        self.addresses.insert(peer, address);
    }

    pub fn disconnected(&mut self, peer: PeerIndex) {
        self.addresses.remove(&peer);
    }

    fn key(&self, peer: PeerIndex) -> String {
        self.addresses
            .get(&peer)
            .cloned()
            .unwrap_or_else(|| format!("session {peer}"))
    }

    pub fn count(&self, peer: PeerIndex) -> u32 {
        let key = self.key(peer);
        self.counts
            .iter()
            .find(|(k, _)| *k == key)
            .map_or(0, |(_, count)| *count)
    }

    pub fn distrust(&mut self, peer: PeerIndex) {
        self.distrust_all([peer]);
    }

    /// Count one failure once against each address involved in it.
    pub fn distrust_all(&mut self, peers: impl IntoIterator<Item = PeerIndex>) {
        let keys: HashSet<_> = peers.into_iter().map(|peer| self.key(peer)).collect();
        keys.into_iter().for_each(|key| self.distrust_key(key));
    }

    fn distrust_key(&mut self, key: String) {
        let count = self
            .counts
            .iter()
            .position(|(k, _)| *k == key)
            .and_then(|at| self.counts.remove(at))
            .map_or(0, |(_, count)| count);
        self.counts.push_back((key, count.saturating_add(1)));
        while self.counts.len() > MAX_ADDRESSES {
            self.counts.pop_front();
        }
    }

    pub fn claim(&mut self, window: u32, peer: PeerIndex, from: u64, hashes: &[packed::Byte32]) {
        let key = self.key(peer);
        self.claims.push_back(Claim {
            window,
            peer,
            key,
            from,
            hashes: hashes.to_vec(),
        });
        while self.claims.len() > MAX_CLAIMS {
            self.claims.pop_front();
        }
    }

    pub fn failed(&mut self, failure: Failure) {
        let key = self.key(failure.peer);
        self.failures.push_back((key, failure));
        while self.failures.len() > MAX_FAILURES {
            self.failures.pop_front();
        }
    }

    /// Window `window`, starting after block `checkpoint`, has verified:
    /// `truth[i]` is the hash of block `checkpoint + 1 + i`, proved from block
    /// `proven` on. Returns the peers whose hashes, and whose filters, are now
    /// known to have been wrong.
    pub fn verified(
        &mut self,
        window: u32,
        checkpoint: u64,
        parent: &packed::Byte32,
        truth: &[packed::Byte32],
        proven: u64,
    ) -> (HashSet<PeerIndex>, HashSet<PeerIndex>) {
        let at = |block: u64| {
            if block < proven {
                None
            } else if block == checkpoint {
                Some(parent)
            } else {
                truth.get(block.checked_sub(checkpoint + 1)? as usize)
            }
        };
        let mut keys = HashSet::new();
        let mut suppliers = HashSet::new();
        for claim in self.claims.iter().filter(|c| c.window == window) {
            let wrong = claim
                .hashes
                .iter()
                .zip(claim.from..)
                .any(|(hash, block)| at(block).is_some_and(|truth| truth != hash));
            if wrong && suppliers.insert(claim.peer) {
                keys.insert(claim.key.clone());
            }
        }
        let mut senders = HashSet::new();
        for (key, f) in self.failures.iter().filter(|(_, f)| f.window == window) {
            // Only a filter measured against proved values convicts its sender.
            let wrong = at(f.block.saturating_sub(1)) == Some(&f.parent)
                && at(f.block) == Some(&f.expected);
            if wrong && senders.insert(f.peer) {
                keys.insert(key.clone());
            }
        }
        self.claims.retain(|c| c.window != window);
        self.failures.retain(|(_, f)| f.window != window);
        keys.into_iter().for_each(|key| self.distrust_key(key));
        (suppliers, senders)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn records_and_addresses_are_bounded() {
        let mut trust = Trust::default();
        for n in 0..MAX_ADDRESSES + 10 {
            trust.distrust(PeerIndex::new(n));
            trust.claim(0, PeerIndex::new(n), 1, &[packed::Byte32::default()]);
        }
        assert_eq!(trust.counts.len(), MAX_ADDRESSES);
        assert_eq!(trust.claims.len(), MAX_CLAIMS);
        assert_eq!(trust.count(PeerIndex::new(0)), 0);
        assert_eq!(trust.count(PeerIndex::new(MAX_ADDRESSES)), 1);
    }
}
