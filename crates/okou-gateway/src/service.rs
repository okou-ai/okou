use std::fs;
use std::io;
use std::path::{Path, PathBuf};

pub const SYSTEMD_SERVICE_NAME: &str = "okou-gateway.service";
pub const LAUNCHD_LABEL: &str = "ai.okou.gateway";

pub struct InstallOptions {
    pub executable: PathBuf,
    pub host_name: Option<String>,
    pub no_shell: bool,
    pub allow_dir: Option<PathBuf>,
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
    if opts.no_shell {
        exec_parts.push("--no-shell".to_string());
    }
    if let Some(ref name) = opts.host_name {
        validate_no_control_chars("host name", name)?;
        exec_parts.push("--name".to_string());
        exec_parts.push(systemd_quote(name));
    }
    if let Some(ref dir) = opts.allow_dir {
        let dir_str = dir.to_string_lossy();
        validate_no_control_chars("allowed directory", &dir_str)?;
        exec_parts.push("--allow-dir".to_string());
        exec_parts.push(systemd_quote(&dir_str));
    }
    let exec_start = exec_parts.join(" ");
    Ok(format!(
        "[Unit]\n\
         Description=Okou Gateway Device Host\n\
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

pub fn render_launchd_plist(opts: &InstallOptions, log_dir: &Path) -> io::Result<String> {
    let exe_str = opts.executable.to_string_lossy().to_string();
    validate_no_control_chars("executable path", &exe_str)?;
    let mut args = vec![exe_str, "run".to_string()];
    if opts.no_shell {
        args.push("--no-shell".to_string());
    }
    if let Some(ref name) = opts.host_name {
        validate_no_control_chars("host name", name)?;
        args.push("--name".to_string());
        args.push(name.clone());
    }
    if let Some(ref dir) = opts.allow_dir {
        let dir_str = dir.to_string_lossy().to_string();
        validate_no_control_chars("allowed directory", &dir_str)?;
        args.push("--allow-dir".to_string());
        args.push(dir_str);
    }
    let arg_xml: String = args
        .iter()
        .map(|arg| format!("    <string>{}</string>\n", xml_escape(arg)))
        .collect();
    let stdout_path = log_dir.join("gateway.stdout.log");
    let stderr_path = log_dir.join("gateway.stderr.log");
    Ok(format!(
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n\
         <!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n\
         <plist version=\"1.0\">\n\
         <dict>\n\
           <key>Label</key>\n\
           <string>{LAUNCHD_LABEL}</string>\n\
           <key>ProgramArguments</key>\n\
           <array>\n\
         {arg_xml}\
           </array>\n\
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

pub fn service_file_path(home: &Path) -> PathBuf {
    #[cfg(target_os = "macos")]
    {
        home.join("Library")
            .join("LaunchAgents")
            .join(format!("{LAUNCHD_LABEL}.plist"))
    }
    #[cfg(not(target_os = "macos"))]
    {
        home.join(".config")
            .join("systemd")
            .join("user")
            .join(SYSTEMD_SERVICE_NAME)
    }
}

pub fn install_user_service(home: &Path, opts: &InstallOptions) -> io::Result<PathBuf> {
    let path = service_file_path(home);
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
    }
    #[cfg(target_os = "macos")]
    let content = {
        let log_dir = home.join("Library").join("Logs").join("Okou");
        fs::create_dir_all(&log_dir)?;
        render_launchd_plist(opts, &log_dir)?
    };
    #[cfg(not(target_os = "macos"))]
    let content = render_systemd_unit(opts)?;

    fs::write(&path, content)?;
    Ok(path)
}

pub fn uninstall_user_service(home: &Path) -> io::Result<Option<PathBuf>> {
    let path = service_file_path(home);
    match fs::remove_file(&path) {
        Ok(()) => Ok(Some(path)),
        Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(err) => Err(err),
    }
}

fn systemd_quote(value: &str) -> String {
    let escaped = value
        .replace('\\', "\\\\")
        .replace('"', "\\\"")
        .replace('%', "%%");
    format!("\"{escaped}\"")
}

fn xml_escape(value: &str) -> String {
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
    fn renders_systemd_and_launchd_files() {
        let opts = InstallOptions {
            executable: PathBuf::from("/usr/local/bin/okou-gateway"),
            host_name: Some("dev-box".to_string()),
            no_shell: false,
            allow_dir: None,
        };
        let unit = render_systemd_unit(&opts).unwrap();
        assert!(unit.contains("ExecStart=\"/usr/local/bin/okou-gateway\" run --name \"dev-box\""));
        assert!(unit.contains("Restart=always"));

        let plist =
            render_launchd_plist(&opts, Path::new("/Users/test/Library/Logs/Okou")).unwrap();
        assert!(plist.contains("<string>ai.okou.gateway</string>"));
        assert!(plist.contains("<string>/usr/local/bin/okou-gateway</string>"));
        assert!(plist.contains("<string>dev-box</string>"));
    }

    #[test]
    fn rejects_newline_injection_and_escapes_systemd_specifiers() {
        let injected = InstallOptions {
            executable: PathBuf::from("/usr/local/bin/okou-gateway"),
            host_name: Some("box\nExecStartPost=/bin/evil".to_string()),
            no_shell: false,
            allow_dir: None,
        };
        assert!(render_systemd_unit(&injected).is_err());

        let with_percent = InstallOptions {
            executable: PathBuf::from("/usr/local/bin/okou-gateway"),
            host_name: Some("dev-%u".to_string()),
            no_shell: false,
            allow_dir: None,
        };
        let unit = render_systemd_unit(&with_percent).unwrap();
        assert!(unit.contains("--name \"dev-%%u\""));
    }
}
