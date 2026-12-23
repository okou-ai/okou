use super::*;

#[test]
fn rejects_blank_efforts_and_claude_options() {
    for (framework, effort) in [
        (Framework::Codex, ""),
        (Framework::ClaudeCode, "--help"),
        (Framework::Antigravity, " "),
    ] {
        let env = HashMap::from([("OKOU_REASONING_EFFORT".to_string(), effort.to_string())]);
        assert!(resolve(framework, &env).is_err(), "{framework:?}: {effort}");
    }
}

#[test]
fn translates_extra_only_for_claude_code() {
    let env = HashMap::from([("OKOU_REASONING_EFFORT".to_string(), "extra".to_string())]);
    assert_eq!(resolve(Framework::ClaudeCode, &env).unwrap(), Some("xhigh"));
    assert_eq!(resolve(Framework::Codex, &env).unwrap(), Some("extra"));
    assert_eq!(
        resolve(Framework::Antigravity, &env).unwrap(),
        Some("extra")
    );
    assert_eq!(resolve(Framework::Pi, &env).unwrap(), None);
}
