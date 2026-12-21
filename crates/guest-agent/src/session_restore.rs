//! One bounded, conditional download into an already mounted, fresh Home.
//! Request and decoder errors can contain signed URLs or Session data. Never
//! include them in the helper's output.

use guest_contracts::session_backup::{RestoreReport, RestoreRequest};
use guest_contracts::session_files::restore_session_archive;
use std::io::{self, Read};
use std::path::Path;
use std::time::Duration;
use ureq::tls::{RootCerts, TlsConfig};

/// Read the object grant from stdin and report only publication and transfer size.
pub fn run_helper() -> io::Result<()> {
    let request: RestoreRequest = serde_json::from_reader(io::stdin().take(64 * 1024))?;
    let agent = ureq::Agent::config_builder()
        .https_only(true)
        .max_redirects(0)
        .timeout_global(Some(Duration::from_secs(6)))
        .tls_config(
            TlsConfig::builder()
                .root_certs(RootCerts::PlatformVerifier)
                .build(),
        )
        .build()
        .new_agent();
    let report = download(&agent, &request, &crate::reuse_preparation::home_path())?;
    serde_json::to_writer(io::stdout(), &report)?;
    Ok(())
}

fn download(
    agent: &ureq::Agent,
    request: &RestoreRequest,
    home: &Path,
) -> io::Result<RestoreReport> {
    let report = RestoreReport {
        restored: false,
        downloaded_bytes: 0,
    };
    let Ok(mut response) = agent
        .get(&request.url)
        .header("If-Match", &request.if_match)
        .header("Accept-Encoding", "identity")
        .call()
    else {
        return Ok(report);
    };
    // The same bytes can be uploaded by two different Runs with the same ETag.
    if response.status() != 200
        || response
            .headers()
            .get("x-amz-meta-source-run-id")
            .and_then(|h| h.to_str().ok())
            != Some(request.source_run_id.to_string().as_str())
    {
        return Ok(report);
    }
    let Some(length) = response.body().content_length() else {
        return Ok(report);
    };
    restore_session_archive(
        response.body_mut().as_reader(),
        length,
        &request.framework,
        home,
    )
}

#[cfg(test)]
mod tests;
