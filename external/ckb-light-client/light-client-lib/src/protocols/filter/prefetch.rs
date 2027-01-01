//! Checkpoint windows at or below the last stored checkpoint ("the line").
//!
//! A window is the blocks `k * interval + 1 ..= (k + 1) * interval`. Its
//! filter hashes must chain from checkpoint `k` to checkpoint `k + 1`, so one
//! window downloaded whole can be verified on its own, without a hash list.
//! One peer serves one window, both halves at once. Nothing a window held is
//! read until it verified; then it is handed over to be saved, per script, in
//! block order. Everything here is held in memory only, and nothing here does
//! network or storage work.
use crate::protocols::trust::Source;
use crate::storage::scan::{ScanIdentity, ScanState};
use crate::utils::scans::{repeated, Match};
use ckb_network::PeerIndex;
use ckb_types::{packed, prelude::*};
use log::warn;
use std::collections::{BTreeMap, HashMap, HashSet};

/// How long a part is first waited for.
const PART_TIMEOUT_MS: u64 = 6_000;
/// The longest a part is waited for, however often its window was retried.
const MAX_TIMEOUT_MS: u64 = 30_000;
/// A peer that let a part time out gets no new window for this long, as long
/// as another peer can take it.
const COOL_DOWN_MS: u64 = 30_000;
/// Windows a script waiting on its proofs has fetched ahead.
const PENDING_LOOKAHEAD: u32 = 2;
/// How long a sent request is remembered, so that its late reply can be taken.
const LATE_REPLY_MS: u64 = MAX_TIMEOUT_MS * 4;
/// Most requests remembered, whatever was sent.
const MAX_REMEMBERED: usize = 256;
/// How long a peer whose copy of a window did not verify is not asked for it.
const EXCLUDE_MS: u64 = 10 * 60_000;
/// Most doublings of the part timeout carried over to other windows.
const MAX_STRETCH: u32 = 3;

/// How much is fetched at once. The defaults are the normal profile; the
/// upper bounds hold whatever a caller asks.
///
/// Memory: a window request is answered by at most about 1.8 MB. A request
/// counts as on the wire from when it is sent until its reply arrives, its
/// peer disconnects or 30 seconds pass, also after its window was given up or
/// rebuilt. No request is sent past `2 * windows_per_peer + 2` on the wire for
/// one peer, or `2 * windows_in_flight + 8` for all peers: 20 replies (about
/// 36 MB) by default and 40 (about 72 MB) at the upper bounds. A reply later
/// than 30 seconds can come on top of that. The tail above the line has its
/// own limit of 32 requests. Typical testnet replies are near 100 KB. A window
/// held in memory keeps 64 KB of data hashes, its script list and its matches,
/// so 40 of them stay within a few MB.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ScanLimits {
    /// Windows being downloaded.
    pub windows_in_flight: u32,
    /// Windows asked of one peer.
    pub windows_per_peer: u32,
    /// Windows downloading or verified and not yet saved.
    pub jobs_in_memory: u32,
    /// Windows fetched ahead of one group of scripts.
    pub lookahead: u32,
    /// Requests for one window before it moves to another peer.
    pub requests_per_job: u32,
}

impl Default for ScanLimits {
    fn default() -> Self {
        Self {
            windows_in_flight: 6,
            windows_per_peer: 2,
            jobs_in_memory: 8,
            lookahead: 8,
            requests_per_job: 8,
        }
    }
}

impl ScanLimits {
    /// Most requests on the wire for one peer.
    fn wire_per_peer(&self) -> usize {
        2 * self.windows_per_peer.max(1) as usize + 2
    }
    /// Most requests on the wire for all peers.
    fn wire_total(&self) -> usize {
        2 * self.windows_in_flight.max(1) as usize + 8
    }
}

pub(crate) type SharedScanLimits = std::sync::Arc<std::sync::RwLock<ScanLimits>>;

impl ScanLimits {
    pub const MIN: Self = Self {
        windows_in_flight: 1,
        windows_per_peer: 1,
        jobs_in_memory: 1,
        lookahead: 1,
        requests_per_job: 4,
    };
    pub const MAX: Self = Self {
        windows_in_flight: 16,
        windows_per_peer: 6,
        jobs_in_memory: 40,
        lookahead: 40,
        requests_per_job: 16,
    };

