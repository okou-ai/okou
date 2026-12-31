//! Project rule parsing and precedence for both filesystem and document-tree scans.
use std::io::{BufRead, ErrorKind};
use std::path::Path;
use std::sync::Arc;

use ignore::gitignore::{Gitignore, GitignoreBuilder};

use super::skipped_directory;

#[derive(Clone, Copy, PartialEq, Eq)]
pub(super) enum Source {
    Ignore,
    GitIgnore,
    Exclude,
}

impl Source {
    pub(super) const PRECEDENCE: [Self; 3] = [Self::Ignore, Self::GitIgnore, Self::Exclude];
}

struct Rule {
    source: Source,
    matcher: Gitignore,
}

/// Append rules from the outermost directory down. Provider branches share
/// compiled matchers and the native walker pops them on directory exit.
#[derive(Clone, Default)]
pub(super) struct Rules(Vec<Arc<Rule>>);

impl Rules {
    pub fn add(&mut self, dir: &Path, source: Source, reader: impl BufRead, truncated: &mut bool) {
        let mut builder = GitignoreBuilder::new(dir);
        for (index, line) in reader.lines().enumerate() {
            let line = match line {
                Ok(line) => line,
                Err(err) => {
                    *truncated = true;
                    // A UTF-8 error consumes just this line. Keep later patterns.
                    if err.kind() == ErrorKind::InvalidData {
                        continue;
                    }
                    break;
                }
            };
            let line = if index == 0 {
                line.trim_start_matches('\u{feff}')
            } else {
                &line
            };
            if builder.add_line(None, line).is_err() {
                *truncated = true;
            }
        }
        match builder.build() {
            Ok(matcher) if !matcher.is_empty() => self.0.push(Arc::new(Rule { source, matcher })),
            Ok(_) => {}
            Err(_) => *truncated = true,
        }
    }

    pub fn included(
        &self,
        path: &Path,
        directory: bool,
        global: impl FnOnce() -> Option<bool>,
    ) -> bool {
        let Some(name) = path.file_name() else {
            return false;
        };
        if directory && skipped_directory(name) {
            return false;
        }
        // Type takes precedence over proximity. Within a type the nearest
        // matching file wins, including explicit whitelists of hidden names.
        for source in Source::PRECEDENCE {
            for rule in self.0.iter().rev().filter(|rule| rule.source == source) {
                let matched = rule.matcher.matched(path, directory);
                if !matched.is_none() {
                    return matched.is_whitelist();
                }
            }
        }
        global().unwrap_or_else(|| !name.as_encoded_bytes().starts_with(b"."))
    }

    #[cfg(not(target_os = "android"))]
    pub fn len(&self) -> usize {
        self.0.len()
    }

    #[cfg(not(target_os = "android"))]
    pub fn truncate(&mut self, len: usize) {
        self.0.truncate(len);
    }
}
