//! On-demand copying and validation of observed CLI Sessions from a quiescent Home.
//!
//! The caller owns the freeze or isolated snapshot and decides when to publish.
//! This module applies no total-size cap and no pruning policy.

use crate::cli_agent_session_id::is_valid_cli_agent_session_id;
use crate::nofollow_fs::{Dir, FileIdentity, file_identity};
use crate::session_source::SessionSource;
use sha2::{Digest, Sha256};
use std::ffi::OsStr;
use std::fs::File;
use std::io::{self, BufReader, Read};
use std::os::unix::fs::{MetadataExt, OpenOptionsExt, PermissionsExt};
use std::path::{Path, PathBuf};
use tempfile::TempDir;

mod jsonl;
mod pi;
mod select;
mod sqlite;

#[cfg(test)]
mod tests;

/// A private snapshot of the observed Session files. Dropping it discards the unpublished copy.
pub struct SessionCopy {
    /// Contains only the selected history at its original Home-relative location.
    pub home: TempDir,
    /// Path relative to the root of the clean Home.
    pub relative_path: PathBuf,
    /// Length of the staged file as stored on disk, including any original compression.
    pub bytes: u64,
    /// Decoded byte length verified during source-format validation (equals `bytes` when uncompressed).
    pub decoded_bytes: u64,
    /// SHA-256 of the staged file as stored.
    pub sha256: [u8; 32],
}

/// One canonical Session discovered inside a Home root across any supported CLI.
#[derive(Clone, Eq, PartialEq)]
pub struct DiscoveredSession {
    /// Home-relative path to the main Session file.
    pub relative_path: PathBuf,
    /// Native source identity suitable for [`SessionSource::copy_to`].
    pub source: SessionSource,
}

/// Discover all canonical Session files present in `home` across Claude Code, Codex, Pi,
/// and Antigravity without following symlinks or crossing mount boundaries.
pub fn discover_session_sources(home: &Path) -> io::Result<Vec<DiscoveredSession>> {
    let root = Dir::open_absolute(home)?;
    let discovered = select::discover(&root)?;
    Ok(discovered
        .into_iter()
        .map(|(relative_path, source)| DiscoveredSession {
            relative_path,
            source,
        })
        .collect())
}

/// Parse a Codex rollout filename and return its canonical thread UUID if it matches.
#[must_use]
pub fn codex_rollout_thread_id(file_name: &str) -> Option<String> {
    select::rollout_thread(file_name).map(crate::codex_thread_id::CodexThreadId::into_string)
}

fn invalid() -> io::Error {
    io::Error::new(
        io::ErrorKind::InvalidData,
        "invalid or changed session source",
    )
}

impl SessionSource {
    /// Copy the observed Session into a new private directory on a separate trusted tree.
    ///
    /// Success verifies file identity and source format, consolidates Antigravity SQLite WAL
    /// frames into a standalone database, and computes stored length, decoded length, and
    /// SHA-256 digest without imposing a size cap or pruning policy. The CLI still decides
    /// which Session to resume. The source must have no concurrent writers. Never publish
    /// the result if the enclosing Home generation changes. Run on a blocking worker.
    pub fn copy_to(&self, home: &Path, destination: &Path) -> io::Result<SessionCopy> {
        let source = SourceFiles::open(home, self)?;
        Dir::open_absolute(destination)?;
        let staged = tempfile::Builder::new()
            .permissions(std::fs::Permissions::from_mode(0o700))
            .tempdir_in(destination)?;
        let path = staged.path().join(&source.relative_path);
        let parent = path.parent().ok_or_else(invalid)?;
        std::fs::create_dir_all(parent)?;
        source.main.copy(&path)?;
        if matches!(self, Self::Antigravity(_)) {
            // An empty WAL has no frames and SQLite may leave it behind in
            // rollback mode. Keep its source stamp for the final recheck.
            let wal = source.wal.as_ref().filter(|file| file.stamp.len != 0);
            if let Some(wal) = wal {
                wal.copy(&sidecar(&path, "-wal"))?;
            }
            sqlite::consolidate(&path, wal)?;
        }

        let file = File::open(&path)?;
        file.set_modified(source.main.file.metadata()?.modified()?)?;
        let bytes = file.metadata()?.len();
        let mut input = HashingReader {
            file,
            hash: Sha256::new(),
            read: 0,
        };
        let decoded_bytes = match self {
            Self::ClaudeCode(id) => {
                jsonl::validate_claude(BufReader::new(&mut input), id)?;
                bytes
            }
            Self::Codex(id) if path.extension() == Some(OsStr::new("zst")) => {
                let decoded = zstd::stream::read::Decoder::new(&mut input)?;
                let mut counted = CountingReader {
                    inner: decoded,
                    count: 0,
                };
                jsonl::validate_codex(BufReader::new(&mut counted), id)?;
                counted.count
            }
            Self::Codex(id) => {
                jsonl::validate_codex(BufReader::new(&mut input), id)?;
                bytes
            }
            Self::Pi { id, .. } => {
                pi::validate(BufReader::new(&mut input), id, staged.path())?;
                bytes
            }
            Self::Antigravity(_) => {
                io::copy(&mut input, &mut io::sink())?;
                bytes
            }
        };
        if input.read != bytes {
            return Err(invalid());
        }
        source.recheck(home, self)?;
        Ok(SessionCopy {
            home: staged,
            relative_path: source.relative_path,
            bytes,
            decoded_bytes,
            sha256: input.hash.finalize().into(),
        })
    }

