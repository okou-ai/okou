//! Resolve our own helpers without looking up executables in the caller's PATH.
use std::{io, path::PathBuf};

#[cfg(target_os = "macos")]
fn directory() -> io::Result<PathBuf> {
    crate::doctor::mac::helpers()
}

#[cfg(bundled_agent_tools)]
fn directory() -> io::Result<PathBuf> {
    Ok(crate::config::home_dir()?.join(".local/share/okou/agent-tools"))
}

#[cfg(not(any(bundled_agent_tools, target_os = "macos")))]
fn directory() -> io::Result<PathBuf> {
    Err(io::ErrorKind::Unsupported.into())
}

pub(crate) fn tools() -> Option<PathBuf> {
    use std::os::unix::fs::PermissionsExt;
    let dir = directory().ok()?;
    ["kantutani", "herdr-core"]
        .iter()
        .all(|name| {
            dir.join(name)
                .symlink_metadata()
                .is_ok_and(|m| m.is_file() && m.permissions().mode() & 0o100 != 0)
        })
        .then_some(dir)
}

// Standalone Linux updates replace one executable. Keep hook paths stable
// across updates, replacing each file atomically before announcing the host.
#[cfg(bundled_agent_tools)]
pub(crate) fn install() -> io::Result<()> {
    use std::{fs, io::Write, os::unix::fs::PermissionsExt};
    let dir = directory()?;
    crate::config::ensure_private_dir(&dir)?;
    macro_rules! bundled {
        ($name:literal) => {
            (
                $name,
                include_bytes!(concat!(env!("OKOU_AGENT_TOOLS"), "/", $name)).as_slice(),
            )
        };
    }
    for (name, bytes) in [
        bundled!("LICENSE"),
        bundled!("THIRD-PARTY-NOTICES"),
        bundled!("kantutani-LICENSE"),
        bundled!("herdr-core"),
        bundled!("kantutani"),
    ] {
        let path = dir.join(name);
        let mode = if matches!(name, "kantutani" | "herdr-core") {
            0o700
        } else {
            0o600
        };
        if path
            .symlink_metadata()
            .is_ok_and(|m| m.is_file() && m.permissions().mode() & 0o777 == mode)
            && fs::read(&path)? == bytes
        {
            continue;
        }
        let mut temp = tempfile::NamedTempFile::new_in(&dir)?;
        temp.write_all(bytes)?;
        temp.as_file()
            .set_permissions(fs::Permissions::from_mode(mode))?;
        temp.persist(path)?;
    }
    Ok(())
}
