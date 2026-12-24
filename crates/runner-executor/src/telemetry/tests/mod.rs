use super::*;
use runner_network::proxy::ProxyRegistryHandle;
use serde_json::{Value, json};
use tokio::net::UnixListener;

#[test]
fn session_restore_counts_acknowledged_gets_separately_from_startup() {
    let mut telemetry = JobTelemetry::new(RunId::new_v4(), None);
    for (outcome, bytes, gets) in [
        ("no_grant", None, Some(0)),
        ("miss", Some(12), Some(1)),
        ("installed", Some(42), Some(1)),
        ("uncertain", None, None),
    ] {
        telemetry.record_session_restore(Duration::from_millis(20), outcome, bytes);
        let op = telemetry.pending.operations().last().unwrap();
        assert_eq!(op.action_type, "runner_session_restore");
        assert_eq!(op.outcome.as_deref(), Some(outcome));
        assert_eq!(op.session_backup_downloaded_bytes, bytes);
        assert_eq!(op.session_backup_get_attempts, gets);
        assert!(op.home_reuse_result.is_none());
    }
}

fn proxy_control() -> (tempfile::TempDir, UnixListener, ProxyRegistryHandle) {
    use std::os::unix::fs::PermissionsExt;

    let directory = tempfile::Builder::new()
        .permissions(std::fs::Permissions::from_mode(0o700))
        .tempdir()
        .unwrap();
    let root = directory.path();
    let listener = UnixListener::bind(root.join("control.sock")).unwrap();
    let registry = ProxyRegistryHandle::new(root.join("registry"), root.join("lock"));
    registry.set_control_target_for_test(root.into(), "generation-1".into());
    (directory, listener, registry)
}

async fn reply_to_snapshot(
    listener: &UnixListener,
    run_id: RunId,
    request: Option<u64>,
    traffic: Value,
) {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    let (mut stream, _) = listener.accept().await.unwrap();
    let mut bytes = vec![0; stream.read_u32().await.unwrap() as usize];
    stream.read_exact(&mut bytes).await.unwrap();
    let query: Value = serde_json::from_slice(&bytes).unwrap();
    assert_eq!(query["method"], "usage.snapshot");
    assert_eq!(query["params"]["runId"], run_id.to_string());
    let reply = serde_json::to_vec(&json!({
        "type": "result", "requestId": query["requestId"], "generation": "generation-1",
        "data": {
            "state": "available", "runId": run_id, "revision": 3,
            "sampledAtMs": 1_700_000_005_000_u64, "firstLlmRequestAtMs": request,
            "traffic": traffic,
            "observedResponses": 0, "outstandingResponses": 0,
            "complete": false, "reasons": ["interrupted"],
            "totals": {"input": 0, "cacheRead": 0, "cacheCreation": 0, "output": 0, "total": 0}
        }
    }))
    .unwrap();
    stream.write_u32(reply.len() as u32).await.unwrap();
    stream.write_all(&reply).await.unwrap();
    stream.shutdown().await.unwrap();
}

#[tokio::test]
async fn first_llm_request_uses_dispatch_time_even_when_the_response_is_interrupted() {
    let (_dir, listener, registry) = proxy_control();
    let spawn = 1_700_000_000_000_u64;
    for (api_start, request, expected) in [
        (Some(spawn - 250), Some(spawn + 800), 2),
        (None, Some(spawn + 800), 1),
        (Some(123), Some(spawn + 800), 1),
        (Some(spawn - 250), None, 0),
        (None, Some(spawn - 1), 0),
    ] {
        let run_id = RunId::new_v4();
        let mut telemetry = JobTelemetry::new(run_id, None);
        telemetry.track_network(registry.run_usage(run_id));
        telemetry.track_first_llm_request(spawn, api_start);
        telemetry.record("agent_execute", Duration::from_secs(5), false, None);
        let addon = reply_to_snapshot(&listener, run_id, request, Value::Null);
        let ((), served) = tokio::join!(
            telemetry.record_network(),
            tokio::time::timeout(Duration::from_secs(5), addon)
        );
        served.unwrap();
        let ops = serde_json::to_value(telemetry.pending.operations()).unwrap();
        let ops = ops.as_array().unwrap();
        assert_eq!(ops.len(), 1 + expected);
        assert_eq!(ops[0]["action_type"], "agent_execute");
        if expected > 0 {
            assert_eq!(ops[1]["action_type"], "spawn_to_first_llm_request");
            assert_eq!(ops[1]["duration_ms"], 800);
            assert_eq!(ops[1]["ts"], "2023-11-14T22:13:20.800Z");
        }
        if expected == 2 {
            assert_eq!(ops[2]["action_type"], "api_to_first_llm_request");
            assert_eq!(ops[2]["duration_ms"], 1050);
            assert_eq!(ops[2]["ts"], ops[1]["ts"]);
        }
    }
}