    pub(crate) fn id(&self) -> io::Result<&str> {
        let id = match self {
            Self::ClaudeCode(id)
            | Self::Codex(id)
            | Self::Pi { id, .. }
            | Self::Antigravity(id) => id,
        };
        is_valid_cli_agent_session_id(id)
            .then_some(id.as_str())
            .ok_or_else(invalid)
    }
}

// Digest the exact stored bytes during validation, before any decompression.
struct HashingReader {
    file: File,
    hash: Sha256,
    read: u64,
}

impl Read for HashingReader {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.file.read(buf)?;
        self.hash.update(buf.get(..n).ok_or_else(invalid)?);
        self.read += n as u64;
        Ok(n)
    }
}

struct CountingReader<R> {
    inner: R,
    count: u64,
}

impl<R: Read> Read for CountingReader<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.inner.read(buf)?;
        self.count = self.count.checked_add(n as u64).ok_or_else(invalid)?;
        Ok(n)
    }
}

fn sidecar(path: &Path, suffix: &str) -> PathBuf {
    let mut name = path.as_os_str().to_owned();
    name.push(suffix);
    name.into()
}

#[derive(PartialEq, Eq)]
struct Stamp {
    identity: FileIdentity,
    len: u64,
    modified: (i64, i64),
    changed: (i64, i64),
}

struct SourceFile {
    file: File,
    stamp: Stamp,
}

impl SourceFile {
    fn open(parent: &Dir, name: &OsStr, mount: FileIdentity) -> io::Result<Self> {
        let file = parent.open_child_file(name)?;
        let identity = file_identity(&file)?;
        identity.ensure_same_mount(mount)?;
        let meta = file.metadata()?;
        if !meta.is_file() || meta.nlink() != 1 {
            return Err(invalid());
        }
        let stamp = Stamp {
            identity,
            len: meta.len(),
            modified: (meta.mtime(), meta.mtime_nsec()),
            changed: (meta.ctime(), meta.ctime_nsec()),
        };
        Ok(Self { file, stamp })
    }

    fn copy(&self, target: &Path) -> io::Result<()> {
        let mut output = File::options()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .open(target)?;
        if io::copy(&mut (&self.file).take(self.stamp.len), &mut output)? != self.stamp.len {
            return Err(invalid());
        }
        Ok(())
    }
}

struct SourceFiles {
    relative_path: PathBuf,
    main: SourceFile,
    wal: Option<SourceFile>,
}

impl SourceFiles {
    fn open(home: &Path, source: &SessionSource) -> io::Result<Self> {
        let root = Dir::open_absolute(home)?;
        let mount = root.identity()?;
        let relative_path = select::path(&root, source)?;
        let parent = select::directory(&root, relative_path.parent().ok_or_else(invalid)?)?;
        let name = relative_path.file_name().ok_or_else(invalid)?;
        let main = SourceFile::open(&parent, name, mount)?;
        if main.stamp.len == 0 {
            return Err(invalid());
        }
        let mut wal = None;
        if matches!(source, SessionSource::Antigravity(_)) {
            let optional = |suffix| {
                let leaf = sidecar(Path::new(name), suffix);
                match SourceFile::open(&parent, leaf.as_os_str(), mount) {
                    Ok(file) => Ok(Some(file)),
                    Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(None),
                    Err(err) => Err(err),
                }
            };
            // A rollback journal can need recovery. Never replay one from an
            // untrusted Home. SQLite rebuilds the transient shared memory index.
            if optional("-journal")?.is_some_and(|file| file.stamp.len != 0) {
                return Err(invalid());
            }
            wal = optional("-wal")?;
        }
        Ok(Self {
            relative_path,
            main,
            wal,
        })
    }

    fn recheck(&self, home: &Path, source: &SessionSource) -> io::Result<()> {
        // Re-resolve the names too. A pinned fd can outlive a replacement or a
        // newly ambiguous Codex rollout, and a previously empty WAL can appear.
        let current = Self::open(home, source)?;
        if current.relative_path != self.relative_path
            || current.main.stamp != self.main.stamp
            || current.wal.as_ref().map(|f| &f.stamp) != self.wal.as_ref().map(|f| &f.stamp)
        {
            return Err(invalid());
        }
        Ok(())
    }
}
