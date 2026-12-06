//! Best-effort Runner-owned storage mount diagnostics written directly to Axiom.
//!
//! Emits actual resolved mount paths, per-entry outcomes, and cleanup paths to
//! `vm0-run-context-{suffix}` without blocking sandbox startup or Run completion.

use std::path::Path;
use std::sync::Arc;
use std::time::Duration;

use api_contracts::generated::constants::runners::paths::CANONICAL_GUEST_HOME_DIR;
use chrono::{SecondsFormat, Utc};
use guest_contracts::{
    agent_instructions::instruction_paths,
    env::CliAgentTypeSelection,
    storage_manifest::{MEMORY_STORAGE_NAME, TEMPLATE_GUIDANCE_STORAGE_NAME},
};
use reqwest::{Client, redirect::Policy};
use runner_storage::storage_plan::{PlannedMountAction, PlannedMountInventory};
use runner_types::{
    ids::RunId,
    storage_manifest::{INSTRUCTION_STORAGE_NAME, StorageManifest},
};
use serde::{Deserialize, Serialize, de::IgnoredAny};
use tokio::{
    sync::{OwnedSemaphorePermit, Semaphore, mpsc},
    time::{MissedTickBehavior, interval},
};
use tokio_util::{sync::CancellationToken, task::AbortOnDropHandle};

pub const RUNNER_STORAGE_MOUNTS_RECORD_TYPE: &str = "runner-storage-mounts";

