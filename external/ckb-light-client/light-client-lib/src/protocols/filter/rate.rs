//! One log line every ten seconds while the scan is working, to measure it
//! from the platform log. Fixed prefix `scan-rate:`.
use super::prefetch::{ScanLimits, Stats};
use ckb_network::PeerIndex;
use std::collections::BTreeMap;

const INTERVAL_MS: u64 = 10_000;

/// The scan as it is now.
pub(super) struct Sample {
    /// Lowest block any script is saved through.
    pub lowest: u64,
    pub interval: u64,
    pub stats: Stats,
    pub in_flight: usize,
    pub in_memory: usize,
    /// Window and tail requests awaiting a reply, per peer.
    pub requests: BTreeMap<PeerIndex, usize>,
    pub limits: ScanLimits,
}

#[derive(Default)]
pub(super) struct ScanRate {
    /// When the current interval started, and what was counted then.
    since: Option<(u64, u64, Stats)>,
    bytes: u64,
}

impl ScanRate {
    pub fn received(&mut self, bytes: usize) {
        self.bytes += bytes as u64;
    }

    pub fn due(&self, now: u64) -> bool {
        self.since
            .is_none_or(|(at, ..)| now.saturating_sub(at) >= INTERVAL_MS)
    }

    /// The line for the interval ending now, or nothing when it saw no work.
    pub fn sample(&mut self, now: u64, sample: Sample) -> Option<String> {
        let previous = self.since.replace((now, sample.lowest, sample.stats));
        let bytes = std::mem::take(&mut self.bytes);
        let (at, lowest, stats) = previous?;
        let gained = sample.lowest.saturating_sub(lowest);
        let verified = sample.stats.verified - stats.verified;
        if gained == 0 && bytes == 0 && sample.requests.is_empty() {
            return None;
        }
        let millis = now.saturating_sub(at).max(1);
        let requests: Vec<String> = sample
            .requests
            .iter()
            .map(|(peer, n)| format!("{}:{n}", peer.value()))
            .collect();
        let limits = sample.limits;
        Some(format!(
            "scan-rate: lowest={} gained={gained} blocks/s={} window-blocks/s={} \
             verified={verified} discarded={} timeouts={} in-flight={} in-memory={} \
             requests=[{}] rx-bytes={bytes} limits={}/{}/{}/{}/{}",
            sample.lowest,
            gained * 1000 / millis,
            verified * sample.interval * 1000 / millis,
            sample.stats.discarded - stats.discarded,
            sample.stats.timeouts - stats.timeouts,
            sample.in_flight,
            sample.in_memory,
            requests.join(","),
            limits.windows_in_flight,
            limits.windows_per_peer,
            limits.jobs_in_memory,
            limits.lookahead,
            limits.requests_per_job,
        ))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample(lowest: u64, verified: u64, requests: &[(usize, usize)]) -> Sample {
        Sample {
            lowest,
            interval: 2000,
            stats: Stats {
                verified,
                ..Default::default()
            },
            in_flight: 6,
            in_memory: 8,
            requests: requests
                .iter()
                .map(|(peer, n)| (PeerIndex::new(*peer), *n))
                .collect(),
            limits: Default::default(),
        }
    }

    #[test]
    fn one_line_per_interval_of_work() {
        let mut rate = ScanRate::default();
        assert!(rate.due(0));
        assert_eq!(rate.sample(0, sample(1_000, 0, &[])), None);
        assert!(!rate.due(9_999));
        rate.received(300);
        assert!(rate.due(10_000));
        assert_eq!(
            rate.sample(10_000, sample(61_000, 30, &[(3, 4), (7, 2)]))
                .unwrap(),
            "scan-rate: lowest=61000 gained=60000 blocks/s=6000 window-blocks/s=6000 \
             verified=30 discarded=0 timeouts=0 in-flight=6 in-memory=8 \
             requests=[3:4,7:2] rx-bytes=300 limits=6/2/8/8/8"
        );
        assert_eq!(rate.sample(20_000, sample(61_000, 30, &[])), None);
    }
}
