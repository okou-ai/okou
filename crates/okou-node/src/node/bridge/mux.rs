//! Minimal 9-byte binary frame mux over local `ws://127.0.0.1` for Chrome.
//!
//! Wire format:
//! `[type: u8][stream_id: u32 BE][len: u32 BE][payload: len bytes]`

/// Fixed binary frame header length in bytes.
pub const MUX_HEADER_LEN: usize = 9;
/// Maximum payload per single WS binary frame (256 KiB).
pub const MAX_MUX_PAYLOAD: usize = 256 * 1024;
/// Initial per-stream flow-control credit in bytes (1 MiB).
pub const INITIAL_STREAM_WINDOW: usize = 1024 * 1024;

pub const FRAME_OPEN: u8 = 1;
pub const FRAME_DATA: u8 = 2;
pub const FRAME_FIN: u8 = 3;
pub const FRAME_RESET: u8 = 4;
pub const FRAME_WINDOW: u8 = 5;
pub const FRAME_DGRAM: u8 = 6;

/// Decoded 9-byte binary mux frame.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum MuxFrame {
    Open { stream_id: u32 },
    Data { stream_id: u32, payload: Vec<u8> },
    Fin { stream_id: u32 },
    Reset { stream_id: u32, reason: String },
    Window { stream_id: u32, increment: u32 },
    Dgram { payload: Vec<u8> },
}

impl MuxFrame {
    pub fn encode(&self) -> Result<Vec<u8>, &'static str> {
        let (frame_type, stream_id, payload): (u8, u32, &[u8]) = match self {
            Self::Open { stream_id } => (FRAME_OPEN, *stream_id, &[]),
            Self::Data { stream_id, payload } => (FRAME_DATA, *stream_id, payload.as_slice()),
            Self::Fin { stream_id } => (FRAME_FIN, *stream_id, &[]),
            Self::Reset { stream_id, reason } => (FRAME_RESET, *stream_id, reason.as_bytes()),
            Self::Window {
                stream_id,
                increment,
            } => {
                let mut out = Vec::with_capacity(MUX_HEADER_LEN + 4);
                out.push(FRAME_WINDOW);
                out.extend_from_slice(&stream_id.to_be_bytes());
                out.extend_from_slice(&4u32.to_be_bytes());
                out.extend_from_slice(&increment.to_be_bytes());
                return Ok(out);
            }
            Self::Dgram { payload } => (FRAME_DGRAM, 0, payload.as_slice()),
        };

        if payload.len() > MAX_MUX_PAYLOAD {
            return Err("Mux frame payload exceeds limit");
        }
        let mut out = Vec::with_capacity(MUX_HEADER_LEN + payload.len());
        out.push(frame_type);
        out.extend_from_slice(&stream_id.to_be_bytes());
        out.extend_from_slice(&(payload.len() as u32).to_be_bytes());
        out.extend_from_slice(payload);
        Ok(out)
    }

    pub fn decode(raw: &[u8]) -> Result<Self, &'static str> {
        let header = raw
            .get(..MUX_HEADER_LEN)
            .ok_or("Mux frame shorter than 9-byte header")?;
        let Some((&frame_type, rest)) = header.split_first() else {
            return Err("Empty mux header");
        };
        let stream_id_bytes: [u8; 4] = rest
            .get(..4)
            .and_then(|s| s.try_into().ok())
            .ok_or("Invalid stream_id bytes")?;
        let len_bytes: [u8; 4] = rest
            .get(4..8)
            .and_then(|s| s.try_into().ok())
            .ok_or("Invalid payload length bytes")?;

        let stream_id = u32::from_be_bytes(stream_id_bytes);
        let len = u32::from_be_bytes(len_bytes) as usize;
        if len > MAX_MUX_PAYLOAD {
            return Err("Mux frame payload exceeds limit");
        }
        let payload = raw
            .get(MUX_HEADER_LEN..)
            .ok_or("Missing mux frame payload")?;
        if payload.len() != len {
            return Err("Mux frame length mismatch");
        }

        match frame_type {
            FRAME_OPEN => {
                if stream_id == 0 || !payload.is_empty() {
                    return Err("Invalid OPEN frame");
                }
                Ok(Self::Open { stream_id })
            }
            FRAME_DATA => {
                if stream_id == 0 {
                    return Err("Invalid DATA stream_id");
                }
                Ok(Self::Data {
                    stream_id,
                    payload: payload.to_vec(),
                })
            }
            FRAME_FIN => {
                if stream_id == 0 || !payload.is_empty() {
                    return Err("Invalid FIN frame");
                }
                Ok(Self::Fin { stream_id })
            }
            FRAME_RESET => {
                if stream_id == 0 {
                    return Err("Invalid RESET stream_id");
                }
                let reason = String::from_utf8_lossy(payload).into_owned();
                Ok(Self::Reset { stream_id, reason })
            }
            FRAME_WINDOW => {
                if stream_id == 0 || payload.len() != 4 {
                    return Err("Invalid WINDOW frame");
                }
                let inc_bytes: [u8; 4] =
                    payload.try_into().map_err(|_| "Invalid WINDOW increment")?;
                Ok(Self::Window {
                    stream_id,
                    increment: u32::from_be_bytes(inc_bytes),
                })
            }
            FRAME_DGRAM => Ok(Self::Dgram {
                payload: payload.to_vec(),
            }),
            _ => Err("Unknown mux frame type"),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trips_all_frame_types() {
        let frames = [
            MuxFrame::Open { stream_id: 1 },
            MuxFrame::Data {
                stream_id: 7,
                payload: b"hello world".to_vec(),
            },
            MuxFrame::Fin { stream_id: 7 },
            MuxFrame::Reset {
                stream_id: 9,
                reason: "cancelled".into(),
            },
            MuxFrame::Window {
                stream_id: 7,
                increment: 65_536,
            },
            MuxFrame::Dgram {
                payload: vec![1, 2, 3, 4],
            },
        ];
        for frame in frames {
            let encoded = frame.encode().unwrap();
            assert!(encoded.len() >= MUX_HEADER_LEN);
            let decoded = MuxFrame::decode(&encoded).unwrap();
            assert_eq!(decoded, frame);
        }
    }

    #[test]
    fn rejects_malformed_frames() {
        assert!(MuxFrame::decode(&[1, 2, 3]).is_err());
        assert!(MuxFrame::decode(&[99, 0, 0, 0, 1, 0, 0, 0, 0]).is_err());
        assert!(MuxFrame::decode(&[FRAME_OPEN, 0, 0, 0, 0, 0, 0, 0, 0]).is_err());
        assert!(MuxFrame::decode(&[FRAME_DATA, 0, 0, 0, 1, 0, 0, 0, 5, 1, 2]).is_err());
    }
}
