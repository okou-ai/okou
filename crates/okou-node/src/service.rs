use std::fs;
use std::io;
use std::path::{Path, PathBuf};

pub const SYSTEMD_SERVICE_NAME: &str = "okou-node.service";
pub const LAUNCHD_LABEL: &str = "ai.okou.node";

pub struct InstallOptions {
    pub executable: PathBuf,
    pub host_name: Option<String>,
}

fn validate_no_control_chars(label: &str, value: &str) -> io::Result<()> {
    if value.chars().any(|c| c.is_control()) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("{label} must not contain control characters"),
        ));
    }
    Ok(())
}

pub fn render_systemd_unit(opts: &InstallOptions) -> io::Result<String> {
    let exe_str = opts.executable.to_string_lossy();
    validate_no_control_chars("executable path", &exe_str)?;
    let mut exec_parts = vec![systemd_quote(&exe_str), "run".to_string()];
    if let Some(ref name) = opts.host_name {
        validate_no_control_chars("host name", name)?;
        exec_parts.push("--name".to_string());
        exec_parts.push(systemd_quote(name));
    }
    exec_parts.push("--service".to_owned());
    let exec_start = exec_parts.join(" ");
    Ok(format!(
        "[Unit]\n\
         Description=Okou Node Device Host\n\
         After=network-online.target\n\
         Wants=network-online.target\n\
         \n\
         [Service]\n\
         Type=simple\n\
         ExecStart={exec_start}\n\
         Restart=always\n\
         RestartSec=5\n\
         \n\
         [Install]\n\
         WantedBy=default.target\n"
    ))
}

// A LaunchAgent defaults to Aqua, which is unavailable on an SSH-only Mac.
#[derive(Clone, Copy)]
pub struct LaunchdSession {
    pub(crate) session_type: &'static str,
    pub domain: &'static str,
}

impl LaunchdSession {
    #[cfg(target_os = "macos")]
    pub fn current(label: &str) -> io::Result<Self> {
        // Reinstalling from another session must not create a second job.
        // SAFETY: getuid has no preconditions.
        let uid = unsafe { libc::getuid() };
        for name in ["Background", "Aqua"] {
            let session = Self::from_manager_name(name)?;
            let target = format!("{}/{uid}/{label}", session.domain);
            if std::process::Command::new("/bin/launchctl")
                .args(["print", &target])
                .output()?
                .status
                .success()
            {
                return Ok(session);
            }
        }
        let output = std::process::Command::new("/bin/launchctl")
            .arg("managername")
            .output()?;
        if !output.status.success() {
            return Err(io::Error::other(format!(
                "launchctl managername failed: {}",
                String::from_utf8_lossy(&output.stderr).trim()
            )));
        }
        Self::from_manager_name(String::from_utf8_lossy(&output.stdout).trim())
    }

    pub fn from_manager_name(name: &str) -> io::Result<Self> {
        match name {
            "Aqua" => Ok(Self {
                session_type: "Aqua",
                domain: "gui",
            }),
            "Background" => Ok(Self {
                session_type: "Background",
                domain: "user",
            }),
            _ => Err(io::Error::other(format!(
                "Unsupported launchd session '{name}'. Run install as the signed-in user or over SSH."
            ))),
        }
    }
}

pub fn render_launchd_plist(
    opts: &InstallOptions,
    log_dir: &Path,
    label: &str,
    session: LaunchdSession,
) -> io::Result<String> {
    let session_type = session.session_type;
    let exe_str = opts.executable.to_string_lossy().to_string();
    validate_no_control_chars("executable path", &exe_str)?;
    let mut args = vec![exe_str, "run".to_string()];
    if let Some(ref name) = opts.host_name {
        validate_no_control_chars("host name", name)?;
        args.push("--name".to_string());
        args.push(name.clone());
    }
    args.push("--service".to_owned());
    let arg_xml: String = args
        .iter()
        .map(|arg| format!("    <string>{}</string>\n", xml_escape(arg)))
        .collect();
    let stdout_path = log_dir.join("node.stdout.log");
    let stderr_path = log_dir.join("node.stderr.log");
    Ok(format!(
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n\
         <!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n\
         <plist version=\"1.0\">\n\
         <dict>\n\
           <key>Label</key>\n\
           <string>{label}</string>\n\
           <key>ProgramArguments</key>\n\
           <array>\n\
         {arg_xml}\
           </array>\n\
           <key>LimitLoadToSessionType</key>\n\
           <string>{session_type}</string>\n\
           <key>RunAtLoad</key>\n\
           <true/>\n\
           <key>KeepAlive</key>\n\
           <true/>\n\
           <key>StandardOutPath</key>\n\
           <string>{}</string>\n\
           <key>StandardErrorPath</key>\n\
           <string>{}</string>\n\
         </dict>\n\
         </plist>\n",
        xml_escape(&stdout_path.to_string_lossy()),
        xml_escape(&stderr_path.to_string_lossy()),
    ))
}

