//! Optional read-only Guest activity snapshot reader bound to one Run assignment.

use std::io;
use std::time::Duration;

use async_trait::async_trait;

/// Assignment-bound read-only capability to query the guest's bounded local
/// activity snapshot JSON (`{ "revision": "...", "entries": [...] }`).
///
/// A stale capability never follows sandbox reuse or reads a parked sandbox.
#[async_trait]
pub trait GuestActivityReader: Send + Sync {
    /// Read the bounded UTF-8 JSON activity snapshot for the bound run.
    async fn read_activity_snapshot(
        &self,
        runtime_dir: &str,
        timeout: Duration,
    ) -> io::Result<Vec<u8>>;
}
