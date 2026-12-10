use std::collections::BTreeSet;
use std::ffi::OsStr;
use std::fs::Permissions;
use std::io::{self, Read, Write};
use std::os::unix::fs::{MetadataExt, PermissionsExt};
use std::path::{Path, PathBuf};

use base64::{Engine, engine::general_purpose::STANDARD};
use guest_contracts::ephemeral_exec::{
    EPHEMERAL_EXEC_MAX_CAPTURE_FILE_BYTES, EPHEMERAL_EXEC_MAX_CAPTURE_FILES,
    EPHEMERAL_EXEC_MAX_INPUT_FILE_BYTES, EPHEMERAL_EXEC_MAX_INPUT_FILES, EphemeralExecCapturedFile,
    EphemeralExecInputFile, EphemeralExecRequest,
};
use uuid::Uuid;

use super::invalid_request;
use crate::nofollow_fs::Dir;

const MAX_PATH_BYTES: usize = 1024;
const MAX_COMPONENT_BYTES: usize = 255;
const MAX_PATH_DEPTH: usize = 16;

pub(super) fn validate_paths(request: &EphemeralExecRequest) -> io::Result<()> {
    if request.files.len() > EPHEMERAL_EXEC_MAX_INPUT_FILES
        || request.capture.files.len() > EPHEMERAL_EXEC_MAX_CAPTURE_FILES
    {
        return Err(invalid_request());
    }
    let mut input_paths = BTreeSet::new();
    for file in &request.files {
        if !matches!(file.mode, 0o600 | 0o700)
            || !valid_relative_path(&file.path)
            || !input_paths.insert(file.path.as_str())
        {
            return Err(invalid_request());
        }
    }
    let mut output_paths = BTreeSet::new();
    for path in &request.capture.files {
        if !valid_relative_path(path) || !output_paths.insert(path.as_str()) {
            return Err(invalid_request());
        }
    }
    Ok(())
}

fn valid_relative_path(path: &str) -> bool {
    if path.len() > MAX_PATH_BYTES || path.contains(['\0', '\\']) {
        return false;
    }
    let mut parts = path.split('/');
    parts.clone().count() <= MAX_PATH_DEPTH
        && parts.all(|part| {
            !part.is_empty() && part != "." && part != ".." && part.len() <= MAX_COMPONENT_BYTES
        })
}

pub(super) struct InputFile<'a> {
    path: &'a str,
    mode: u32,
    bytes: Vec<u8>,
}

pub(super) fn decode_inputs(files: &[EphemeralExecInputFile]) -> io::Result<Vec<InputFile<'_>>> {
    let mut remaining = EPHEMERAL_EXEC_MAX_INPUT_FILE_BYTES;
    files
        .iter()
        .map(|file| {
            let bytes = STANDARD
                .decode(&file.content_base64)
                .map_err(|_| invalid_request())?;
            remaining = remaining
                .checked_sub(bytes.len())
                .ok_or_else(invalid_request)?;
            Ok(InputFile {
                path: &file.path,
                mode: file.mode,
                bytes,
            })
        })
        .collect()
}

pub(super) struct TaskDirectory {
    parent: Dir,
    root: Dir,
    name: String,
    path: PathBuf,
}

impl TaskDirectory {
    pub(super) fn create(task_id: Uuid) -> io::Result<Self> {
        let tmp = Path::new("/tmp");
        let parent = Dir::open(tmp)?;
        let name = format!("okou-ephemeral-{task_id}");
        let root = parent.create_new_child_dir(OsStr::new(&name))?;
        let path = tmp.join(&name);
        Ok(Self {
            parent,
            root,
            name,
            path,
        })
    }

    pub(super) fn path(&self) -> &Path {
        &self.path
    }

    pub(super) fn write_inputs(&self, files: Vec<InputFile<'_>>) -> io::Result<()> {
        for file in files {
            let (directory, leaf) = self.open_parent(file.path, true)?;
            let temp_name = format!(".okou-input-{}", Uuid::new_v4());
            let temp = OsStr::new(&temp_name);
            let mut writer = directory.create_child_file(temp)?;
            writer.write_all(&file.bytes)?;
            writer.set_permissions(Permissions::from_mode(file.mode))?;
            directory.rename_child(temp, leaf)?;
        }
        Ok(())
    }

    pub(super) fn capture(&self, paths: &[String]) -> io::Result<Vec<EphemeralExecCapturedFile>> {
        let mut remaining = EPHEMERAL_EXEC_MAX_CAPTURE_FILE_BYTES;
        paths
            .iter()
            .map(|path| {
                let mut captured = EphemeralExecCapturedFile {
                    path: path.clone(),
                    content_base64: None,
                    truncated: false,
                };
                let file = self
                    .open_parent(path, false)
                    .and_then(|(directory, leaf)| directory.open_child_file(leaf));
                let file = match file {
                    Ok(file) => file,
                    Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(captured),
                    Err(error) => return Err(error),
                };
                let metadata = file.metadata()?;
                if !metadata.is_file() || metadata.nlink() != 1 {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        "unsafe captured file",
                    ));
                }
                let mut bytes = Vec::new();
                file.take((remaining + 1) as u64).read_to_end(&mut bytes)?;
                captured.truncated = bytes.len() > remaining;
                bytes.truncate(remaining);
                remaining -= bytes.len();
                captured.content_base64 = Some(STANDARD.encode(bytes));
                Ok(captured)
            })
            .collect()
    }

    pub(super) fn remove(self) -> io::Result<()> {
        let identity = self.root.identity()?;
        self.root.remove_children_except(&[], identity, &[])?;
        let name = OsStr::new(&self.name);
        if self.parent.open_child_dir(name)?.identity()? != identity {
            return Err(io::Error::other("ephemeral task directory changed"));
        }
        self.parent.unlink_child_dir(name)
    }

    fn open_parent<'a>(&self, path: &'a str, create: bool) -> io::Result<(Dir, &'a OsStr)> {
        let mut directory = self.root.try_clone()?;
        let (parents, leaf) = path
            .rsplit_once('/')
            .map_or((None, path), |(parents, leaf)| (Some(parents), leaf));
        if let Some(parents) = parents {
            for parent in parents.split('/').map(OsStr::new) {
                directory = if create {
                    directory.create_child_dir(parent)?
                } else {
                    directory.open_child_dir(parent)?
                };
            }
        }
        Ok((directory, OsStr::new(leaf)))
    }
}
