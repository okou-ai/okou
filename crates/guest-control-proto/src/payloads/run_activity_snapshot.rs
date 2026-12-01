use std::path::Path;

use crate::ProtocolError;
use crate::read::{
    checked_payload_len_add, ensure_payload_fits_message, ensure_u16_len, ensure_u32_len,
    expect_consumed, read_slice, read_str, read_u16, read_u32,
};

/// Maximum encoded run-id length accepted by the run activity snapshot query.
pub const RUN_ACTIVITY_SNAPSHOT_MAX_RUN_ID_BYTES: usize = 256;

/// Maximum encoded guest runtime-directory length accepted by the run activity snapshot query.
pub const RUN_ACTIVITY_SNAPSHOT_MAX_RUNTIME_DIR_BYTES: usize = 4 * 1024;

/// Maximum encoded JSON payload bytes returned in a run activity snapshot response.
pub const RUN_ACTIVITY_SNAPSHOT_MAX_JSON_BYTES: usize =
    guest_contracts::runtime_paths::ACTIVITY_SNAPSHOT_MAX_BYTES;

/// Decoded read-only run activity snapshot request payload.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct DecodedRunActivitySnapshotRequest<'a> {
    /// Run identifier whose activity snapshot is requested.
    pub run_id: &'a str,
    /// Absolute guest runtime directory for that run.
    pub runtime_dir: &'a str,
}

/// Decoded read-only run activity snapshot response payload.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct DecodedRunActivitySnapshotResult<'a> {
    /// Bounded UTF-8 JSON snapshot `{ "revision": "...", "entries": [...] }`.
    pub snapshot_json: &'a [u8],
}

/// Encode a read-only run activity snapshot request payload.
///
/// # Errors
///
/// Returns [`ProtocolError`] if `run_id` is empty, contains a NUL byte, or
/// exceeds [`RUN_ACTIVITY_SNAPSHOT_MAX_RUN_ID_BYTES`]; or if `runtime_dir` is
/// empty, is not absolute, contains a NUL byte, or exceeds
/// [`RUN_ACTIVITY_SNAPSHOT_MAX_RUNTIME_DIR_BYTES`].
pub fn encode_run_activity_snapshot_request(
    run_id: &str,
    runtime_dir: &str,
) -> Result<Vec<u8>, ProtocolError> {
    let (run_id_len, runtime_dir_len) = validate_request(run_id, runtime_dir)?;
    let len = checked_payload_len_add(2 + run_id.len(), 2 + runtime_dir.len())?;
    ensure_payload_fits_message(len)?;
    let mut payload = Vec::with_capacity(len);
    payload.extend_from_slice(&run_id_len.to_be_bytes());
    payload.extend_from_slice(run_id.as_bytes());
    payload.extend_from_slice(&runtime_dir_len.to_be_bytes());
    payload.extend_from_slice(runtime_dir.as_bytes());
    Ok(payload)
}

/// Decode a read-only run activity snapshot request payload.
pub fn decode_run_activity_snapshot_request(
    payload: &[u8],
) -> Result<DecodedRunActivitySnapshotRequest<'_>, ProtocolError> {
    let mut offset = 0;
    let run_id_len = usize::from(read_u16(
        payload,
        &mut offset,
        "run_activity_snapshot run_id_len truncated",
    )?);
    let run_id = read_str(
        payload,
        &mut offset,
        run_id_len,
        "run_activity_snapshot run_id truncated",
        "run_activity_snapshot run_id invalid UTF-8",
    )?;
    let runtime_dir_len = usize::from(read_u16(
        payload,
        &mut offset,
        "run_activity_snapshot runtime_dir_len truncated",
    )?);
    let runtime_dir = read_str(
        payload,
        &mut offset,
        runtime_dir_len,
        "run_activity_snapshot runtime_dir truncated",
        "run_activity_snapshot runtime_dir invalid UTF-8",
    )?;
    expect_consumed(payload, offset, "run_activity_snapshot trailing bytes")?;
    validate_request(run_id, runtime_dir)?;
    Ok(DecodedRunActivitySnapshotRequest {
        run_id,
        runtime_dir,
    })
}

/// Encode a read-only run activity snapshot response payload.
///
/// # Errors
///
/// Returns [`ProtocolError`] if `snapshot_json` is empty, not valid UTF-8, or
/// exceeds [`RUN_ACTIVITY_SNAPSHOT_MAX_JSON_BYTES`].
pub fn encode_run_activity_snapshot_result(snapshot_json: &[u8]) -> Result<Vec<u8>, ProtocolError> {
    let json_len = validate_result(snapshot_json)?;
    let len = checked_payload_len_add(4, snapshot_json.len())?;
    ensure_payload_fits_message(len)?;
    let mut payload = Vec::with_capacity(len);
    payload.extend_from_slice(&json_len.to_be_bytes());
    payload.extend_from_slice(snapshot_json);
    Ok(payload)
}