pub struct ServiceFile {
    pub path: PathBuf,
    pub name: &'static str,
}

pub fn default_config(home: &Path, path: &Path) -> bool {
    let current = home.join(".config/okou/node.json");
    path == current
        || (path == home.join(".config/okou/gateway.json")
            && matches!(current.try_exists(), Ok(false)))
}

pub fn service_file(home: &Path) -> io::Result<ServiceFile> {
    #[cfg(target_os = "macos")]
    {
        Ok(ServiceFile {
            path: home
                .join("Library/LaunchAgents")
                .join(format!("{LAUNCHD_LABEL}.plist")),
            name: LAUNCHD_LABEL,
        })
    }
    #[cfg(not(target_os = "macos"))]
    {
        Ok(ServiceFile {
            path: home.join(".config/systemd/user").join(SYSTEMD_SERVICE_NAME),
            name: SYSTEMD_SERVICE_NAME,
        })
    }
}

impl ServiceFile {
    /// A second installation (for example a private test node) must never
    /// restart the user's default service.
    pub(crate) fn uses(&self, exe: &Path) -> io::Result<bool> {
        #[cfg(not(target_os = "macos"))]
        {
            let definition = fs::read_to_string(&self.path)?;
            Ok(definition.lines().any(|line| {
                line.starts_with(&format!(
                    "ExecStart={} run ",
                    systemd_quote(&exe.to_string_lossy())
                ))
            }))
        }
        #[cfg(target_os = "macos")]
        {
            launchd_uses(&self.path, exe)
        }
    }
}

#[cfg(any(target_os = "macos", test))]
fn launchd_uses(file: &Path, exe: &Path) -> io::Result<bool> {
    let definition = plist::Value::from_file(file)
        .map_err(|error| io::Error::new(io::ErrorKind::InvalidData, error))?;
    let first = definition
        .as_dictionary()
        .and_then(|dict| dict.get("ProgramArguments"))
        .and_then(plist::Value::as_array)
        .and_then(|args| args.first())
        .and_then(plist::Value::as_string)
        .map(Path::new);
    // Only the canonical sibling refreshes the signed app (see
    // mac_bundle::service_executable). A renamed CLI is independent.
    let host = exe.with_file_name("Okou Node.app/Contents/MacOS/okou-node");
    Ok(first == Some(exe) || (exe.ends_with("okou-node") && first == Some(host.as_path())))
}

pub fn install_user_service(
    service: &ServiceFile,
    #[cfg(target_os = "macos")] home: &Path,
    opts: &InstallOptions,
    #[cfg(target_os = "macos")] session: LaunchdSession,
) -> io::Result<()> {
    if let Some(parent) = service.path.parent() {
        fs::create_dir_all(parent)?;
    }
    #[cfg(target_os = "macos")]
    let content = {
        let log_dir = home.join("Library").join("Logs").join("Okou");
        fs::create_dir_all(&log_dir)?;
        render_launchd_plist(opts, &log_dir, service.name, session)?
    };
    #[cfg(not(target_os = "macos"))]
    let content = render_systemd_unit(opts)?;

    let mut staged =
        tempfile::NamedTempFile::new_in(service.path.parent().ok_or(io::ErrorKind::InvalidInput)?)?;
    std::io::Write::write_all(&mut staged, content.as_bytes())?;
    staged.persist(&service.path).map_err(|e| e.error)?;
    Ok(())
}

fn systemd_quote(value: &str) -> String {
    let escaped = value
        .replace('\\', "\\\\")
        .replace('"', "\\\"")
        .replace('%', "%%");
    format!("\"{escaped}\"")
}

