//! Terminal-only setup. Never read answers from the installer pipe.
use okou_node::config::{NodeConfig, home_dir};
use okou_node::instance;
use std::env;
use std::fs::OpenOptions;
use std::io::{self, Read, Write};
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::{Path, PathBuf};

use okou_node::terminal::{ask, interactive, local_desktop, tr};

pub fn offer_browser(link: &str) {
    if !local_desktop() || !url::Url::parse(link).is_ok_and(|url| url.scheme() == "https") {
        return;
    }
    if ask(
        tr("Open your browser to sign in?", "打开浏览器登录吗？"),
        true,
    )
    .unwrap_or(false)
    {
        let opener = if cfg!(target_os = "macos") {
            "/usr/bin/open"
        } else {
            "xdg-open"
        };
        if std::process::Command::new(opener)
            .arg(link)
            .stdin(std::process::Stdio::null())
            .spawn()
            .is_err()
        {
            println!(
                "{}",
                tr("Open the link below to continue.", "请手动打开下方链接。")
            );
        }
    }
}

pub async fn run() -> Result<(), String> {
    if !interactive() {
        return Err(tr(
            "Run setup in a terminal, or use login and install separately.",
            "请在终端中运行 setup，或分别执行 login 和 install。",
        )
        .into());
    }
    let path = okou_node::config::config_path().map_err(|e| e.to_string())?;
    if instance::status(&path)
        .map_err(|e| e.to_string())?
        .is_some()
    {
        super::run_status(super::StatusOutput::Setup)?;
        check_path(true);
        return Ok(());
    }
    let config = NodeConfig::load_or_default(&path).map_err(|e| e.to_string())?;
    if config
        .host_credential
        .as_deref()
        .is_none_or(|v| v.trim().is_empty())
    {
        super::run_login(None, None, None, None, true).await?;
    } else {
        println!("{}", tr("✓ Already signed in", "✓ 已登录"));
    }
    println!(
        "{}",
        tr(
            "A background service keeps this computer available after you close the terminal.",
            "使用后台服务时，关闭终端后仍可通过 Okou 使用这台电脑。"
        )
    );
    if !ask(
        tr("Run Okou in the background?", "允许 Okou 在后台运行吗？"),
        true,
    )
    .map_err(|e| e.to_string())?
    {
        check_path(true);
        println!(
            "{} {} run",
            tr(
                "To run only in this terminal:",
                "仅在此终端中运行，请执行："
            ),
            command()
        );
        return Ok(());
    }
    super::run_install(None, super::InstallMode::Guided).await
}

pub async fn offer_desktop(path: &Path) {
    if !local_desktop() {
        return;
    }
    if ask(
        tr(
            "Check remote desktop permissions too?",
            "还要检查远程桌面权限吗？",
        ),
        false,
    )
    .unwrap_or(false)
    {
        if matches!(
            okou_node::doctor::desktop(path, true, false).await,
            Ok(true)
        ) {
            println!("{}", tr("✓ Desktop checks passed", "✓ 桌面检查通过"));
            return;
        }
        println!(
            "{} {} doctor --fix",
            tr(
                "Still connected. To finish desktop setup locally, run:",
                "电脑仍在线。要完成桌面设置，请在本机运行："
            ),
            command()
        );
    }
}

fn on_path(exe: &Path) -> bool {
    env::split_paths(&env::var_os("PATH").unwrap_or_default())
        .map(|dir| dir.join("okou-node"))
        .find(|file| {
            file.metadata()
                .is_ok_and(|m| m.is_file() && m.mode() & 0o111 != 0)
        })
        .and_then(|file| file.canonicalize().ok())
        .as_deref()
        == Some(exe)
}

