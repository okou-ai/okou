use crate::ProtocolError;
use crate::frame::{encode_into, encode_with_borrowed_payload_into};
use crate::payloads::exec_operation::{
    encode_exec_result_frame_into_with_prefix, encode_exec_result_payload,
};
use crate::read::{
    checked_payload_len_add, ensure_payload_fits_message, ensure_u16_len, ensure_u32_len,
    expect_consumed, read_slice, read_u16, read_u32,
};
use crate::wire::{MSG_GUEST_STORAGE_MANIFEST, MSG_GUEST_STORAGE_MANIFEST_RESULT};
use crate::{DecodedExecResult, ExecCapturedOutput, MAX_EXEC_STDIN_BYTES};

use super::run_context::{self, EncodedRunContext, RunContext, RunContextErrors};

/// Maximum encoded run-id length accepted by the fixed storage operation.
pub const GUEST_STORAGE_MANIFEST_MAX_RUN_ID_BYTES: usize = run_context::MAX_RUN_ID_BYTES;

/// Maximum encoded guest runtime-directory length accepted by the operation.
pub const GUEST_STORAGE_MANIFEST_MAX_RUNTIME_DIR_BYTES: usize = run_context::MAX_RUNTIME_DIR_BYTES;

/// Fixed stdout/stderr capture bound for the storage helper.
pub const GUEST_STORAGE_MANIFEST_OUTPUT_LIMIT_BYTES: usize = 1024 * 1024;

/// Maximum optional JSON resource summary, separate from helper output/errors.
pub const GUEST_STORAGE_RESOURCE_SUMMARY_LIMIT_BYTES: usize = 4 * 1024;

/// Dedicated storage result with bounded optional resource evidence.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct DecodedGuestStorageManifestResult<'a> {
    /// Original terminal process metadata and captured helper output.
    pub result: DecodedExecResult<'a>,
    /// Optional resource JSON; empty means unavailable. Typed validation belongs
    /// to the host consumer and cannot change the core operation outcome.
    pub resource_summary: &'a [u8],
}

/// Storage-manifest payload borrowed by [`StorageManifestFrame`].
#[derive(Clone, Copy, Debug)]
pub enum StorageManifestFramePayload<'a> {
    /// Contiguous JSON manifest or encoded binary storage-files input.
    Bytes(&'a [u8]),
    /// Pre-validated vectored binary storage-files input.
    Vectored(&'a guest_contracts::storage_files::VectoredStorageInput<'a>),
}

/// A complete guest storage-manifest request frame with borrowed payload slices.
pub struct StorageManifestFrame<'a> {
    header: Vec<u8>,
    payload: StorageManifestFramePayload<'a>,
}

enum StorageManifestFramePayloadSlices<'a> {
    Bytes(std::option::IntoIter<&'a [u8]>),
    Vectored(guest_contracts::storage_files::VectoredStorageSlices<'a>),
}

impl<'a> Iterator for StorageManifestFramePayloadSlices<'a> {
    type Item = &'a [u8];

    fn next(&mut self) -> Option<Self::Item> {
        match self {
            Self::Bytes(iter) => iter.next(),
            Self::Vectored(iter) => iter.next(),
        }
    }

    fn size_hint(&self) -> (usize, Option<usize>) {
        match self {
            Self::Bytes(iter) => iter.size_hint(),
            Self::Vectored(iter) => iter.size_hint(),
        }
    }
}

impl StorageManifestFrame<'_> {
    /// Iterate over the slices in wire order. Send all slices as one frame.
    pub fn slices(&self) -> impl Iterator<Item = &[u8]> + '_ {
        let payload = match self.payload {
            StorageManifestFramePayload::Bytes(bytes) => StorageManifestFramePayloadSlices::Bytes(
                (!bytes.is_empty()).then_some(bytes).into_iter(),
            ),
            StorageManifestFramePayload::Vectored(input) => {
                StorageManifestFramePayloadSlices::Vectored(input.slices())
            }
        };
        std::iter::once(self.header.as_slice()).chain(payload)
    }
}

/// Decoded fixed guest storage-manifest request.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct DecodedGuestStorageManifestRequest<'a> {
    /// Positive child-process timeout in milliseconds.
    pub timeout_ms: u32,
    /// Run identity exposed to the fixed helper.
    pub run_id: &'a str,
    /// Absolute guest runtime directory exposed to the fixed helper.
    pub runtime_dir: &'a str,
    /// Canonical JSON or explicitly framed decoded-files input for the fixed helper.
    pub manifest_json: &'a [u8],
}