#[tokio::test]
async fn final_traffic_is_independent_of_raw_files_batches_and_receipts() {
    use raw_http_test_support::raw_http::{RawHttpAction, RawHttpTestServer, json_response};
    use runner_network::network_logs::{NetworkLogUploadSessionOutcome, upload_network_logs};
    use runner_remote::telemetry::Sink;
    use runner_types::types::SubscriptionUsageIdentity;

    let (dir, listener, registry) = proxy_control();
    let receipt = |ingested| {
        RawHttpAction::Respond(json_response(
            "200 OK",
            &json!({"ingested": ingested, "failed": 0}).to_string(),
        ))
    };
    for (debug_run, file_present, raw_receipts) in [
        (false, false, vec![]),
        (false, true, vec![]),
        (true, true, vec![receipt(1), receipt(1)]),
        (true, true, vec![receipt(0)]),
    ] {
        let batches = raw_receipts.len();
        let server =
            RawHttpTestServer::spawn(raw_receipts.into_iter().chain([receipt(1)]).collect()).await;
        let run_id = RunId::new_v4();
        let mut context = runner_types::test_fixtures::execution_context_for_test(run_id);
        context.debug_run = debug_run;
        context.cli_agent_type = "codex".into();
        context.subscription_usage_identity = Some(SubscriptionUsageIdentity {
            user_id: "owner".into(),
            org_id: "org".into(),
            provider_type: None,
            account_id: None,
        });
        let direct = Sink::for_test(&server.url())
            .unwrap()
            .for_job(&context, "v1")
            .unwrap();
        let mut telemetry = JobTelemetry::new(run_id, None);
        telemetry.direct = Some(direct.clone());
        // A Blank registration followed by another attempt, with no Agent ready event.
        {
            let mut phase = telemetry.concurrent_phase();
            let (_, proxy) = phase.collectors();
            proxy
                .track_network(registry.run_usage(run_id))
                .observe_packet(11);
        }
        telemetry
            .track_network(registry.run_usage(run_id))
            .observe_packet(13);

        let path = dir.path().join(format!("network-{run_id}.jsonl"));
        if file_present {
            // A stale file must not authorize a network upload on an ordinary run.
            // Each input record consumes more than half the upload batch budget.
            let row = json!({
                "timestamp": "2026-12-10T01:02:04Z", "type": "http", "request_size": 5,
                "response_size": 7, "latency_ms": 30, "padding": "x".repeat(530 * 1024)
            });
            std::fs::write(&path, format!("{row}\n{row}\n")).unwrap();
        }
        let result = upload_network_logs(&direct, run_id, &path).await;
        assert_eq!(
            result,
            if batches == 2 {
                NetworkLogUploadSessionOutcome::Success
            } else {
                NetworkLogUploadSessionOutcome::Excluded
            }
        );

        let traffic = json!({
            "netTxBytes": 10, "netRxBytes": 14, "connCount": 2, "maxConnDurationMs": 30,
        });
        let addon = reply_to_snapshot(&listener, run_id, None, traffic);
        let ((), served) = tokio::join!(
            telemetry.flush(),
            tokio::time::timeout(Duration::from_secs(5), addon)
        );
        served.unwrap();
        let requests = server.assert_finished_with_requests().await;
        assert_eq!(requests.len(), batches + 1);
        let (operations, network) = requests.split_last().unwrap();
        assert!(
            network
                .iter()
                .all(|r| r
                    .starts_with("POST /v1/datasets/vm0-sandbox-telemetry-network-dev/ingest "))
        );
        assert!(operations.starts_with("POST /v1/datasets/vm0-sandbox-op-log-dev/ingest "));
        let [summary]: [Value; 1] =
            serde_json::from_str(operations.split_once("\r\n\r\n").unwrap().1).unwrap();
        assert_eq!(summary["op_type"], "sandbox_network_summary");
        assert_eq!(summary["run_id"], run_id.to_string());
        assert_eq!(summary["user_id"], "owner");
        assert_eq!(summary["success"], true);
        assert_eq!(summary["net_tx_bytes"], 34);
        assert_eq!(summary["net_rx_bytes"], 14);
        assert_eq!(summary["conn_count"], 2);
        assert_eq!(summary["max_conn_duration_ms"], 30);
        assert_eq!(summary["duration_ms"], 30);
    }
}

