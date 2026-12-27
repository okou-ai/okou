//! The shell and environment `svc:exec` scripts run with: the user's login
//! shell, with the environment a new terminal window would have.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::time::Duration;

use tokio::io::AsyncReadExt;

use crate::node::process_group::{DropPolicy, ManagedProcessGroup, SessionSetup};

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
        #[cfg(target_os = "macos")]
        let vars = with_node_tools(vars, crate::doctor::mac::helpers().ok());
        let mut vars = vars;
        if let Some(tools) = super::agent_tools::tools() {
            let env = vars.get_or_insert_with(|| std::env::vars().collect());
            let path = env.entry("PATH".into()).or_default();
            if let Some(dir) = tools.to_str().filter(|dir| !dir.contains(':')) {
                if path.is_empty() {
                    path.push_str(dir);
                } else if !path.split(':').any(|item| item == dir) {
                    *path = format!("{dir}:{path}");
                }
                env.insert("KANTUTANI_HC".into(), format!("{dir}/herdr-core"));
            }
        }
        if vars.is_none() {
            tracing::warn!(
                shell = %program.display(),
                "Could not read the login shell environment; scripts use the node environment"
            );
        }
        Self { program, vars }
    }
}

#[cfg(any(target_os = "macos", test))]
fn with_node_tools(
    vars: Option<HashMap<String, String>>,
    helpers: Option<PathBuf>,
) -> Option<HashMap<String, String>> {
    let Some(helpers) = helpers else {
        return vars;
    };
    let dir = helpers.into_os_string();
    let Ok(dir) = dir.into_string() else {
        return vars;
    };
    if !Path::new(&dir).is_absolute()
        || !Path::new(&dir).ends_with("Okou Node.app/Contents/Helpers")
        || dir.contains(':')
    {
        return vars;
    }
    let mut vars = vars.unwrap_or_else(|| std::env::vars().collect());
    let path = vars.entry("PATH".into()).or_default();
    if path.is_empty() {
        *path = dir;
    } else {
        *path = format!("{dir}:{path}");
    }
    Some(vars)
}

fn configured_shell() -> Option<PathBuf> {
    std::env::var_os("SHELL")
        .filter(|shell| !shell.is_empty())
        .map(PathBuf::from)
}

fn platform_shell() -> PathBuf {
    if cfg!(target_os = "macos") {
        "/bin/zsh".into()
    } else {
        "/bin/sh".into()
    }
}

fn user_shell() -> PathBuf {
    configured_shell().unwrap_or_else(platform_shell)
}

// A node started by a service or container may not inherit SHELL.
pub(super) fn terminal_shell() -> PathBuf {
    configured_shell()
        .or_else(|| {
            nix::unistd::User::from_uid(nix::unistd::Uid::current())
                .ok()
                .flatten()
                .map(|user| user.shell)
                .filter(|path| path.is_absolute())
        })
        .unwrap_or_else(platform_shell)
}

async fn resolve_vars(shell: &Path) -> Option<HashMap<String, String>> {
    resolve_vars_with_timeout(shell, RESOLVE_TIMEOUT).await
}

async fn resolve_vars_with_timeout(
    shell: &Path,
    timeout: Duration,
) -> Option<HashMap<String, String>> {
    let script = format!("printf '%s' {MARKER}; exec /usr/bin/env -0");
    let mut command = std::process::Command::new(shell);
    command
        .args(["-l", "-i", "-c", &script])
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null());
    // Without a controlling terminal (`SessionSetup::NewSession`), the
    // interactive shell skips job control instead of waiting to own the
    // terminal of a node started from one.
    let mut group =
        ManagedProcessGroup::spawn(command, SessionSetup::NewSession, DropPolicy::KillGroup)
            .ok()?;
    let mut stdout = group.take_stdout()?;
    // Drain stdout before calling `group.wait()` so the shell leader stays
    // unreaped (pinning its PGID) even if it exits while a background child
    // keeps stdout open.
    let result = tokio::time::timeout(timeout, async {
        let mut out = Vec::new();
        stdout.read_to_end(&mut out).await?;
        let status = group.wait().await?;
        std::io::Result::Ok((status, out))
    })
    .await;
    let Ok(Ok((status, out))) = result else {
        drop(stdout);
        let _ = group.kill_and_wait().await;
        return None;
    };
    if !status.success() {
        return None;
    }
    parse_env(&out)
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
    use std::time::Duration;

    use super::{parse_env, resolve_vars, resolve_vars_with_timeout};

    #[test]
    fn standalone_keeps_bundled_tools_and_login_path_separate_from_desktop() {
        let path = "/Applications/Okou Node.app/Contents/Helpers";
        let vars = std::collections::HashMap::from([("PATH".into(), "/usr/bin".into())]);
        let standalone = super::with_node_tools(Some(vars.clone()), Some(path.into())).unwrap();
        assert_eq!(standalone["PATH"], format!("{path}:/usr/bin"));
        for helpers in [
            None,
            Some("/Applications/Okou.app/Contents/Helpers".into()),
            Some("/a:b/Okou Node.app/Contents/Helpers".into()),
        ] {
            assert_eq!(
                super::with_node_tools(Some(vars.clone()), helpers).as_ref(),
                Some(&vars)
            );
        }
    }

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

    fn process_alive(pid: libc::pid_t) -> bool {
        // SAFETY: signal 0 only probes whether the process exists.
        if unsafe { libc::kill(pid, 0) } != 0 {
            return false;
        }
        std::fs::read_to_string(format!("/proc/{pid}/stat")).map_or(true, |stat| {
            !stat
                .rsplit(')')
                .next()
                .is_some_and(|rest| rest.trim_start().starts_with('Z'))
        })
    }

    #[tokio::test]
    async fn timeout_kills_process_group_when_background_child_keeps_stdout_open() {
        let dir = tempfile::tempdir().unwrap();
        let pid_file = dir.path().join("bg.pid");
        let shell = dir.path().join("hanging-shell");
        // The shell leader exits immediately while a background descendant keeps
        // stdout open; timeout must kill the whole process group before reaping.
        std::fs::write(
            &shell,
            format!(
                "#!/bin/sh\nsleep 30 &\nprintf '%s' \"$!\" > '{}'\nexit 0\n",
                pid_file.display()
            ),
        )
        .unwrap();
        std::fs::set_permissions(&shell, std::fs::Permissions::from_mode(0o700)).unwrap();

        let vars = resolve_vars_with_timeout(&shell, Duration::from_millis(500)).await;
        assert!(vars.is_none());

        let bg_pid: libc::pid_t = std::fs::read_to_string(&pid_file)
            .unwrap()
            .trim()
            .parse()
            .unwrap();
        let mut alive = true;
        for _ in 0..40 {
            if !process_alive(bg_pid) {
                alive = false;
                break;
            }
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
        assert!(
            !alive,
            "background descendant {bg_pid} survived resolve_vars timeout"
        );
    }
}
