//! Production telemetry emitted while applying a `guest-storage-apply` manifest.
//!
//! This module owns a fixed-cardinality sandbox-operation contract. The action
//! names, dimensions, and emission rules are consumed by production dashboards
//! and queries, so they are compatibility boundaries rather than incidental log
//! messages. The exact action list is guarded by
//! `complete_action_schema_is_exact_and_unique` below.
//!
//! # Run-level metrics
//!
//! `DownloadRunTelemetry` records metrics about the prepared tasks and the
//! scheduler. The nine count families are:
//!
//! - `guest_storage_apply_task_count_*`: all prepared download tasks.
//! - `guest_storage_apply_remote_url_count_*`: tasks with an HTTP(S) URL.
//! - `guest_storage_apply_file_url_count_*`: tasks with a `file://` URL.
//! - `guest_storage_apply_skill_child_task_count_*`: tasks mounted below the
//!   framework skill directories.
//! - `guest_storage_apply_potential_parent_child_overlap_count_*`: matching
//!   ancestor occurrences among normalized mount paths.
//! - `guest_storage_apply_mount_conflict_deferral_count_*`: all scheduler conflict
//!   deferral observations.
//! - `guest_storage_apply_instructions_skill_conflict_deferral_count_*`: deferrals
//!   between the framework home-instructions task and a skill-child task.
//! - `guest_storage_apply_exact_path_conflict_deferral_count_*`: deferrals for equal
//!   mount paths.
//! - `guest_storage_apply_other_parent_child_conflict_deferral_count_*`: other
//!   ancestor/descendant mount-path deferrals.
//!
//! Every `*_count_*` family uses the same buckets: `0`, `1`, `2`, `3..=4`,
//! `5..=8`, `9..=16`, and `17+`. The potential-overlap metric walks ancestors
//! of each normalized path, so equal paths and sibling paths do not contribute
//! to that metric. It counts matching ancestor occurrences, including repeated
//! occurrences of an ancestor.
//!
//! The scheduler scans the pending queue when looking for a startable task. If
//! a pending task conflicts with a reservation, it records one deferral
//! observation against the first blocking reservation found during that scan
//! and continues scanning. Repeated scans or repeated observations of the same
//! task can increment these metrics. These values are therefore not counts of unique
//! tasks or unique path pairs. Each observation contributes to the total and
//! exactly one of the three classified conflict families.
//! Ordering checks against earlier pending tasks do not add observations; these
//! counters retain their reservation-conflict semantics.
//!
//! The run also emits
//! `guest_storage_apply_framework_home_instructions_task_{present,absent}`. This is
//! a successful zero-duration presence flag, not a count bucket.
//!
//! # Task totals and dimensions
//!
//! Each task that reaches a final success or failure result emits
//! `storage_download` for a storage archive or `artifact_download` for an
//! artifact archive. The boolean `success` field records whether the task
//! succeeded or failed. The task total also carries two bounded dimensions:
//!
//! - `outcome` identifies the URL kind and compressed-size classification,
//!   independently of task success or failure. A remote task uses `remote_*`,
//!   a local `file://` task uses `file_*`, and any other URL uses `other_unknown`.
//!   Direct decoded materialization uses `decoded_files` and emits no remote
//!   attribution rows, regardless of the original archive URL in its manifest.
//!   The size suffixes are `zero`,
//!   `lt_64_kib`, `64_kib_to_256_kib`, `256_kib_to_1_mib`, `1_mib_to_4_mib`,
//!   `4_mib_to_16_mib`, `16_mib_to_64_mib`, and `64_mib_plus`; an unavailable
//!   size is reported as `remote_unknown` or `file_unknown`.
//! - `reason` identifies the task role: `framework_home_instructions`,
//!   `framework_skill_child`, or `other`. A task with an instructions target
//!   has the first role; otherwise a task mounted below
//!   `/home/user/.agents/skills`, `/home/user/.codex/skills`, `/home/user/.claude/skills`, or
//!   `/home/user/.gemini/skills` has the second role.
//!
//! The size buckets are half-open ranges: zero bytes; 1..65,535 bytes;
//! 65,536..262,143 bytes; 262,144..1,048,575 bytes; 1,048,576..4,194,303
//! bytes; 4,194,304..16,777,215 bytes; 16,777,216..67,108,863 bytes; and
//! 67,108,864 bytes or more. Local size comes from the opened regular file's
//! metadata. A task total may carry the sanitized failure detail in its
//! `error` field; the remote attribution rows never carry that detail.
//!
//! # Remote attribution
//!
//! HTTP(S) storage and artifact tasks additionally emit five remote-attribution
//! rows. Their action names are prefixed with `storage_download_remote_` or
//! `artifact_download_remote_` and cover:
//!
//! - `request_to_response_headers`: elapsed time for the request through
//!   receipt of response headers.
//! - `body_read`: time spent reading the compressed response body.
//! - `extract_outside_body_read`: extraction wall time not accounted for by
//!   body reads.
//! - `compressed_bytes_consumed_*`: compressed bytes read, classified with the
//!   same eight size buckets as task outcomes.
//! - `attempt_count_1`: one download request.
//!
//! Header time, body-read time, extraction-outside-body-read time, and compressed
//! bytes describe the task's download. The task total is emitted first, followed
//! by the remote rows. Every remote row inherits the task success value. Only
//! the task total carries failure detail. `file://` tasks do not allocate remote
//! metrics and never emit remote-attribution rows. Once a local file opens, they
//! emit `*_file_body_read` and `*_file_extract_outside_body_read`, splitting
//! extraction wall time into compressed-file reads and remaining work. The
//! rows inherit task success, compressed-size bucket, and task role while
//! carrying no paths or URLs. An open failure emits only the task total because
//! extraction never started.
//!
//! # Compatibility boundary
//!
//! Cleanup attribution additionally emits separate stale-path and instruction
//! wall/CPU actions; see [`cleanup`] for requested-entry buckets, CPU availability
//! and emission ordering. These are nested observations, not additional startup
//! latency to sum with the unchanged combined cleanup action.
//!
//! `complete_action_schema_is_exact_and_unique` constructs the complete list of
//! 99 action names, checks its order, and checks uniqueness. The binary
//! attribution tests in
//! `tests/integration/binary_logging/attribution.rs` cover action ordering,
//! successful and failed downloads, local-versus-remote emission,
//! timing separation, size buckets, and framework task roles.
//! The sibling `tests/integration/binary_logging/redaction.rs` tests cover
//! sanitized failure details and the absence of raw URLs and paths. Changes to
//! an action name, bucket, dimension, or emission point change this production
//! contract and must update the schema and attribution evidence together.

