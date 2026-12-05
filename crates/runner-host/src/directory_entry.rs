use std::{fs, io};

/// Reads one blocking directory entry and lets scan tests observe its consumption.
pub(crate) struct DirectoryEntryReader {
    #[cfg(test)]
    after_entry: Option<Box<dyn FnMut() -> io::Result<()> + Send>>,
}

impl DirectoryEntryReader {
    pub(crate) const fn new() -> Self {
        Self {
            #[cfg(test)]
            after_entry: None,
        }
    }

    #[cfg(test)]
    pub(crate) fn after_entry(
        after_entry: impl FnMut() -> io::Result<()> + Send + 'static,
    ) -> Self {
        Self {
            after_entry: Some(Box::new(after_entry)),
        }
    }

    pub(crate) fn next_entry(
        &mut self,
        entries: &mut fs::ReadDir,
    ) -> io::Result<Option<fs::DirEntry>> {
        let entry = entries.next().transpose()?;

        #[cfg(test)]
        if entry.is_some()
            && let Some(after_entry) = &mut self.after_entry
        {
            after_entry()?;
        }

        Ok(entry)
    }
}
