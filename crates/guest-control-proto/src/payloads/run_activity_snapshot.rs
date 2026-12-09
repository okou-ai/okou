use crate::ProtocolError;
use crate::read::{
    checked_payload_len_add, ensure_payload_fits_message, ensure_u32_len, expect_consumed,
    read_slice, read_u32,
};

use super::run_context::{self, RunContext, RunContextErrors};

/// Maximum encoded run-id length accepted by the run activity snapshot query.
pub const RUN_ACTIVITY_SNAPSHOT_MAX_RUN_ID_BYTES: usize = run_context::MAX_RUN_ID_BYTES;

/// Maximum encoded guest runtime-directory length accepted by the run activity snapshot query.
pub const RUN_ACTIVITY_SNAPSHOT_MAX_RUNTIME_DIR_BYTES: usize = run_context::MAX_RUNTIME_DIR_BYTES;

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
    let context = RunContext {
        run_id,
        runtime_dir,
    }
    .validate(&RunContextErrors::ACTIVITY_SNAPSHOT)?;
    let len = context.encoded_len();
    ensure_payload_fits_message(len)?;
    let mut payload = Vec::with_capacity(len);
    context.append_encoded(&mut payload);
    Ok(payload)
}

/// Decode a read-only run activity snapshot request payload.
pub fn decode_run_activity_snapshot_request(
    payload: &[u8],
) -> Result<DecodedRunActivitySnapshotRequest<'_>, ProtocolError> {
    let mut offset = 0;
    let context = RunContext::read(payload, &mut offset, &RunContextErrors::ACTIVITY_SNAPSHOT)?;
    expect_consumed(payload, offset, "run_activity_snapshot trailing bytes")?;
    context.validate(&RunContextErrors::ACTIVITY_SNAPSHOT)?;
    Ok(DecodedRunActivitySnapshotRequest {
        run_id: context.run_id,
        runtime_dir: context.runtime_dir,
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
    fn request_round_trip_uses_utf8_byte_lengths() {
        let encoded = encode_run_activity_snapshot_request("rún", "/run/é").unwrap();
        assert_eq!(encoded, b"\0\x04r\xc3\xban\0\x07/run/\xc3\xa9");
        let decoded = decode_run_activity_snapshot_request(&encoded).unwrap();
        assert_eq!(decoded.run_id, "rún");
        assert_eq!(decoded.runtime_dir, "/run/é");
    }

    #[test]
    fn request_rejects_invalid_fields() {
        for (run_id, runtime_dir, expected) in [
            (
                "",
                "/tmp/run",
                "run_activity_snapshot run_id must not be empty",
            ),
            (
                "run\0a",
                "/tmp/run",
                "run_activity_snapshot run_id contains NUL",
            ),
            (
                "run-1",
                "relative/dir",
                "run_activity_snapshot runtime_dir must be absolute",
            ),
            (
                "run-1",
                "/tmp/run\0dir",
                "run_activity_snapshot runtime_dir contains NUL",
            ),
        ] {
            assert!(matches!(
                encode_run_activity_snapshot_request(run_id, runtime_dir),
                Err(ProtocolError::InvalidPayload(actual)) if actual == expected
            ));
        }
        assert!(matches!(
            decode_run_activity_snapshot_request(b"\0\x01\xff\0\x01/"),
            Err(ProtocolError::InvalidPayload(
                "run_activity_snapshot run_id invalid UTF-8"
            ))
        ));
        assert!(matches!(
            decode_run_activity_snapshot_request(b"\0\0\0\x01/\0"),
            Err(ProtocolError::InvalidPayload(
                "run_activity_snapshot trailing bytes"
            ))
        ));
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
