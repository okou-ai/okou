pub use guest_contracts::memory_snapshot::{MEMORY_SNAPSHOT_PAYLOAD_SIZE, MemorySnapshot};

use crate::ProtocolError;

/// Decode an exact-width memory-snapshot response payload.
pub fn decode_memory_snapshot(payload: &[u8]) -> Result<MemorySnapshot, ProtocolError> {
    let payload = payload.try_into().map_err(|_| {
        ProtocolError::InvalidPayload("memory snapshot payload must be exactly 144 bytes")
    })?;
    Ok(MemorySnapshot::decode_payload(payload))
}
