//! Guest timezone names and snapshot restore behavior.

/// Timezone behavior selected for a fixed guest-state restore operation.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum RestoreTimezone<Name> {
    /// Leave the guest timezone unchanged.
    None,
    /// Attempt timezone synchronization without failing the restore.
    BestEffort(Name),
    /// Require timezone synchronization to succeed.
    Required(Name),
}

/// Restore mode borrowed from a caller or a decoded request.
pub type GuestStateRestoreTimezone<'a> = RestoreTimezone<&'a str>;

/// Restore mode retained independently of the request.
pub type OwnedRestoreTimezone = RestoreTimezone<String>;

impl RestoreTimezone<&str> {
    /// Copy a named timezone when the request outlives its input buffer.
    pub fn into_owned(self) -> OwnedRestoreTimezone {
        match self {
            Self::None => RestoreTimezone::None,
            Self::BestEffort(name) => RestoreTimezone::BestEffort(name.to_owned()),
            Self::Required(name) => RestoreTimezone::Required(name.to_owned()),
        }
    }
}

/// Whether a nonempty guest timezone name uses the shared ASCII alphabet.
///
/// This checks only the name's characters. It does not verify that a zoneinfo
/// file exists, require a canonical IANA name, or impose a transport length limit.
pub fn is_safe_timezone_name(timezone: &str) -> bool {
    !timezone.is_empty()
        && timezone.bytes().all(|byte| {
            byte.is_ascii_alphanumeric()
                || byte == b'/'
                || byte == b'_'
                || byte == b'-'
                || byte == b'+'
        })
}
