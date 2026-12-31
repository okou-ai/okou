//! Dispatch intake preserves admission capacity and retry ownership.

use super::*;
use crate::ingress::test_support::RUNNER_VERSION;
use serde_json::json;
use tokio::task::JoinHandle;

fn body(identity: RunnerProcessIdentity, run_id: RunId, not_after: u64) -> String {
    json!({
        "runnerId": identity.runner_id(), "heartbeatGeneration": identity.heartbeat_generation(),
        "profile": "vm0/default", "notAfter": not_after,
        "executionContext": {"runId":run_id,"prompt":"hello","sandboxToken":"run-token","firewallToken":"firewall-token","debugRun": false, "cliAgentType":"","continueSession": false, "platformEnvironment": {},"connectorRuntimeTargets":[],
            "startupInputs": {
                "memory": null,
                "contentBundles": {
                    "format": "tar-gzip-v1",
                    "skills": [],
                    "instructions": {
                        "sha256": "a".repeat(64),
                        "archiveBytes": 128,
                        "downloadUrl": "https://storage.example/instructions.tar.gz"
                    }
                }
            }
        }
    }).to_string()
}

fn submit(
    intake: &Arc<DispatchIntake>,
    identity: RunnerProcessIdentity,
    run_id: RunId,
    bytes: String,
    now: u64,
) -> JoinHandle<Disposition> {
    let intake = intake.clone();
    tokio::spawn(async move {
        let permit = intake.try_reserve().unwrap();
        intake
            .submit(
                identity,
                run_id,
                bytes.as_bytes(),
                permit,
                now,
                &mut DispatchTiming::start(RUNNER_VERSION),
            )
            .await
    })
}

#[tokio::test(start_paused = true)]
async fn preferred_checkout_keeps_the_wire_deadline_and_source_across_replay() {
    let (intake, mut receiver) = DispatchIntake::new(Arc::new(Semaphore::new(2)));
    let intake = Arc::new(intake);
    let identity = RunnerProcessIdentity::new(uuid::Uuid::new_v4(), 1).unwrap();
    let source = RunId::new_v4();
    for (wait_until, remaining) in [(1_500, 500), (1_000, 0), (4_000, 1_000)] {
        let run_id = RunId::new_v4();
        let mut offer: serde_json::Value =
            serde_json::from_str(&body(identity, run_id, 5_000)).unwrap();
        offer["executionContext"]["reuseKey"] = json!("thread:preferred-admission");
        offer["preferredHomeCheckout"] = json!({
            "predecessorRunId": source, "waitUntil": wait_until,
        });
        let bytes = offer.to_string();
        let started = tokio::time::Instant::now();
        let first = submit(&intake, identity, run_id, bytes.clone(), 1_000);
        let work = receiver.recv().await.unwrap();
        let home = work.home_checkout.unwrap();
        assert_eq!(home.source, source);
        assert_eq!(
            home.wait_until,
            Some(started + Duration::from_millis(remaining))
        );
        let accepted = Disposition::Accepted(Instant::now());
        work.settle(accepted);
        assert_eq!(first.await.unwrap(), accepted);
        assert_eq!(
            submit(&intake, identity, run_id, bytes, 1_000)
                .await
                .unwrap(),
            accepted
        );
    }
}

#[tokio::test]
async fn idle_listener_releases_expired_history_on_its_own_tick() {
    use crate::ingress::IngressRuntime;
    use crate::ingress::test_support::{HOST, TOKEN};
    use crate::ingress::tests::{dispatch_request, namespace, request};
    use std::time::Duration;

    let (_root, directory) = namespace();
    let identity = RunnerProcessIdentity::new(uuid::Uuid::new_v4(), 1).unwrap();
    let runtime = IngressRuntime::start(
        directory.clone(),
        identity,
        HOST.into(),
        TOKEN,
        RUNNER_VERSION,
    )
    .await
    .unwrap();
    let (intake, mut receiver) = DispatchIntake::new(Arc::new(Semaphore::new(4)));
    runtime.enable_dispatch(intake);
    let socket = directory.join(format!("{}.sock", identity.runner_id()));
    let run_id = RunId::new_v4();
    let deadline = now_ms() + 60_000;
    let bytes = body(identity, run_id, deadline);
    let wire = dispatch_request(identity, run_id, &bytes);
    let sending = tokio::spawn(async move { request(&socket, &wire).await });
    let work = tokio::time::timeout(Duration::from_secs(5), receiver.recv())
        .await
        .unwrap()
        .unwrap();
    work.settle(Disposition::Accepted(Instant::now()));
    drop(work);
    let response = sending.await.unwrap();
    assert_eq!(response.0, 200);
    assert_eq!(
        serde_json::from_str::<serde_json::Value>(&response.1).unwrap()["disposition"],
        "accepted"
    );

    let intake = runtime.handler.dispatch.get().unwrap();
    let mut retained = intake
        .records
        .lock()
        .unwrap()
        .get(&run_id)
        .unwrap()
        .verdict
        .subscribe();
    // Advance only the receiver's observed wall time, without invoking cleanup.
    // The completed HTTP round trip proves the listener and its timer are armed.
    intake.observe_time(deadline);
    assert!(retained.has_changed().is_ok());
    raw_http_test_support::clock::advance_timer_phase(Duration::from_secs(1)).await;
    tokio::time::timeout(Duration::from_secs(5), retained.changed())
        .await
        .expect("idle listener must reclaim expired history on its periodic tick")
        .expect_err("the expired record's final verdict sender must be released");
    runtime.shutdown().await;
}

