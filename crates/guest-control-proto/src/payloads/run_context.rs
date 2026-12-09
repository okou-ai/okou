//! Binary run context shared by storage and activity requests.

use std::path::Path;

use crate::ProtocolError;
use crate::read::{ensure_u16_len, read_str, read_u16};

pub(super) const MAX_RUN_ID_BYTES: usize = 256;
pub(super) const MAX_RUNTIME_DIR_BYTES: usize = 4 * 1024;

#[derive(Clone, Copy)]
pub(super) struct RunContext<'a> {
    pub(super) run_id: &'a str,
    pub(super) runtime_dir: &'a str,
}

impl<'a> RunContext<'a> {
    // Keep structural reads separate so each envelope retains its validation order.
    pub(super) fn read(
        payload: &'a [u8],
        offset: &mut usize,
        errors: &RunContextErrors,
    ) -> Result<Self, ProtocolError> {
        let run_id_len = usize::from(read_u16(payload, offset, errors.run_id_len_truncated)?);
        let run_id = read_str(
            payload,
            offset,
            run_id_len,
            errors.run_id_truncated,
            errors.run_id_invalid_utf8,
        )?;
        let runtime_dir_len =
            usize::from(read_u16(payload, offset, errors.runtime_dir_len_truncated)?);
        let runtime_dir = read_str(
            payload,
            offset,
            runtime_dir_len,
            errors.runtime_dir_truncated,
            errors.runtime_dir_invalid_utf8,
        )?;
        Ok(Self {
            run_id,
            runtime_dir,
        })
    }

    pub(super) fn validate(
        self,
        errors: &RunContextErrors,
    ) -> Result<EncodedRunContext<'a>, ProtocolError> {
        if self.run_id.is_empty() {
            return Err(ProtocolError::InvalidPayload(errors.run_id_empty));
        }
        if self.run_id.len() > MAX_RUN_ID_BYTES {
            return Err(ProtocolError::PayloadTooLarge("run_id", self.run_id.len()));
        }
        if self.run_id.as_bytes().contains(&0) {
            return Err(ProtocolError::InvalidPayload(errors.run_id_contains_nul));
        }
        if self.runtime_dir.is_empty() || !Path::new(self.runtime_dir).is_absolute() {
            return Err(ProtocolError::InvalidPayload(errors.runtime_dir_relative));
        }
        if self.runtime_dir.len() > MAX_RUNTIME_DIR_BYTES {
            return Err(ProtocolError::PayloadTooLarge(
                "runtime_dir",
                self.runtime_dir.len(),
            ));
        }
        if self.runtime_dir.as_bytes().contains(&0) {
            return Err(ProtocolError::InvalidPayload(
                errors.runtime_dir_contains_nul,
            ));
        }
        Ok(EncodedRunContext {
            run_id_len: ensure_u16_len("run_id", self.run_id.len())?,
            runtime_dir_len: ensure_u16_len("runtime_dir", self.runtime_dir.len())?,
            context: self,
        })
    }
}

pub(super) struct EncodedRunContext<'a> {
    context: RunContext<'a>,
    run_id_len: u16,
    runtime_dir_len: u16,
}

impl EncodedRunContext<'_> {
    pub(super) fn encoded_len(&self) -> usize {
        2 * size_of::<u16>() + usize::from(self.run_id_len) + usize::from(self.runtime_dir_len)
    }

    pub(super) fn append_encoded(&self, payload: &mut Vec<u8>) {
        payload.extend_from_slice(&self.run_id_len.to_be_bytes());
        payload.extend_from_slice(self.context.run_id.as_bytes());
        payload.extend_from_slice(&self.runtime_dir_len.to_be_bytes());
        payload.extend_from_slice(self.context.runtime_dir.as_bytes());
    }
}

pub(super) struct RunContextErrors {
    run_id_len_truncated: &'static str,
    run_id_truncated: &'static str,
    run_id_invalid_utf8: &'static str,
    runtime_dir_len_truncated: &'static str,
    runtime_dir_truncated: &'static str,
    runtime_dir_invalid_utf8: &'static str,
    run_id_empty: &'static str,
    run_id_contains_nul: &'static str,
    runtime_dir_relative: &'static str,
    runtime_dir_contains_nul: &'static str,
}

macro_rules! run_context_errors {
    ($message:literal) => {
        RunContextErrors {
            run_id_len_truncated: concat!($message, " run_id_len truncated"),
            run_id_truncated: concat!($message, " run_id truncated"),
            run_id_invalid_utf8: concat!($message, " run_id invalid UTF-8"),
            runtime_dir_len_truncated: concat!($message, " runtime_dir_len truncated"),
            runtime_dir_truncated: concat!($message, " runtime_dir truncated"),
            runtime_dir_invalid_utf8: concat!($message, " runtime_dir invalid UTF-8"),
            run_id_empty: concat!($message, " run_id must not be empty"),
            run_id_contains_nul: concat!($message, " run_id contains NUL"),
            runtime_dir_relative: concat!($message, " runtime_dir must be absolute"),
            runtime_dir_contains_nul: concat!($message, " runtime_dir contains NUL"),
        }
    };
}

impl RunContextErrors {
    pub(super) const STORAGE_MANIFEST: Self = run_context_errors!("guest_storage_manifest");
    pub(super) const ACTIVITY_SNAPSHOT: Self = run_context_errors!("run_activity_snapshot");
}
