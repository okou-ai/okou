//! The shell and environment `svc:exec` scripts run with: the user's login
//! shell, with the environment a new terminal window would have.

use std::collections::HashMap;
use std::os::unix::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::time::Duration;

use tokio::process::Command;

/// How long the login shell may take to report its environment.
const RESOLVE_TIMEOUT: Duration = Duration::from_secs(10);
/// Separates anything the shell's startup files print from the environment.
const MARKER: &str = "__OKOU_SHELL_ENV__";
/// Variables that describe the resolving shell itself, not the user's setup.
const SHELL_STATE_VARS: [&str; 4] = ["PWD", "OLDPWD", "SHLVL", "_"];

#[derive(Debug, Clone)]
pub struct ShellEnv {
    pub program: PathBuf,
    /// `None` when the login shell could not report its environment; scripts
    /// then inherit the node's environment.
    pub vars: Option<HashMap<String, String>>,
}

impl ShellEnv {
    /// Runs the login shell once as an interactive login shell, which reads
    /// the same startup files as a terminal, and records its environment.
    pub async fn resolve() -> Self {
        let program = user_shell();
        let vars = resolve_vars(&program).await;
        if vars.is_none() {
            tracing::warn!(
                shell = %program.display(),
                "Could not read the login shell environment; scripts use the node environment"
            );
        }
        Self { program, vars }
    }
}

/// `$SHELL`, else the platform default, like the legacy remote exec.
pub(super) fn user_shell() -> PathBuf {
    match std::env::var_os("SHELL").filter(|shell| !shell.is_empty()) {
        Some(shell) => shell.into(),
        None if cfg!(target_os = "macos") => "/bin/zsh".into(),
        None => "/bin/sh".into(),
    }
}

async fn resolve_vars(shell: &Path) -> Option<HashMap<String, String>> {
    let script = format!("printf '%s' {MARKER}; exec /usr/bin/env -0");
    let mut command = std::process::Command::new(shell);
    command
        .args(["-l", "-i", "-c", &script])
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null());
    // SAFETY: setsid() is async-signal-safe between fork() and exec(). Without
    // a controlling terminal the interactive shell skips job control instead
    // of waiting to own the terminal of a node started from one.
    unsafe {
        command.pre_exec(|| {
            libc::setsid();
            Ok(())
        });
    }
    let mut command = Command::from(command);
    command.kill_on_drop(true);
    let child = command.spawn().ok()?;
    let pgid = child.id().and_then(|pid| libc::pid_t::try_from(pid).ok());
    let Ok(output) = tokio::time::timeout(RESOLVE_TIMEOUT, child.wait_with_output()).await else {
        if let Some(pgid) = pgid {
            // SAFETY: SIGKILL to the resolving shell's own session group.
            unsafe {
                libc::killpg(pgid, libc::SIGKILL);
            }
        }
        return None;
    };
    let output = output.ok()?;
    if !output.status.success() {
        return None;
    }
    parse_env(&output.stdout)
}

/// Parses `env -0` output that follows the marker.
fn parse_env(stdout: &[u8]) -> Option<HashMap<String, String>> {
    let start = stdout
        .windows(MARKER.len())
        .position(|window| window == MARKER.as_bytes())?
        + MARKER.len();
    let vars: HashMap<String, String> = stdout
        .get(start..)?
        .split(|byte| *byte == 0)
        .filter_map(|entry| {
            let (name, value) = std::str::from_utf8(entry).ok()?.split_once('=')?;
            (!name.is_empty() && !SHELL_STATE_VARS.contains(&name))
                .then(|| (name.to_string(), value.to_string()))
        })
        .collect();
    (!vars.is_empty()).then_some(vars)
}

#[cfg(test)]
mod tests {
    use std::os::unix::fs::PermissionsExt;

    use super::{parse_env, resolve_vars};

    #[tokio::test]
    async fn reads_the_environment_a_login_shell_sets_up() {
        let dir = std::env::temp_dir().join(format!("okou-shell-{}", uuid::Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        // Stands in for a login shell whose startup files print a greeting
        // and export a variable; it runs the `-c` script it is given.
        let shell = dir.join("login-shell");
        std::fs::write(
            &shell,
            "#!/bin/sh\n[ \"$1 $2 $3\" = \"-l -i -c\" ] || exit 9\necho Welcome\nexport OKOU_FROM_PROFILE=yes\nexec /bin/sh -c \"$4\"\n",
        )
        .unwrap();
        std::fs::set_permissions(&shell, std::fs::Permissions::from_mode(0o700)).unwrap();
        let vars = resolve_vars(&shell).await.unwrap();
        std::fs::remove_dir_all(&dir).unwrap();
        assert_eq!(vars["OKOU_FROM_PROFILE"], "yes");
        assert!(!vars.keys().any(|name| name.contains("Welcome")));
        assert!(!vars.contains_key("PWD"));
    }

    #[test]
    fn parses_the_environment_after_startup_output() {
        let stdout =
            b"Welcome!\n__OKOU_SHELL_ENV__PATH=/opt/homebrew/bin:/usr/bin\0MULTI=a\nb\0SHLVL=2\0PWD=/tmp\0broken\0";
        let vars = parse_env(stdout).unwrap();
        assert_eq!(vars.len(), 2);
        assert_eq!(vars["PATH"], "/opt/homebrew/bin:/usr/bin");
        assert_eq!(vars["MULTI"], "a\nb");
        assert_eq!(parse_env(b"no marker"), None);
    }
}