    /// The limits asked for: zero keeps a value's default, anything else is
    /// held within [`Self::MIN`] and [`Self::MAX`].
    pub fn from_requested(
        windows_in_flight: u32,
        windows_per_peer: u32,
        jobs_in_memory: u32,
        lookahead: u32,
        requests_per_job: u32,
    ) -> Self {
        let held = |asked: u32, field: fn(&Self) -> u32| match asked {
            0 => field(&Self::default()),
            asked => asked.clamp(field(&Self::MIN), field(&Self::MAX)),
        };
        Self {
            windows_in_flight: held(windows_in_flight, |l| l.windows_in_flight),
            windows_per_peer: held(windows_per_peer, |l| l.windows_per_peer),
            jobs_in_memory: held(jobs_in_memory, |l| l.jobs_in_memory),
            lookahead: held(lookahead, |l| l.lookahead),
            requests_per_job: held(requests_per_job, |l| l.requests_per_job),
        }
    }
}

/// A proved peer a window can be asked of.
#[derive(Clone, Copy, Debug)]
pub(crate) struct Peer {
    pub id: PeerIndex,
    /// Its proved tip.
    pub tip: u64,
    pub distrust: u32,
}

/// What one planning pass looks at.
pub(crate) struct View<'a> {
    pub states: &'a [ScanState],
    /// Number of whole windows below the line.
    pub windows: u32,
    pub interval: u64,
    pub peers: &'a [Peer],
    pub limits: ScanLimits,
}

/// One script a window is matched against, with what matched so far.
#[derive(Clone, Debug)]
pub(crate) struct Member {
    pub identity: ScanIdentity,
    pub script_hash: packed::Byte32,
    matches: Vec<Match>,
}

/// One half of a window.
#[derive(Debug)]
struct Part {
    first: u64,
    end: u64,
    /// Data hash of each filter received, from `first` on.
    data: Vec<[u8; 32]>,
    /// When the outstanding request, for `next()`, was sent.
    sent: Option<u64>,
}

impl Part {
    fn next(&self) -> u64 {
        self.first + self.data.len() as u64
    }
    fn complete(&self) -> bool {
        self.next() > self.end
    }
}

/// A request that was sent and has not been answered.
#[derive(Clone, Copy, Debug)]
struct Sent {
    peer: PeerIndex,
    start: u64,
    at: u64,
}

impl Sent {
    fn on_wire(&self, now: u64) -> bool {
        now.saturating_sub(self.at) < MAX_TIMEOUT_MS
    }
}

#[derive(Debug)]
struct Job {
    /// Tells this window from a later one of the same index.
    serial: u64,
    epoch: [u8; 16],
    parent: packed::Byte32,
    end: packed::Byte32,
    members: Vec<Member>,
    parts: Vec<Part>,
    peer: Option<PeerIndex>,
    /// Peers whose late reply already took the window over, which each may do
    /// once.
    took_over: Vec<PeerIndex>,
    /// Peers asked only when no other can be.
    avoid: Vec<PeerIndex>,
    /// Peers whose copy of this window did not verify, each with the time it
    /// may be asked again.
    excluded: Vec<(PeerIndex, u64)>,
    /// When the window was last started over for a new script.
    rebuilt: Option<u64>,
    /// Nothing is requested before this.
    not_before: u64,
    /// Whether waiting only on excluded peers was logged.
    waiting_logged: bool,
    attempts: u32,
    requests: u32,
    /// The request limit in force when the window got its peer, so lowering
    /// it never takes a window off a peer mid-download.
    request_limit: u32,
    /// Block hash of the serving peer's proved tip.
    proved: packed::Byte32,
    verified: bool,
}

impl Job {
    fn empty(&self) -> bool {
        self.parts.iter().all(|p| p.data.is_empty())
    }

    fn clear_received(&mut self) {
        for part in &mut self.parts {
            if !part.data.is_empty() {
                part.data.clear();
                part.sent = None;
            }
        }
        for member in &mut self.members {
            member.matches.clear();
        }
    }

