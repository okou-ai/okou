#![cfg(target_os = "linux")]

use std::net::Ipv4Addr;
use std::process::Stdio;
use std::time::Duration;

use tokio::io::AsyncReadExt;
use tokio::net::TcpStream;
use tokio::process::Command;
use tokio::time::timeout;

const CLIENT: &str = env!("CARGO_BIN_EXE_runner-rpc-client");

#[tokio::test]
async fn readiness_descriptor_closes_before_signal_shutdown() {
    let mut child = Command::new("sh")
        .args([
            "-c",
            r#"exec 4>&1; exec "$1" browser-bridge --ready-fd 4 >/dev/null"#,
            "sh",
            CLIENT,
        ])
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .kill_on_drop(true)
        .spawn()
        .unwrap();
    timeout(Duration::from_secs(10), async {
        let mut bytes = Vec::new();
        child
            .stdout
            .take()
            .unwrap()
            .read_to_end(&mut bytes)
            .await
            .unwrap();
        let value: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
        let port = u16::try_from(value["port"].as_u64().unwrap()).unwrap();
        assert_eq!(bytes, format!("{{\"port\":{port}}}\n").as_bytes());
        assert!(
            TcpStream::connect((Ipv4Addr::LOCALHOST, port))
                .await
                .is_ok()
        );

        let pid = i32::try_from(child.id().unwrap()).unwrap();
        // SAFETY: child remains owned and unreaped until wait_with_output.
        assert_eq!(unsafe { libc::kill(pid, libc::SIGTERM) }, 0);
        let output = child.wait_with_output().await.unwrap();
        assert!(output.status.success());
        assert!(output.stderr.is_empty());
    })
    .await
    .unwrap();
}

#[test]
fn invalid_options_and_non_pipe_descriptors_are_rejected() {
    for args in [
        vec!["browser-bridge", "--ready-fd", "1"],
        vec!["browser-bridge", "--ready-fd", "+4"],
        vec!["browser-bridge", "--ready-fd", "4", "--cid", "private"],
    ] {
        let output = std::process::Command::new(CLIENT)
            .args(args)
            .output()
            .unwrap();
        assert_eq!(output.status.code(), Some(1));
        assert!(output.stdout.is_empty());
        let stderr = String::from_utf8(output.stderr).unwrap();
        assert!(stderr.starts_with("usage: runner-rpc-client"));
        assert!(!stderr.contains("private"));
    }
    for script in [
        r#"exec 4>/dev/null; exec "$1" browser-bridge --ready-fd 4"#,
        r#"printf "" | (exec 4<&0; exec "$1" browser-bridge --ready-fd 4)"#,
    ] {
        let output = std::process::Command::new("sh")
            .args(["-c", script, "sh", CLIENT])
            .output()
            .unwrap();
        assert_eq!(output.status.code(), Some(1));
        assert!(output.stdout.is_empty());
    }
}