#[tokio::test]
async fn unavailable_proxy_preserves_only_observed_packet_bytes() {
    let directory = tempfile::tempdir().unwrap();
    let registry = ProxyRegistryHandle::new(
        directory.path().join("registry"),
        directory.path().join("lock"),
    );
    for bytes in [0, 63] {
        let run = RunId::new_v4();
        let mut telemetry = JobTelemetry::new(run, None);
        let packets = telemetry.track_network(registry.run_usage(run));
        if bytes != 0 {
            packets.observe_packet(bytes);
        }
        telemetry.record_network().await;
        let ops = telemetry.pending_rows();
        if bytes == 0 {
            assert_eq!(ops, json!([]));
        } else {
            assert_eq!(ops[0]["net_tx_bytes"], bytes);
            assert_eq!(ops[0]["conn_count"], 0);
            assert_eq!(ops[0]["success"], false);
            assert_eq!(ops[0]["outcome"], "partial");
        }
    }
}

#[test]
fn sandbox_op_serializes_base_observations() {
    let op = SandboxOp {
        ts: "2026-01-15T10:00:00+00:00".to_string(),
        action_type: "sandbox_create".to_string(),
        duration_ms: 1500,
        success: true,
        error: None,
        outcome: None,
        reason: None,
        runner_startup_path: None,
        is_first_run: None,
        reuse_key: None,
        cache_key: None,
        profile_name: None,
        image_generation: None,
        home_reuse_result: None,
        session_backup_downloaded_bytes: None,
        session_backup_get_attempts: None,
        sandbox_reuse_result: None,
        runner_pre_spawn_concurrency_bucket: None,
        runner_resource_budget_vcpu_utilization_bucket: None,
        runner_resource_budget_memory_utilization_bucket: None,
        runner_resource_budget_lease_count_bucket: None,
        dns_readiness: None,
        traffic: None,
        storage_batch: None,
        storage_stage_write: None,
        archive_size_mismatch: None,
        archive_connection_attempt: None,
        home: None,
    };
    let json = serde_json::to_value(&op).unwrap();
    assert_eq!(
        json,
        serde_json::json!({
            "ts": "2026-01-15T10:00:00+00:00",
            "action_type": "sandbox_create",
            "duration_ms": 1500,
            "success": true,
        })
    );
}

#[test]
fn bounded_outcome_serializes_fixed_dimensions() {
    let mut telemetry = JobTelemetry::new(RunId::from(uuid::Uuid::nil()), None);
    telemetry.record_bounded_outcome(
        "storage_cache_fresh_delivery_scan_groups",
        true,
        "17_plus",
        Some("prepared"),
    );

    assert_eq!(
        serde_json::to_value(&telemetry.pending.operations()[0]).unwrap(),
        serde_json::json!({
            "ts": telemetry.pending.operations()[0].ts.clone(),
            "action_type": "storage_cache_fresh_delivery_scan_groups",
            "duration_ms": 0,
            "success": true,
            "outcome": "17_plus",
            "reason": "prepared",
        })
    );
}

