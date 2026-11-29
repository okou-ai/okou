//! Paired pipes and terminal stream state for the native JSON-RPC clients.

use std::io;

use serde_json::Value;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader, Lines};
use tokio::process::{ChildStdin, ChildStdout};

use super::line_reader::{UnboundedLineError, read_unbounded_utf8_line};
use super::native_child::{NativeChild, NativeChildExitError};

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

#[derive(Debug)]
pub(super) enum NativeStdioRead {
    Line(String),
    Eof,
    Closed,
    ReadError(UnboundedLineError),
    Exit(Result<(), NativeChildExitError>),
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

    pub(super) async fn read_event(&mut self, child: &NativeChild) -> NativeStdioRead {
        let Some(pipes) = self.pipes.as_mut() else {
            return NativeStdioRead::Closed;
        };
        loop {
            tokio::select! {
                // A buffered record wins over an already observed child exit.
                biased;
                line = read_unbounded_utf8_line(&mut pipes.stdout_lines) => match line {
                    Ok(Some(line)) if !line.trim().is_empty() => return NativeStdioRead::Line(line),
                    Ok(Some(_)) => {}
                    Ok(None) => return NativeStdioRead::Eof,
                    Err(error) => return NativeStdioRead::ReadError(error),
                },
                exit = child.observe_exit(), if child.is_owned() => return NativeStdioRead::Exit(exit),
            }
        }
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

#[cfg(test)]
mod tests {
    use std::process::Stdio;
    use std::time::Duration;

    use tokio::process::Command;

    use super::*;

    #[tokio::test]
    async fn buffered_stdout_wins_over_observed_child_exit() {
        let mut child = Command::new("/bin/sh")
            .args([
                "-c",
                "printf 'ready\n \t\nlast\n'; IFS= read -r line; exit 23",
            ])
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .process_group(0)
            .kill_on_drop(true)
            .spawn()
            .expect("spawn a child with buffered stdout");
        let mut stdio = NativeStdio::new(
            child.stdin.take().expect("piped stdin"),
            child.stdout.take().expect("piped stdout"),
        );
        let mut child = NativeChild::new(child, None);

        tokio::time::timeout(Duration::from_secs(5), async {
            let event = stdio.read_event(&child).await;
            assert!(
                matches!(&event, NativeStdioRead::Line(line) if line == "ready"),
                "{event:?}"
            );
            stdio
                .writer()
                .expect("open stdin")
                .write(b"\n")
                .await
                .unwrap();
            child
                .observe_exit()
                .await
                .expect("observe exit before the next read");

            let event = stdio.read_event(&child).await;
            assert!(
                matches!(&event, NativeStdioRead::Line(line) if line == "last"),
                "{event:?}"
            );
            let status = child
                .reap_observed_exit()
                .await
                .unwrap()
                .expect("unreaped child");
            assert_eq!(status.code(), Some(23));
        })
        .await
        .expect("read both records and reap the child");
    }
}
