//! Isolate the mock CLI's process environment and keep both lookups stalled
//! through both the first prompt and terminal result.
use guest_agent::http::HttpClient;
use guest_agent_tests as common;
use std::time::Duration;

#[tokio::test]
async fn claude_finishes_while_both_passive_requests_are_still_open()
-> Result<(), Box<dyn std::error::Error>> {
    let mock = common::build_and_locate_mock()?;
    let home = tempfile::tempdir()?;
    unsafe {
        common::setup_env(&mock, home.path(), "echo ready", 3, 1)?;
    }
    let mut runtime = common::guest_runtime_from_process_env()?;
    let _files = common::RunFilesGuard::new_for_paths(&runtime.paths);
    let mut server = common::ControlledHttpServer::start().await?;
    runtime
        .config
        .feature_flags
        .insert("onDemandConnectorSkills".into(), true);
    runtime
        .config
        .feature_flags
        .insert("forYouInnerVoice".into(), true);
    runtime.http = HttpClient::with_api_config(
        &server.base_url,
        "test-token",
        &runtime.config.run_id,
        Duration::ZERO,
    )?;
    let execution = common::execute_cli_for_runtime(&runtime, common::spawn_dummy_heartbeat());
    let deadline = Duration::from_secs(5);
    let mut connectors = None;
    let mut suggestions = None;
    let mut saw_events = false;
    tokio::pin!(execution);
    let result = tokio::time::timeout(deadline, async {
        loop {
            tokio::select! {
                result = &mut execution => break result,
                request = server.next_request(deadline) => {
                    let request = request.expect("Guest request");
                    if request.request.path == "/api/runs/current/inner-voice/connectors" {
                        assert!(connectors.replace(request).is_none());
                    } else if request.request.path == "/api/runs/current/inner-voice/suggestions" {
                        assert!(suggestions.replace(request).is_none());
                    } else {
                        saw_events |= request.request.path == "/api/webhooks/run/events";
                        request.respond(200).expect("acknowledge Guest webhook");
                    }
                }
            }
        }
    })
    .await??;
    assert_eq!(result.exit_code, common::CLEAN_EXIT);
    assert!(saw_events);
    assert!(connectors.is_some());
    assert!(suggestions.is_some());
    Ok(())
}
