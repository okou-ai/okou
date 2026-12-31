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
    dir.join("herdr-core")
        .symlink_metadata()
        .is_ok_and(|m| m.is_file() && m.permissions().mode() & 0o100 != 0)
        .then_some(dir)
}

// Replace files atomically before announcing the host.
#[cfg(bundled_agent_tools)]
pub(crate) fn install() -> io::Result<()> {
    install_into(&directory()?)
}

#[cfg(bundled_agent_tools)]
fn install_into(dir: &std::path::Path) -> io::Result<()> {
    use std::{fs, io::Write, os::unix::fs::PermissionsExt};
    crate::config::ensure_private_dir(dir)?;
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
        bundled!("herdr-core"),
    ] {
        let path = dir.join(name);
        let mode = if name == "herdr-core" { 0o700 } else { 0o600 };
        if path
            .symlink_metadata()
            .is_ok_and(|m| m.is_file() && m.permissions().mode() & 0o777 == mode)
            && fs::read(&path)? == bytes
        {
            continue;
        }
        let mut temp = tempfile::NamedTempFile::new_in(dir)?;
        temp.write_all(bytes)?;
        temp.as_file()
            .set_permissions(fs::Permissions::from_mode(mode))?;
        temp.persist(path)?;
    }
    // Previous Linux releases extracted both private package files here.
    // Leave independently installed programs and session state alone.
    let notice = dir.join("kantutani-LICENSE");
    if notice.is_file() {
        for path in [dir.join("kantutani"), notice] {
            if let Err(err) = fs::remove_file(path)
                && err.kind() != io::ErrorKind::NotFound
            {
                return Err(err);
            }
        }
    }
    Ok(())
}

#[cfg(all(test, bundled_agent_tools))]
#[test]
fn upgrade_replaces_the_private_tool_bundle() {
    use std::fs;
    let home = tempfile::tempdir().unwrap();
    let dir = home.path().join("agent-tools");
    fs::create_dir(&dir).unwrap();
    for name in ["kantutani", "kantutani-LICENSE", "herdr-core"] {
        fs::write(dir.join(name), b"previous release").unwrap();
    }
    install_into(&dir).unwrap();
    install_into(&dir).unwrap();
    let mut files: Vec<_> = fs::read_dir(&dir)
        .unwrap()
        .map(|entry| entry.unwrap().file_name())
        .collect();
    files.sort();
    assert_eq!(files, ["LICENSE", "THIRD-PARTY-NOTICES", "herdr-core"]);
    assert!(
        std::process::Command::new(dir.join("herdr-core"))
            .arg("--version")
            .output()
            .unwrap()
            .status
            .success()
    );
}