pub(crate) fn xml_escape(value: &str) -> String {
    value
        .replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('"', "&quot;")
        .replace('\'', "&apos;")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn service_ownership_matches_the_exact_install_path() {
        let home = tempfile::tempdir().unwrap();
        let exe = home.path().join("a & b/okou-node");
        let service = service_file(home.path()).unwrap();
        install_user_service(
            &service,
            #[cfg(target_os = "macos")]
            home.path(),
            &InstallOptions {
                #[cfg(target_os = "macos")]
                executable: exe.with_file_name("Okou Node.app/Contents/MacOS/okou-node"),
                #[cfg(not(target_os = "macos"))]
                executable: exe.clone(),
                host_name: Some("private".into()),
            },
            #[cfg(target_os = "macos")]
            LaunchdSession::from_manager_name("Aqua").unwrap(),
        )
        .unwrap();
        assert!(service.uses(&exe).unwrap());
        assert!(!service.uses(&exe.with_file_name("okou-node-test")).unwrap());
        assert!(!service.uses(&home.path().join("test/okou-node")).unwrap());
    }

    #[test]
    fn renders_systemd_and_launchd_files() {
        let opts = InstallOptions {
            executable: PathBuf::from("/usr/local/bin/okou-node"),
            host_name: Some("dev-box".to_string()),
        };
        let unit = render_systemd_unit(&opts).unwrap();
        assert!(unit.contains("ExecStart=\"/usr/local/bin/okou-node\" run --name \"dev-box\""));
        assert!(unit.contains("Restart=always"));

        let plist = render_launchd_plist(
            &opts,
            Path::new("/Users/test/Library/Logs/Okou"),
            LAUNCHD_LABEL,
            LaunchdSession::from_manager_name("Aqua").unwrap(),
        )
        .unwrap();
        assert!(plist.contains("<string>ai.okou.node</string>"));
        assert!(plist.contains("<string>/usr/local/bin/okou-node</string>"));
        assert!(plist.contains("<string>dev-box</string>"));
    }

    #[test]
    fn launchd_ownership_uses_the_decoded_program_path() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("node.plist");
        let exe = Path::new("/Users/A & B/okou-node");
        let host = exe.with_file_name("Okou Node.app/Contents/MacOS/okou-node");
        let definition = render_launchd_plist(
            &InstallOptions {
                executable: host,
                host_name: None,
            },
            dir.path(),
            LAUNCHD_LABEL,
            LaunchdSession::from_manager_name("Aqua").unwrap(),
        )
        .unwrap();
        fs::write(&file, definition).unwrap();
        assert!(launchd_uses(&file, exe).unwrap());
        assert!(!launchd_uses(&file, &exe.with_file_name("test-node")).unwrap());
    }

    #[test]
    fn pairs_launch_agent_session_with_bootstrap_domain() {
        let opts = InstallOptions {
            executable: PathBuf::from("/usr/local/bin/okou-node"),
            host_name: None,
        };
        for (manager, domain) in [("Background", "user"), ("Aqua", "gui")] {
            let session = LaunchdSession::from_manager_name(manager).unwrap();
            let plist =
                render_launchd_plist(&opts, Path::new("/tmp"), LAUNCHD_LABEL, session).unwrap();
            assert_eq!(session.domain, domain);
            let (_, value) = plist
                .split_once("<key>LimitLoadToSessionType</key>")
                .unwrap();
            assert!(
                value
                    .trim_start()
                    .starts_with(&format!("<string>{manager}</string>"))
            );
            assert!(plist.contains("<string>ai.okou.node</string>"));
        }
        assert!(LaunchdSession::from_manager_name("System").is_err());
    }

    #[test]
    fn rejects_newline_injection_and_escapes_systemd_specifiers() {
        let injected = InstallOptions {
            executable: PathBuf::from("/usr/local/bin/okou-node"),
            host_name: Some("box\nExecStartPost=/bin/evil".to_string()),
        };
        assert!(render_systemd_unit(&injected).is_err());

        let with_percent = InstallOptions {
            executable: PathBuf::from("/usr/local/bin/okou-node"),
            host_name: Some("dev-%u".to_string()),
        };
        let unit = render_systemd_unit(&with_percent).unwrap();
        assert!(unit.contains("--name \"dev-%%u\""));
    }
}
