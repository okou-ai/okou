use super::app_server_args;

#[test]
fn app_server_args_put_root_config_overrides_before_subcommand() {
    let args = app_server_args(&[
        r#"model_provider="openrouter-codex""#.to_string(),
        r#"model_providers.openrouter-codex.supports_websockets=false"#.to_string(),
        r#"web_search="disabled""#.to_string(),
    ]);

    let expected = [
        "-c",
        r#"model_provider="openrouter-codex""#,
        "-c",
        r#"model_providers.openrouter-codex.supports_websockets=false"#,
        "-c",
        r#"web_search="disabled""#,
        "app-server",
        "--listen",
        "stdio://",
    ]
    .map(String::from)
    .to_vec();
    assert_eq!(args, expected);
}