/// Encode a fixed guest storage-manifest request payload.
///
/// # Errors
///
/// Returns [`ProtocolError`] if `timeout_ms` is zero, `run_id` is empty,
/// contains a NUL byte, or exceeds [`GUEST_STORAGE_MANIFEST_MAX_RUN_ID_BYTES`]
/// bytes; if `runtime_dir` is empty, is not absolute, contains a NUL byte, or
/// exceeds [`GUEST_STORAGE_MANIFEST_MAX_RUNTIME_DIR_BYTES`] bytes; if
/// JSON exceeds [`MAX_EXEC_STDIN_BYTES`] bytes or a binary storage-files input
/// violates its separate bounded framing; if an encoded field
/// does not fit its wire length field; or if the encoded payload exceeds the
/// maximum protocol message size. String limits are measured in UTF-8 bytes,
/// not characters.
pub fn encode_guest_storage_manifest_request(
    timeout_ms: u32,
    run_id: &str,
    runtime_dir: &str,
    manifest_json: &[u8],
) -> Result<Vec<u8>, ProtocolError> {
    let context = RunContext {
        run_id,
        runtime_dir,
    };
    let request = validate_request(timeout_ms, context, manifest_json)?;
    let mut payload = Vec::with_capacity(request.payload_len);
    append_request_payload(&mut payload, timeout_ms, manifest_json, &request);
    Ok(payload)
}

/// Encode a full fixed guest storage-manifest request frame into `frame`.
///
/// # Errors
///
/// Returns [`ProtocolError`] if `timeout_ms` is zero, `run_id` is empty,
/// contains a NUL byte, or exceeds [`GUEST_STORAGE_MANIFEST_MAX_RUN_ID_BYTES`]
/// bytes; if `runtime_dir` is empty, is not absolute, contains a NUL byte, or
/// exceeds [`GUEST_STORAGE_MANIFEST_MAX_RUNTIME_DIR_BYTES`] bytes; if
/// JSON exceeds [`MAX_EXEC_STDIN_BYTES`] bytes or a binary storage-files input
/// violates its separate bounded framing; if an encoded field
/// does not fit its wire length field; or if the encoded payload exceeds the
/// maximum protocol message size. String limits are measured in UTF-8 bytes,
/// not characters.
///
/// Request validation runs before the shared frame encoder clears `frame`, so
/// validation errors leave the destination unchanged. After validation
/// succeeds, the shared frame encoder clears `frame` before checking the frame
/// size and writing the encoded bytes.
pub fn encode_guest_storage_manifest_request_frame_into(
    frame: &mut Vec<u8>,
    seq: u32,
    timeout_ms: u32,
    run_id: &str,
    runtime_dir: &str,
    manifest_json: &[u8],
) -> Result<(), ProtocolError> {
    let context = RunContext {
        run_id,
        runtime_dir,
    };
    let request = validate_request(timeout_ms, context, manifest_json)?;
    encode_into(
        frame,
        MSG_GUEST_STORAGE_MANIFEST,
        seq,
        request.payload_len,
        |frame| append_request_payload(frame, timeout_ms, manifest_json, &request),
    )
}

/// Encode the frame prefix and return the validated payload as a borrowed suffix.
///
/// Send `prefix` and the returned suffix in order under the same frame write.
/// The encoded body length covers both parts.
///
/// # Errors
///
/// Uses the same validation as [`encode_guest_storage_manifest_request_frame_into`].
pub fn encode_guest_storage_manifest_request_frame_prefix_into<'a>(
    prefix: &mut Vec<u8>,
    seq: u32,
    timeout_ms: u32,
    run_id: &str,
    runtime_dir: &str,
    manifest_json: &'a [u8],
) -> Result<&'a [u8], ProtocolError> {
    let context = RunContext {
        run_id,
        runtime_dir,
    };
    let request = validate_request(timeout_ms, context, manifest_json)?;
    encode_with_borrowed_payload_into(
        prefix,
        MSG_GUEST_STORAGE_MANIFEST,
        seq,
        request_prefix_len(&request.context),
        manifest_json.len(),
        |prefix| append_request_prefix(prefix, timeout_ms, &request),
    )?;
    Ok(manifest_json)
}