    fn excludes(&self, peer: PeerIndex) -> bool {
        self.excluded.iter().any(|(p, _)| *p == peer)
    }

    /// Give the window up on its peer. What that peer sent is dropped, so a
    /// window always comes whole from one peer.
    fn release(&mut self) {
        self.clear_received();
        for part in &mut self.parts {
            part.sent = None;
        }
        self.requests = 0;
        self.peer = None;
    }

    fn move_away(&mut self) {
        if let Some(peer) = self.peer {
            if !self.avoid.contains(&peer) {
                self.avoid.push(peer);
            }
        }
        self.release();
        self.attempts = self.attempts.saturating_add(1);
    }
}

/// What one reply to a window request did.
#[derive(Debug, PartialEq, Eq)]
pub(crate) enum Intake {
    /// Nothing waits for it.
    Stale,
    /// No filter at all: the window goes to another peer.
    Empty,
    Partial,
    Verified,
    /// The whole window is wrong. It is discarded and its peer not asked for
    /// it again.
    Failed(&'static str),
}

/// A received slice of filters: data hash of each, and for each member the
/// matched positions with their block hashes.
pub(crate) struct Slice {
    pub data: Vec<[u8; 32]>,
    pub matches: Vec<Vec<(usize, packed::Byte32)>>,
}

/// Who sent a reply, noted while it is connected.
pub(crate) struct Sender {
    pub source: Source,
    pub proved: packed::Byte32,
}

/// One script's share of a verified window: its next block and its matches
/// from that block on.
pub(crate) struct SettleItem {
    pub identity: ScanIdentity,
    pub start: u64,
    pub matches: Vec<Match>,
}

pub(crate) struct Settle {
    pub epoch: [u8; 16],
    /// The window this was read from, for [`WindowFetcher::remove`].
    pub serial: u64,
    /// Last block of the window.
    pub end: u64,
    pub proved: packed::Byte32,
    pub items: Vec<SettleItem>,
    /// Nothing else will need the window.
    pub done: bool,
}

#[derive(Default)]
pub(crate) struct Plan {
    /// `GetBlockFilters` to send, as `(peer, start number)`.
    pub requests: Vec<(PeerIndex, u64)>,
    /// Peers that let a part time out.
    pub silent: Vec<PeerIndex>,
}

#[derive(Clone, Copy, Debug, Default)]
pub(crate) struct Stats {
    pub verified: u64,
    pub discarded: u64,
    pub timeouts: u64,
}

#[derive(Default)]
pub(crate) struct WindowFetcher {
    jobs: BTreeMap<u32, Job>,
    /// Requests not yet answered, oldest first. This outlives the windows they
    /// were for.
    sent: Vec<Sent>,
    serial: u64,
    cooling: HashMap<PeerIndex, u64>,
    /// When each peer last answered a window request.
    heard: HashMap<PeerIndex, u64>,
    /// Doublings of the part timeout after recent timeouts, so a slow link is
    /// not asked again and again for every new window.
    stretch: u32,
    pub stats: Stats,
}

/// First block `state` still has to fetch.
fn next_fetch(state: &ScanState) -> u64 {
    state
        .pending
        .as_ref()
        .map_or(state.settled, |range| range.end)
        .saturating_add(1)
}

/// Whether the stored script can be read. One that cannot is left out, so it
/// does not hold up the windows of the others.
fn readable(state: &ScanState) -> bool {
    member(state).is_some()
}

fn member(state: &ScanState) -> Option<Member> {
    let suffix = &state.identity.suffix;
    let script = packed::Script::from_slice(suffix.get(..suffix.len().checked_sub(1)?)?).ok()?;
    Some(Member {
        identity: state.identity.clone(),
        script_hash: script.calc_script_hash(),
        matches: Vec::new(),
    })
}

fn timeout(attempts: u32, stretch: u32) -> u64 {
    let doublings = attempts.max(stretch).min(16);
    (PART_TIMEOUT_MS << doublings).min(MAX_TIMEOUT_MS)
}

/// Windows wanted, most wanted first: the lowest window of each group of
/// scripts before any group's second, groups furthest ahead first and those
/// waiting on proofs last. Also returns the next window of each group that can
/// advance.
fn wanted(view: &View) -> (Vec<u32>, HashSet<u32>) {
    let line = u64::from(view.windows) * view.interval;
    // First window of a group, and whether one of its scripts is idle.
    let mut fronts = BTreeMap::<u32, bool>::new();
    for state in view.states.iter().filter(|s| readable(s)) {
        let next = next_fetch(state);
        if next > line {
            continue;
        }
        let first = ((next - 1) / view.interval) as u32;
        *fronts.entry(first).or_default() |= state.pending.is_none();
    }
    let lookahead = view.limits.lookahead.max(1);
    let mut order: Vec<(u32, bool)> = fronts.into_iter().collect();
    order.sort_by_key(|(first, idle)| (!idle, std::cmp::Reverse(*first)));
    let heads = order.iter().filter(|f| f.1).map(|f| f.0).collect();
    let mut seen = HashSet::new();
    let mut wanted = Vec::new();
    for depth in 0..lookahead {
        for (first, idle) in &order {
            if !idle && depth >= PENDING_LOOKAHEAD {
                continue;
            }
            let index = first.saturating_add(depth);
            if index < view.windows && seen.insert(index) {
                wanted.push(index);
            }
        }
    }
    (wanted, heads)
}

impl WindowFetcher {
    pub fn plan(
        &mut self,
        view: &View,
        checkpoints: impl Fn(u32) -> Option<(packed::Byte32, packed::Byte32)>,
        now: u64,
    ) -> Plan {
        let mut plan = Plan::default();
        let interval = view.interval;
        let epoch = view.states.first().map(|s| s.epoch);
        // Work of another epoch or against other checkpoints is dropped
        // without blaming anyone.
        self.jobs.retain(|index, job| {
            Some(job.epoch) == epoch
                && *index < view.windows
                && checkpoints(*index).is_some_and(|(a, b)| a == job.parent && b == job.end)
        });
        self.cooling.retain(|_, until| *until > now);
        self.sent
            .retain(|s| now.saturating_sub(s.at) < LATE_REPLY_MS);
        for job in self.jobs.values_mut() {
            job.excluded.retain(|(_, until)| *until > now);
        }
        self.expire(now, &mut plan);
        // A window behind every script's next block is of no further use.
        let lowest = view
            .states
            .iter()
            .filter(|s| readable(s))
            .map(next_fetch)
            .min()
            .unwrap_or(u64::MAX);
        self.jobs
            .retain(|index, _| lowest <= (u64::from(*index) + 1) * interval);
        self.refresh_members(view, now);

        let (wanted, heads) = wanted(view);
        let capacity = view.limits.jobs_in_memory.max(1) as usize;
        for index in wanted.iter().copied().take(capacity) {
            if self.jobs.contains_key(&index) {
                continue;
            }
            // A group's next window takes the room of one fetched ahead. A
            // window being downloaded is never dropped for it.
            while self.jobs.len() >= capacity && heads.contains(&index) {
                let spare = self
                    .jobs
                    .iter()
                    .filter(|(i, j)| (j.verified || j.peer.is_none()) && !heads.contains(i))
                    .map(|(i, _)| *i)
                    .max_by_key(|i| {
                        wanted
                            .iter()
                            .position(|w| w == i)
                            .map_or(usize::MAX, |at| at)
                    });
                match spare {
                    Some(spare) => self.jobs.remove(&spare),
                    None => break,
                };
            }
            if self.jobs.len() >= capacity {
                continue;
            }
            let (Some((parent, end)), Some(epoch)) = (checkpoints(index), epoch) else {
                continue;
            };
            let first = u64::from(index) * interval + 1;
            let last = (u64::from(index) + 1) * interval;
            let middle = first + interval.div_ceil(2) - 1;
            let parts = [(first, middle), (middle + 1, last)]
                .into_iter()
                .filter(|(a, b)| a <= b)
                .map(|(first, end)| Part {
                    first,
                    end,
                    data: Vec::new(),
                    sent: None,
                })
                .collect();
            let members = view
                .states
                .iter()
                .filter(|s| next_fetch(s) <= last)
                .filter_map(member)
                .collect();
            self.serial += 1;
            self.jobs.insert(
                index,
                Job {
                    serial: self.serial,
                    epoch,
                    parent,
                    end,
                    members,
                    parts,
                    peer: None,
                    took_over: Vec::new(),
                    avoid: Vec::new(),
                    excluded: Vec::new(),
                    rebuilt: None,
                    not_before: 0,
                    waiting_logged: false,
                    attempts: 0,
                    requests: 0,
                    request_limit: 0,
                    proved: Default::default(),
                    verified: false,
                },
            );
        }
        self.assign(view, &wanted, now);
        self.send(view, now, &mut plan);
        plan
    }