use crate::source;
use guest_contracts::storage_manifest::{
    CANONICAL_ANTIGRAVITY_SKILLS_DIR, CANONICAL_CLAUDE_SKILLS_DIR, CANONICAL_CODEX_SKILLS_DIR,
    CANONICAL_GUEST_HOME_DIR, SHARED_SKILLS_DIR,
};
use guest_telemetry::telemetry::{
    SandboxOpDimensions, record_sandbox_op, record_sandbox_op_with_dimensions,
};
use std::collections::HashMap;
use std::path::Path;
use std::time::Duration;

mod cleanup;
pub(crate) use cleanup::CleanupObservation;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct DownloadTaskTelemetry {
    archive_kind: ArchiveKind,
    task_kind: DownloadTaskKind,
    url_kind: DownloadUrlKind,
}

impl DownloadTaskTelemetry {
    pub(crate) fn decoded(&mut self) {
        self.url_kind = DownloadUrlKind::Decoded;
    }
    pub(crate) fn storage(url: &str, mount_path: &Path, has_instructions_target: bool) -> Self {
        Self {
            archive_kind: ArchiveKind::Storage,
            task_kind: classify_download_task_kind(mount_path, has_instructions_target),
            url_kind: DownloadUrlKind::from_url(url),
        }
    }

    pub(crate) fn artifact(url: &str, mount_path: &Path) -> Self {
        Self {
            archive_kind: ArchiveKind::Artifact,
            task_kind: classify_download_task_kind(mount_path, false),
            url_kind: DownloadUrlKind::from_url(url),
        }
    }

    pub(crate) fn is_remote(self) -> bool {
        matches!(self.url_kind, DownloadUrlKind::Remote)
    }

    pub(crate) fn is_artifact(self) -> bool {
        self.archive_kind == ArchiveKind::Artifact
    }

