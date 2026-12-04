#[derive(Debug)]
pub(crate) struct DownloadError {
    pub(crate) message: String,
    pub(crate) failure: crate::ApplyFailure,
    pub(crate) archive_read_failed: bool,
}

impl DownloadError {
    pub(crate) fn new(message: impl Into<String>) -> Self {
        Self {
            message: message.into(),
            failure: crate::ApplyFailure::Failed,
            archive_read_failed: false,
        }
    }

    pub(crate) fn reading_archive(message: impl Into<String>) -> Self {
        Self {
            archive_read_failed: true,
            ..Self::new(message)
        }
    }

    pub(crate) fn writing_target(message: impl Into<String>, error: std::io::Error) -> Self {
        Self {
            message: format!("{}: {error}", message.into()),
            failure: crate::ApplyFailure::from_target_io(&error),
            archive_read_failed: false,
        }
    }
}

impl std::fmt::Display for DownloadError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}", self.message)
    }
}
