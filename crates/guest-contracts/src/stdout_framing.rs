//! Shared framing for CLI records and guest-agent stdout.
//!
//! The CLI limits are shared by guest-agent readers, mock producers, and
//! integration tests so runtime policy and boundary fixtures stay in lockstep.

/// Maximum retained bytes for one ordinary CLI stdout record before parsing.
///
/// This policy is shared by the Claude Code execution path and Pi standby.
/// LF is excluded. A preceding CR counts before CRLF normalization, and an
/// EOF-terminated final record is measured without an implicit terminator.
pub const ORDINARY_CLI_STDOUT_MAX_LINE_BYTES: usize = 16 * 1024 * 1024;

/// Optional terminal guest-agent output after an acknowledged nonempty Memory publication.
/// Runner treats it only as a hint to query the authoritative API.
pub const MEMORY_PUBLISHED_MARKER: &str = "\n[okou:memory-published]\n";

/// Only a hint about whether to read a result. This carries no webhook data.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CompletionOwner {
    /// Ordinary Guest webhook and concurrent Runner fallback.
    Guest,
    /// The Runner reports after Home finalization.
    Runner,
}

impl CompletionOwner {
    /// Keep terminal hints small even when the result contains many outputs.
    pub const fn marker(self) -> &'static [u8] {
        match self {
            Self::Guest => b"\n[okou:completion=guest]\n",
            Self::Runner => b"\n[okou:completion=runner]\n",
        }
    }
}