    #[cfg(target_os = "linux")]
    pub(crate) fn is_skill_storage(self) -> bool {
        !self.is_artifact() && self.task_kind == DownloadTaskKind::FrameworkSkillChild
    }

    pub(crate) fn remote_metrics(self) -> Option<RemoteArchiveTaskMetrics> {
        self.is_remote().then(RemoteArchiveTaskMetrics::default)
    }

    pub(crate) fn local_metrics(self) -> Option<LocalArchiveTaskMetrics> {
        matches!(self.url_kind, DownloadUrlKind::File).then(LocalArchiveTaskMetrics::default)
    }

    pub(crate) fn record_result(
        self,
        duration: Duration,
        success: bool,
        error: Option<&str>,
        opened_file_compressed_bytes: Option<u64>,
        remote_metrics: Option<&RemoteArchiveTaskMetrics>,
        local_metrics: Option<&LocalArchiveTaskMetrics>,
    ) {
        let outcome = self
            .url_kind
            .source_size_outcome(opened_file_compressed_bytes, remote_metrics);
        let dimensions = SandboxOpDimensions {
            outcome: Some(outcome),
            reason: Some(self.task_kind.label()),
        };
        record_sandbox_op_with_dimensions(
            self.archive_kind.total_action(),
            duration,
            success,
            error,
            dimensions,
        );
        if let Some(metrics) = remote_metrics {
            record_remote_archive_attribution(self.archive_kind, metrics, success);
        }
        if let Some(metrics) = local_metrics.filter(|metrics| metrics.extraction_started) {
            record_local_archive_attribution(self.archive_kind, metrics, success, dimensions);
        }
    }
}

pub(crate) struct DownloadRunTelemetry {
    task_kinds: Vec<DownloadTaskKind>,
    conflict_deferrals: DownloadConflictDeferralStats,
}

impl DownloadRunTelemetry {
    pub(crate) fn start<'a>(
        tasks: impl IntoIterator<Item = (DownloadTaskTelemetry, &'a Path)>,
    ) -> Self {
        let mut task_count = 0;
        let mut remote_url_count = 0;
        let mut file_url_count = 0;
        let mut skill_child_task_count = 0;
        let mut framework_home_instructions_task_present = false;
        let mut mount_paths = Vec::new();
        let mut task_kinds = Vec::new();

        for (task, mount_path) in tasks {
            task_count += 1;
            match task.url_kind {
                DownloadUrlKind::Remote => remote_url_count += 1,
                DownloadUrlKind::File => file_url_count += 1,
                DownloadUrlKind::Other | DownloadUrlKind::Decoded => {}
            }
            match task.task_kind {
                DownloadTaskKind::FrameworkHomeInstructions => {
                    framework_home_instructions_task_present = true;
                }
                DownloadTaskKind::FrameworkSkillChild => skill_child_task_count += 1,
                DownloadTaskKind::Other => {}
            }
            mount_paths.push(mount_path);
            task_kinds.push(task.task_kind);
        }

        record_count_metric(CountMetric::Task, task_count);
        record_count_metric(CountMetric::RemoteUrl, remote_url_count);
        record_count_metric(CountMetric::FileUrl, file_url_count);
        record_count_metric(CountMetric::SkillChildTask, skill_child_task_count);
        record_sandbox_op(
            framework_home_instructions_task_action(framework_home_instructions_task_present),
            Duration::ZERO,
            true,
            None,
        );
        record_count_metric(
            CountMetric::PotentialParentChildOverlap,
            potential_parent_child_overlap_count(&mount_paths),
        );

        Self {
            task_kinds,
            conflict_deferrals: DownloadConflictDeferralStats::default(),
        }
    }

    pub(crate) fn record_conflict(
        &mut self,
        pending_id: usize,
        pending_path: &Path,
        active_id: usize,
        active_path: &Path,
    ) {
        let pending_kind = self.task_kinds.get(pending_id).copied();
        let active_kind = self.task_kinds.get(active_id).copied();
        debug_assert!(
            pending_kind.is_some() && active_kind.is_some(),
            "download telemetry id is out of range"
        );
        let (Some(pending_kind), Some(active_kind)) = (pending_kind, active_kind) else {
            return;
        };
        self.conflict_deferrals.record(classify_download_conflict(
            pending_path,
            pending_kind,
            active_path,
            active_kind,
        ));
    }

