//! Platform-neutral core of the mobile bridges.
//!
//! `jni_bridge` (Android) and `ffi` (iOS/UniFFI) are thin marshalling layers on
//! top of this module: they convert platform string/handle types, call into
//! here, and map [`error::BridgeError`] onto whatever their platform expects.
//!
//! ## Architecture
//!
//! - `types`: global state shared by every platform bridge (OnceLock pattern)
//! - `error`: [`error::BridgeError`], the single error type of the core API
//! - `lifecycle`: init/start/stop/status
//! - `query`: query APIs returning the same JSON strings the JNI bridge returns
//! - `dao`: Nervos DAO arithmetic helpers (no node state involved)
//! - `rpc`: JSON-RPC 2.0 passthrough for a few read-only node methods
//! - `scan_limits`: runtime limits of the chain scan
//! - `store_version`: format version of the on-device store, checked by `init`
//!
//! ## State machine
//!
//! - 0 (INIT): Initialized but not started
//! - 1 (RUNNING): Running
//! - 2 (STOPPED): Stopped

pub mod dao;
pub mod dao_recovery;
pub mod error;
mod cell_read;
pub mod history;
pub mod lifecycle;
pub mod query;
pub mod rpc;
pub mod scan_limits;
pub mod store_version;
pub(crate) mod sync_state;
pub mod verification_epoch;
pub mod types;

pub use error::BridgeError;
