//! Isolated disposable workspace for one subscription-usage probe.
//!
//! Creates sibling `home/`, `codex-home/`, `claude-config/`, `tmp/`, and `cwd/`
//! directories under a private `0o700` root so the probe never touches user
//! sessions, config, or working directories, and removes the tree safely without
//! following symlinks even if a child leaves restrictive permissions behind.

use std::io;
use std::path::{Path, PathBuf};

use uuid::Uuid;

#[cfg(target_os = "linux")]
use std::ffi::OsStr;

#[cfg(target_os = "linux")]
use crate::nofollow_fs::Dir;

const WORKSPACE_PREFIX: &str = "okou-sub-usage-";

pub(super) struct IsolatedWorkspace {
    #[cfg(target_os = "linux")]
    parent: Dir,
    #[cfg(target_os = "linux")]
    root: Dir,
    #[cfg(target_os = "linux")]
    name: String,
    #[cfg(not(target_os = "linux"))]
    root_path: PathBuf,
    home_dir: PathBuf,
    codex_home_dir: PathBuf,
    claude_config_dir: PathBuf,
    tmp_dir: PathBuf,
    cwd_dir: PathBuf,
    removed: bool,
}

impl IsolatedWorkspace {
    pub(super) fn create(parent_dir: &Path) -> io::Result<Self> {
        let name = format!("{WORKSPACE_PREFIX}{}", Uuid::new_v4());
        let root_path = parent_dir.join(&name);
        let home_dir = root_path.join("home");
        let codex_home_dir = root_path.join("codex-home");
        let claude_config_dir = root_path.join("claude-config");
        let tmp_dir = root_path.join("tmp");
        let cwd_dir = root_path.join("cwd");

        #[cfg(target_os = "linux")]
        {
            let parent = Dir::open(parent_dir)?;
            let root = parent.create_new_child_dir(OsStr::new(&name))?;
            let create_children = || -> io::Result<()> {
                let _ = root.create_new_child_dir(OsStr::new("home"))?;
                let _ = root.create_new_child_dir(OsStr::new("codex-home"))?;
                let _ = root.create_new_child_dir(OsStr::new("claude-config"))?;
                let _ = root.create_new_child_dir(OsStr::new("tmp"))?;
                let _ = root.create_new_child_dir(OsStr::new("cwd"))?;
                Ok(())
            };
            if let Err(error) = create_children() {
                let _ = remove_linux_tree(&parent, &root, &name);
                return Err(error);
            }
            Ok(Self {
                parent,
                root,
                name,
                home_dir,
                codex_home_dir,
                claude_config_dir,
                tmp_dir,
                cwd_dir,
                removed: false,
            })
        }

        #[cfg(not(target_os = "linux"))]
        {
            std::fs::create_dir(&root_path)?;
            let create_children = || -> io::Result<()> {
                std::fs::create_dir(&home_dir)?;
                std::fs::create_dir(&codex_home_dir)?;
                std::fs::create_dir(&claude_config_dir)?;
                std::fs::create_dir(&tmp_dir)?;
                std::fs::create_dir(&cwd_dir)?;
                Ok(())
            };
            if let Err(error) = create_children() {
                let _ = std::fs::remove_dir_all(&root_path);
                return Err(error);
            }
            Ok(Self {
                root_path,
                home_dir,
                codex_home_dir,
                claude_config_dir,
                tmp_dir,
                cwd_dir,
                removed: false,
            })
        }
    }

    pub(super) fn home_dir(&self) -> &Path {
        &self.home_dir
    }

    pub(super) fn codex_home_dir(&self) -> &Path {
        &self.codex_home_dir
    }

    pub(super) fn claude_config_dir(&self) -> &Path {
        &self.claude_config_dir
    }

    pub(super) fn tmp_dir(&self) -> &Path {
        &self.tmp_dir
    }

    pub(super) fn cwd_dir(&self) -> &Path {
        &self.cwd_dir
    }

    pub(super) fn remove(mut self) -> io::Result<()> {
        self.remove_inner()
    }

    fn remove_inner(&mut self) -> io::Result<()> {
        if self.removed {
            return Ok(());
        }
        self.removed = true;
        #[cfg(target_os = "linux")]
        {
            remove_linux_tree(&self.parent, &self.root, &self.name)
        }
        #[cfg(not(target_os = "linux"))]
        {
            match std::fs::remove_dir_all(&self.root_path) {
                Ok(()) => Ok(()),
                Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(()),
                Err(error) => Err(error),
            }
        }
    }
}

impl Drop for IsolatedWorkspace {
    fn drop(&mut self) {
        let _ = self.remove_inner();
    }
}

#[cfg(target_os = "linux")]
fn remove_linux_tree(parent: &Dir, root: &Dir, name: &str) -> io::Result<()> {
    let identity = root.remove_disposable_children()?;
    let child_name = OsStr::new(name);
    if parent.open_child_dir(child_name)?.identity()? != identity {
        return Err(io::Error::other(
            "subscription usage workspace directory changed",
        ));
    }
    parent.unlink_child_dir(child_name)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn creates_isolated_sibling_dirs_and_cleans_up_restrictive_permissions() {
        let temp = tempfile::tempdir().unwrap();
        let workspace = IsolatedWorkspace::create(temp.path()).unwrap();
        let root_path = workspace.home_dir().parent().unwrap().to_path_buf();

        assert!(workspace.home_dir().is_dir());
        assert!(workspace.codex_home_dir().is_dir());
        assert!(workspace.claude_config_dir().is_dir());
        assert!(workspace.tmp_dir().is_dir());
        assert!(workspace.cwd_dir().is_dir());
        assert!(!workspace.codex_home_dir().starts_with(workspace.tmp_dir()));
        assert!(
            !workspace
                .claude_config_dir()
                .starts_with(workspace.tmp_dir())
        );

        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let locked_dir = workspace.codex_home_dir().join("locked");
            std::fs::create_dir(&locked_dir).unwrap();
            std::fs::write(locked_dir.join("data"), b"x").unwrap();
            std::fs::set_permissions(&locked_dir, std::fs::Permissions::from_mode(0o000)).unwrap();
        }

        workspace.remove().unwrap();
        assert!(!root_path.exists());
    }
}
