//! Both plain run and run --service enter the app. Only service mode
//! updates the attested outer CLI, leaving the signed bundle intact.
use std::io;
use std::os::unix::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::Command;

const HOST: &str = "Okou Node.app/Contents/MacOS/okou-node";

pub fn service_executable() -> io::Result<PathBuf> {
    let exe = std::env::current_exe()?;
    if exe.ends_with(HOST) {
        let dir = exe.ancestors().nth(4).ok_or(io::ErrorKind::NotFound)?;
        return Ok(dir.join("okou-node"));
    }
    Ok(exe)
}

#[cfg(bundled_node_app)]
const ARCHIVE: &[u8] = include_bytes!(env!("OKOU_NODE_APP_ZIP"));
#[cfg(bundled_node_app)]
const APP: &str = "Okou Node.app";

#[cfg(bundled_node_app)]
fn verify_app(path: &Path) -> io::Result<bool> {
    use okou_node::config::NODE_VERSION;
    okou_node::update::verify_signature(path, "ai.okou.node", "Okou Node.app")?;
    let version = Command::new("/usr/bin/plutil")
        .args(["-extract", "CFBundleShortVersionString", "raw", "-o", "-"])
        .arg(path.join("Contents/Info.plist"))
        .output()?;
    Ok(version.status.success() && version.stdout.trim_ascii() == NODE_VERSION.as_bytes())
}

#[cfg(bundled_node_app)]
fn unpack_and_verify(temp: &Path) -> io::Result<PathBuf> {
    let archive = temp.join("app.zip");
    std::fs::write(&archive, ARCHIVE)?;
    let staged = temp.join(APP);
    let unpack = Command::new("/usr/bin/ditto")
        .args(["-x", "-k"])
        .arg(&archive)
        .arg(temp)
        .stdout(std::process::Stdio::null())
        .status()?;
    if !unpack.success() || !verify_app(&staged)? {
        return Err(io::Error::other("Cannot verify packaged Okou Node.app"));
    }
    Ok(staged)
}

/// Verify the embedded `Okou Node.app` in an isolated temporary directory
/// without touching any live installation.
#[cfg(bundled_node_app)]
pub fn verify_bundled_app() -> io::Result<()> {
    let temp = tempfile::tempdir()?;
    let _ = unpack_and_verify(temp.path())?;
    Ok(())
}

#[cfg(bundled_node_app)]
pub fn prepare() -> io::Result<PathBuf> {
    use std::ffi::CString;
    use std::fs;
    use std::os::unix::ffi::OsStrExt;

    let cli = std::env::current_exe()?;
    let root = cli.parent().ok_or(io::ErrorKind::NotFound)?;
    let app = root.join(APP);
    let exists = app.try_exists()?;
    if !exists || !verify_app(&app)? {
        let temp = tempfile::tempdir_in(root)?;
        let staged = unpack_and_verify(temp.path())?;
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
    Ok(root.join(HOST))
}

fn enter(host: &Path) -> io::Result<()> {
    Err(Command::new(host).args(std::env::args_os().skip(1)).exec())
}

#[cfg(bundled_node_app)]
pub fn install_host() -> io::Result<PathBuf> {
    let cli = std::env::current_exe()?;
    if cli.file_name().is_none_or(|name| name != "okou-node") {
        return Err(io::Error::other(
            "Install the release binary as okou-node next to Okou Node.app before installing the service",
        ));
    }
    okou_node::update::verify_cli(&cli)?;
    prepare()
}

#[cfg(bundled_node_app)]
pub fn start(_service: bool) -> io::Result<()> {
    enter(&prepare()?)
}

// launchd must start the signed app directly: macOS retains the initial
// executable's identity for TCC across exec. Only the CLI carries the archive.
// Ask it to verify/refresh the bundle after a live update, without making
// the CLI the responsible process for the service.
#[cfg(not(bundled_node_app))]
pub fn start(service: bool) -> io::Result<()> {
    use std::os::unix::fs::MetadataExt;
    let host = std::env::current_exe()?;
    if !service || !host.ends_with(HOST) {
        return Ok(());
    }
    let cli = service_executable()?;
    let inode = host.metadata()?.ino();
    okou_node::update::verify_cli(&cli)?;
    if !Command::new(cli).arg("prepare-app").status()?.success() {
        return Err(io::Error::other("Cannot prepare signed Okou Node.app"));
    }
    if host.metadata()?.ino() != inode {
        return enter(&host);
    }
    Ok(())
}