    /// Move the windows whose peer stopped answering.
    fn expire(&mut self, now: u64, plan: &mut Plan) {
        let mut late = Vec::new();
        for (index, job) in &self.jobs {
            let Some(peer) = job.peer.filter(|_| !job.verified) else {
                continue;
            };
            let timeout = timeout(job.attempts, self.stretch);
            let heard = self.heard.get(&peer).copied().unwrap_or(0);
            // Other replies from the peer show it is still sending, which
            // delays the deadline, but not without end.
            let overdue = job.parts.iter().filter_map(|p| p.sent).any(|sent| {
                now.saturating_sub(sent.max(heard)) >= timeout
                    || now.saturating_sub(sent) >= timeout * 4
            });
            if overdue {
                late.push((*index, peer));
            }
        }
        for (index, peer) in late {
            if let Some(job) = self.jobs.get_mut(&index) {
                job.move_away();
                self.cooling.insert(peer, now + COOL_DOWN_MS);
                self.stats.timeouts += 1;
                self.stretch = (self.stretch + 1).min(MAX_STRETCH);
                if !plan.silent.contains(&peer) {
                    plan.silent.push(peer);
                }
            }
        }
    }

    /// A window being downloaded starts over when a script whose next block is
    /// inside it was not among those it is matched against. What it then has
    /// to ask for again is asked at once, but only once per part timeout.
    fn refresh_members(&mut self, view: &View, now: u64) {
        let interval = view.interval;
        let stretch = self.stretch;
        for (index, job) in &mut self.jobs {
            if job.verified {
                continue;
            }
            let first = u64::from(*index) * interval + 1;
            let last = first + interval - 1;
            let missing = view.states.iter().any(|s| {
                let next = next_fetch(s);
                next >= first
                    && next <= last
                    && readable(s)
                    && !job.members.iter().any(|m| m.identity == s.identity)
            });
            if missing {
                if !job.empty() {
                    let wait = timeout(job.attempts, stretch);
                    match job.rebuilt {
                        Some(at) if now < at + wait => job.not_before = at + wait,
                        _ => job.rebuilt = Some(now),
                    }
                }
                job.clear_received();
                job.members = view
                    .states
                    .iter()
                    .filter(|s| next_fetch(s) <= last)
                    .filter_map(member)
                    .collect();
            }
        }
    }

