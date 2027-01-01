/// Decides from peer counts, and from whether iOS has a network at all,
/// whether the phone is offline (#657). One per
/// process, owned by ``LightClientService``, so Home and Send say the same
/// thing. The iPhone half of Android's `PeerOutage`.
///
/// The light client starts with no peers and needs a moment to find some, so
/// before the first peer a count of 0 means "offline" only once it has lasted
/// ``startupGrace``. After a peer has been seen, 0 means every peer was lost
/// and counts at once.
///
/// The peer count alone is slow here: on a real iPhone the light client keeps
/// counting dead peers for about a minute after the network went away. So no
/// network means offline at once, whatever the count says.
struct PeerOutage {
    enum Connection: Equatable {
        /// No peer count has been read yet, which says nothing either way.
        case unknown
        case connected
        /// No peer yet, too early to call it offline.
        case findingPeers
        case offline
    }

    static let startupGrace = Duration.seconds(20)

    private(set) var connection = Connection.unknown

    /// Monotonic, and it keeps counting while the phone sleeps.
    private let now: () -> ContinuousClock.Instant
    private var hadPeer = false
    private var hasNetwork = true
    private var firstZeroAt: ContinuousClock.Instant?

    init(now: @escaping () -> ContinuousClock.Instant = { ContinuousClock.now }) {
        self.now = now
    }

    /// Takes a peer count that was actually read. A failed read is not passed
    /// in, so the last answer stands.
    mutating func record(peerCount: Int) {
        guard hasNetwork else { return }
        if peerCount > 0 {
            hadPeer = true
            connection = .connected
        } else if hadPeer {
            connection = .offline
        } else {
            let instant = now()
            let since = firstZeroAt ?? instant
            firstZeroAt = since
            connection = since.duration(to: instant) >= Self.startupGrace ? .offline : .findingPeers
        }
    }

    /// Takes what iOS says about the network. Its return gives the light
    /// client the startup grace again, to replace the peers it lost.
    mutating func record(hasNetwork: Bool) {
        guard hasNetwork != self.hasNetwork else { return }
        self.hasNetwork = hasNetwork
        connection = .offline
        if hasNetwork { restartGrace() }
    }

    /// The user stopped the node. It has no peers and cannot get any before
    /// the app is relaunched, so there is nothing to wait for.
    mutating func recordStopped() {
        connection = .offline
    }

    /// iOS kills the sockets of a suspended app, so the first reads after a
    /// return can say 0 on a healthy network. They get the startup grace again.
    mutating func restartGrace() {
        hadPeer = false
        firstZeroAt = nil
        if connection == .offline, hasNetwork { connection = .findingPeers }
    }
}