#[test]
fn storage_batch_telemetry_subtracts_guest_server_duration() {
    let mut telemetry = JobTelemetry::new(RunId::from(uuid::Uuid::nil()), None);
    telemetry.record_storage_apply_batch(
        Duration::from_millis(42),
        true,
        Some(31),
        &sandbox::StorageManifestTiming::default(),
        StorageBatchDimensions {
            transport_position: "dedicated_middle",
            manifest_size_bucket: "32_to_64_kib",
            payload_size_bucket: "none",
        },
    );

    let batches = telemetry.pending_storage_batch_payloads();
    assert_eq!(batches.len(), 1);
    assert_eq!(batches[0]["duration_ms"], 42);
    assert_eq!(batches[0]["storage_batch_guest_duration_ms"], 31);
    assert_eq!(batches[0]["storage_batch_outer_residual_ms"], 11);
    assert_eq!(batches[0]["storage_batch_timing"], "paired");
}

#[test]
fn storage_host_telemetry_preserves_coverage_units_and_missing_phases() {
    use sandbox::{StorageManifestRequestTiming, StorageManifestTiming};
    let mut telemetry = JobTelemetry::new(RunId::from(uuid::Uuid::nil()), None);
    let dimensions = || StorageBatchDimensions {
        transport_position: "dedicated_middle",
        manifest_size_bucket: "32_to_64_kib",
        payload_size_bucket: "64_to_256_kib",
    };
    let full = StorageManifestTiming {
        admission: Some(Duration::from_millis(1)),
        request: StorageManifestRequestTiming {
            host: sandbox::RequestTiming {
                setup: Some(Duration::from_millis(2)),
                frame_builder_wait: Some(Duration::from_millis(3)),
                frame_encode: Some(Duration::from_millis(4)),
                writer_wait: Some(Duration::from_millis(5)),
                frame_write: Some(Duration::from_millis(6)),
                response_wait: Some(Duration::from_millis(7)),
                result_decode: Some(Duration::from_millis(8)),
            },
            guest: sandbox::StorageManifestGuestTiming {
                request_ownership_us: Some(0),
                worker_wait_us: Some(9_007_199_254_740_991),
                response_prepare_us: Some(42),
            },
            resources: sandbox::StorageManifestResources {
                containment_wall_us: Some(1),
                collection_us: Some(0),
                cpu_usage_us: Some(2),
                cpu_throttled_us: Some(0),
                memory_peak_bytes: Some(9_007_199_254_740_991),
                memory_events_oom: Some(0),
                memory_events_oom_kill: Some(0),
                memory_events_oom_group_kill: Some(0),
                pids_events_max: Some(0),
            },
        },
        resource_log: Some(Duration::from_millis(9)),
    };
    telemetry.record_storage_apply_batch(
        Duration::from_millis(100),
        true,
        Some(0),
        &full,
        dimensions(),
    );
    let partial = StorageManifestTiming {
        admission: Some(Duration::ZERO),
        request: StorageManifestRequestTiming {
            host: sandbox::RequestTiming {
                setup: Some(Duration::from_nanos(1)),
                result_decode: Some(Duration::from_millis(u64::from(u32::MAX) + 1)),
                ..sandbox::RequestTiming::default()
            },
            guest: sandbox::StorageManifestGuestTiming {
                request_ownership_us: Some(9_007_199_254_740_992),
                worker_wait_us: Some(0),
                ..sandbox::StorageManifestGuestTiming::default()
            },
            resources: sandbox::StorageManifestResources {
                cpu_usage_us: Some(0),
                memory_peak_bytes: Some(u64::MAX),
                ..sandbox::StorageManifestResources::default()
            },
        },
        ..StorageManifestTiming::default()
    };
    telemetry.record_storage_apply_batch(
        Duration::from_millis(100),
        false,
        None,
        &partial,
        dimensions(),
    );
    telemetry.record_storage_apply_batch(
        Duration::ZERO,
        true,
        None,
        &StorageManifestTiming::default(),
        dimensions(),
    );
    let batches = telemetry.pending_storage_batch_payloads();
    assert_eq!(batches[0]["storage_batch_host_timing"], "complete");
    assert_eq!(batches[0]["storage_batch_guest_timing"], "complete");
    assert_eq!(batches[0]["storage_batch_resources"], "complete");
    assert_eq!(batches[0]["storage_batch_guest_request_ownership_us"], 0);
    assert_eq!(
        batches[0]["storage_batch_guest_worker_wait_us"],
        9_007_199_254_740_991_u64
    );
    assert_eq!(batches[0]["storage_batch_guest_response_prepare_us"], 42);
    assert_eq!(batches[0]["storage_batch_resource_collection_us"], 0);
    assert_eq!(
        batches[0]["storage_batch_memory_peak_bytes"],
        9_007_199_254_740_991_u64
    );
    for (field, value) in [
        ("storage_batch_admission_ms", 1),
        ("storage_batch_request_setup_ms", 2),
        ("storage_batch_frame_builder_wait_ms", 3),
        ("storage_batch_frame_encode_ms", 4),
        ("storage_batch_writer_wait_ms", 5),
        ("storage_batch_frame_write_ms", 6),
        ("storage_batch_response_wait_ms", 7),
        ("storage_batch_result_decode_ms", 8),
        ("storage_batch_resource_log_ms", 9),
    ] {
        assert_eq!(batches[0][field], value);
    }
    assert_eq!(
        batches[0]["storage_batch_payload_size_bucket"],
        "64_to_256_kib"
    );
    assert_eq!(batches[1]["storage_batch_host_timing"], "partial");
    assert_eq!(batches[1]["storage_batch_guest_timing"], "partial");
    assert_eq!(batches[1]["storage_batch_resources"], "partial");
    assert_eq!(batches[1]["storage_batch_guest_worker_wait_us"], 0);
    assert_eq!(batches[1]["storage_batch_cpu_usage_us"], 0);
    assert!(
        batches[1]
            .get("storage_batch_guest_request_ownership_us")
            .is_none()
    );
    assert!(batches[1].get("storage_batch_memory_peak_bytes").is_none());
    assert_eq!(batches[1]["success"], false);
    assert_eq!(batches[1]["storage_batch_admission_ms"], 0);
    assert_eq!(batches[1]["storage_batch_request_setup_ms"], 0);
    assert!(batches[1].get("storage_batch_frame_write_ms").is_none());
    assert!(batches[1].get("storage_batch_result_decode_ms").is_none());
    assert!(batches[1].get("storage_batch_resource_log_ms").is_none());
    assert_eq!(batches[2]["storage_batch_host_timing"], "unavailable");
    assert_eq!(batches[2]["storage_batch_guest_timing"], "unavailable");
    assert_eq!(batches[2]["storage_batch_resources"], "unavailable");
    assert!(batches[2].get("storage_batch_admission_ms").is_none());
}