/// Encode the outer frame prefix and borrow the validated storage-manifest payload slices.
///
/// Send all slices returned by [`StorageManifestFrame::slices`] in order under
/// the same frame write. The encoded body length covers the prefix and all
/// payload slices.
///
/// # Errors
///
/// Uses the same validation as [`encode_guest_storage_manifest_request_frame_into`].
pub fn encode_guest_storage_manifest_request_frame_parts<'a>(
    seq: u32,
    timeout_ms: u32,
    run_id: &str,
    runtime_dir: &str,
    payload: StorageManifestFramePayload<'a>,
) -> Result<StorageManifestFrame<'a>, ProtocolError> {
    let context = RunContext {
        run_id,
        runtime_dir,
    };
    let (request, borrowed_len) = match payload {
        StorageManifestFramePayload::Bytes(bytes) => {
            (validate_request(timeout_ms, context, bytes)?, bytes.len())
        }
        StorageManifestFramePayload::Vectored(input) => (
            validate_vectored_request(timeout_ms, context, input)?,
            input.total_len(),
        ),
    };
    let mut header = Vec::new();
    encode_with_borrowed_payload_into(
        &mut header,
        MSG_GUEST_STORAGE_MANIFEST,
        seq,
        request_prefix_len(&request.context),
        borrowed_len,
        |header| append_request_prefix(header, timeout_ms, &request),
    )?;
    Ok(StorageManifestFrame { header, payload })
}

/// Decode a fixed guest storage-manifest request payload.
pub fn decode_guest_storage_manifest_request(
    payload: &[u8],
) -> Result<DecodedGuestStorageManifestRequest<'_>, ProtocolError> {
    let mut offset = 0;
    let timeout_ms = read_u32(
        payload,
        &mut offset,
        "guest_storage_manifest timeout_ms truncated",
    )?;
    let context = RunContext::read(payload, &mut offset, &RunContextErrors::STORAGE_MANIFEST)?;
    let manifest_len = read_u32(
        payload,
        &mut offset,
        "guest_storage_manifest manifest_len truncated",
    )? as usize;
    let manifest_json = read_slice(
        payload,
        &mut offset,
        manifest_len,
        "guest_storage_manifest manifest truncated",
    )?;
    expect_consumed(payload, offset, "guest_storage_manifest trailing bytes")?;
    validate_request(timeout_ms, context, manifest_json)?;
    Ok(DecodedGuestStorageManifestRequest {
        timeout_ms,
        run_id: context.run_id,
        runtime_dir: context.runtime_dir,
        manifest_json,
    })
}

/// Encode a fixed guest storage-manifest terminal result payload.
pub fn encode_guest_storage_manifest_result(
    result: DecodedExecResult<'_>,
    resource_summary: &[u8],
) -> Result<Vec<u8>, ProtocolError> {
    validate_result_output(result.stdout, "stdout")?;
    validate_result_output(result.stderr, "stderr")?;
    let mut payload = resource_prefix(resource_summary)?;
    let output = encode_exec_result_payload(result)?;
    ensure_payload_fits_message(checked_payload_len_add(payload.len(), output.len())?)?;
    payload.extend_from_slice(&output);
    Ok(payload)
}

/// Encode a full fixed guest storage-manifest terminal result frame.
///
/// # Errors
///
/// Returns [`ProtocolError`] if stdout or stderr was discarded or exceeds
/// [`GUEST_STORAGE_MANIFEST_OUTPUT_LIMIT_BYTES`] bytes; if `diagnostic` cannot
/// fit its wire length field; if resources exceed
/// [`GUEST_STORAGE_RESOURCE_SUMMARY_LIMIT_BYTES`]; or if the encoded payload
/// exceeds the maximum message size.
///
/// Validation runs before the shared frame encoder clears `frame`, so a
/// validation error leaves the destination unchanged.
pub fn encode_guest_storage_manifest_result_frame_into(
    frame: &mut Vec<u8>,
    seq: u32,
    result: DecodedExecResult<'_>,
    resource_summary: &[u8],
) -> Result<(), ProtocolError> {
    validate_result_output(result.stdout, "stdout")?;
    validate_result_output(result.stderr, "stderr")?;
    let prefix = resource_prefix(resource_summary)?;
    encode_exec_result_frame_into_with_prefix::<MSG_GUEST_STORAGE_MANIFEST_RESULT>(
        frame, seq, result, &prefix,
    )
}

fn resource_prefix(resources: &[u8]) -> Result<Vec<u8>, ProtocolError> {
    if resources.len() > GUEST_STORAGE_RESOURCE_SUMMARY_LIMIT_BYTES {
        return Err(ProtocolError::PayloadTooLarge(
            "storage resources",
            resources.len(),
        ));
    }
    let length = ensure_u16_len("storage resources", resources.len())?;
    let mut prefix = Vec::with_capacity(2 + resources.len());
    prefix.extend_from_slice(&length.to_be_bytes());
    prefix.extend_from_slice(resources);
    Ok(prefix)
}

