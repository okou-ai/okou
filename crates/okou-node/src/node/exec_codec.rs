//! `svc:exec` message framing: `type (u8) | length (u32 BE) | payload`.

use bytes::{Buf, BytesMut};
use serde::{Deserialize, Serialize};
use tokio_util::codec::{Decoder as _, LengthDelimitedCodec};

pub const HEADER_BYTES: usize = 5;
pub const MAX_PAYLOAD_BYTES: usize = 64 * 1024;

pub const STDIN: u8 = 0x01;
pub const STDIN_EOF: u8 = 0x02;
pub const SIGNAL: u8 = 0x03;
pub const STDOUT: u8 = 0x11;
pub const STDERR: u8 = 0x12;
pub const EXIT: u8 = 0x13;
pub const ERROR: u8 = 0x14;
pub const STARTED: u8 = 0x15;
pub const TRUNCATED: u8 = 0x16;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExitPayload {
    pub code: Option<i32>,
    pub signal: Option<String>,
    pub timed_out: bool,
    /// Total output a script wrote, including bytes past `maxTransferBytes`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub stdout_bytes: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub stderr_bytes: Option<u64>,
}

/// First message of a script: its process and the files holding its output.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StartedPayload {
    pub pid: u32,
    pub stdout_path: String,
    pub stderr_path: String,
}

/// A script stream reached `maxTransferBytes`; the rest stays in `path`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TruncatedPayload {
    pub stream: String,
    pub bytes_sent: u64,
    pub path: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ErrorPayload {
    pub code: String,
    pub message: String,
}

pub fn encode(message_type: u8, payload: &[u8]) -> Vec<u8> {
    let len = u32::try_from(payload.len()).unwrap_or(u32::MAX);
    let mut out = Vec::with_capacity(HEADER_BYTES + payload.len());
    out.push(message_type);
    out.extend_from_slice(&len.to_be_bytes());
    out.extend_from_slice(payload);
    out
}

pub fn encode_json<T: Serialize>(message_type: u8, value: &T) -> Vec<u8> {
    encode(message_type, &serde_json::to_vec(value).unwrap_or_default())
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum ExecCodecError {
    #[error("exec message exceeds {MAX_PAYLOAD_BYTES} bytes")]
    TooLarge,
}

/// Incremental decoder for a byte stream of exec messages.
pub struct Decoder {
    buffer: BytesMut,
    codec: LengthDelimitedCodec,
}

impl Default for Decoder {
    fn default() -> Self {
        // Keep the type and length prefix in each decoded frame. Tokio bounds
        // the wire length before adding the prefix to the returned size.
        let codec = LengthDelimitedCodec::builder()
            .length_field_offset(1)
            .length_field_type::<u32>()
            .length_adjustment(HEADER_BYTES as isize)
            .num_skip(0)
            .max_frame_length(MAX_PAYLOAD_BYTES)
            .new_codec();
        Self {
            buffer: BytesMut::new(),
            codec,
        }
    }
}

impl Decoder {
    pub fn push(&mut self, bytes: &[u8]) {
        self.buffer.extend_from_slice(bytes);
    }

    pub fn next_message(&mut self) -> Result<Option<(u8, Vec<u8>)>, ExecCodecError> {
        let Some(mut frame) = self
            .codec
            .decode(&mut self.buffer)
            .map_err(|_| ExecCodecError::TooLarge)?
        else {
            return Ok(None);
        };
        let kind = frame.get_u8();
        frame.advance(HEADER_BYTES - 1);
        Ok(Some((kind, frame.to_vec())))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::node::frame::tests_support::hex;

    #[derive(Deserialize)]
    #[serde(rename_all = "camelCase")]
    struct Fixtures {
        max_payload: usize,
        messages: Vec<Case>,
    }

    #[derive(Deserialize)]
    #[serde(rename_all = "camelCase")]
    struct Case {
        name: String,
        #[serde(rename = "type")]
        message_type: u8,
        payload_hex: String,
        bytes_hex: String,
    }

    #[test]
    fn payload_limit_excludes_the_type_and_length_fields() {
        let mut decoder = Decoder::default();
        let payload = vec![42; MAX_PAYLOAD_BYTES];
        decoder.push(&encode(STDOUT, &payload));
        assert_eq!(decoder.next_message().unwrap(), Some((STDOUT, payload)));
        decoder.push(&[STDOUT, 0, 1, 0, 1]);
        assert_eq!(decoder.next_message(), Err(ExecCodecError::TooLarge));
    }

    #[test]
    fn encodes_and_decodes_shared_fixtures() {
        let path = concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../fixtures/node-tunnel/exec-messages.json"
        );
        let fixtures: Fixtures =
            serde_json::from_str(&std::fs::read_to_string(path).unwrap()).unwrap();
        assert_eq!(fixtures.max_payload, MAX_PAYLOAD_BYTES);
        let mut stream = Vec::new();
        for case in &fixtures.messages {
            let payload = hex(&case.payload_hex);
            let bytes = hex(&case.bytes_hex);
            assert_eq!(encode(case.message_type, &payload), bytes, "{}", case.name);
            stream.extend_from_slice(&bytes);
            // JSON payloads round-trip to the exact fixture bytes.
            let reencoded = match case.message_type {
                EXIT => {
                    serde_json::to_vec(&serde_json::from_slice::<ExitPayload>(&payload).unwrap())
                }
                ERROR => {
                    serde_json::to_vec(&serde_json::from_slice::<ErrorPayload>(&payload).unwrap())
                }
                STARTED => {
                    serde_json::to_vec(&serde_json::from_slice::<StartedPayload>(&payload).unwrap())
                }
                TRUNCATED => serde_json::to_vec(
                    &serde_json::from_slice::<TruncatedPayload>(&payload).unwrap(),
                ),
                _ => Ok(payload.clone()),
            };
            assert_eq!(reencoded.unwrap(), payload, "{}", case.name);
        }
        // Feed the concatenated stream one byte at a time.
        let mut decoder = Decoder::default();
        let mut decoded = Vec::new();
        for byte in stream {
            decoder.push(&[byte]);
            while let Some(message) = decoder.next_message().unwrap() {
                decoded.push(message);
            }
        }
        assert_eq!(decoded.len(), fixtures.messages.len());
        for (case, (message_type, payload)) in fixtures.messages.iter().zip(decoded) {
            assert_eq!(message_type, case.message_type, "{}", case.name);
            assert_eq!(payload, hex(&case.payload_hex), "{}", case.name);
        }
    }
}
