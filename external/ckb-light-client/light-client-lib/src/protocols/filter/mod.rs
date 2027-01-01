use std::time::Duration;

mod block_filter;
mod components;
mod prefetch;
mod rate;
mod scheduler;

const BAD_MESSAGE_BAN_TIME: Duration = Duration::from_secs(5 * 60);

pub use block_filter::FilterProtocol;
pub use prefetch::ScanLimits;
pub(crate) use prefetch::SharedScanLimits;

#[cfg(test)]
pub(crate) use block_filter::{GET_BLOCK_FILTERS_TOKEN, GET_BLOCK_FILTER_HASHES_TOKEN};
mod windows;
