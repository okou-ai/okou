use super::*;
use raw_http_test_support::clock::advance_timer_phase;
use runner_rpc_proto::{ErrorCode, ResponseWriter, read_request};
use std::{fs, io::Write};
use tokio::sync::mpsc;

fn receipt(ingested: bool) -> Response {
    Response::Result {
        data: serde_json::value::to_raw_value(&json!({"ingested": ingested})).unwrap(),
    }
}

// Each scripted reply requires one real, complete RPC frame. Withhold a reply
// until the shared deadline when the script specifies None.
async fn pass(
    sources: &mut [Source],
    mode: UploadMode,
    replies: Vec<Option<Response>>,
) -> (Result<FlushReport, AgentError>, Vec<Value>) {
    let (tx, mut rx) = mpsc::unbounded_channel::<UnixStream>();
    let connect = move || {
        let (guest, host) = UnixStream::pair().unwrap();
        tx.send(host).expect("unexpected extra telemetry request");
        std::future::ready(Ok(guest))
    };
    let runner = async move {
        let mut received = Vec::new();
        let mut held = Vec::new();
        for reply in replies {
            let mut host = rx.recv().await.expect("missing telemetry request");
            let request = read_request(&mut host).await.unwrap();
            assert_eq!(request.method, "run.telemetry");
            assert!(
                request
                    .remaining_ms
                    .is_some_and(|ms| ms > 0 && u128::from(ms) <= FLUSH_BUDGET.as_millis())
            );
            received.push(serde_json::from_str(request.params.get()).unwrap());
            if let Some(reply) = reply {
                ResponseWriter::new(host).send(&reply).await.unwrap();
            } else {
                held.push(host);
                advance_timer_phase(FLUSH_BUDGET).await;
            }
        }
        (received, held)
    };
    let (result, (received, _held)) = tokio::join!(upload(sources, mode, connect), runner);
    (result, received)
}

#[tokio::test]
async fn escaped_log_fits_standard_requests_and_a_partial_receipt_is_not_replayed() {
    let dir = tempfile::tempdir().unwrap();
    let log = "\u{1}日志\n".repeat(32_000);
    let log_pos = dir.path().join("log.pos");
    let metric_pos = dir.path().join("metric.pos");
    let log_file = dir.path().join("log");
    let metrics = dir.path().join("metrics");
    fs::write(&log_file, &log).unwrap();
    fs::write(&metrics, "{\"cpu\":3}\n").unwrap();
    let mut sources = [
        Source::new("systemLog", log_file, &log_pos),
        Source::new("metrics", &metrics, &metric_pos),
    ];
    let (result, frames) = pass(
        &mut sources,
        UploadMode::Live,
        vec![
            Some(receipt(true)),
            Some(receipt(true)),
            Some(receipt(false)),
        ],
    )
    .await;
    assert!(result.is_err());
    assert_eq!(
        frames[0]["systemLog"].as_str().unwrap().to_owned()
            + frames[1]["systemLog"].as_str().unwrap(),
        log
    );
    assert_eq!(frames[2], json!({"metrics":[{"cpu":3}]}));
    assert_eq!(fs::read_to_string(log_pos).unwrap(), log.len().to_string());
    assert!(!metric_pos.exists());

    fs::OpenOptions::new()
        .append(true)
        .open(&metrics)
        .unwrap()
        .write_all(br#"{"cpu":4}"#)
        .unwrap();
    let (result, frames) = pass(&mut sources, UploadMode::Final, vec![Some(receipt(true))]).await;
    assert!(result.unwrap().uploaded);
    assert_eq!(frames, [json!({"metrics":[{"cpu":4}]})]);
}

#[tokio::test]
async fn lost_reply_consumes_only_the_attempted_parts_and_keeps_unsent_data() {
    let dir = tempfile::tempdir().unwrap();
    let file = dir.path().join("log");
    let parts = ['a', 'b', 'c', 'd'].map(|c| format!("{c}\u{1}\u{1}\n").repeat(15_000));
    fs::write(&file, parts.concat()).unwrap();
    let mut sources = [Source::new("systemLog", &file, dir.path().join("pos"))];
    let (result, frames) = pass(
        &mut sources,
        UploadMode::Live,
        vec![Some(receipt(true)), None],
    )
    .await;
    assert!(
        matches!(result, Err(AgentError::Execution(ref message)) if message.contains("unknown"))
    );
    assert_eq!(
        frames,
        [json!({"systemLog":parts[0]}), json!({"systemLog":parts[1]})]
    );

    let (result, frames) = pass(
        &mut sources,
        UploadMode::Live,
        vec![Some(Response::error(
            ErrorCode::ResourceExhausted,
            Delivery::NotDispatched,
        ))],
    )
    .await;
    assert!(result.is_err());
    assert_eq!(frames, [json!({"systemLog":parts[2]})]);
    fs::OpenOptions::new()
        .append(true)
        .open(file)
        .unwrap()
        .write_all(b"tail")
        .unwrap();
    let (result, frames) = pass(
        &mut sources,
        UploadMode::Final,
        vec![
            Some(receipt(true)),
            Some(receipt(true)),
            Some(receipt(true)),
        ],
    )
    .await;
    assert!(result.unwrap().uploaded);
    assert_eq!(
        frames,
        [
            json!({"systemLog":parts[2]}),
            json!({"systemLog":parts[3]}),
            json!({"systemLog":"tail"})
        ]
    );
}

#[tokio::test]
async fn failed_connection_preserves_data_and_failed_cursor_write_does_not_replay_it() {
    let dir = tempfile::tempdir().unwrap();
    let file = dir.path().join("ops");
    fs::write(&file, "{\"op\":\"one\"}\n").unwrap();
    let cursor = dir.path().join("pos");
    fs::create_dir(&cursor).unwrap();
    let mut sources = [Source::new("sandboxOperations", &file, cursor)];
    assert!(
        upload(&mut sources, UploadMode::Live, || async {
            Err(io::ErrorKind::ConnectionRefused.into())
        })
        .await
        .is_err()
    );
    let (result, frames) = pass(&mut sources, UploadMode::Live, vec![Some(receipt(true))]).await;
    assert_eq!(frames, [json!({"sandboxOperations":[{"op":"one"}]})]);
    assert_eq!(
        result.unwrap(),
        FlushReport {
            uploaded: true,
            position_persisted: false
        }
    );
    let (result, frames) = pass(&mut sources, UploadMode::Final, vec![]).await;
    assert!(frames.is_empty());
    assert!(!result.unwrap().uploaded);
}
