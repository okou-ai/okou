//! Adapt a single managed Home transcript to the pinned CLI's disposable session directory.

use std::fs::File;
use std::io::{self, BufReader, Read};
use std::os::unix::fs::MetadataExt;
use std::path::{Path, PathBuf};

use guest_contracts::session_files::grok;
use guest_telemetry::log_warn;
use serde_json::Value;

use crate::cli::{CliRuntimeConfig, LOG_TAG, user_env_value};
use crate::error::AgentError;
use crate::nofollow_fs::Dir;
use crate::paths::CANONICAL_WORKING_DIR;

const HISTORY: &str = "chat_history.jsonl";
const SUMMARY: &str = "summary.json";

fn sessions(runtime: &CliRuntimeConfig<'_>) -> PathBuf {
    Path::new(user_env_value(runtime.user_env, "GROK_HOME"))
        .join("sessions")
        .join(CANONICAL_WORKING_DIR.replace('/', "%2F"))
}

fn invalid() -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, "Invalid Grok session data")
}

fn native_file(session: &Dir, name: &str) -> io::Result<File> {
    let file = session.open_child_file(name.as_ref())?;
    let metadata = file.metadata()?;
    if !metadata.is_file() || metadata.nlink() != 1 || metadata.len() == 0 {
        return Err(invalid());
    }
    Ok(file)
}

fn summary(session: &Dir, id: &str) -> io::Result<Value> {
    let file = native_file(session, SUMMARY)?;
    let summary: Value =
        serde_json::from_reader(BufReader::new(file.take(1024 * 1024))).map_err(|_| invalid())?;
    if summary.pointer("/info/id").and_then(Value::as_str) != Some(id)
        || summary.pointer("/info/cwd").and_then(Value::as_str) != Some(CANONICAL_WORKING_DIR)
    {
        return Err(invalid());
    }
    Ok(summary)
}

pub(super) struct Previous {
    sessions: PathBuf,
    history: grok::History,
}

pub(super) async fn load(runtime: &CliRuntimeConfig<'_>) -> Result<Option<Previous>, AgentError> {
    let explicit = runtime.resume_session_id.as_ref();
    if !runtime.continue_session && explicit.is_empty() {
        return Ok(None);
    }
    let home = PathBuf::from(runtime.home_dir.as_ref());
    let source = tokio::task::spawn_blocking(move || grok::open(&home))
        .await
        .map_err(|_| AgentError::Execution("Grok session lookup failed".into()))?;
    match source {
        Ok(history) if explicit.is_empty() || history.id == explicit => Ok(Some(Previous {
            sessions: sessions(runtime),
            history,
        })),
        Ok(_) => Err(AgentError::Execution(
            "Requested Grok session does not match".into(),
        )),
        Err(error)
            if matches!(
                error.kind(),
                io::ErrorKind::NotFound | io::ErrorKind::InvalidData
            ) =>
        {
            Ok(None)
        }
        Err(error) => Err(error.into()),
    }
}

impl Previous {
    pub(super) async fn stage(self, fresh: &str) -> io::Result<(String, usize)> {
        let grok::History { id, file, prompts } = self.history;
        let sessions = Dir::open_absolute(&self.sessions)?;
        let template = sessions.open_child_dir(fresh.as_ref())?;
        let mut summary = summary(&template, fresh)?;
        *summary.pointer_mut("/info/id").ok_or_else(invalid)? = Value::String(id.clone());
        let selected = sessions.create_child_dir(id.as_ref())?;
        let mut output = selected.create_child_file(HISTORY.as_ref())?;
        let mut prefix = native_file(&template, HISTORY)?;
        io::copy(&mut prefix, &mut output)?;
        let mut output = tokio::fs::File::from_std(output);
        let mut history = tokio::fs::File::from_std(file);
        tokio::io::copy(&mut history, &mut output).await?;
        tokio::io::AsyncWriteExt::flush(&mut output).await?;
        serde_json::to_writer(selected.create_child_file(SUMMARY.as_ref())?, &summary)?;
        Ok((id, prompts))
    }
}

pub(super) async fn save(
    runtime: &CliRuntimeConfig<'_>,
    id: String,
    expected_prompts: usize,
) -> Result<(), AgentError> {
    let home = PathBuf::from(runtime.home_dir.as_ref());
    let path = sessions(runtime).join(&id);
    tokio::task::spawn_blocking(move || {
        let publish = || {
            let session = Dir::open_absolute(&path)?;
            summary(&session, &id)?;
            grok::publish(
                &home,
                &id,
                native_file(&session, HISTORY)?,
                expected_prompts,
            )
        };
        if let Err(error) = publish() {
            // The reply has already been delivered. Never leave an older
            // conversation eligible for the next successful continuation.
            log_warn!(
                LOG_TAG,
                "Grok session unavailable after shutdown: {:?}",
                error.kind()
            );
            grok::clear(&home)?;
        }
        io::Result::Ok(())
    })
    .await
    .map_err(|_| AgentError::Execution("Grok session publication failed".into()))??;
    Ok(())
}