const QUEUE_CAPACITY: usize = 128;
const QUEUE_MAX_BYTES: usize = 4 * 1024 * 1024;
const MAX_RECORD_BYTES: usize = 512 * 1024;
const INGEST_BYTES: usize = 2 * 1024 * 1024;
const INGEST_EVENTS: usize = 20;
const INGEST_RECEIPT_BYTES: usize = 64 * 1024;
const FLUSH_INTERVAL: Duration = Duration::from_secs(1);
const REQUEST_TIMEOUT: Duration = Duration::from_secs(10);
const SHUTDOWN_TIMEOUT: Duration = Duration::from_secs(15);

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum MountKind {
    Memory,
    Instructions,
    Skill,
    Template,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum MountOutcome {
    Applied,
    Reused,
    Empty,
    Skipped,
    Failed,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RunContextStorageMount {
    pub kind: MountKind,
    pub name: String,
    pub mount_path: String,
    pub version: String,
    pub writeback: bool,
    pub outcome: MountOutcome,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub archive_bytes: Option<u64>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RunContextStorageMountsRecord {
    #[serde(rename = "_time")]
    pub time: String,
    pub run_id: RunId,
    pub record_type: &'static str,
    pub storage_mounts: Vec<RunContextStorageMount>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub cleanup_paths: Vec<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum StorageSettlement {
    Applied,
    SkippedReusedHome,
    Failed,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum InstructionStage {
    Reused,
    PendingApply,
    Skipped,
    Failed,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct StorageMountsObservation {
    storage_mounts: Vec<RunContextStorageMount>,
    cleanup_paths: Vec<String>,
}

impl StorageMountsObservation {
    pub(crate) fn from_planned(
        cli_agent_type: &str,
        planned: PlannedMountInventory,
        settlement: StorageSettlement,
        instructions: InstructionStage,
    ) -> Self {
        let instruction_target = resolve_instruction_target_path(cli_agent_type);
        let storage_mounts = planned
            .entries
            .into_iter()
            .map(|entry| {
                let kind = classify_mount_kind(entry.writeback, &entry.vas_storage_name);
                let (name, mount_path) = match kind {
                    MountKind::Instructions => (
                        "instructions".to_string(),
                        instruction_target
                            .clone()
                            .unwrap_or_else(|| entry.mount_path.clone()),
                    ),
                    _ => (entry.name, entry.mount_path),
                };
                let outcome = match kind {
                    MountKind::Instructions => match instructions {
                        InstructionStage::Reused => MountOutcome::Reused,
                        InstructionStage::Skipped => MountOutcome::Skipped,
                        InstructionStage::Failed => MountOutcome::Failed,
                        InstructionStage::PendingApply => match settlement {
                            StorageSettlement::Applied => MountOutcome::Applied,
                            StorageSettlement::SkippedReusedHome => MountOutcome::Skipped,
                            StorageSettlement::Failed => MountOutcome::Failed,
                        },
                    },
                    _ => outcome_for_planned_action(entry.action, settlement),
                };
                RunContextStorageMount {
                    kind,
                    name,
                    mount_path,
                    version: entry.version,
                    writeback: entry.writeback,
                    outcome,
                    archive_bytes: entry.archive_bytes,
                }
            })
            .collect();
        Self {
            storage_mounts,
            cleanup_paths: planned.cleanup_paths,
        }
    }

    pub(crate) fn from_manifest_failure(
        cli_agent_type: &str,
        manifest: &StorageManifest,
        instructions: InstructionStage,
    ) -> Self {
        let instruction_target = resolve_instruction_target_path(cli_agent_type);
        let mut storage_mounts =
            Vec::with_capacity(manifest.artifacts.len() + manifest.storages.len());
        for artifact in &manifest.artifacts {
            let name = if artifact.vas_storage_name.is_empty() {
                MEMORY_STORAGE_NAME.to_string()
            } else {
                artifact.vas_storage_name.clone()
            };
            storage_mounts.push(RunContextStorageMount {
                kind: MountKind::Memory,
                name,
                mount_path: artifact.mount_path.clone(),
                version: artifact.vas_version_id.clone(),
                writeback: true,
                outcome: MountOutcome::Failed,
                archive_bytes: artifact.archive_size.filter(|size| *size > 0),
            });
        }
        for storage in &manifest.storages {
            let kind = classify_mount_kind(false, &storage.vas_storage_name);
            let (name, mount_path) = match kind {
                MountKind::Instructions => (
                    "instructions".to_string(),
                    instruction_target
                        .clone()
                        .unwrap_or_else(|| storage.mount_path.clone()),
                ),
                _ => (
                    if storage.name.is_empty() {
                        storage.vas_storage_name.clone()
                    } else {
                        storage.name.clone()
                    },
                    storage.mount_path.clone(),
                ),
            };
            let outcome = match kind {
                MountKind::Instructions => match instructions {
                    InstructionStage::Reused => MountOutcome::Reused,
                    InstructionStage::Skipped => MountOutcome::Skipped,
                    InstructionStage::PendingApply | InstructionStage::Failed => {
                        MountOutcome::Failed
                    }
                },
                _ => MountOutcome::Failed,
            };
            storage_mounts.push(RunContextStorageMount {
                kind,
                name,
                mount_path,
                version: storage.vas_version_id.clone(),
                writeback: false,
                outcome,
                archive_bytes: storage.archive_size.filter(|size| *size > 0),
            });
        }
        Self {
            storage_mounts,
            cleanup_paths: Vec::new(),
        }
    }

    pub(crate) fn set_instructions_outcome(&mut self, outcome: MountOutcome) {
        for entry in &mut self.storage_mounts {
            if entry.kind == MountKind::Instructions {
                entry.outcome = outcome;
            }
        }
    }

    pub(crate) fn into_record(self, run_id: RunId) -> RunContextStorageMountsRecord {
        RunContextStorageMountsRecord {
            time: Utc::now().to_rfc3339_opts(SecondsFormat::Nanos, true),
            run_id,
            record_type: RUNNER_STORAGE_MOUNTS_RECORD_TYPE,
            storage_mounts: self.storage_mounts,
            cleanup_paths: self.cleanup_paths,
        }
    }
}

fn classify_mount_kind(writeback: bool, vas_storage_name: &str) -> MountKind {
    if writeback || vas_storage_name == MEMORY_STORAGE_NAME {
        MountKind::Memory
    } else if vas_storage_name == INSTRUCTION_STORAGE_NAME {
        MountKind::Instructions
    } else if vas_storage_name == TEMPLATE_GUIDANCE_STORAGE_NAME {
        MountKind::Template
    } else {
        MountKind::Skill
    }
}

fn resolve_instruction_target_path(cli_agent_type: &str) -> Option<String> {
    let selection = CliAgentTypeSelection::parse(cli_agent_type);
    instruction_paths(
        Path::new(CANONICAL_GUEST_HOME_DIR),
        selection.normalized_cli_agent_type(),
    )
    .map(|paths| paths.target.to_string_lossy().into_owned())
}

fn outcome_for_planned_action(
    action: PlannedMountAction,
    settlement: StorageSettlement,
) -> MountOutcome {
    match action {
        PlannedMountAction::ReuseExisting => MountOutcome::Reused,
        PlannedMountAction::PrepareEmpty { cached } => match settlement {
            StorageSettlement::Applied => MountOutcome::Empty,
            StorageSettlement::SkippedReusedHome => {
                if cached {
                    MountOutcome::Empty
                } else {
                    MountOutcome::Skipped
                }
            }
            StorageSettlement::Failed => MountOutcome::Failed,
        },
        PlannedMountAction::Download => match settlement {
            StorageSettlement::Applied => MountOutcome::Applied,
            StorageSettlement::SkippedReusedHome => MountOutcome::Skipped,
            StorageSettlement::Failed => MountOutcome::Failed,
        },
    }
}

struct QueuedRecord {
    data: Vec<u8>,
    _budget: OwnedSemaphorePermit,
}

#[derive(Clone)]
pub struct Sink {
    queue: mpsc::Sender<QueuedRecord>,
    budget: Arc<Semaphore>,
}

pub struct Guard {
    close: CancellationToken,
    worker: AbortOnDropHandle<()>,
}

impl Guard {
    pub async fn shutdown(mut self) {
        self.close.cancel();
        let _ = tokio::time::timeout(SHUTDOWN_TIMEOUT, &mut self.worker).await;
    }
}

impl Sink {
    pub fn from_env() -> Option<(Self, Guard)> {
        let token = std::env::var("AXIOM_TOKEN_TELEMETRY").ok()?;
        let suffix = std::env::var("AXIOM_DATASET_SUFFIX").ok()?;
        if token.is_empty() || !matches!(suffix.as_str(), "prod" | "dev") {
            return None;
        }
        let url = format!("https://api.axiom.co/v1/datasets/vm0-run-context-{suffix}/ingest");
        match Self::start(url, token) {
            Ok(runtime) => Some(runtime),
            Err(_) => {
                tracing::warn!("run-context mounts Axiom client initialization failed");
                None
            }
        }
    }

    pub fn start(url: String, token: String) -> Result<(Self, Guard), reqwest::Error> {
        let client = Client::builder()
            .timeout(REQUEST_TIMEOUT)
            .redirect(Policy::none())
            .build()?;
        let (queue, receiver) = mpsc::channel(QUEUE_CAPACITY);
        let close = CancellationToken::new();
        let worker = AbortOnDropHandle::new(tokio::spawn(dispatcher(
            client,
            url,
            token,
            receiver,
            close.clone(),
        )));
        Ok((
            Self {
                queue,
                budget: Arc::new(Semaphore::new(QUEUE_MAX_BYTES)),
            },
            Guard { close, worker },
        ))
    }

    pub fn emit(&self, record: RunContextStorageMountsRecord) {
        let Ok(data) = serde_json::to_vec(&record) else {
            tracing::warn!(run_id = %record.run_id, "failed to serialize run-context mounts record");
            return;
        };
        if data.is_empty() || data.len() > MAX_RECORD_BYTES {
            tracing::warn!(
                run_id = %record.run_id,
                bytes = data.len(),
                "run-context mounts record exceeds byte limit; dropping"
            );
            return;
        }
        let Ok(cost) = u32::try_from(data.len()) else {
            return;
        };
        let Ok(budget) = Arc::clone(&self.budget).try_acquire_many_owned(cost) else {
            tracing::warn!(run_id = %record.run_id, "run-context mounts queue byte budget exhausted; dropping");
            return;
        };
        if self
            .queue
            .try_send(QueuedRecord {
                data,
                _budget: budget,
            })
            .is_err()
        {
            tracing::warn!(run_id = %record.run_id, "run-context mounts queue full or closed; dropping");
        }
    }
}

struct Ingest {
    client: Client,
    url: String,
    token: String,
    body: Vec<u8>,
    events: usize,
}

#[derive(Deserialize)]
struct IngestReceipt {
    ingested: usize,
    failed: usize,
    #[serde(default)]
    failures: Vec<IgnoredAny>,
}

async fn read_ingest_receipt(mut response: reqwest::Response) -> Option<IngestReceipt> {
    let mut body = Vec::new();
    while let Some(chunk) = response.chunk().await.ok()? {
        if chunk.len() > INGEST_RECEIPT_BYTES.saturating_sub(body.len()) {
            return None;
        }
        body.extend_from_slice(&chunk);
    }
    serde_json::from_slice(&body).ok()
}

impl Ingest {
    async fn push(&mut self, event: Vec<u8>) {
        if self.body.len() + event.len() + 2 > INGEST_BYTES {
            self.flush().await;
        }
        if event.len() + 2 > INGEST_BYTES {
            return;
        }
        self.body.push(if self.events == 0 { b'[' } else { b',' });
        self.body.extend_from_slice(&event);
        self.events += 1;
        if self.events == INGEST_EVENTS {
            self.flush().await;
        }
    }

    async fn flush(&mut self) {
        if self.events == 0 {
            return;
        }
        let expected = std::mem::take(&mut self.events);
        self.body.push(b']');
        let result = self
            .client
            .post(&self.url)
            .bearer_auth(&self.token)
            .header(reqwest::header::CONTENT_TYPE, "application/json")
            .body(std::mem::take(&mut self.body))
            .send()
            .await;
        let response = match result {
            Ok(response) if response.status().is_success() => response,
            Ok(response) => {
                tracing::warn!(
                    status = %response.status(),
                    "run-context mounts Axiom ingest rejected"
                );
                return;
            }
            Err(error) => {
                tracing::warn!(
                    timeout = error.is_timeout(),
                    "run-context mounts Axiom ingest failed"
                );
                return;
            }
        };
        let Some(receipt) = read_ingest_receipt(response).await else {
            tracing::warn!(
                expected,
                "run-context mounts Axiom ingest receipt could not be verified"
            );
            return;
        };
        if receipt.ingested != expected || receipt.failed != 0 || !receipt.failures.is_empty() {
            tracing::warn!(
                expected,
                ingested = receipt.ingested,
                failed = receipt.failed,
                failure_details = receipt.failures.len(),
                "run-context mounts Axiom ingest receipt reported incomplete delivery"
            );
        }
    }
}

async fn dispatcher(
    client: Client,
    url: String,
    token: String,
    mut queue: mpsc::Receiver<QueuedRecord>,
    close: CancellationToken,
) {
    let mut ingest = Ingest {
        client,
        url,
        token,
        body: Vec::new(),
        events: 0,
    };
    let mut tick = interval(FLUSH_INTERVAL);
    tick.set_missed_tick_behavior(MissedTickBehavior::Delay);
    let mut draining = false;
    loop {
        let record = tokio::select! {
            () = close.cancelled(), if !draining => {
                queue.close();
                draining = true;
                continue;
            }
            _ = tick.tick(), if !draining => {
                ingest.flush().await;
                continue;
            }
            record = queue.recv() => record,
        };
        let Some(record) = record else {
            ingest.flush().await;
            return;
        };
        ingest.push(record.data).await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use runner_storage::storage_plan::PlannedMountEntry;
    use std::collections::HashMap;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::TcpListener;

    #[test]
    fn projects_all_four_mount_kinds_and_antigravity_instruction_target() {
        let run_id: RunId = "00000000-0000-4000-8000-000000054572".parse().unwrap();
        let planned = PlannedMountInventory {
            entries: vec![
                PlannedMountEntry {
                    name: "memory".into(),
                    vas_storage_name: "memory".into(),
                    mount_path: "/home/user/.gemini/memory".into(),
                    version: "mem-v1".into(),
                    writeback: true,
                    archive_bytes: Some(1024),
                    action: PlannedMountAction::Download,
                },
                PlannedMountEntry {
                    name: "instructions".into(),
                    vas_storage_name: "instruction".into(),
                    mount_path: "/home/user/.vm0/agent-instructions/antigravity".into(),
                    version: "a".repeat(64),
                    writeback: false,
                    archive_bytes: Some(256),
                    action: PlannedMountAction::Download,
                },
                PlannedMountEntry {
                    name: "github".into(),
                    vas_storage_name: "workflow".into(),
                    mount_path: "/home/user/.gemini/skills/github".into(),
                    version: "b".repeat(64),
                    writeback: false,
                    archive_bytes: Some(512),
                    action: PlannedMountAction::ReuseExisting,
                },
                PlannedMountEntry {
                    name: "presentation-template/859550cb-28ad-47ef-8728-f6b3849f8c55".into(),
                    vas_storage_name: "template-guidance".into(),
                    mount_path: "/home/user/workspace/generated/presentation-template/859550cb-28ad-47ef-8728-f6b3849f8c55".into(),
                    version: "c".repeat(64),
                    writeback: false,
                    archive_bytes: Some(2048),
                    action: PlannedMountAction::Download,
                },
            ],
            cleanup_paths: vec!["/home/user/.gemini/skills/old-skill".into()],
        };

        let mut observation = StorageMountsObservation::from_planned(
            "antigravity",
            planned,
            StorageSettlement::Applied,
            InstructionStage::PendingApply,
        );
        observation.set_instructions_outcome(MountOutcome::Applied);
        let record = observation.into_record(run_id);
        let value = serde_json::to_value(&record).unwrap();

        assert_eq!(value["runId"], run_id.to_string());
        assert_eq!(value["recordType"], RUNNER_STORAGE_MOUNTS_RECORD_TYPE);
        assert_eq!(
            value["cleanupPaths"],
            serde_json::json!(["/home/user/.gemini/skills/old-skill"])
        );
        let mounts = value["storageMounts"].as_array().unwrap();
        assert_eq!(mounts.len(), 4);
        assert_eq!(mounts[0]["kind"], "memory");
        assert_eq!(mounts[0]["mountPath"], "/home/user/.gemini/memory");
        assert_eq!(mounts[0]["writeback"], true);
        assert_eq!(mounts[0]["outcome"], "applied");
        assert_eq!(mounts[0]["archiveBytes"], 1024);

        assert_eq!(mounts[1]["kind"], "instructions");
        assert_eq!(mounts[1]["name"], "instructions");
        assert_eq!(mounts[1]["mountPath"], "/home/user/.gemini/GEMINI.md");
        assert_eq!(mounts[1]["outcome"], "applied");

        assert_eq!(mounts[2]["kind"], "skill");
        assert_eq!(mounts[2]["name"], "github");
        assert_eq!(mounts[2]["outcome"], "reused");

        assert_eq!(mounts[3]["kind"], "template");
        assert_eq!(
            mounts[3]["name"],
            "presentation-template/859550cb-28ad-47ef-8728-f6b3849f8c55"
        );
        assert_eq!(mounts[3]["outcome"], "applied");
    }

    #[test]
    fn projects_empty_skipped_and_failed_outcomes() {
        let planned = PlannedMountInventory {
            entries: vec![
                PlannedMountEntry {
                    name: "memory".into(),
                    vas_storage_name: "memory".into(),
                    mount_path: "/home/user/.codex/memories".into(),
                    version: "mem-empty".into(),
                    writeback: true,
                    archive_bytes: None,
                    action: PlannedMountAction::PrepareEmpty { cached: false },
                },
                PlannedMountEntry {
                    name: "instructions".into(),
                    vas_storage_name: "instruction".into(),
                    mount_path: "/home/user/.vm0/agent-instructions/codex".into(),
                    version: "a".repeat(64),
                    writeback: false,
                    archive_bytes: Some(128),
                    action: PlannedMountAction::ReuseExisting,
                },
                PlannedMountEntry {
                    name: "slack".into(),
                    vas_storage_name: "workflow".into(),
                    mount_path: "/home/user/.codex/skills/slack".into(),
                    version: "b".repeat(64),
                    writeback: false,
                    archive_bytes: Some(512),
                    action: PlannedMountAction::Download,
                },
            ],
            cleanup_paths: Vec::new(),
        };

        let applied = StorageMountsObservation::from_planned(
            "codex",
            planned.clone(),
            StorageSettlement::Applied,
            InstructionStage::Reused,
        );
        assert_eq!(applied.storage_mounts[0].outcome, MountOutcome::Empty);
        assert_eq!(applied.storage_mounts[1].outcome, MountOutcome::Reused);
        assert_eq!(
            applied.storage_mounts[1].mount_path,
            "/home/user/.codex/AGENTS.md"
        );
        assert_eq!(applied.storage_mounts[2].outcome, MountOutcome::Applied);

        let skipped = StorageMountsObservation::from_planned(
            "codex",
            planned.clone(),
            StorageSettlement::SkippedReusedHome,
            InstructionStage::Skipped,
        );
        assert_eq!(skipped.storage_mounts[0].outcome, MountOutcome::Skipped);
        assert_eq!(skipped.storage_mounts[1].outcome, MountOutcome::Skipped);
        assert_eq!(skipped.storage_mounts[2].outcome, MountOutcome::Skipped);

        let mut cached_empty_planned = planned.clone();
        cached_empty_planned.entries[0].action = PlannedMountAction::PrepareEmpty { cached: true };
        let skipped_cached_empty = StorageMountsObservation::from_planned(
            "codex",
            cached_empty_planned,
            StorageSettlement::SkippedReusedHome,
            InstructionStage::Reused,
        );
        assert_eq!(
            skipped_cached_empty.storage_mounts[0].outcome,
            MountOutcome::Empty
        );
        assert_eq!(
            skipped_cached_empty.storage_mounts[1].outcome,
            MountOutcome::Reused
        );
        assert_eq!(
            skipped_cached_empty.storage_mounts[2].outcome,
            MountOutcome::Skipped
        );

        let failed = StorageMountsObservation::from_planned(
            "codex",
            planned,
            StorageSettlement::Failed,
            InstructionStage::PendingApply,
        );
        assert_eq!(failed.storage_mounts[0].outcome, MountOutcome::Failed);
        assert_eq!(failed.storage_mounts[1].outcome, MountOutcome::Failed);
        assert_eq!(failed.storage_mounts[2].outcome, MountOutcome::Failed);
    }

    #[tokio::test]
    async fn sink_delivers_record_on_shutdown_with_bearer_token() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let server = tokio::spawn(async move {
            let (mut stream, _) = listener.accept().await.unwrap();
            let mut raw = Vec::new();
            let mut buf = [0u8; 4096];
            loop {
                let n = stream.read(&mut buf).await.unwrap();
                if n == 0 {
                    break;
                }
                raw.extend_from_slice(&buf[..n]);
                if let Some(header_end) = raw.windows(4).position(|w| w == b"\r\n\r\n") {
                    let headers = String::from_utf8_lossy(&raw[..header_end]);
                    let content_len = headers
                        .lines()
                        .find_map(|line| {
                            let (k, v) = line.split_once(':')?;
                            k.eq_ignore_ascii_case("content-length")
                                .then(|| v.trim().parse::<usize>().ok())
                                .flatten()
                        })
                        .unwrap_or(0);
                    if raw.len() >= header_end + 4 + content_len {
                        let response = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 39\r\nConnection: close\r\n\r\n{\"ingested\":1,\"failed\":0,\"failures\":[]}";
                        stream.write_all(response.as_bytes()).await.unwrap();
                        let header_map: HashMap<String, String> = headers
                            .lines()
                            .skip(1)
                            .filter_map(|line| {
                                let (k, v) = line.split_once(':')?;
                                Some((k.trim().to_ascii_lowercase(), v.trim().to_string()))
                            })
                            .collect();
                        let body = raw[header_end + 4..header_end + 4 + content_len].to_vec();
                        return (header_map, body);
                    }
                }
            }
            panic!("incomplete HTTP request");
        });

        let (sink, guard) = Sink::start(
            format!("http://{addr}/v1/datasets/vm0-run-context-dev/ingest"),
            "test-telemetry-token".into(),
        )
        .unwrap();
        let run_id: RunId = "00000000-0000-4000-8000-000000054572".parse().unwrap();
        sink.emit(RunContextStorageMountsRecord {
            time: "2026-12-06T05:45:00.000Z".into(),
            run_id,
            record_type: RUNNER_STORAGE_MOUNTS_RECORD_TYPE,
            storage_mounts: vec![RunContextStorageMount {
                kind: MountKind::Memory,
                name: "memory".into(),
                mount_path: "/home/user/.gemini/memory".into(),
                version: "mem-1".into(),
                writeback: true,
                outcome: MountOutcome::Applied,
                archive_bytes: Some(64),
            }],
            cleanup_paths: Vec::new(),
        });
        guard.shutdown().await;

        let (headers, body) = server.await.unwrap();
        assert_eq!(
            headers.get("authorization").map(String::as_str),
            Some("Bearer test-telemetry-token")
        );
        let parsed: serde_json::Value = serde_json::from_slice(&body).unwrap();
        let batch = parsed.as_array().unwrap();
        assert_eq!(batch.len(), 1);
        assert_eq!(batch[0]["runId"], run_id.to_string());
        assert_eq!(batch[0]["recordType"], RUNNER_STORAGE_MOUNTS_RECORD_TYPE);
        assert_eq!(batch[0]["storageMounts"][0]["kind"], "memory");
        assert!(batch[0].get("cleanupPaths").is_none());
    }
}