    fn assign(&mut self, view: &View, wanted: &[u32], now: u64) {
        let mut load = HashMap::<PeerIndex, u32>::new();
        let mut in_flight = 0;
        for job in self.jobs.values_mut() {
            if job.verified {
                continue;
            }
            if job
                .peer
                .is_some_and(|peer| !view.peers.iter().any(|p| p.id == peer))
            {
                job.release();
            }
            if let Some(peer) = job.peer {
                *load.entry(peer).or_default() += 1;
                in_flight += 1;
            }
        }
        let mut wire = HashMap::<PeerIndex, usize>::new();
        for sent in self.sent.iter().filter(|s| s.on_wire(now)) {
            *wire.entry(sent.peer).or_default() += 1;
        }
        let rest = self.jobs.keys().copied().filter(|i| !wanted.contains(i));
        let order: Vec<u32> = wanted.iter().copied().chain(rest).collect();
        for index in order {
            if in_flight >= view.limits.windows_in_flight.max(1) {
                break;
            }
            let last = (u64::from(index) + 1) * view.interval;
            let Some(job) = self.jobs.get_mut(&index) else {
                continue;
            };
            if job.verified || job.peer.is_some() {
                continue;
            }
            let mut pool: Vec<&Peer> = view.peers.iter().filter(|p| p.tip >= last).collect();
            let reaching = pool.len();
            pool.retain(|p| !job.excludes(p.id));
            if reaching > 0 && pool.is_empty() {
                if !job.waiting_logged {
                    job.waiting_logged = true;
                    let until = job.excluded.iter().map(|(_, until)| *until).min();
                    warn!(
                        "window {index} is waiting: no connected peer's copy of it verified, \
                         asking them again in {} s",
                        until.unwrap_or(now).saturating_sub(now) / 1000
                    );
                }
                continue;
            }
            job.waiting_logged = false;
            // A peer with its share of requests unanswered takes no window.
            pool.retain(|p| wire.get(&p.id).copied().unwrap_or(0) < view.limits.wire_per_peer());
            if pool.iter().any(|p| !job.avoid.contains(&p.id)) {
                pool.retain(|p| !job.avoid.contains(&p.id));
            }
            let cooling = &self.cooling;
            let cool = |p: &Peer| cooling.get(&p.id).is_some_and(|until| *until > now);
            if pool.iter().any(|p| !cool(p)) {
                pool.retain(|p| !cool(p));
            }
            let loaded = |p: &Peer| load.get(&p.id).copied().unwrap_or(0);
            // Stable, so equals keep the best-difficulty order.
            let chosen = pool
                .into_iter()
                .filter(|p| loaded(p) < view.limits.windows_per_peer.max(1))
                .min_by_key(|p| (p.distrust, loaded(p)))
                .map(|p| p.id);
            if let Some(peer) = chosen {
                job.peer = Some(peer);
                job.request_limit = view.limits.requests_per_job;
                *load.entry(peer).or_default() += 1;
                in_flight += 1;
            }
        }
    }