pub fn command() -> String {
    let Ok(exe) = env::current_exe() else {
        return "okou-node".into();
    };
    if on_path(&exe) {
        return "okou-node".into();
    }
    if home_dir().is_ok_and(|home| exe == home.join(".local/bin/okou-node")) {
        return "~/.local/bin/okou-node".into();
    }
    format!("'{}'", exe.display().to_string().replace('\'', "'\"'\"'"))
}

pub fn check_path(fix: bool) {
    if let Err(err) = path_advice(fix) {
        eprintln!(
            "{} {err}",
            tr("Couldn’t configure PATH.", "无法配置 PATH。")
        );
    }
}

fn profile(home: &Path) -> Option<PathBuf> {
    let shell = PathBuf::from(env::var_os("SHELL")?);
    match shell.file_name()?.to_str()? {
        "zsh" => Some(
            env::var_os("ZDOTDIR")
                .map(PathBuf::from)
                .unwrap_or_else(|| home.into())
                .join(".zshrc"),
        ),
        "bash" if cfg!(target_os = "macos") => Some(
            [".bash_profile", ".bash_login", ".profile"]
                .into_iter()
                .map(|name| home.join(name))
                .find(|file| file.exists())
                .unwrap_or_else(|| home.join(".bash_profile")),
        ),
        "bash" => Some(home.join(".bashrc")),
        _ => None,
    }
}

const EXPORT: &str = r#"export PATH="$PATH:$HOME/.local/bin""#;
const PROFILE_LINE: &str = r#"case ":$PATH:" in *":$HOME/.local/bin:"*) ;; *) export PATH="$PATH:$HOME/.local/bin" ;; esac"#;

fn path_advice(fix: bool) -> io::Result<()> {
    let home = home_dir()?;
    let exe = env::current_exe()?;
    if on_path(&exe) {
        return Ok(());
    }
    let target = profile(&home).filter(|file| {
        file.is_absolute()
            && file.starts_with(&home)
            && !file
                .components()
                .any(|part| part == std::path::Component::ParentDir)
            && exe == home.join(".local/bin/okou-node")
            && !env::split_paths(&env::var_os("PATH").unwrap_or_default())
                .any(|dir| dir.join("okou-node").is_file())
    });
    let Some(file) = target else {
        println!(
            "{} {}",
            tr("Until you update PATH, use:", "配置 PATH 前请使用："),
            command()
        );
        return Ok(());
    };
    if !fix || !interactive() {
        println!("{} {EXPORT}", tr("For this session:", "仅当前终端生效："));
        println!(
            "{} {} doctor --fix",
            tr(
                "For future terminals, run:",
                "若希望以后直接使用短命令，请执行："
            ),
            command()
        );
        return Ok(());
    }
    println!(
        "{} {}",
        tr(
            "To use okou-node in new terminals, add ~/.local/bin to PATH in",
            "若希望在新终端直接使用 okou-node，可将 ~/.local/bin 加到以下文件的 PATH 中："
        ),
        file.display()
    );
    println!("  {EXPORT}");
    if !ask(tr("Update this file?", "更新此文件吗？"), false)? {
        println!(
            "{} {} doctor --fix",
            tr("To set this up later:", "以后可运行："),
            command()
        );
        return Ok(());
    }
    let mut profile = OpenOptions::new()
        .read(true)
        .append(true)
        .create(true)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(&file)?;
    profile.lock()?;
    let meta = profile.metadata()?;
    if !meta.is_file() || meta.nlink() != 1 || meta.uid() != nix::unistd::geteuid().as_raw() {
        return Err(io::Error::other("Expected a private shell profile"));
    }
    let mut contents = String::new();
    profile.read_to_string(&mut contents)?;
    if !contents
        .lines()
        .any(|line| matches!(line.trim(), EXPORT | PROFILE_LINE))
    {
        writeln!(profile, "\n# Okou Node\n{PROFILE_LINE}")?;
    }
    println!(
        "{}",
        tr(
            "Open a new terminal to use okou-node.",
            "请打开新终端使用 okou-node。"
        )
    );
    Ok(())
}
