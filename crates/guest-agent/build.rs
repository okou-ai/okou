use std::fs;

// Use the versions installed in the rootfs without executing the shell script.
fn main() -> Result<(), Box<dyn std::error::Error>> {
    const TEMPLATE: &str = "../runner/scripts/build-template.sh";
    println!("cargo::rerun-if-changed={TEMPLATE}");
    let template = fs::read_to_string(TEMPLATE)?;
    for key in [
        "CLAUDE_CODE_VERSION",
        "CODEX_CLI_VERSION",
        "AGY_VERSION",
        "GROK_VERSION",
    ] {
        let prefix = format!("{key}=\"");
        let version = template
            .lines()
            .find_map(|line| line.strip_prefix(&prefix)?.strip_suffix('"'))
            .ok_or_else(|| format!("Missing {key} in {TEMPLATE}"))?;
        println!("cargo::rustc-env={key}={version}");
    }
    Ok(())
}
