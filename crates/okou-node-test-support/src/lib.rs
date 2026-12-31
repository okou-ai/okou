#![cfg(feature = "test-support")]
//! Shared file-service contract for the native tunnel and Android storage tests.

use std::io;
use std::path::{Path, PathBuf};

use serde_json::{Value, json};

/// An address that cannot safely be pasted into an HTTP query.
pub const REPORTS: &str = "Reports+A&B%2B";

/// Re-run a search test with isolated Git settings. Only the child receives
/// the home directory. The parent checks that the exact filter ran the test.
pub fn search_test_home() -> io::Result<Option<PathBuf>> {
    const CHILD: &str = "OKOU_NODE_SEARCH_TEST_HOME";
    if let Some(home) = std::env::var_os(CHILD) {
        std::fs::create_dir(&home)?;
        return Ok(Some(home.into()));
    }

    let tmp = tempfile::tempdir()?;
    let home = tmp.path().join("home");
    let test = std::thread::current();
    let name = test
        .name()
        .ok_or_else(|| io::Error::other("missing test name"))?;
    let status = std::process::Command::new(std::env::current_exe()?)
        .args(["--exact", name])
        .env(CHILD, &home)
        .env("HOME", &home)
        .env_remove("XDG_CONFIG_HOME")
        .env_remove("GIT_CONFIG_GLOBAL")
        .env("GIT_CONFIG_SYSTEM", tmp.path().join("system.gitconfig"))
        .status()?;
    assert!(status.success(), "{name} failed with {status}");
    assert!(home.is_dir(), "child did not run {name}");
    Ok(None)
}

/// Encode one dynamic query value. Keep malformed wire fragments in the fixture intact.
pub fn encoded_path(path: impl AsRef<Path>) -> String {
    url::form_urlencoded::byte_serialize(path.as_ref().as_os_str().as_encoded_bytes()).collect()
}

/// Follow the paths returned by the picker and search through the same request sequence.
pub async fn check_file_contract(
    home: &str,
    root: &str,
    mut exchange: impl AsyncFnMut(String) -> String,
) -> Result<(), Box<dyn std::error::Error>> {
    #[derive(serde::Deserialize)]
    struct Case {
        request: String,
        status: u16,
        json: Option<Value>,
        error: Option<String>,
        #[serde(default)]
        contains: Vec<String>,
    }

    let fixture = include_str!("../../../fixtures/node-tunnel/fs-requests.json")
        .replace(r#""{home}""#, &json!(home).to_string())
        .replace(r#""{root}""#, &json!(root).to_string())
        .replace(
            r#""{reports}""#,
            &json!(format!("{root}/{REPORTS}")).to_string(),
        );
    let cases: Vec<Case> = serde_json::from_str(&fixture)?;
    let root = encoded_path(root);
    let mut child = String::new();
    let mut file = String::new();
    for case in cases {
        let request = case
            .request
            .replace("{root}", &root)
            .replace("{child}", &encoded_path(&child))
            .replace("{file}", &encoded_path(&file));
        let response = exchange(request.clone()).await;
        assert!(
            response.starts_with(&format!("HTTP/1.1 {}", case.status)),
            "{request}: {response}"
        );
        let (_, body) = response
            .split_once("\r\n\r\n")
            .ok_or("missing HTTP header terminator")?;
        if let Some(expected) = case.json {
            let actual: Value = serde_json::from_str(body)?;
            assert_eq!(actual, expected, "{request}");
            if let Some(path) = actual
                .pointer("/directories/0/path")
                .and_then(Value::as_str)
            {
                child = path.to_owned();
            }
            if let Some(path) = actual.pointer("/items/0/path").and_then(Value::as_str) {
                file = format!("{child}/{path}");
            }
        }
        if let Some(code) = case.error {
            assert_eq!(
                serde_json::from_str::<Value>(body)?
                    .pointer("/error/code")
                    .and_then(Value::as_str),
                Some(code.as_str()),
                "{request}"
            );
        }
        for expected in case.contains {
            assert!(
                response.contains(&expected),
                "{request}: expected {expected} in {response}"
            );
        }
    }
    Ok(())
}