    pub(crate) fn finish(self) {
        record_count_metric(
            CountMetric::MountConflictDeferral,
            self.conflict_deferrals.total,
        );
        record_count_metric(
            CountMetric::InstructionsSkillConflictDeferral,
            self.conflict_deferrals.instructions_skill,
        );
        record_count_metric(
            CountMetric::ExactPathConflictDeferral,
            self.conflict_deferrals.exact_path,
        );
        record_count_metric(
            CountMetric::OtherParentChildConflictDeferral,
            self.conflict_deferrals.other_parent_child,
        );
    }
}

#[derive(Default)]
pub(crate) struct RemoteArchiveTaskMetrics {
    request_to_response_headers: Duration,
    body_read: Duration,
    extract_outside_body_read: Duration,
    compressed_bytes_consumed: u64,
}

#[derive(Default)]
pub(crate) struct LocalArchiveTaskMetrics {
    body_read: Duration,
    extract_outside_body_read: Duration,
    extraction_started: bool,
}

impl LocalArchiveTaskMetrics {
    pub(crate) fn record_extraction(&mut self, body_read: Duration, extract_wall: Duration) {
        self.body_read = body_read.min(extract_wall);
        self.extract_outside_body_read = extract_wall.saturating_sub(self.body_read);
        self.extraction_started = true;
    }
}

impl RemoteArchiveTaskMetrics {
    pub(crate) fn record_attempt(
        &mut self,
        metrics: source::RemoteArchiveAttemptSnapshot,
        extract_wall: Duration,
    ) {
        self.request_to_response_headers = self
            .request_to_response_headers
            .saturating_add(metrics.request_to_response_headers);
        self.body_read = self.body_read.saturating_add(metrics.body_read);
        self.extract_outside_body_read = self
            .extract_outside_body_read
            .saturating_add(extract_wall.saturating_sub(metrics.body_read));
        self.compressed_bytes_consumed = self
            .compressed_bytes_consumed
            .saturating_add(metrics.compressed_bytes_consumed);
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum ArchiveKind {
    Storage,
    Artifact,
}

impl ArchiveKind {
    fn total_action(self) -> &'static str {
        match self {
            Self::Storage => "storage_download",
            Self::Artifact => "artifact_download",
        }
    }

    fn request_to_response_headers_action(self) -> &'static str {
        match self {
            Self::Storage => "storage_download_remote_request_to_response_headers",
            Self::Artifact => "artifact_download_remote_request_to_response_headers",
        }
    }

