use super::*;
use runner_rpc_proto::{ResponseWriter, read_request};
use tokio::sync::mpsc;

#[tokio::test]
async fn escaped_log_batches_fit_standard_requests_and_only_confirmed_sources_advance() {
    let dir = tempfile::tempdir().unwrap();
    let log_pos = dir.path().join("log.pos");
    let metric_pos = dir.path().join("metric.pos");
    let log = "\u{1}日志\n".repeat(32_000);
    let (tx, mut rx) = mpsc::unbounded_channel::<UnixStream>();
    let connect = || async {
        let (guest, host) = UnixStream::pair()?;
        tx.send(host).unwrap();
        Ok(guest)
    };
    let sources = [
        (
            "systemLog",
            json!(log),
            Some((log_pos.to_str().unwrap(), 123)),
        ),
        (
            "metrics",
            json!([{"cpu": 3}]),
            Some((metric_pos.to_str().unwrap(), 45)),
        ),
        ("sandboxOperations", json!([]), None),
    ];
    let runner = async {
        let mut received = String::new();
        let mut count = 0;
        loop {
            let mut host = rx.recv().await.unwrap();
            let request = read_request(&mut host).await.unwrap();
            assert_eq!(request.method, "run.telemetry");
            assert!(request.remaining_ms.is_some_and(|ms| ms > 1_000));
            let params: Value = serde_json::from_str(request.params.get()).unwrap();
            let success = params.get("systemLog").is_some();
            if success {
                count += 1;
                received.push_str(params["systemLog"].as_str().unwrap());
            } else {
                assert_eq!(params["metrics"][0]["cpu"], 3);
            }
            ResponseWriter::new(host)
                .send(&Response::Result {
                    data: serde_json::value::to_raw_value(&json!({"ingested":success})).unwrap(),
                })
                .await
                .unwrap();
            if !success {
                break;
            }
        }
        assert!(count > 1);
        assert_eq!(received, log);
    };
    let (result, ()) = tokio::join!(upload(sources, connect), runner);
    assert!(result.is_err());
    assert_eq!(std::fs::read_to_string(log_pos).unwrap(), "123");
    assert!(!metric_pos.exists());
}