    fn send(&mut self, view: &View, now: u64, plan: &mut Plan) {
        let mut total = 0;
        let mut wire = HashMap::<PeerIndex, usize>::new();
        for sent in self.sent.iter().filter(|s| s.on_wire(now)) {
            *wire.entry(sent.peer).or_default() += 1;
            total += 1;
        }
        for job in self.jobs.values_mut() {
            let Some(peer) = job.peer.filter(|_| !job.verified) else {
                continue;
            };
            if job.not_before > now {
                continue;
            }
            // Doubled with each move, so a window of large filters, whose
            // replies are all cut short, still completes in the end.
            let cap = job
                .request_limit
                .max(2)
                .saturating_mul(1 << job.attempts.min(16));
            for at in 0..job.parts.len() {
                if job.parts[at].complete() || job.parts[at].sent.is_some() {
                    continue;
                }
                if job.requests >= cap {
                    job.move_away();
                    break;
                }
                let loaded = wire.entry(peer).or_default();
                if total >= view.limits.wire_total() || *loaded >= view.limits.wire_per_peer() {
                    break;
                }
                *loaded += 1;
                total += 1;
                job.parts[at].sent = Some(now);
                job.requests += 1;
                let start = job.parts[at].next();
                self.sent.push(Sent {
                    peer,
                    start,
                    at: now,
                });
                plan.requests.push((peer, start));
            }
        }
        let excess = self.sent.len().saturating_sub(MAX_REMEMBERED);
        self.sent.drain(..excess);
    }

    fn remembers(&self, peer: PeerIndex, start: u64) -> bool {
        self.sent.iter().any(|s| s.peer == peer && s.start == start)
    }

    /// A reply from `peer` starting at `start` arrived: it is off the wire.
    pub fn arrived(&mut self, peer: PeerIndex, start: u64) {
        self.sent.retain(|s| s.peer != peer || s.start != start);
    }

    /// The window a reply from `peer` starting at `start` answers, and whether
    /// it is a late reply of an earlier peer.
    fn find(&self, peer: PeerIndex, start: u64) -> Option<(u32, bool)> {
        let open = || self.jobs.iter().filter(|(_, job)| !job.verified);
        open()
            .find(|(_, job)| {
                job.peer == Some(peer)
                    && job
                        .parts
                        .iter()
                        .any(|p| p.sent.is_some() && p.next() == start)
            })
            .map(|(index, _)| (*index, false))
            .or_else(|| {
                // Only for a request this peer was really sent, once, and
                // only while the window holds nothing.
                if !self.remembers(peer, start) {
                    return None;
                }
                open()
                    .find(|(_, job)| {
                        job.peer != Some(peer)
                            && job.empty()
                            && !job.took_over.contains(&peer)
                            && !job.excludes(peer)
                            && job.parts.iter().any(|p| p.first == start)
                    })
                    .map(|(index, _)| (*index, true))
            })
    }

