//! Raw, boot-relative dmesg timestamps shared by host evidence readers.

use rustix::time::{ClockId, clock_gettime};

const MICROSECONDS_PER_SECOND: i128 = 1_000_000;

/// Boot-relative monotonic timestamp with kernel record precision.
#[derive(Clone, Copy, Debug, Eq, Ord, PartialEq, PartialOrd)]
pub struct Timestamp(i128);

impl Timestamp {
    /// Construct a timestamp in microseconds since boot.
    pub const fn from_micros(micros: i128) -> Self {
        Self(micros)
    }
}

/// Capture the host monotonic clock used by raw kernel-log timestamps.
pub fn timestamp_now() -> Timestamp {
    let timestamp = clock_gettime(ClockId::Monotonic);
    Timestamp::from_micros(
        i128::from(timestamp.tv_sec) * MICROSECONDS_PER_SECOND
            + i128::from(timestamp.tv_nsec) / 1_000,
    )
}

/// Split the default `dmesg` output into a boot-relative timestamp and message.
/// util-linux 2.39 emits this format by default but rejects an explicit `raw` format.
pub fn parse_raw_record(line: &str) -> Option<(Timestamp, &str)> {
    let (timestamp, message) = line.trim_start().strip_prefix('[')?.split_once(']')?;
    let (seconds, micros) = timestamp.trim().split_once('.')?;
    if seconds.is_empty()
        || !seconds.bytes().all(|byte| byte.is_ascii_digit())
        || micros.len() != 6
        || !micros.bytes().all(|byte| byte.is_ascii_digit())
    {
        return None;
    }
    let micros = seconds
        .parse::<i128>()
        .ok()?
        .checked_mul(MICROSECONDS_PER_SECOND)?
        .checked_add(micros.parse::<i128>().ok()?)?;
    Some((Timestamp::from_micros(micros), message))
}
