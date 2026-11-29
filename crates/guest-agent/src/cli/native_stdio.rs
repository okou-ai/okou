//! Paired pipes and terminal stream state for the native JSON-RPC clients.

use std::io;

use serde_json::Value;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader, Lines};
use tokio::process::{ChildStdin, ChildStdout};

use super::native_child::NativeChild;

pub(super) fn encode_json_line(message: &Value) -> Result<Vec<u8>, serde_json::Error> {
    let mut bytes = serde_json::to_vec(message)?;
    bytes.push(b'\n');
    Ok(bytes)
}

pub(super) struct NativeStdio {
    pipes: Option<NativeStdioPipes>,
    write_incomplete: bool,
    failure_reason: Option<String>,
}

struct NativeStdioPipes {
    // Fields drop in declaration order, so stdin closes before stdout.
    stdin: ChildStdin,
    stdout_lines: Lines<BufReader<ChildStdout>>,
}

impl NativeStdio {
    pub(super) fn new(stdin: ChildStdin, stdout: ChildStdout) -> Self {
        Self {
            pipes: Some(NativeStdioPipes {
                stdin,
                stdout_lines: BufReader::new(stdout).lines(),
            }),
            write_incomplete: false,
            failure_reason: None,
        }
    }

    pub(super) fn is_open(&self) -> bool {
        self.pipes.is_some()
    }

    pub(super) fn stdout_lines(&mut self) -> Option<&mut Lines<BufReader<ChildStdout>>> {
        self.pipes.as_mut().map(|pipes| &mut pipes.stdout_lines)
    }

    pub(super) fn writer(&mut self) -> Option<NativeStdioWriter<'_>> {
        let pipes = self.pipes.as_mut()?;
        Some(NativeStdioWriter {
            stdin: &mut pipes.stdin,
            incomplete: &mut self.write_incomplete,
        })
    }

    /// Close both pipes and report whether EOF was requested on open stdin.
    pub(super) fn close(&mut self) -> bool {
        self.pipes.take().is_some()
    }

    pub(super) fn close_and_kill(&mut self, child: &NativeChild) {
        self.close();
        child.kill_group();
    }

    pub(super) fn poison(&mut self, child: &NativeChild, reason: String) {
        if self.failure_reason.is_none() {
            self.failure_reason = Some(reason);
        }
        self.close_and_kill(child);
    }

    pub(super) fn check_outbound(
        &mut self,
        child: &NativeChild,
        incomplete_write_message: &str,
    ) -> Result<(), String> {
        if let Some(reason) = self.failure_reason.clone() {
            child.kill_group();
            return Err(reason);
        }
        if self.write_incomplete {
            let reason = incomplete_write_message.to_owned();
            self.poison(child, reason.clone());
            return Err(reason);
        }
        Ok(())
    }
}

pub(super) struct NativeStdioWriter<'a> {
    stdin: &'a mut ChildStdin,
    incomplete: &'a mut bool,
}

impl NativeStdioWriter<'_> {
    /// A dropped write may have sent part of a record. Leave it marked
    /// incomplete until the caller can reject stream reuse.
    pub(super) async fn write(self, bytes: &[u8]) -> io::Result<()> {
        *self.incomplete = true;
        let result = async {
            self.stdin.write_all(bytes).await?;
            self.stdin.flush().await
        }
        .await;
        *self.incomplete = false;
        result
    }
}