#[test]
fn api_startup_boundaries_serialize_bounded_startup_metadata() {
    let mut telemetry = JobTelemetry::new(RunId::from(uuid::Uuid::nil()), None);
    let budget = Arc::new(ResourceBudget::new(4, 400, 1.0, 0));
    let _lease = ResourceBudget::try_reserve_lease(&budget, 2, 300).unwrap();
    let mut attribution =
        RunnerPreSpawnAttribution::new(RunnerPreSpawnConcurrencyBucket::ThreeToFour);
    attribution.set_resource_budget_occupancy(RunnerResourceBudgetOccupancy::capture(&budget));
    telemetry.start_runner_pre_spawn_attribution(attribution);
    telemetry.record_api_to_spawn(
        Duration::from_millis(125),
        RunnerStartupPath::Home,
        SandboxReuseResult::PoolMiss,
    );
    telemetry.record_api_to_agent_ready(
        Duration::from_millis(150),
        RunnerStartupPath::Home,
        SandboxReuseResult::PoolMiss,
    );

    assert_eq!(
        serde_json::to_value(&telemetry.pending.operations()[0]).unwrap(),
        serde_json::json!({
            "ts": telemetry.pending.operations()[0].ts.clone(),
            "action_type": "api_to_spawn",
            "duration_ms": 125,
            "success": true,
            "runner_startup_path": "home",
            "sandbox_reuse_result": "poolMiss",
            "runner_pre_spawn_concurrency_bucket": "3_4",
            "runner_resource_budget_vcpu_utilization_bucket": "51_75",
            "runner_resource_budget_memory_utilization_bucket": "51_75",
            "runner_resource_budget_lease_count_bucket": "1",
        })
    );
    assert_eq!(
        serde_json::to_value(&telemetry.pending.operations()[1]).unwrap(),
        serde_json::json!({
            "ts": telemetry.pending.operations()[1].ts.clone(),
            "action_type": "api_to_agent_ready",
            "duration_ms": 150,
            "success": true,
            "runner_startup_path": "home",
            "sandbox_reuse_result": "poolMiss",
            "runner_pre_spawn_concurrency_bucket": "3_4",
            "runner_resource_budget_vcpu_utilization_bucket": "51_75",
            "runner_resource_budget_memory_utilization_bucket": "51_75",
            "runner_resource_budget_lease_count_bucket": "1",
        })
    );
}