#[tokio::test]
async fn original_window_replays_then_reclaims_settled_history_without_closing_new_intake() {
    let identity = RunnerProcessIdentity::new(uuid::Uuid::new_v4(), 1).unwrap();
    let (intake, mut receiver) = DispatchIntake::new(Arc::new(Semaphore::new(4)));
    let intake = Arc::new(intake);
    let mut originals = Vec::new();
    for accepted in [true, false] {
        let run_id = RunId::new_v4();
        let bytes = body(identity, run_id, 2_000);
        let submitted = submit(&intake, identity, run_id, bytes.clone(), 1_000);
        let work = receiver.recv().await.unwrap();
        let verdict = if accepted {
            Disposition::Accepted(Instant::now())
        } else {
            Disposition::Rejected
        };
        work.settle(verdict);
        drop(work);
        assert_eq!(submitted.await.unwrap(), verdict);
        intake.expire(u64::MAX);
        assert_eq!(
            submit(&intake, identity, run_id, bytes.clone(), u64::MAX)
                .await
                .unwrap(),
            Disposition::Unknown
        );
        assert_eq!(
            submit(&intake, identity, run_id, bytes.clone(), 1_001)
                .await
                .unwrap(),
            verdict
        );
        assert_eq!(
            submit(
                &intake,
                identity,
                run_id,
                body(identity, run_id, 3_000),
                1_001
            )
            .await
            .unwrap(),
            Disposition::Conflict,
            "a renewed deadline cannot replace the original delivery"
        );
        originals.push((run_id, bytes));
    }
    intake.expire(1_999);
    assert_eq!(intake.records.lock().unwrap().len(), 2);
    intake.expire(2_000);
    assert!(
        intake.records.lock().unwrap().is_empty(),
        "expired metadata must be released"
    );
    for (run_id, bytes) in originals {
        for now in [2_000, 1_000] {
            assert_eq!(
                submit(&intake, identity, run_id, bytes.clone(), now)
                    .await
                    .unwrap(),
                Disposition::Unknown,
                "expiry stays irreversible even if an older clock observation arrives"
            );
        }
    }
    assert!(receiver.try_recv().is_err());
    let fresh = RunId::new_v4();
    let submitted = submit(
        &intake,
        identity,
        fresh,
        body(identity, fresh, 3_000),
        2_000,
    );
    let work = receiver.recv().await.unwrap();
    let accepted = Disposition::Accepted(Instant::now());
    work.settle(accepted);
    drop(work);
    assert_eq!(submitted.await.unwrap(), accepted);
}

#[tokio::test]
async fn owner_loss_is_unknown_and_never_reopens_original_input_after_expiry() {
    let identity = RunnerProcessIdentity::new(uuid::Uuid::new_v4(), 1).unwrap();
    let (intake, mut receiver) = DispatchIntake::new(Arc::new(Semaphore::new(4)));
    let intake = Arc::new(intake);
    let run_id = RunId::new_v4();
    let bytes = body(identity, run_id, 2_000);
    let submitted = submit(&intake, identity, run_id, bytes.clone(), 1_000);
    drop(receiver.recv().await.unwrap());
    assert_eq!(submitted.await.unwrap(), Disposition::Unknown);
    assert_eq!(
        submit(&intake, identity, run_id, bytes.clone(), 1_001)
            .await
            .unwrap(),
        Disposition::Unknown
    );
    intake.expire(2_000);
    assert!(intake.records.lock().unwrap().is_empty());
    assert_eq!(
        submit(&intake, identity, run_id, bytes, 2_000)
            .await
            .unwrap(),
        Disposition::Unknown
    );
    assert!(receiver.try_recv().is_err());
}

#[tokio::test]
async fn history_expiry_does_not_drop_owned_admission_or_its_existing_observers() {
    let identity = RunnerProcessIdentity::new(uuid::Uuid::new_v4(), 1).unwrap();
    let (intake, mut receiver) = DispatchIntake::new(Arc::new(Semaphore::new(4)));
    let intake = Arc::new(intake);
    let run_id = RunId::new_v4();
    let bytes = body(identity, run_id, 2_000);
    let original = submit(&intake, identity, run_id, bytes.clone(), 1_000);
    let work = receiver.recv().await.unwrap();
    let permit = intake.try_reserve().unwrap();
    let mut timing = DispatchTiming::start(RUNNER_VERSION);
    let observer = intake.submit(
        identity,
        run_id,
        bytes.as_bytes(),
        permit,
        1_001,
        &mut timing,
    );
    tokio::pin!(observer);
    assert!(futures_util::poll!(observer.as_mut()).is_pending());
    intake.expire(2_000);
    assert!(intake.records.lock().unwrap().is_empty());
    assert_eq!(
        submit(&intake, identity, run_id, bytes.clone(), 2_000)
            .await
            .unwrap(),
        Disposition::Unknown
    );
    assert!(receiver.try_recv().is_err());
    // The retained admission owner can still finish rollback and settle callers
    // that subscribed while the original window was open.
    work.settle(Disposition::Rejected);
    drop(work);
    assert_eq!(original.await.unwrap(), Disposition::Rejected);
    assert_eq!(observer.await, Disposition::Rejected);
}