    fn body_read_action(self) -> &'static str {
        match self {
            Self::Storage => "storage_download_remote_body_read",
            Self::Artifact => "artifact_download_remote_body_read",
        }
    }

    fn extract_outside_body_read_action(self) -> &'static str {
        match self {
            Self::Storage => "storage_download_remote_extract_outside_body_read",
            Self::Artifact => "artifact_download_remote_extract_outside_body_read",
        }
    }

    fn file_body_read_action(self) -> &'static str {
        match self {
            Self::Storage => "storage_download_file_body_read",
            Self::Artifact => "artifact_download_file_body_read",
        }
    }

    fn file_extract_outside_body_read_action(self) -> &'static str {
        match self {
            Self::Storage => "storage_download_file_extract_outside_body_read",
            Self::Artifact => "artifact_download_file_extract_outside_body_read",
        }
    }

    fn compressed_bytes_consumed_action(self, bytes: u64) -> &'static str {
        match (self, CompressedBytesBucket::from_bytes(bytes)) {
            (Self::Storage, CompressedBytesBucket::Zero) => {
                "storage_download_remote_compressed_bytes_consumed_zero"
            }
            (Self::Storage, CompressedBytesBucket::Under64Kib) => {
                "storage_download_remote_compressed_bytes_consumed_lt_64_kib"
            }
            (Self::Storage, CompressedBytesBucket::Kib64To256) => {
                "storage_download_remote_compressed_bytes_consumed_64_kib_to_256_kib"
            }
            (Self::Storage, CompressedBytesBucket::Kib256To1Mib) => {
                "storage_download_remote_compressed_bytes_consumed_256_kib_to_1_mib"
            }
            (Self::Storage, CompressedBytesBucket::Mib1To4) => {
                "storage_download_remote_compressed_bytes_consumed_1_mib_to_4_mib"
            }
            (Self::Storage, CompressedBytesBucket::Mib4To16) => {
                "storage_download_remote_compressed_bytes_consumed_4_mib_to_16_mib"
            }
            (Self::Storage, CompressedBytesBucket::Mib16To64) => {
                "storage_download_remote_compressed_bytes_consumed_16_mib_to_64_mib"
            }
            (Self::Storage, CompressedBytesBucket::Mib64Plus) => {
                "storage_download_remote_compressed_bytes_consumed_64_mib_plus"
            }
            (Self::Artifact, CompressedBytesBucket::Zero) => {
                "artifact_download_remote_compressed_bytes_consumed_zero"
            }
            (Self::Artifact, CompressedBytesBucket::Under64Kib) => {
                "artifact_download_remote_compressed_bytes_consumed_lt_64_kib"
            }
            (Self::Artifact, CompressedBytesBucket::Kib64To256) => {
                "artifact_download_remote_compressed_bytes_consumed_64_kib_to_256_kib"
            }
            (Self::Artifact, CompressedBytesBucket::Kib256To1Mib) => {
                "artifact_download_remote_compressed_bytes_consumed_256_kib_to_1_mib"
            }
            (Self::Artifact, CompressedBytesBucket::Mib1To4) => {
                "artifact_download_remote_compressed_bytes_consumed_1_mib_to_4_mib"
            }
            (Self::Artifact, CompressedBytesBucket::Mib4To16) => {
                "artifact_download_remote_compressed_bytes_consumed_4_mib_to_16_mib"
            }
            (Self::Artifact, CompressedBytesBucket::Mib16To64) => {
                "artifact_download_remote_compressed_bytes_consumed_16_mib_to_64_mib"
            }
            (Self::Artifact, CompressedBytesBucket::Mib64Plus) => {
                "artifact_download_remote_compressed_bytes_consumed_64_mib_plus"
            }
        }
    }

    fn attempt_count_action(self) -> &'static str {
        match self {
            Self::Storage => "storage_download_remote_attempt_count_1",
            Self::Artifact => "artifact_download_remote_attempt_count_1",
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum DownloadTaskKind {
    FrameworkHomeInstructions,
    FrameworkSkillChild,
    Other,
}

impl DownloadTaskKind {
    fn label(self) -> &'static str {
        match self {
            Self::FrameworkHomeInstructions => "framework_home_instructions",
            Self::FrameworkSkillChild => "framework_skill_child",
            Self::Other => "other",
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum DownloadUrlKind {
    Decoded,
    Remote,
    File,
    Other,
}

impl DownloadUrlKind {
    fn from_url(url: &str) -> Self {
        if url.starts_with("http://") || url.starts_with("https://") {
            Self::Remote
        } else if url.starts_with("file://") {
            Self::File
        } else {
            Self::Other
        }
    }

    fn source_size_outcome(
        self,
        opened_file_compressed_bytes: Option<u64>,
        remote_metrics: Option<&RemoteArchiveTaskMetrics>,
    ) -> &'static str {
        match self {
            Self::File => opened_file_compressed_bytes
                .map(CompressedBytesBucket::from_bytes)
                .map(CompressedBytesBucket::file_outcome)
                .unwrap_or("file_unknown"),
            Self::Remote => remote_metrics
                .map(|metrics| CompressedBytesBucket::from_bytes(metrics.compressed_bytes_consumed))
                .map(CompressedBytesBucket::remote_outcome)
                .unwrap_or("remote_unknown"),
            Self::Other => "other_unknown",
            Self::Decoded => "decoded_files",
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum DownloadConflictKind {
    InstructionsSkill,
    ExactPath,
    OtherParentChild,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
struct DownloadConflictDeferralStats {
    total: usize,
    instructions_skill: usize,
    exact_path: usize,
    other_parent_child: usize,
}

impl DownloadConflictDeferralStats {
    fn record(&mut self, kind: DownloadConflictKind) {
        self.total += 1;
        match kind {
            DownloadConflictKind::InstructionsSkill => self.instructions_skill += 1,
            DownloadConflictKind::ExactPath => self.exact_path += 1,
            DownloadConflictKind::OtherParentChild => self.other_parent_child += 1,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum CompressedBytesBucket {
    Zero,
    Under64Kib,
    Kib64To256,
    Kib256To1Mib,
    Mib1To4,
    Mib4To16,
    Mib16To64,
    Mib64Plus,
}

impl CompressedBytesBucket {
    fn from_bytes(bytes: u64) -> Self {
        match bytes {
            0 => Self::Zero,
            1..65_536 => Self::Under64Kib,
            65_536..262_144 => Self::Kib64To256,
            262_144..1_048_576 => Self::Kib256To1Mib,
            1_048_576..4_194_304 => Self::Mib1To4,
            4_194_304..16_777_216 => Self::Mib4To16,
            16_777_216..67_108_864 => Self::Mib16To64,
            _ => Self::Mib64Plus,
        }
    }

    fn file_outcome(self) -> &'static str {
        match self {
            Self::Zero => "file_zero",
            Self::Under64Kib => "file_lt_64_kib",
            Self::Kib64To256 => "file_64_kib_to_256_kib",
            Self::Kib256To1Mib => "file_256_kib_to_1_mib",
            Self::Mib1To4 => "file_1_mib_to_4_mib",
            Self::Mib4To16 => "file_4_mib_to_16_mib",
            Self::Mib16To64 => "file_16_mib_to_64_mib",
            Self::Mib64Plus => "file_64_mib_plus",
        }
    }

    fn remote_outcome(self) -> &'static str {
        match self {
            Self::Zero => "remote_zero",
            Self::Under64Kib => "remote_lt_64_kib",
            Self::Kib64To256 => "remote_64_kib_to_256_kib",
            Self::Kib256To1Mib => "remote_256_kib_to_1_mib",
            Self::Mib1To4 => "remote_1_mib_to_4_mib",
            Self::Mib4To16 => "remote_4_mib_to_16_mib",
            Self::Mib16To64 => "remote_16_mib_to_64_mib",
            Self::Mib64Plus => "remote_64_mib_plus",
        }
    }
}

#[derive(Clone, Copy)]
enum CountMetric {
    Task,
    RemoteUrl,
    FileUrl,
    SkillChildTask,
    PotentialParentChildOverlap,
    MountConflictDeferral,
    InstructionsSkillConflictDeferral,
    ExactPathConflictDeferral,
    OtherParentChildConflictDeferral,
}

impl CountMetric {
    fn actions(self) -> CountMetricActions {
        match self {
            Self::Task => CountMetricActions {
                zero: "guest_storage_apply_task_count_0",
                one: "guest_storage_apply_task_count_1",
                two: "guest_storage_apply_task_count_2",
                three_to_four: "guest_storage_apply_task_count_3_4",
                five_to_eight: "guest_storage_apply_task_count_5_8",
                nine_to_sixteen: "guest_storage_apply_task_count_9_16",
                seventeen_plus: "guest_storage_apply_task_count_17_plus",
            },
            Self::RemoteUrl => CountMetricActions {
                zero: "guest_storage_apply_remote_url_count_0",
                one: "guest_storage_apply_remote_url_count_1",
                two: "guest_storage_apply_remote_url_count_2",
                three_to_four: "guest_storage_apply_remote_url_count_3_4",
                five_to_eight: "guest_storage_apply_remote_url_count_5_8",
                nine_to_sixteen: "guest_storage_apply_remote_url_count_9_16",
                seventeen_plus: "guest_storage_apply_remote_url_count_17_plus",
            },
            Self::FileUrl => CountMetricActions {
                zero: "guest_storage_apply_file_url_count_0",
                one: "guest_storage_apply_file_url_count_1",
                two: "guest_storage_apply_file_url_count_2",
                three_to_four: "guest_storage_apply_file_url_count_3_4",
                five_to_eight: "guest_storage_apply_file_url_count_5_8",
                nine_to_sixteen: "guest_storage_apply_file_url_count_9_16",
                seventeen_plus: "guest_storage_apply_file_url_count_17_plus",
            },
            Self::SkillChildTask => CountMetricActions {
                zero: "guest_storage_apply_skill_child_task_count_0",
                one: "guest_storage_apply_skill_child_task_count_1",
                two: "guest_storage_apply_skill_child_task_count_2",
                three_to_four: "guest_storage_apply_skill_child_task_count_3_4",
                five_to_eight: "guest_storage_apply_skill_child_task_count_5_8",
                nine_to_sixteen: "guest_storage_apply_skill_child_task_count_9_16",
                seventeen_plus: "guest_storage_apply_skill_child_task_count_17_plus",
            },
            Self::PotentialParentChildOverlap => CountMetricActions {
                zero: "guest_storage_apply_potential_parent_child_overlap_count_0",
                one: "guest_storage_apply_potential_parent_child_overlap_count_1",
                two: "guest_storage_apply_potential_parent_child_overlap_count_2",
                three_to_four: "guest_storage_apply_potential_parent_child_overlap_count_3_4",
                five_to_eight: "guest_storage_apply_potential_parent_child_overlap_count_5_8",
                nine_to_sixteen: "guest_storage_apply_potential_parent_child_overlap_count_9_16",
                seventeen_plus: "guest_storage_apply_potential_parent_child_overlap_count_17_plus",
            },
            Self::MountConflictDeferral => CountMetricActions {
                zero: "guest_storage_apply_mount_conflict_deferral_count_0",
                one: "guest_storage_apply_mount_conflict_deferral_count_1",
                two: "guest_storage_apply_mount_conflict_deferral_count_2",
                three_to_four: "guest_storage_apply_mount_conflict_deferral_count_3_4",
                five_to_eight: "guest_storage_apply_mount_conflict_deferral_count_5_8",
                nine_to_sixteen: "guest_storage_apply_mount_conflict_deferral_count_9_16",
                seventeen_plus: "guest_storage_apply_mount_conflict_deferral_count_17_plus",
            },
            Self::InstructionsSkillConflictDeferral => CountMetricActions {
                zero: "guest_storage_apply_instructions_skill_conflict_deferral_count_0",
                one: "guest_storage_apply_instructions_skill_conflict_deferral_count_1",
                two: "guest_storage_apply_instructions_skill_conflict_deferral_count_2",
                three_to_four: "guest_storage_apply_instructions_skill_conflict_deferral_count_3_4",
                five_to_eight: "guest_storage_apply_instructions_skill_conflict_deferral_count_5_8",
                nine_to_sixteen: "guest_storage_apply_instructions_skill_conflict_deferral_count_9_16",
                seventeen_plus: "guest_storage_apply_instructions_skill_conflict_deferral_count_17_plus",
            },
            Self::ExactPathConflictDeferral => CountMetricActions {
                zero: "guest_storage_apply_exact_path_conflict_deferral_count_0",
                one: "guest_storage_apply_exact_path_conflict_deferral_count_1",
                two: "guest_storage_apply_exact_path_conflict_deferral_count_2",
                three_to_four: "guest_storage_apply_exact_path_conflict_deferral_count_3_4",
                five_to_eight: "guest_storage_apply_exact_path_conflict_deferral_count_5_8",
                nine_to_sixteen: "guest_storage_apply_exact_path_conflict_deferral_count_9_16",
                seventeen_plus: "guest_storage_apply_exact_path_conflict_deferral_count_17_plus",
            },
            Self::OtherParentChildConflictDeferral => CountMetricActions {
                zero: "guest_storage_apply_other_parent_child_conflict_deferral_count_0",
                one: "guest_storage_apply_other_parent_child_conflict_deferral_count_1",
                two: "guest_storage_apply_other_parent_child_conflict_deferral_count_2",
                three_to_four: "guest_storage_apply_other_parent_child_conflict_deferral_count_3_4",
                five_to_eight: "guest_storage_apply_other_parent_child_conflict_deferral_count_5_8",
                nine_to_sixteen: "guest_storage_apply_other_parent_child_conflict_deferral_count_9_16",
                seventeen_plus: "guest_storage_apply_other_parent_child_conflict_deferral_count_17_plus",
            },
        }
    }
}

#[derive(Clone, Copy)]
struct CountMetricActions {
    zero: &'static str,
    one: &'static str,
    two: &'static str,
    three_to_four: &'static str,
    five_to_eight: &'static str,
    nine_to_sixteen: &'static str,
    seventeen_plus: &'static str,
}

impl CountMetricActions {
    fn action(self, count: usize) -> &'static str {
        match count {
            0 => self.zero,
            1 => self.one,
            2 => self.two,
            3 | 4 => self.three_to_four,
            5..=8 => self.five_to_eight,
            9..=16 => self.nine_to_sixteen,
            _ => self.seventeen_plus,
        }
    }
}

fn record_count_metric(metric: CountMetric, count: usize) {
    record_sandbox_op(metric.actions().action(count), Duration::ZERO, true, None);
}

fn framework_home_instructions_task_action(present: bool) -> &'static str {
    if present {
        "guest_storage_apply_framework_home_instructions_task_present"
    } else {
        "guest_storage_apply_framework_home_instructions_task_absent"
    }
}

fn classify_download_task_kind(
    mount_path: &Path,
    has_instructions_target: bool,
) -> DownloadTaskKind {
    if has_instructions_target {
        return DownloadTaskKind::FrameworkHomeInstructions;
    }

    if is_framework_skill_child_path(mount_path) {
        return DownloadTaskKind::FrameworkSkillChild;
    }

    DownloadTaskKind::Other
}

fn classify_download_conflict(
    left_path: &Path,
    left_kind: DownloadTaskKind,
    right_path: &Path,
    right_kind: DownloadTaskKind,
) -> DownloadConflictKind {
    if left_path == right_path {
        return DownloadConflictKind::ExactPath;
    }
    if task_kinds_are_instructions_and_skill(left_kind, right_kind) {
        return DownloadConflictKind::InstructionsSkill;
    }
    DownloadConflictKind::OtherParentChild
}

fn task_kinds_are_instructions_and_skill(left: DownloadTaskKind, right: DownloadTaskKind) -> bool {
    matches!(
        (left, right),
        (
            DownloadTaskKind::FrameworkHomeInstructions,
            DownloadTaskKind::FrameworkSkillChild
        ) | (
            DownloadTaskKind::FrameworkSkillChild,
            DownloadTaskKind::FrameworkHomeInstructions
        )
    )
}

fn potential_parent_child_overlap_count(normalized_paths: &[&Path]) -> usize {
    let mut path_counts = HashMap::new();
    for &path in normalized_paths {
        *path_counts.entry(path).or_insert(0usize) += 1;
    }

    let mut count = 0;
    for &path in normalized_paths {
        for ancestor in path.ancestors().skip(1) {
            if let Some(ancestor_count) = path_counts.get(ancestor) {
                count += ancestor_count;
            }
        }
    }
    count
}

fn is_framework_skill_child_path(path: &Path) -> bool {
    path.strip_prefix(CANONICAL_GUEST_HOME_DIR)
        .is_ok_and(|relative| is_child_path(relative, Path::new(SHARED_SKILLS_DIR)))
        || is_child_path(path, Path::new(CANONICAL_CODEX_SKILLS_DIR))
        || is_child_path(path, Path::new(CANONICAL_CLAUDE_SKILLS_DIR))
        || is_child_path(path, Path::new(CANONICAL_ANTIGRAVITY_SKILLS_DIR))
}

fn is_child_path(path: &Path, parent: &Path) -> bool {
    path.starts_with(parent) && path != parent
}

fn record_remote_archive_attribution(
    archive_kind: ArchiveKind,
    metrics: &RemoteArchiveTaskMetrics,
    success: bool,
) {
    record_sandbox_op(
        archive_kind.request_to_response_headers_action(),
        metrics.request_to_response_headers,
        success,
        None,
    );
    record_sandbox_op(
        archive_kind.body_read_action(),
        metrics.body_read,
        success,
        None,
    );
    record_sandbox_op(
        archive_kind.extract_outside_body_read_action(),
        metrics.extract_outside_body_read,
        success,
        None,
    );
    record_sandbox_op(
        archive_kind.compressed_bytes_consumed_action(metrics.compressed_bytes_consumed),
        Duration::ZERO,
        success,
        None,
    );
    record_sandbox_op(
        archive_kind.attempt_count_action(),
        Duration::ZERO,
        success,
        None,
    );
}

fn record_local_archive_attribution(
    archive_kind: ArchiveKind,
    metrics: &LocalArchiveTaskMetrics,
    success: bool,
    dimensions: SandboxOpDimensions<'_>,
) {
    record_sandbox_op_with_dimensions(
        archive_kind.file_body_read_action(),
        metrics.body_read,
        success,
        None,
        dimensions,
    );
    record_sandbox_op_with_dimensions(
        archive_kind.file_extract_outside_body_read_action(),
        metrics.extract_outside_body_read,
        success,
        None,
        dimensions,
    );
}

#[cfg(test)]
mod tests;