#[test]
fn resource_budget_occupancy_uses_fixed_buckets() {
    for (allocated, effective, expected) in [
        (
            0,
            0,
            RunnerResourceBudgetUtilizationBucket::ZeroToTwentyFive,
        ),
        (1, 0, RunnerResourceBudgetUtilizationBucket::OverOneHundred),
        (
            25,
            100,
            RunnerResourceBudgetUtilizationBucket::ZeroToTwentyFive,
        ),
        (
            26,
            100,
            RunnerResourceBudgetUtilizationBucket::TwentySixToFifty,
        ),
        (
            50,
            100,
            RunnerResourceBudgetUtilizationBucket::TwentySixToFifty,
        ),
        (
            51,
            100,
            RunnerResourceBudgetUtilizationBucket::FiftyOneToSeventyFive,
        ),
        (
            75,
            100,
            RunnerResourceBudgetUtilizationBucket::FiftyOneToSeventyFive,
        ),
        (
            76,
            100,
            RunnerResourceBudgetUtilizationBucket::SeventySixToOneHundred,
        ),
        (
            100,
            100,
            RunnerResourceBudgetUtilizationBucket::SeventySixToOneHundred,
        ),
        (
            101,
            100,
            RunnerResourceBudgetUtilizationBucket::OverOneHundred,
        ),
    ] {
        assert_eq!(
            RunnerResourceBudgetUtilizationBucket::from_allocation(allocated, effective),
            expected,
        );
    }

    for (count, expected) in [
        (0, RunnerResourceBudgetLeaseCountBucket::Zero),
        (1, RunnerResourceBudgetLeaseCountBucket::One),
        (2, RunnerResourceBudgetLeaseCountBucket::Two),
        (3, RunnerResourceBudgetLeaseCountBucket::ThreeToFour),
        (4, RunnerResourceBudgetLeaseCountBucket::ThreeToFour),
        (5, RunnerResourceBudgetLeaseCountBucket::FiveToEight),
        (8, RunnerResourceBudgetLeaseCountBucket::FiveToEight),
        (9, RunnerResourceBudgetLeaseCountBucket::NinePlus),
    ] {
        assert_eq!(
            RunnerResourceBudgetLeaseCountBucket::from_count(count),
            expected,
        );
    }
}

