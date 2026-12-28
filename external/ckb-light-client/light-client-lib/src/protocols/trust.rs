//! How far each peer is trusted below the last checkpoint. Peers are ordered by
//! distrust, kept per network address so it outlives a reconnect. What a
//! rejected window was built from is kept until the window verifies, which
//! shows who was wrong. Everything here is bounded and held in memory only.
use crate::types::{Duration, Instant};
use ckb_network::PeerIndex;
use ckb_types::packed;
use std::{
    collections::{HashMap, HashSet, VecDeque},
    sync::Arc,
};

const MAX_ADDRESSES: usize = 256;
/// Each claim holds at most one window of hashes (about 64 KB).
const MAX_CLAIMS: usize = 8;
const MAX_FAILURES: usize = 32;
/// How long distrust from a failure that did not show who was at fault lasts.
const DOUBT_TIME: Duration = Duration::from_secs(5 * 60);

struct Record {
    /// Failures this address was shown to be at fault for.
    proven: u32,
    /// Failures it was only involved in, the latest at `since`.
    doubt: u32,
    since: Instant,
}

impl Record {
    fn doubt(&self) -> u32 {
        if self.since.elapsed() < DOUBT_TIME {
            self.doubt
        } else {
            0
        }
    }
}

/// A peer and the address it had when it gave something, so what is learnt
/// about it later still follows it across a reconnect.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct Source {
    pub peer: PeerIndex,
    key: Arc<str>,
}

/// Filter hashes a peer gave for blocks `from..` of a window.
struct Claim {
    window: u32,
    source: Source,
    from: u64,
    hashes: Vec<packed::Byte32>,
}

/// A filter that did not produce the hash expected of it.
pub(crate) struct Failure {
    pub window: u32,
    pub source: Source,
    pub block: u64,
    pub parent: packed::Byte32,
    pub expected: packed::Byte32,
}

#[derive(Default)]
pub(crate) struct Trust {
    addresses: HashMap<PeerIndex, Arc<str>>,
    /// Least recently distrusted first.
    counts: VecDeque<(Arc<str>, Record)>,
    claims: VecDeque<Claim>,
    failures: VecDeque<Failure>,
}

impl Trust {
    pub fn connected(&mut self, peer: PeerIndex, address: String) {
        self.addresses.insert(peer, address.into());
    }

    pub fn disconnected(&mut self, peer: PeerIndex) {
        self.addresses.remove(&peer);
    }

    fn key(&self, peer: PeerIndex) -> Arc<str> {
        self.addresses
            .get(&peer)
            .cloned()
            .unwrap_or_else(|| format!("session {peer}").into())
    }

    /// Take this while `peer` is connected, when accepting something from it.
    pub fn source(&self, peer: PeerIndex) -> Source {
        Source {
            peer,
            key: self.key(peer),
        }
    }

    pub fn count(&self, peer: PeerIndex) -> u32 {
        let key = self.key(peer);
        self.counts
            .iter()
            .find(|(k, _)| *k == key)
            .map_or(0, |(_, r)| r.proven.saturating_add(r.doubt()))
    }

    pub fn distrust(&mut self, peer: PeerIndex) {
        self.distrust_all([self.source(peer)]);
    }

    /// Count one failure, for a while, against each address involved in it.
    /// Nothing shows which of them was at fault.
    pub fn distrust_all(&mut self, sources: impl IntoIterator<Item = Source>) {
        let keys: HashSet<_> = sources.into_iter().map(|source| source.key).collect();
        keys.into_iter().for_each(|key| self.record(key, false));
    }

    /// Count a failure for good against an address shown to be at fault.
    pub fn proven(&mut self, source: Source) {
        self.record(source.key, true);
    }

    fn record(&mut self, key: Arc<str>, proven: bool) {
        let mut record = self
            .counts
            .iter()
            .position(|(k, _)| *k == key)
            .and_then(|at| self.counts.remove(at))
            .map_or(
                Record {
                    proven: 0,
                    doubt: 0,
                    since: Instant::now(),
                },
                |(_, record)| record,
            );
        if proven {
            record.proven = record.proven.saturating_add(1);
        } else {
            record.doubt = record.doubt().saturating_add(1);
            record.since = Instant::now();
        }
        self.counts.push_back((key, record));
        while self.counts.len() > MAX_ADDRESSES {
            self.counts.pop_front();
        }
    }