    pub fn expects(&self, peer: PeerIndex, start: u64) -> bool {
        self.find(peer, start).is_some()
    }

    /// Give up the window a reply answers: the reply could not be used.
    pub fn reject(&mut self, peer: PeerIndex, start: u64) {
        if let Some((index, false)) = self.find(peer, start) {
            if let Some(job) = self.jobs.get_mut(&index) {
                job.move_away();
                self.stats.discarded += 1;
            }
        }
        self.arrived(peer, start);
    }

    /// Take `count` filters from `start`. `matcher` is given the scripts to
    /// match and how many of the filters belong to the window.
    pub fn intake<E>(
        &mut self,
        peer: PeerIndex,
        start: u64,
        count: usize,
        now: u64,
        sender: Sender,
        matcher: impl FnOnce(&[Member], usize) -> Result<Slice, E>,
    ) -> Result<Intake, E> {
        let Some((index, late)) = self.find(peer, start) else {
            self.arrived(peer, start);
            return Ok(Intake::Stale);
        };
        // Halves this peer was asked for and still owes, besides this one.
        let owed: Vec<u64> = self
            .sent
            .iter()
            .filter(|s| s.peer == peer && s.start != start && s.on_wire(now))
            .map(|s| s.start)
            .collect();
        self.arrived(peer, start);
        let job = self.jobs.get_mut(&index).expect("found");
        if count == 0 {
            if !late {
                job.move_away();
            }
            return Ok(Intake::Empty);
        }
        if late {
            job.release();
            job.peer = Some(peer);
            job.took_over.push(peer);
            // A half it does not owe a reply for is asked for again.
            for part in &mut job.parts {
                if part.first == start || owed.contains(&part.first) {
                    part.sent = Some(now);
                    job.requests += 1;
                }
            }
        }
        let at = job
            .parts
            .iter()
            .position(|p| p.sent.is_some() && p.next() == start)
            .expect("found");
        let take = count.min((job.parts[at].end - start + 1) as usize);
        let slice = match matcher(&job.members, take) {
            Ok(slice) => slice,
            Err(error) => {
                job.move_away();
                self.stats.discarded += 1;
                return Err(error);
            }
        };
        self.heard.insert(peer, now);
        job.proved = sender.proved;
        job.parts[at].data.extend(slice.data.into_iter().take(take));
        job.parts[at].sent = None;
        for (member, matched) in job.members.iter_mut().zip(slice.matches) {
            member
                .matches
                .extend(matched.into_iter().map(|(at, hash)| Match {
                    hash,
                    number: start + at as u64,
                    source: sender.source.clone(),
                }));
        }
        if !job.parts.iter().all(Part::complete) {
            return Ok(Intake::Partial);
        }
        Ok(self.verify(index, peer, now))
    }

    fn verify(&mut self, index: u32, peer: PeerIndex, now: u64) -> Intake {
        let job = self.jobs.get_mut(&index).expect("verifying");
        let mut hash = job.parent.clone();
        for data in job.parts.iter().flat_map(|p| &p.data) {
            hash = ckb_hash::blake2b_256([hash.as_slice(), data].concat()).pack();
        }
        let mut named: Vec<Match> = job
            .members
            .iter()
            .flat_map(|m| m.matches.iter().cloned())
            .collect();
        named.sort_by(|a, b| (a.number, a.hash.as_slice()).cmp(&(b.number, b.hash.as_slice())));
        named.dedup_by(|a, b| a.number == b.number && a.hash == b.hash);
        let failure = if hash != job.end {
            Some("filters do not reach the stored checkpoint")
        } else if repeated(&named).is_some() {
            Some("one block named for two filters")
        } else {
            None
        };
        if let Some(failure) = failure {
            job.excluded.push((peer, now + EXCLUDE_MS));
            job.move_away();
            self.stats.discarded += 1;
            return Intake::Failed(failure);
        }
        job.verified = true;
        for part in &mut job.parts {
            // Only the matches are needed from here on.
            part.data = Vec::new();
        }
        for member in &mut job.members {
            member.matches.sort_by_key(|m| m.number);
        }
        if job.attempts == 0 {
            self.stretch = self.stretch.saturating_sub(1);
        }
        self.stats.verified += 1;
        Intake::Verified
    }