/// Decode a fixed guest storage-manifest terminal result payload.
pub fn decode_guest_storage_manifest_result(
    payload: &[u8],
) -> Result<DecodedGuestStorageManifestResult<'_>, ProtocolError> {
    let mut offset = 0;
    let length = usize::from(read_u16(
        payload,
        &mut offset,
        "storage resources length truncated",
    )?);
    if length > GUEST_STORAGE_RESOURCE_SUMMARY_LIMIT_BYTES {
        return Err(ProtocolError::PayloadTooLarge("storage resources", length));
    }
    let resource_summary = read_slice(payload, &mut offset, length, "storage resources truncated")?;
    let result = payload
        .get(offset..)
        .ok_or(ProtocolError::InvalidPayload("storage result truncated"))?;
    let decoded = crate::decode_exec_result(result)?;
    validate_result_output(decoded.stdout, "stdout")?;
    validate_result_output(decoded.stderr, "stderr")?;
    Ok(DecodedGuestStorageManifestResult {
        result: decoded,
        resource_summary,
    })
}

struct ValidatedRequest<'a> {
    context: EncodedRunContext<'a>,
    manifest_len: u32,
    payload_len: usize,
}

fn validate_request<'a>(
    timeout_ms: u32,
    context: RunContext<'a>,
    manifest_json: &[u8],
) -> Result<ValidatedRequest<'a>, ProtocolError> {
    let context = validate_request_context(timeout_ms, context)?;
    if manifest_json.starts_with(guest_contracts::storage_files::INPUT_MAGIC) {
        guest_contracts::storage_files::split_input(manifest_json)
            .map_err(|_| ProtocolError::InvalidPayload("invalid storage files input framing"))?;
    } else if manifest_json.len() > MAX_EXEC_STDIN_BYTES {
        return Err(ProtocolError::PayloadTooLarge(
            "manifest_json",
            manifest_json.len(),
        ));
    }

    finish_validate_request(context, manifest_json.len())
}

fn validate_vectored_request<'a>(
    timeout_ms: u32,
    context: RunContext<'a>,
    input: &guest_contracts::storage_files::VectoredStorageInput<'_>,
) -> Result<ValidatedRequest<'a>, ProtocolError> {
    let context = validate_request_context(timeout_ms, context)?;
    if input.manifest_len() > guest_contracts::storage_files::MAX_MANIFEST_BYTES
        || input.payload_len() == 0
        || input.payload_len() > guest_contracts::storage_files::MAX_PAYLOAD_BYTES
        || input.total_len() > guest_contracts::storage_files::MAX_INPUT_BYTES
    {
        return Err(ProtocolError::InvalidPayload(
            "invalid storage files input framing",
        ));
    }

    finish_validate_request(context, input.total_len())
}

fn validate_request_context(
    timeout_ms: u32,
    context: RunContext<'_>,
) -> Result<EncodedRunContext<'_>, ProtocolError> {
    if timeout_ms == 0 {
        return Err(ProtocolError::InvalidPayload(
            "guest_storage_manifest timeout_ms must be positive",
        ));
    }
    context.validate(&RunContextErrors::STORAGE_MANIFEST)
}

fn finish_validate_request(
    context: EncodedRunContext<'_>,
    manifest_bytes: usize,
) -> Result<ValidatedRequest<'_>, ProtocolError> {
    let manifest_len = ensure_u32_len("manifest_json", manifest_bytes)?;
    let payload_len = checked_payload_len_add(request_prefix_len(&context), manifest_bytes)?;
    ensure_payload_fits_message(payload_len)?;
    Ok(ValidatedRequest {
        context,
        manifest_len,
        payload_len,
    })
}

fn request_prefix_len(context: &EncodedRunContext<'_>) -> usize {
    2 * size_of::<u32>() + context.encoded_len()
}

fn append_request_payload(
    payload: &mut Vec<u8>,
    timeout_ms: u32,
    manifest_json: &[u8],
    request: &ValidatedRequest<'_>,
) {
    append_request_prefix(payload, timeout_ms, request);
    payload.extend_from_slice(manifest_json);
}

fn append_request_prefix(payload: &mut Vec<u8>, timeout_ms: u32, request: &ValidatedRequest<'_>) {
    payload.extend_from_slice(&timeout_ms.to_be_bytes());
    request.context.append_encoded(payload);
    payload.extend_from_slice(&request.manifest_len.to_be_bytes());
}

fn validate_result_output(
    output: ExecCapturedOutput<'_>,
    field: &'static str,
) -> Result<(), ProtocolError> {
    super::validate_bounded_capture(
        output,
        GUEST_STORAGE_MANIFEST_OUTPUT_LIMIT_BYTES,
        field,
        "guest_storage_manifest_result output must be captured",
    )
}
