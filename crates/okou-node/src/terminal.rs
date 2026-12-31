use std::env;
use std::io::{self, IsTerminal, Write};

pub fn tr<'a>(en: &'a str, zh: &'a str) -> &'a str {
    if ["LC_ALL", "LC_MESSAGES", "LANG"]
        .iter()
        .filter_map(|key| env::var(key).ok())
        .find(|value| !value.is_empty())
        .is_some_and(|locale| locale.starts_with("zh"))
    {
        zh
    } else {
        en
    }
}

pub fn print_chat_hint(name: &str, api_url: &str) {
    if api_url.trim_end_matches('/') == crate::config::DEFAULT_API_URL {
        println!(
            "{} {}",
            tr("Open", "打开"),
            crate::config::PRODUCTION_APP_URL
        );
    } else {
        println!(
            "{}",
            tr(
                "Open Okou in the same environment.",
                "请打开当前环境的 Okou。"
            )
        );
    }
    println!(
        "{} @{name} {}",
        tr("Type", "在对话中输入"),
        tr("in a chat to use this computer.", "即可使用这台电脑。")
    );
}

pub fn interactive() -> bool {
    io::stdin().is_terminal() && io::stdout().is_terminal()
}

pub fn ask(question: &str, default: bool) -> io::Result<bool> {
    if !interactive() {
        return Ok(false);
    }
    print!("{question} {} ", if default { "[Y/n]" } else { "[y/N]" });
    io::stdout().flush()?;
    let mut answer = String::new();
    if io::stdin().read_line(&mut answer)? == 0 {
        return Ok(false);
    }
    Ok(match answer.trim().to_ascii_lowercase().as_str() {
        "" => default,
        "y" | "yes" | "是" => true,
        _ => false,
    })
}

pub fn remote_session() -> bool {
    ["SSH_CLIENT", "SSH_TTY", "SSH_CONNECTION"]
        .iter()
        .any(|key| env::var_os(key).is_some())
}

pub fn local_desktop() -> bool {
    let local_session = interactive() && !remote_session();

    #[cfg(target_os = "linux")]
    {
        local_session && crate::doctor::linux::session().is_some()
    }

    #[cfg(not(target_os = "linux"))]
    {
        local_session
    }
}
