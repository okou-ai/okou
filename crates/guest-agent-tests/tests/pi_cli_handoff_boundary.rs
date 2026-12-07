//! The Pi RPC stream must start with an official JSON record: stdout closing
//! or non-JSON output before one fails the run instead of starting the public
//! event pipeline.

use guest_agent_tests as common;

use guest_contracts::diagnostics::CliTerminationReason;
use std::collections::HashMap;
use std::os::unix::fs::PermissionsExt;
use std::time::Duration;

struct BoundaryCase {
    name: &'static str,
    script: &'static str,
    expected_code: &'static str,
}

#[tokio::test]
async fn guest_fails_closed_before_pi_rpc_startup() -> Result<(), Box<dyn std::error::Error>> {
    let cases = [
        BoundaryCase {
            name: "closed-before-startup",
            script: "exec >&-",
            expected_code: "PI_HANDOFF_BOUNDARY_MISSING",
        },
        BoundaryCase {
            name: "not-json-before-startup",
            script: "printf '%s\\n' 'not json'",
            expected_code: "PI_HANDOFF_BOUNDARY_INVALID",
        },
    ];
    let original_directory = std::env::current_dir()?;
    let base_path = std::env::var_os("PATH").unwrap_or_default();

    for (index, case) in cases.iter().enumerate() {
        let tmp = tempfile::tempdir()?;
        let server = common::RecordingServer::start(200, Duration::ZERO).await?;
        let bin_dir = tmp.path().join("bin");
        std::fs::create_dir_all(&bin_dir)?;
        let okou = bin_dir.join("okou");
        std::fs::write(
            &okou,
            format!(
                "#!/bin/sh\nset -eu\n{}\nwhile :; do sleep 1; done\n",
                case.script
            ),
        )?;
        let mut permissions = std::fs::metadata(&okou)?.permissions();
        permissions.set_mode(0o700);
        std::fs::set_permissions(&okou, permissions)?;

        let run_id = format!("00000000-0000-4000-8000-{:012}", index + 200);
        let runtime_dir = guest_contracts::runtime_paths::run_dir_for_home(tmp.path(), &run_id)?;
        unsafe {
            common::clear_guest_agent_bootstrap_env_for_test();
            std::env::set_var(guest_contracts::env::CLI_AGENT_TYPE_ENV, "pi");
            std::env::set_var(guest_contracts::env::RUN_ID_ENV, &run_id);
            std::env::set_var(
                guest_contracts::env::CANONICAL_API_URL_ENV,
                &server.base_url,
            );
            std::env::set_var(guest_contracts::env::CANONICAL_API_TOKEN_ENV, "test-token");
            std::env::set_var(
                guest_contracts::env::CANONICAL_SANDBOX_ID_ENV,
                "00000000-0000-4000-8000-000000000abc",
            );
            std::env::set_var("HOME", tmp.path());
            std::env::set_var("PATH", &base_path);
            std::env::set_var("OKOU_TEST_PI_CLI_PATH", &okou);
            common::set_run_payload_file_env_for_test(
                &runtime_dir,
                &guest_contracts::env::RunPayload {
                    prompt: format!("reject {} Pi handoff boundary", case.name),
                    pi_launch_config: r#"{"schemaVersion":2}"#.to_string(),
                    pi_model_config: "{}".to_string(),
                    pi_session_id: "11111111-1111-4111-8111-111111111111".to_string(),
                    ..guest_contracts::env::RunPayload::default()
                },
            )?;
            common::set_user_env_file_env_for_test(&runtime_dir, &HashMap::new())?;
        }
        common::ensure_canonical_workspace_for_test()?;
        std::env::set_current_dir(tmp.path())?;

        let runtime = common::guest_runtime_from_process_env()?;
        let result = tokio::time::timeout(
            Duration::from_secs(10),
            common::execute_cli_for_runtime(&runtime, common::spawn_dummy_heartbeat()),
        )
        .await
        .unwrap_or_else(|_| panic!("{} boundary case timed out", case.name))?;
        std::env::set_current_dir(&original_directory)?;

        let control_error = result
            .control_error
            .unwrap_or_else(|| panic!("{} boundary case must fail", case.name))
            .to_string();
        assert!(
            control_error.contains(case.expected_code),
            "{} boundary case produced unexpected error: {control_error}",
            case.name
        );
        assert_eq!(
            result.cli_termination.map(|termination| termination.reason),
            Some(CliTerminationReason::StdoutIngestion)
        );
    }

    // When the Pi child actually exits before RPC startup instead of staying
    // alive after breaking framing, Guest observes the child exit rather than
    // attributing it to Guest-initiated StdoutIngestion termination, and only
    // probes disk for a vanished child or explicit disk-full stderr.
    for (offset, (name, script, expected_probe)) in [
        ("exited-before-startup", "exit 2", true),
        (
            "invalid-before-startup-non-disk-stderr",
            "printf '%s\\n' 'not json'\nprintf '%s\\n' 'syntax error' >&2\nexit 1",
            false,
        ),
        (
            "invalid-before-startup-enospc-stderr",
            "printf '%s\\n' 'not json'\nprintf '%s\\n' 'ENOSPC: no space left on device' >&2\nexit 1",
            true,
        ),
    ]
    .into_iter()
    .enumerate()
    {
        let tmp = tempfile::tempdir()?;
        let server = common::RecordingServer::start(200, Duration::ZERO).await?;
        let bin_dir = tmp.path().join("bin");
        std::fs::create_dir_all(&bin_dir)?;
        let okou = bin_dir.join("okou");
        std::fs::write(&okou, format!("#!/bin/sh\nset -eu\n{script}\n"))?;
        let mut permissions = std::fs::metadata(&okou)?.permissions();
        permissions.set_mode(0o700);
        std::fs::set_permissions(&okou, permissions)?;

        let run_id = format!("00000000-0000-4000-8000-{:012}", 300 + offset);
        let runtime_dir = guest_contracts::runtime_paths::run_dir_for_home(tmp.path(), &run_id)?;
        unsafe {
            common::clear_guest_agent_bootstrap_env_for_test();
            std::env::set_var(guest_contracts::env::CLI_AGENT_TYPE_ENV, "pi");
            std::env::set_var(guest_contracts::env::RUN_ID_ENV, &run_id);
            std::env::set_var(
                guest_contracts::env::CANONICAL_API_URL_ENV,
                &server.base_url,
            );
            std::env::set_var(guest_contracts::env::CANONICAL_API_TOKEN_ENV, "test-token");
            std::env::set_var(
                guest_contracts::env::CANONICAL_SANDBOX_ID_ENV,
                "00000000-0000-4000-8000-000000000abc",
            );
            std::env::set_var("HOME", tmp.path());
            std::env::set_var("PATH", &base_path);
            std::env::set_var("OKOU_TEST_PI_CLI_PATH", &okou);
            common::set_run_payload_file_env_for_test(
                &runtime_dir,
                &guest_contracts::env::RunPayload {
                    prompt: format!("observe exited Pi startup {name}"),
                    pi_launch_config: r#"{"schemaVersion":2}"#.to_string(),
                    pi_model_config: "{}".to_string(),
                    pi_session_id: "11111111-1111-4111-8111-111111111111".to_string(),
                    ..guest_contracts::env::RunPayload::default()
                },
            )?;
            common::set_user_env_file_env_for_test(&runtime_dir, &HashMap::new())?;
        }
        common::ensure_canonical_workspace_for_test()?;
        std::env::set_current_dir(tmp.path())?;

        let runtime = common::guest_runtime_from_process_env()?;
        let err = tokio::time::timeout(
            Duration::from_secs(10),
            common::execute_cli_for_runtime(&runtime, common::spawn_dummy_heartbeat()),
        )
        .await
        .unwrap_or_else(|_| panic!("{name} timed out"))
        .expect_err("exited Pi startup failure must surface the execution error");
        std::env::set_current_dir(&original_directory)?;
        assert_eq!(err.warrants_disk_probe(), expected_probe, "{name}: {err}");
    }

    Ok(())
}
