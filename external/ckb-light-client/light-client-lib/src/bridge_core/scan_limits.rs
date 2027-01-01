//! How much of the chain scan is fetched at once, adjustable while the node
//! runs. The filter protocol reads it on every planning pass, so a change
//! needs no restart. It may be set before the node starts.

use std::sync::{Arc, OnceLock};

use crate::protocols::{ScanLimits, SharedScanLimits};

/// The process-wide limits the filter protocol is started with.
pub(crate) fn shared() -> SharedScanLimits {
    static LIMITS: OnceLock<SharedScanLimits> = OnceLock::new();
    Arc::clone(LIMITS.get_or_init(Default::default))
}

/// Replace the scan limits. Zero keeps a value's default, and every value is
/// held within its bounds (see [`ScanLimits`]). Returns what is now in force,
/// as a JSON object.
pub fn set_scan_limits(
    windows_in_flight: u32,
    windows_per_peer: u32,
    jobs_in_memory: u32,
    lookahead: u32,
    requests_per_job: u32,
) -> String {
    let limits = ScanLimits::from_requested(
        windows_in_flight,
        windows_per_peer,
        jobs_in_memory,
        lookahead,
        requests_per_job,
    );
    *crate::write_lock!(shared()) = limits;
    log::info!("scan-rate: limits set to {limits:?}");
    serde_json::json!({
        "windows_in_flight": limits.windows_in_flight,
        "windows_per_peer": limits.windows_per_peer,
        "jobs_in_memory": limits.jobs_in_memory,
        "lookahead": limits.lookahead,
        "requests_per_job": limits.requests_per_job,
    })
    .to_string()
}
