use std::io;

use serde_json::Value;
use tokio::io::AsyncWriteExt;
use tokio::process::ChildStdin;

pub(super) fn encode_json_line(message: &Value) -> Result<Vec<u8>, serde_json::Error> {
    let mut bytes = serde_json::to_vec(message)?;
    bytes.push(b'\n');
    Ok(bytes)
}

#[derive(Default)]
pub(super) struct NativeStdioWrite {
    incomplete: bool,
}

impl NativeStdioWrite {
    pub(super) fn is_incomplete(&self) -> bool {
        self.incomplete
    }

    /// A dropped write may have sent part of a record. Leave it marked
    /// incomplete until the caller can reject stream reuse.
    pub(super) async fn write(&mut self, stdin: &mut ChildStdin, bytes: &[u8]) -> io::Result<()> {
        self.incomplete = true;
        let result = async {
            stdin.write_all(bytes).await?;
            stdin.flush().await
        }
        .await;
        self.incomplete = false;
        result
    }
}