    #[cfg(test)]
    pub fn age(&mut self) {
        for (_, record) in &mut self.counts {
            record.since = record.since.checked_sub(DOUBT_TIME).expect("uptime");
        }
    }

    pub fn claim(&mut self, window: u32, source: Source, from: u64, hashes: &[packed::Byte32]) {
        self.claims.push_back(Claim {
            window,
            source,
            from,
            hashes: hashes.to_vec(),
        });
        while self.claims.len() > MAX_CLAIMS {
            self.claims.pop_front();
        }
    }

    pub fn failed(&mut self, failure: Failure) {
        self.failures.push_back(failure);
        while self.failures.len() > MAX_FAILURES {
            self.failures.pop_front();
        }
    }

    /// Window `window`, starting after block `checkpoint`, has verified:
    /// `truth[i]` is the hash of block `checkpoint + 1 + i`, proved from block
    /// `proven` on. `involved` contributed to it; those not found wrong, then
    /// or before, are no longer in doubt. Returns the peers whose hashes, and whose filters, are now
    /// known to have been wrong.
    pub fn verified(
        &mut self,
        window: u32,
        checkpoint: u64,
        parent: &packed::Byte32,
        truth: &[packed::Byte32],
        proven: u64,
        involved: Vec<Source>,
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
        let mut right: HashSet<_> = involved.into_iter().map(|s| s.key).collect();
        let mut suppliers = HashSet::new();
        for claim in self.claims.iter().filter(|c| c.window == window) {
            let wrong = claim
                .hashes
                .iter()
                .zip(claim.from..)
                .any(|(hash, block)| at(block).is_some_and(|truth| truth != hash));
            if wrong {
                suppliers.insert(claim.source.peer);
                keys.insert(claim.source.key.clone());
            } else {
                right.insert(claim.source.key.clone());
            }
        }
        let mut senders = HashSet::new();
        for f in self.failures.iter().filter(|f| f.window == window) {
            // Only a filter measured against proved values convicts its sender.
            let wrong = at(f.block.saturating_sub(1)) == Some(&f.parent)
                && at(f.block) == Some(&f.expected);
            if wrong {
                senders.insert(f.source.peer);
                keys.insert(f.source.key.clone());
            } else {
                right.insert(f.source.key.clone());
            }
        }
        self.claims.retain(|c| c.window != window);
        self.failures.retain(|f| f.window != window);
        for (key, record) in &mut self.counts {
            if right.contains(key) && !keys.contains(key) {
                record.doubt = 0;
            }
        }
        keys.into_iter().for_each(|key| self.record(key, true));
        (suppliers, senders)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn what_was_given_follows_the_address_after_a_disconnect() {
        let mut trust = Trust::default();
        trust.connected(PeerIndex::new(1), "a".to_owned());
        let source = trust.source(PeerIndex::new(1));
        trust.disconnected(PeerIndex::new(1));
        trust.distrust_all([source]);
        trust.connected(PeerIndex::new(2), "a".to_owned());
        assert_eq!(trust.count(PeerIndex::new(2)), 1);
    }

    #[test]
    fn doubt_passes_and_proof_stays() {
        let mut trust = Trust::default();
        let peer = PeerIndex::new(1);
        trust.distrust(peer);
        trust.proven(trust.source(peer));
        assert_eq!(trust.count(peer), 2);
        trust.age();
        assert_eq!(trust.count(peer), 1);
    }

    #[test]
    fn records_and_addresses_are_bounded() {
        let mut trust = Trust::default();
        for n in 0..MAX_ADDRESSES + 10 {
            trust.distrust(PeerIndex::new(n));
            let source = trust.source(PeerIndex::new(n));
            trust.claim(0, source, 1, &[packed::Byte32::default()]);
        }
        assert_eq!(trust.counts.len(), MAX_ADDRESSES);
        assert_eq!(trust.claims.len(), MAX_CLAIMS);
        assert_eq!(trust.count(PeerIndex::new(0)), 0);
        assert_eq!(trust.count(PeerIndex::new(MAX_ADDRESSES)), 1);
    }
}
