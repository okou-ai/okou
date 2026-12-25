use guest_contracts::failure_report::{
    GuestFailureReport, MAX_FAILURE_REPORT_BYTES, failure_report_path,
};
use sandbox::Sandbox;
use tracing::warn;

use runner_types::ids::RunId;

/// Read the volatile Guest failure report from `/dev/shm`.
///
/// Failure reports are optional and best-effort. They must never mask the
/// original process exit status, and any payload whose `run_id` does not match
/// the current Run is ignored.
pub(in crate::executor) async fn read_guest_failure_report(
    sandbox: &dyn Sandbox,
    run_id: RunId,
) -> Option<GuestFailureReport> {
    let path = failure_report_path();
    let expected_run_id = run_id.to_string();
    match sandbox
        .read_file(&path, MAX_FAILURE_REPORT_BYTES as u64)
        .await
    {
        Ok(Some(bytes)) if !bytes.iter().all(u8::is_ascii_whitespace) => {
            let report = GuestFailureReport::decode(&bytes, &expected_run_id);
            if report.is_none() {
                warn!(
                    run_id = %run_id,
                    "guest failure report was invalid or did not match run_id"
                );
            }
            report
        }
        Ok(_) => None,
        Err(e) => {
            warn!(run_id = %run_id, error = %e, "failed to read guest failure report");
            None
        }
    }
}
