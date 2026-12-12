//! Stage authorized user recordings for the lifetime of the Codex run.

use std::io;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::time::Duration;

use futures_util::{StreamExt, TryStreamExt, stream};
use guest_contracts::env::VoiceInput;
use guest_contracts::okou_cli::OKOU_CLI_LAUNCHER_PATH;
use guest_telemetry::log_warn;
use serde::Deserialize;
use serde_json::{Value, json};
use tempfile::TempDir;
use tokio::process::Command;
use uuid::Uuid;

use super::{CliRuntimeConfig, LOG_TAG, child_env};
use crate::workload_containment::WorkloadContainment;

// Responses allows 50 MiB per inline base64 URL and 64 MiB across decoded clips.
const MAX_INLINE_BYTES: u64 = (50 * 1024 * 1024 - 64) * 3 / 4;
const MAX_AUDIO_BYTES: u64 = 64 * 1024 * 1024;
const NATIVE_PROMPT: &str = "[Voice message] Listen to the attached recordings in order as part of the user's message. Respond directly to their request.";

pub(super) struct CodexInputs<'a> {
    runtime: &'a CliRuntimeConfig<'a>,
    containment: Option<&'a WorkloadContainment>,
    launcher: &'a str,
    // A steer acknowledgement may precede the model reading the files.
    recordings: Vec<TempDir>,
}

impl<'a> CodexInputs<'a> {
    pub(super) fn new(
        runtime: &'a CliRuntimeConfig<'a>,
        containment: Option<&'a WorkloadContainment>,
    ) -> Self {
        Self {
            runtime,
            containment,
            launcher: OKOU_CLI_LAUNCHER_PATH,
            recordings: Vec::new(),
        }
    }

    pub(super) async fn prepare(&mut self, prompt: &str, voice: Option<&VoiceInput>) -> Value {
        let Some(voice) = voice.filter(|v| {
            self.runtime.openai_model == "gpt-6.3-astra"
                && !v.file_ids.is_empty()
                && !v.transcribe_prompt.is_empty()
                && prompt.contains(&v.transcribe_prompt)
        }) else {
            return json!([text_input(prompt)]);
        };
        // Never submit a partial voice message. Keep the original transcription
        // instruction if the recording cannot be staged for native listening.
        let staged = tokio::time::timeout(Duration::from_secs(45), self.stage(voice)).await;
        let Ok(Ok((dir, paths))) = staged else {
            log_warn!(
                LOG_TAG,
                "Codex voice staging failed; retaining the transcription prompt"
            );
            return json!([text_input(prompt)]);
        };
        self.recordings.push(dir);
        let mut input = vec![text_input(&prompt.replacen(
            &voice.transcribe_prompt,
            NATIVE_PROMPT,
            1,
        ))];
        input.extend(
            paths
                .into_iter()
                .map(|path| json!({"type": "localAudio", "path": path})),
        );
        Value::Array(input)
    }

    async fn stage(&self, voice: &VoiceInput) -> io::Result<(TempDir, Vec<PathBuf>)> {
        let directory = tempfile::Builder::new()
            .prefix("okou-voice-")
            .permissions(std::fs::Permissions::from_mode(0o700))
            .tempdir()?;
        // Give each buffered download its own ID so the spawned run remains Send.
        let mut clips = stream::iter(voice.file_ids.iter().cloned().enumerate())
            .map(|(index, id)| self.download(id, directory.path().join(index.to_string())))
            .buffered(4);
        let mut paths = Vec::new();
        let mut total = 0;
        while let Some(path) = clips.try_next().await? {
            let size = tokio::fs::metadata(&path).await?.len();
            if size == 0 || size >= MAX_INLINE_BYTES || size > MAX_AUDIO_BYTES - total {
                return Err(io::Error::other("voice clip outside audio size limits"));
            }
            total += size;
            paths.push(path);
        }
        drop(clips);
        Ok((directory, paths))
    }

    fn command(&self, binary: &str) -> io::Result<Command> {
        let mut cmd = Command::new(binary);
        cmd.kill_on_drop(true)
            .stdin(Stdio::null())
            .stderr(Stdio::null())
            .env_clear();
        if let Some(containment) = self.containment {
            containment.configure_command(&mut cmd)?;
        }
        Ok(cmd)
    }

    async fn download(&self, id: String, raw: PathBuf) -> io::Result<PathBuf> {
        #[derive(Deserialize)]
        struct Download {
            mimetype: String,
        }

        let id = Uuid::parse_str(&id).map_err(io::Error::other)?;
        let mut cmd = self.command(self.launcher)?;
        child_env::apply_values_to_tokio_command(
            &mut cmd,
            &child_env::values_for_runtime(self.runtime),
        );
        let result = cmd
            .args(["web", "download-file", &id.to_string(), "--out"])
            .arg(&raw)
            .output()
            .await?;
        if !result.status.success() {
            return Err(io::Error::other("voice download failed"));
        }
        let download: Download = serde_json::from_slice(&result.stdout)?;
        let extension = match download
            .mimetype
            .split(';')
            .next()
            .unwrap_or_default()
            .trim()
            .to_ascii_lowercase()
            .as_str()
        {
            "audio/wav" => "wav",
            "audio/mpeg" | "audio/mp3" => "mp3",
            "audio/m4a" | "audio/mp4" => "m4a",
            "audio/ogg" => "ogg",
            "audio/webm" => "webm",
            "audio/flac" | "audio/x-aac" => return self.convert(&raw).await,
            _ => return Err(io::Error::other("unsupported voice format")),
        };
        let path = raw.with_extension(extension);
        tokio::fs::rename(raw, &path).await?;
        Ok(path)
    }

    async fn convert(&self, raw: &Path) -> io::Result<PathBuf> {
        let wav = raw.with_extension("wav");
        let status = self
            .command("/usr/bin/ffmpeg")?
            .args([
                "-nostdin",
                "-protocol_whitelist",
                "file",
                "-format_whitelist",
                "flac,aac",
                "-i",
            ])
            .arg(raw)
            .args(["-vn", "-ac", "1", "-ar", "16000", "-fs"])
            .arg(MAX_INLINE_BYTES.to_string())
            .arg(&wav)
            .status()
            .await?;
        if !status.success() {
            return Err(io::Error::other("voice conversion failed"));
        }
        tokio::fs::remove_file(raw).await?;
        Ok(wav)
    }
}

fn text_input(text: &str) -> Value {
    json!({"type":"text", "text":text, "text_elements":[]})
}

#[cfg(test)]
mod tests;