    /// Verified windows, lowest first.
    pub fn verified(&self) -> Vec<u32> {
        self.jobs
            .iter()
            .filter(|(_, job)| job.verified)
            .map(|(index, _)| *index)
            .collect()
    }

    /// What verified window `index` saves now. Only a verified window has
    /// anything to save.
    pub fn settle(
        &self,
        index: u32,
        states: &[ScanState],
        interval: u64,
        checkpoints: impl Fn(u32) -> Option<(packed::Byte32, packed::Byte32)>,
    ) -> Option<Settle> {
        let job = self.jobs.get(&index).filter(|job| job.verified)?;
        if !checkpoints(index).is_some_and(|(a, b)| a == job.parent && b == job.end) {
            return None;
        }
        let first = u64::from(index) * interval + 1;
        let end = first + interval - 1;
        let mut items = Vec::new();
        let mut missing = false;
        let mut later = false;
        for state in states
            .iter()
            .filter(|s| s.epoch == job.epoch && readable(s))
        {
            let next = next_fetch(state);
            if next > end {
                continue;
            }
            if state.pending.is_some() || next < first {
                later = true;
                continue;
            }
            match job.members.iter().find(|m| m.identity == state.identity) {
                Some(member) => items.push(SettleItem {
                    identity: state.identity.clone(),
                    start: next,
                    matches: member
                        .matches
                        .iter()
                        .filter(|m| m.number >= next)
                        .cloned()
                        .collect(),
                }),
                // Fetched again for it.
                None => missing = true,
            }
        }
        Some(Settle {
            serial: job.serial,
            epoch: job.epoch,
            end,
            proved: job.proved.clone(),
            items,
            done: missing || !later,
        })
    }

    /// Drop window `index`, if it is still the one `serial` was read from.
    pub fn remove(&mut self, index: u32, serial: u64) {
        if self.jobs.get(&index).is_some_and(|j| j.serial == serial) {
            self.jobs.remove(&index);
        }
    }

    pub fn peer_gone(&mut self, peer: PeerIndex) {
        for job in self.jobs.values_mut() {
            if job.peer == Some(peer) && !job.verified {
                job.release();
            }
        }
        self.sent.retain(|s| s.peer != peer);
        self.cooling.remove(&peer);
        self.heard.remove(&peer);
    }

    /// Windows being downloaded.
    pub fn in_flight(&self) -> usize {
        self.jobs
            .values()
            .filter(|j| j.peer.is_some() && !j.verified)
            .count()
    }

    /// Windows held in memory.
    pub fn len(&self) -> usize {
        self.jobs.len()
    }

    /// Requests awaiting a reply, per peer.
    pub fn outstanding(&self) -> BTreeMap<PeerIndex, usize> {
        let mut outstanding = BTreeMap::new();
        for job in self.jobs.values() {
            if let Some(peer) = job.peer.filter(|_| !job.verified) {
                *outstanding.entry(peer).or_default() +=
                    job.parts.iter().filter(|p| p.sent.is_some()).count();
            }
        }
        outstanding
    }

    /// Let every outstanding request reach its deadline, without a clock.
    #[cfg(test)]
    pub fn age(&mut self) {
        let age = MAX_TIMEOUT_MS * 8;
        for job in self.jobs.values_mut() {
            job.not_before = 0;
            for part in &mut job.parts {
                part.sent = part.sent.map(|at| at.saturating_sub(age));
            }
        }
        for sent in &mut self.sent {
            // Still remembered, no longer counted as on the wire.
            sent.at = sent.at.saturating_sub(MAX_TIMEOUT_MS);
        }
        for at in self.heard.values_mut() {
            *at = at.saturating_sub(age);
        }
    }
}

#[cfg(test)]
#[path = "prefetch_tests.rs"]
mod tests;
