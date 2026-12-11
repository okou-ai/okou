//! Tunnel-mode frame codec. See `docs/node-tunnel-protocol.md`.
//!
//! Legacy pipe modes keep using `pipe_host::{encode_frame, decode_frame}`.

use serde::{Deserialize, Serialize};

pub const FRAME_HEADER_BYTES: usize = 9;
pub const MAX_FRAME_PAYLOAD_BYTES: usize = 64 * 1024;

pub const OPEN: u8 = 0x01;
pub const OPEN_OK: u8 = 0x02;
pub const DATA: u8 = 0x03;
pub const WINDOW: u8 = 0x04;
pub const END: u8 = 0x05;
pub const RST: u8 = 0x06;
pub const ACK: u8 = 0x07;
pub const RESUME: u8 = 0x08;
pub const GOAWAY: u8 = 0x09;
pub const CONTROL: u8 = 0x0A;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Frame {
    pub frame_type: u8,
    pub stream_id: u32,
    pub seq: u32,
    pub payload: Vec<u8>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum FrameError {
    #[error("frame is shorter than its header")]
    Truncated,
    #[error("unknown frame type {0:#04x}")]
    UnknownType(u8),
    #[error("frame payload exceeds {MAX_FRAME_PAYLOAD_BYTES} bytes")]
    PayloadTooLarge,
}

impl Frame {
    pub fn new(frame_type: u8, stream_id: u32, payload: Vec<u8>) -> Self {
        Self {
            frame_type,
            stream_id,
            seq: 0,
            payload,
        }
    }

    pub fn encode(&self) -> Vec<u8> {
        encode(self.frame_type, self.stream_id, self.seq, &self.payload)
    }

    /// ACK and RESUME are link-level and never consume a sequence number.
    pub fn is_sequenced(&self) -> bool {
        is_sequenced_type(self.frame_type)
    }
}

pub fn is_sequenced_type(frame_type: u8) -> bool {
    frame_type != ACK && frame_type != RESUME
}

pub fn encode(frame_type: u8, stream_id: u32, seq: u32, payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(FRAME_HEADER_BYTES + payload.len());
    out.push(frame_type);
    out.extend_from_slice(&stream_id.to_be_bytes());
    out.extend_from_slice(&seq.to_be_bytes());
    out.extend_from_slice(payload);
    out
}

pub fn decode(data: &[u8]) -> Result<Frame, FrameError> {
    let header: &[u8; FRAME_HEADER_BYTES] = data
        .get(..FRAME_HEADER_BYTES)
        .and_then(|h| h.try_into().ok())
        .ok_or(FrameError::Truncated)?;
    let [frame_type, s0, s1, s2, s3, q0, q1, q2, q3] = *header;
    if !(OPEN..=CONTROL).contains(&frame_type) {
        return Err(FrameError::UnknownType(frame_type));
    }
    let payload = data.get(FRAME_HEADER_BYTES..).unwrap_or_default();
    if payload.len() > MAX_FRAME_PAYLOAD_BYTES {
        return Err(FrameError::PayloadTooLarge);
    }
    Ok(Frame {
        frame_type,
        stream_id: u32::from_be_bytes([s0, s1, s2, s3]),
        seq: u32::from_be_bytes([q0, q1, q2, q3]),
        payload: payload.to_vec(),
    })
}

/// Overwrites the `seq` header field of an encoded frame in place.
pub fn set_seq(encoded: &mut [u8], seq: u32) {
    if let Some(field) = encoded.get_mut(5..FRAME_HEADER_BYTES) {
        field.copy_from_slice(&seq.to_be_bytes());
    }
}

pub fn encode_u32(value: u32) -> Vec<u8> {
    value.to_be_bytes().to_vec()
}

pub fn decode_u32(payload: &[u8]) -> Option<u32> {
    let bytes: [u8; 4] = payload.get(..4)?.try_into().ok()?;
    Some(u32::from_be_bytes(bytes))
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct OpenPayload {
    pub target: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reason: Option<String>,
    /// Chat thread the stream works for, shown in the Desktop activity log.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub thread_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub thread_title: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct RstPayload {
    pub code: String,
    pub message: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct GoawayPayload {
    pub last_stream_id: u32,
    pub reason: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ClientInfo {
    pub kind: String,
    pub version: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct Limits {
    pub max_streams: u32,
    pub max_frame_payload: u32,
    pub stream_window: u32,
    pub connection_window: u32,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(tag = "type", rename_all = "camelCase")]
pub enum Control {
    Hello {
        versions: [u32; 2],
        ticket: String,
        client: ClientInfo,
    },
    #[serde(rename_all = "camelCase")]
    Welcome {
        version: u32,
        node_id: String,
        kind: String,
        node_version: String,
        services: Vec<String>,
        limits: Limits,
        session_id: String,
        ticket_exp: u64,
    },
    Error {
        code: String,
        message: String,
    },
    Reauth {
        ticket: String,
    },
    #[serde(rename_all = "camelCase")]
    ReauthOk {
        ticket_exp: u64,
    },
}

pub fn control_frame(control: &Control) -> Frame {
    Frame::new(CONTROL, 0, serde_json::to_vec(control).unwrap_or_default())
}

pub fn rst_frame(stream_id: u32, code: &str, message: &str) -> Frame {
    let payload = RstPayload {
        code: code.to_string(),
        message: message.chars().take(512).collect(),
    };
    Frame::new(
        RST,
        stream_id,
        serde_json::to_vec(&payload).unwrap_or_default(),
    )
}

#[cfg(test)]
pub(crate) mod tests_support {
    pub(crate) fn hex(input: &str) -> Vec<u8> {
        (0..input.len())
            .step_by(2)
            .map(|i| u8::from_str_radix(&input[i..i + 2], 16).unwrap())
            .collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde::Deserialize;

    #[derive(Deserialize)]
    #[serde(rename_all = "camelCase")]
    struct Fixtures {
        max_frame_payload: usize,
        frames: Vec<FrameCase>,
        invalid_frames: Vec<InvalidCase>,
    }

    #[derive(Deserialize)]
    #[serde(rename_all = "camelCase")]
    struct FrameCase {
        name: String,
        #[serde(rename = "type")]
        frame_type: u8,
        stream_id: u32,
        seq: u32,
        payload_hex: String,
        bytes_hex: String,
    }

    #[derive(Deserialize)]
    #[serde(rename_all = "camelCase")]
    struct InvalidCase {
        name: String,
        bytes_hex: String,
        zero_payload_bytes: usize,
    }

    use super::tests_support::hex;

    fn fixtures() -> Fixtures {
        let path = concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../fixtures/node-tunnel/frames.json"
        );
        serde_json::from_str(&std::fs::read_to_string(path).unwrap()).unwrap()
    }

    #[test]
    fn encodes_and_decodes_shared_fixtures() {
        let fixtures = fixtures();
        assert_eq!(fixtures.max_frame_payload, MAX_FRAME_PAYLOAD_BYTES);
        for case in fixtures.frames {
            let payload = hex(&case.payload_hex);
            let bytes = hex(&case.bytes_hex);
            assert_eq!(
                encode(case.frame_type, case.stream_id, case.seq, &payload),
                bytes,
                "{}",
                case.name
            );
            let decoded = decode(&bytes).unwrap();
            assert_eq!(decoded.frame_type, case.frame_type, "{}", case.name);
            assert_eq!(decoded.stream_id, case.stream_id, "{}", case.name);
            assert_eq!(decoded.seq, case.seq, "{}", case.name);
            assert_eq!(decoded.payload, payload, "{}", case.name);
            match case.frame_type {
                OPEN => {
                    serde_json::from_slice::<OpenPayload>(&payload).unwrap();
                }
                RST => {
                    serde_json::from_slice::<RstPayload>(&payload).unwrap();
                }
                GOAWAY => {
                    serde_json::from_slice::<GoawayPayload>(&payload).unwrap();
                }
                CONTROL => {
                    serde_json::from_slice::<Control>(&payload).unwrap();
                }
                _ => {}
            }
        }
    }

    #[test]
    fn rejects_invalid_fixture_frames() {
        for case in fixtures().invalid_frames {
            let mut bytes = hex(&case.bytes_hex);
            bytes.resize(bytes.len() + case.zero_payload_bytes, 0);
            assert!(decode(&bytes).is_err(), "{}", case.name);
        }
    }
}