/// Decode a read-only run activity snapshot response payload.
pub fn decode_run_activity_snapshot_result(
    payload: &[u8],
) -> Result<DecodedRunActivitySnapshotResult<'_>, ProtocolError> {
    let mut offset = 0;
    let json_len = read_u32(
        payload,
        &mut offset,
        "run_activity_snapshot_result json_len truncated",
    )? as usize;
    if json_len > RUN_ACTIVITY_SNAPSHOT_MAX_JSON_BYTES {
        return Err(ProtocolError::PayloadTooLarge("snapshot_json", json_len));
    }
    let snapshot_json = read_slice(
        payload,
        &mut offset,
        json_len,
        "run_activity_snapshot_result json truncated",
    )?;
    expect_consumed(
        payload,
        offset,
        "run_activity_snapshot_result trailing bytes",
    )?;
    validate_result(snapshot_json)?;
    Ok(DecodedRunActivitySnapshotResult { snapshot_json })
}

fn validate_request(run_id: &str, runtime_dir: &str) -> Result<(u16, u16), ProtocolError> {
    if run_id.is_empty() {
        return Err(ProtocolError::InvalidPayload(
            "run_activity_snapshot run_id must not be empty",
        ));
    }
    if run_id.len() > RUN_ACTIVITY_SNAPSHOT_MAX_RUN_ID_BYTES {
        return Err(ProtocolError::PayloadTooLarge("run_id", run_id.len()));
    }
    if run_id.as_bytes().contains(&0) {
        return Err(ProtocolError::InvalidPayload(
            "run_activity_snapshot run_id contains NUL",
        ));
    }
    if runtime_dir.is_empty() || !Path::new(runtime_dir).is_absolute() {
        return Err(ProtocolError::InvalidPayload(
            "run_activity_snapshot runtime_dir must be absolute",
        ));
    }
    if runtime_dir.len() > RUN_ACTIVITY_SNAPSHOT_MAX_RUNTIME_DIR_BYTES {
        return Err(ProtocolError::PayloadTooLarge(
            "runtime_dir",
            runtime_dir.len(),
        ));
    }
    if runtime_dir.as_bytes().contains(&0) {
        return Err(ProtocolError::InvalidPayload(
            "run_activity_snapshot runtime_dir contains NUL",
        ));
    }
    Ok((
        ensure_u16_len("run_id", run_id.len())?,
        ensure_u16_len("runtime_dir", runtime_dir.len())?,
    ))
}

fn validate_result(snapshot_json: &[u8]) -> Result<u32, ProtocolError> {
    if snapshot_json.is_empty() {
        return Err(ProtocolError::InvalidPayload(
            "run_activity_snapshot_result json must not be empty",
        ));
    }
    if snapshot_json.len() > RUN_ACTIVITY_SNAPSHOT_MAX_JSON_BYTES {
        return Err(ProtocolError::PayloadTooLarge(
            "snapshot_json",
            snapshot_json.len(),
        ));
    }
    if std::str::from_utf8(snapshot_json).is_err() {
        return Err(ProtocolError::InvalidPayload(
            "run_activity_snapshot_result json invalid UTF-8",
        ));
    }
    ensure_u32_len("snapshot_json", snapshot_json.len())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn request_round_trip() {
        let encoded = encode_run_activity_snapshot_request(
            "run-123",
            "/home/user/.vm0/guest-agent/runs/run-123",
        )
        .unwrap();
        let decoded = decode_run_activity_snapshot_request(&encoded).unwrap();
        assert_eq!(decoded.run_id, "run-123");
        assert_eq!(
            decoded.runtime_dir,
            "/home/user/.vm0/guest-agent/runs/run-123"
        );
    }

    #[test]
    fn request_rejects_invalid_fields() {
        assert!(encode_run_activity_snapshot_request("", "/tmp/run").is_err());
        assert!(encode_run_activity_snapshot_request("run\0a", "/tmp/run").is_err());
        assert!(encode_run_activity_snapshot_request("run-1", "relative/dir").is_err());
        assert!(encode_run_activity_snapshot_request("run-1", "/tmp/run\0dir").is_err());

        let mut encoded = encode_run_activity_snapshot_request("run-1", "/tmp/run-1").unwrap();
        encoded.push(0);
        assert!(decode_run_activity_snapshot_request(&encoded).is_err());
    }

    #[test]
    fn result_round_trip_and_bounds() {
        let json = br#"{"revision":"empty","entries":[]}"#;
        let encoded = encode_run_activity_snapshot_result(json).unwrap();
        let decoded = decode_run_activity_snapshot_result(&encoded).unwrap();
        assert_eq!(decoded.snapshot_json, json);

        assert!(encode_run_activity_snapshot_result(&[]).is_err());
        assert!(encode_run_activity_snapshot_result(&[0xFF, 0xFE]).is_err());
        let oversized = vec![b'a'; RUN_ACTIVITY_SNAPSHOT_MAX_JSON_BYTES + 1];
        assert!(encode_run_activity_snapshot_result(&oversized).is_err());
    }
}
