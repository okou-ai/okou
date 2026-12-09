use crate::ProtocolError;
use crate::read::{read_i32, read_u8};

const TERMINATION_EXITED: u8 = 0x00;
const TERMINATION_TIMED_OUT: u8 = 0x01;
pub(super) const TERMINATION_CANCELLED: u8 = 0x02;
const TERMINATION_START_FAILED: u8 = 0x03;
const TERMINATION_WAIT_FAILED: u8 = 0x04;

/// Guest process terminal state.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ExecTermination {
    /// Process exited with an exit status.
    Exited {
        /// Signed process exit code reported by the guest, with signals
        /// represented as `128 + signal`.
        exit_code: i32,
    },
    /// Operation timed out before completion.
    TimedOut,
    /// Operation was cancelled before completion.
    Cancelled,
    /// Guest failed to start the process.
    StartFailed,
    /// Guest failed while waiting for the process to finish.
    WaitFailed,
}

impl ExecTermination {
    /// Byte length of the binary termination segment, including the tag.
    pub fn encoded_len(self) -> usize {
        match self {
            Self::Exited { .. } => 1 + size_of::<i32>(),
            Self::TimedOut | Self::Cancelled | Self::StartFailed | Self::WaitFailed => 1,
        }
    }

    /// Append the binary termination segment to a response buffer.
    pub fn append_encoded(self, payload: &mut Vec<u8>) {
        match self {
            Self::Exited { exit_code } => {
                payload.push(TERMINATION_EXITED);
                payload.extend_from_slice(&exit_code.to_be_bytes());
            }
            Self::TimedOut => payload.push(TERMINATION_TIMED_OUT),
            Self::Cancelled => payload.push(TERMINATION_CANCELLED),
            Self::StartFailed => payload.push(TERMINATION_START_FAILED),
            Self::WaitFailed => payload.push(TERMINATION_WAIT_FAILED),
        }
    }
}

/// Process termination read from the first byte of a binary termination segment.
pub enum ExecTerminationPrefix {
    /// An exit code follows as a signed big-endian i32.
    ExitCode,
    /// The tag alone specifies the terminal state.
    Complete(ExecTermination),
}

impl ExecTerminationPrefix {
    /// Decode the termination tag, returning `None` for an unknown tag.
    pub fn decode(tag: u8) -> Option<Self> {
        match tag {
            TERMINATION_EXITED => Some(Self::ExitCode),
            TERMINATION_TIMED_OUT => Some(Self::Complete(ExecTermination::TimedOut)),
            TERMINATION_CANCELLED => Some(Self::Complete(ExecTermination::Cancelled)),
            TERMINATION_START_FAILED => Some(Self::Complete(ExecTermination::StartFailed)),
            TERMINATION_WAIT_FAILED => Some(Self::Complete(ExecTermination::WaitFailed)),
            _ => None,
        }
    }
}

pub(super) struct TerminationDecodeErrors {
    pub(super) termination_truncated: &'static str,
    pub(super) exit_code_truncated: &'static str,
    pub(super) invalid_tag: &'static str,
}

pub(super) fn decode_termination(
    payload: &[u8],
    offset: &mut usize,
    errors: TerminationDecodeErrors,
) -> Result<ExecTermination, ProtocolError> {
    let tag = read_u8(payload, offset, errors.termination_truncated)?;
    match ExecTerminationPrefix::decode(tag) {
        Some(ExecTerminationPrefix::ExitCode) => Ok(ExecTermination::Exited {
            exit_code: read_i32(payload, offset, errors.exit_code_truncated)?,
        }),
        Some(ExecTerminationPrefix::Complete(termination)) => Ok(termination),
        None => Err(ProtocolError::InvalidPayload(errors.invalid_tag)),
    }
}

#[cfg(test)]
mod tests;