#[test]
fn new_creates_empty_telemetry() {
    let telemetry = JobTelemetry::new(RunId::from(uuid::Uuid::nil()), None);
    assert!(telemetry.pending.is_empty());
    assert!(telemetry.pending.age().is_none());
    assert!(telemetry.in_flight_flushes.is_empty());
}

#[test]
fn record_buffers_ops() {
    let mut telemetry = JobTelemetry::new(RunId::from(uuid::Uuid::nil()), None);

    telemetry.record("sandbox_create", Duration::from_millis(500), true, None);
    telemetry.record(
        "agent_execute",
        Duration::from_secs(10),
        false,
        Some("timeout"),
    );

    assert_eq!(telemetry.pending.len(), 2);
    assert_eq!(
        telemetry.pending.operations()[0].action_type,
        "sandbox_create"
    );
    assert_eq!(telemetry.pending.operations()[0].duration_ms, 500);
    assert!(telemetry.pending.operations()[0].success);
    assert!(telemetry.pending.operations()[0].error.is_none());
    assert_eq!(
        telemetry.pending.operations()[1].action_type,
        "agent_execute"
    );
    assert!(!telemetry.pending.operations()[1].success);
    assert_eq!(
        telemetry.pending.operations()[1].error.as_deref(),
        Some("timeout")
    );
    assert!(telemetry.pending.age().is_some());
}

#[test]
fn record_saturates_large_duration() {
    let mut telemetry = JobTelemetry::new(RunId::from(uuid::Uuid::nil()), None);

    telemetry.record("huge_op", Duration::MAX, true, None);

    assert_eq!(telemetry.pending.len(), 1);
    assert_eq!(telemetry.pending.operations()[0].duration_ms, u64::MAX);
}

#[tokio::test]
async fn record_within_threshold_does_not_flush() {
    let mut telemetry = JobTelemetry::new(RunId::from(uuid::Uuid::nil()), None);

    telemetry.record("op1", Duration::from_millis(10), true, None);
    telemetry.record("op2", Duration::from_millis(10), true, None);

    assert_eq!(telemetry.pending_ops_snapshot().len(), 2);
    assert!(telemetry.pending.age().is_some());
}

#[tokio::test]
async fn merged_pending_phases_keep_the_earliest_age_and_insertion_order() {
    for older_phase in [false, true] {
        let mut telemetry = JobTelemetry::new(RunId::new_v4(), None);
        let mut phase = telemetry.fork_concurrent_phase();
        telemetry.record("parent", Duration::ZERO, true, None);
        phase.record("phase", Duration::ZERO, true, None);
        let older = if older_phase {
            &mut phase
        } else {
            &mut telemetry
        };
        older.rewind_oldest_pending_for_test(FLUSH_THRESHOLD + Duration::from_millis(1));
        telemetry.merge_concurrent_phase(phase);
        assert_eq!(
            telemetry
                .pending
                .operations()
                .iter()
                .map(|op| op.action_type.as_str())
                .collect::<Vec<_>>(),
            ["parent", "phase"]
        );
        telemetry.record("trigger", Duration::ZERO, true, None);

        assert!(telemetry.pending.is_empty());
        assert_eq!(telemetry.in_flight_flushes.len(), 1);
        telemetry.flush().await;
    }
}

#[tokio::test]
async fn first_run_context_survives_concurrent_phase_ownership() {
    let mut telemetry = JobTelemetry::new(RunId::new_v4(), None);
    telemetry.set_first_run(Some(true));
    let mut phase = telemetry.fork_concurrent_phase();
    phase.record("concurrent", Duration::ZERO, true, None);
    telemetry.merge_concurrent_phase(phase);
    telemetry.record("continued", Duration::ZERO, true, None);
    let operations = telemetry.pending.operations();
    assert_eq!(operations.len(), 2);
    assert!(operations.iter().all(|op| op.is_first_run == Some(true)));
}
