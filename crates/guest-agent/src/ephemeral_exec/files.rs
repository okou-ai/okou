use std::ffi::OsStr;
use std::fs::Permissions;
use std::io::{self, Read, Write};
use std::os::unix::fs::{MetadataExt, PermissionsExt};
use std::path::{Path, PathBuf};

use base64::{Engine, engine::general_purpose::STANDARD};
use guest_contracts::ephemeral_exec::{
    EPHEMERAL_EXEC_MAX_CAPTURE_FILE_BYTES, EphemeralExecCapturedFile, EphemeralExecInputFile,
};
use uuid::Uuid;

use crate::nofollow_fs::Dir;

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

    pub(super) fn write_inputs<'a>(
        &self,
        files: impl IntoIterator<Item = (&'a EphemeralExecInputFile, Vec<u8>)>,
    ) -> io::Result<()> {
        for (file, bytes) in files {
            let (directory, leaf) = self.open_parent(&file.path, true)?;
            let temp_name = format!(".okou-input-{}", Uuid::new_v4());
            let temp = OsStr::new(&temp_name);
            let mut writer = directory.create_child_file(temp)?;
            writer.write_all(&bytes)?;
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
