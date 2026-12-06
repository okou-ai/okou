//! Raw CLI stderr diagnostic tail collection.
//!
//! This module keeps stderr collection bounded and intentionally leaves final
//! secret masking to the shared CLI execution path.

use guest_contracts::cli_stderr_diagnostics::{
    CLI_STDERR_OMITTED_LONG_LINE, CLI_STDERR_RESULT_MAX_LINE_BYTES, CLI_STDERR_RESULT_MAX_LINES,
};
use std::collections::VecDeque;
use std::time::Duration;
use tokio::io::{AsyncRead, AsyncReadExt};
use tokio::runtime::Handle;
use tokio::task::JoinHandle;

use super::{pi_preparation_timing, pi_startup::PiStartupSegments};

const STDERR_READ_BUFFER_BYTES: usize = 8 * 1024;
const STDERR_DRAIN_GRACE: Duration = Duration::from_secs(2);

/// Owns the collector and raw diagnostic lines for a native stdio client.
pub(super) struct NativeStderrTail {
    worker: Option<JoinHandle<Vec<String>>>,
    lines: Vec<String>,
}

impl NativeStderrTail {
    pub(super) fn spawn(runtime: &Handle, stderr: impl AsyncRead + Unpin + Send + 'static) -> Self {
        Self {
            worker: Some(runtime.spawn(collect_stderr_result_tail(stderr))),
            lines: Vec::new(),
        }
    }

    pub(super) fn lines(&self) -> &[String] {
        &self.lines
    }

    /// Cancelling a pending drain keeps the worker available for a later drain.
    pub(super) async fn drain(&mut self) {
        let Some(worker) = self.worker.as_mut() else {
            return;
        };
        if !worker.is_finished() {
            tokio::task::yield_now().await;
        }

        match tokio::time::timeout(STDERR_DRAIN_GRACE, worker).await {
            Ok(Ok(lines)) => {
                self.lines = lines;
                self.worker = None;
            }
            Ok(Err(_)) => self.worker = None,
            Err(_) => {
                if let Some(worker) = self.worker.take() {
                    worker.abort();
                    let _ = worker.await;
                }
            }
        }
    }

    pub(super) fn abort(&mut self) {
        if let Some(worker) = self.worker.take() {
            worker.abort();
        }
    }
}

impl Drop for NativeStderrTail {
    fn drop(&mut self) {
        self.abort();
    }
}

/// Structured stderr envelopes a framework's collector recognizes live.
///
/// Collection stays bounded and diagnostic-only by default. Pi additionally
/// carries preparation observations on stderr, and those must be recorded as
/// they arrive rather than from the retained tail, so their timestamps reflect
/// when the phase actually finished.
#[derive(Clone, Copy, Default, PartialEq, Eq)]
pub(super) enum CliStderrLineObserver {
    #[default]
    None,
    PiPreparationTiming,
}

impl CliStderrLineObserver {
    fn observe(self, line: &[u8], startup: Option<&PiStartupSegments>) {
        match self {
            Self::None => {}
            Self::PiPreparationTiming => {
                pi_preparation_timing::record_pi_preparation_timing_line(line, startup);
            }
        }
    }
}

fn push_stderr_result_line(lines: &mut VecDeque<String>, line: String) {
    if lines.len() == CLI_STDERR_RESULT_MAX_LINES {
        lines.pop_front();
    }
    lines.push_back(line);
}

fn push_decoded_stderr_result_line(lines: &mut VecDeque<String>, line: &[u8]) {
    let line = String::from_utf8_lossy(line);
    if line.len() > CLI_STDERR_RESULT_MAX_LINE_BYTES {
        push_stderr_result_line(lines, CLI_STDERR_OMITTED_LONG_LINE.to_string());
    } else {
        push_stderr_result_line(lines, line.into_owned());
    }
}

fn finish_stderr_result_line(
    lines: &mut VecDeque<String>,
    line: &mut Vec<u8>,
    line_omitted: &mut bool,
    strip_trailing_cr: bool,
    observer: CliStderrLineObserver,
    startup: Option<&PiStartupSegments>,
) {
    if *line_omitted {
        push_stderr_result_line(lines, CLI_STDERR_OMITTED_LONG_LINE.to_string());
    } else {
        if strip_trailing_cr && line.last() == Some(&b'\r') {
            line.pop();
        }
        if line.len() > CLI_STDERR_RESULT_MAX_LINE_BYTES {
            push_stderr_result_line(lines, CLI_STDERR_OMITTED_LONG_LINE.to_string());
        } else {
            observer.observe(line, startup);
            push_decoded_stderr_result_line(lines, line);
        }
    }
    line.clear();
    *line_omitted = false;
}

/// Collect a bounded stderr tail without observing individual lines.
async fn collect_stderr_result_tail<R>(stderr: R) -> Vec<String>
where
    R: AsyncRead + Unpin,
{
    collect_stderr_result_tail_observed(stderr, CliStderrLineObserver::None, None).await
}

pub(super) async fn collect_stderr_result_tail_observed<R>(
    mut stderr: R,
    observer: CliStderrLineObserver,
    startup: Option<PiStartupSegments>,
) -> Vec<String>
where
    R: AsyncRead + Unpin,
{
    let mut lines = VecDeque::with_capacity(CLI_STDERR_RESULT_MAX_LINES);
    let mut line = Vec::with_capacity(CLI_STDERR_RESULT_MAX_LINE_BYTES.min(1024));
    let mut line_omitted = false;
    let mut buffer = [0u8; STDERR_READ_BUFFER_BYTES];

    loop {
        let read = match stderr.read(&mut buffer).await {
            Ok(0) => break,
            Ok(read) => read,
            Err(_) => break,
        };

        for &byte in buffer.iter().take(read) {
            if byte == b'\n' {
                finish_stderr_result_line(
                    &mut lines,
                    &mut line,
                    &mut line_omitted,
                    true,
                    observer,
                    startup.as_ref(),
                );
                continue;
            }

            if line_omitted {
                continue;
            }

            if line.len() < CLI_STDERR_RESULT_MAX_LINE_BYTES
                || (byte == b'\r' && line.len() == CLI_STDERR_RESULT_MAX_LINE_BYTES)
            {
                line.push(byte);
            } else {
                line.clear();
                line_omitted = true;
            }
        }
    }

    if !line.is_empty() || line_omitted {
        finish_stderr_result_line(
            &mut lines,
            &mut line,
            &mut line_omitted,
            false,
            observer,
            startup.as_ref(),
        );
    }

    lines.into_iter().collect()
}

#[cfg(test)]
mod tests;
