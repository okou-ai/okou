//! One fresh Memory archive read from the Runner during Storage application.

use uuid::Uuid;

/// Firecracker routes this Guest-to-Host port to its per-VM socket directory.
pub const VSOCK_PORT: u32 = 52711;

/// Maximum compressed size of a Runner-owned streamed Memory archive.
pub const MAX_BYTES: u64 = 8 * 1024 * 1024;

/// Sent after the announced number of bytes, once Host cache publication succeeds.
pub const COMMITTED: u8 = 1;

const URL_PREFIX: &str = "vsock-archive://";

/// Internal source bound to one invocation of the fixed Storage helper.
#[derive(Clone, Copy)]
pub struct ArchiveStream {
    /// One-use identifier sent by the Guest before receiving archive bytes.
    pub id: Uuid,
    /// Number of compressed bytes before the publication marker.
    pub bytes: u64,
}

impl ArchiveStream {
    /// Encode the source for the fixed Guest helper's storage manifest.
    pub fn url(self) -> String {
        format!("{URL_PREFIX}{}/{}", self.id, self.bytes)
    }

    /// Parse a bounded internal stream source.
    pub fn parse(url: &str) -> Option<Self> {
        let (id, bytes) = url.strip_prefix(URL_PREFIX)?.split_once('/')?;
        let id = Uuid::parse_str(id).ok()?;
        let bytes = bytes.parse().ok()?;
        (1..=MAX_BYTES)
            .contains(&bytes)
            .then_some(Self { id, bytes })
    }
}
