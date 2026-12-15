//! Keep the update supervisor on the attested outer CLI. Only the launchd
//! service enters the app, so live worker swaps never mutate a signed bundle.
use std::io;
use std::path::PathBuf;

pub fn service_executable() -> io::Result<PathBuf> {
    let exe = std::env::current_exe()?;
    if exe.ends_with("Okou Node.app/Contents/MacOS/okou-node") {
        let dir = exe.ancestors().nth(4).ok_or(io::ErrorKind::NotFound)?;
        return Ok(dir.join("okou-node"));
    }
    Ok(exe)
}

#[cfg(bundled_node_app)]
pub fn enter() -> io::Result<()> {
    use okou_node::config::NODE_VERSION;
    use std::ffi::CString;
    use std::fs;
    use std::os::unix::{ffi::OsStrExt, process::CommandExt};
    use std::path::Path;
    use std::process::Command;
    const ARCHIVE: &[u8] = include_bytes!(env!("OKOU_NODE_APP_ZIP"));
    const APP: &str = "Okou Node.app";

    fn verify(path: &Path) -> io::Result<bool> {
        let result=Command::new("/usr/bin/codesign")
            .args(["--verify","--deep","--strict","-R=anchor apple generic and identifier \"ai.okou.node\" and certificate leaf[subject.OU] = \"C5UWSXYB67\""])
            .arg(path).status()?;
        if !result.success() {
            return Err(io::Error::other("Invalid Okou Node.app signature"));
        }
        let version = Command::new("/usr/bin/plutil")
            .args(["-extract", "CFBundleShortVersionString", "raw", "-o", "-"])
            .arg(path.join("Contents/Info.plist"))
            .output()?;
        Ok(version.status.success() && version.stdout.trim_ascii() == NODE_VERSION.as_bytes())
    }

    let cli = std::env::current_exe()?;
    let root = cli.parent().ok_or(io::ErrorKind::NotFound)?;
    let app = root.join(APP);
    let exists = app.try_exists()?;
    if !exists || !verify(&app)? {
        let temp = tempfile::tempdir_in(root)?;
        let archive = temp.path().join("app.zip");
        fs::write(&archive, ARCHIVE)?;
        let staged = temp.path().join(APP);
        let unpack = Command::new("/usr/bin/ditto")
            .args(["-x", "-k"])
            .arg(&archive)
            .arg(temp.path())
            .status()?;
        if !unpack.success() || !verify(&staged)? {
            return Err(io::Error::other("Cannot verify packaged Okou Node.app"));
        }
        if exists {
            let from = CString::new(staged.as_os_str().as_bytes())?;
            let to = CString::new(app.as_os_str().as_bytes())?;
            // SAFETY: both paths are live NUL-terminated strings on one filesystem.
            if unsafe { libc::renamex_np(from.as_ptr(), to.as_ptr(), libc::RENAME_SWAP) } != 0 {
                return Err(io::Error::last_os_error());
            }
        } else {
            fs::rename(staged, &app)?;
        }
    }
    Err(Command::new(app.join("Contents/MacOS/okou-node"))
        .args(std::env::args_os().skip(1))
        .exec())
}
