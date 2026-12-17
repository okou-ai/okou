//! Guest storage-manifest transport.

use std::collections::HashMap;
use std::io::{self, Write};
use std::sync::Arc;
use std::time::{Duration, Instant};

use guest_contracts::storage_files::{self, StorageFile};
use guest_contracts::storage_manifest::Manifest;
use sandbox::{
    EXEC_OUTPUT_LIMIT_1_MIB, EXEC_OUTPUT_LIMIT_64_KIB, ExecRequest, Sandbox,
    StorageManifestPayload, StorageManifestPipelineContinuation, StorageManifestPipelineGate,
    StorageManifestRequest, StorageManifestTiming,
};
use tracing::{info, warn};

use super::{DEFAULT_EXEC_TIMEOUT, RunnerError, RunnerResult, guest_runtime_dir};
use crate::helper_exec::{format_helper_exec_failure, helper_exec_succeeded};
use crate::storage_cache::decoded::CachedFiles;
use crate::storage_cache::{GuestStorageInput, PendingGuestArchives};
use crate::telemetry::{JobTelemetry, StorageBatchDimensions};
use guest_contracts::guest_binary::STORAGE_APPLY_PATH;
use guest_contracts::runtime_paths::STORAGE_MANIFEST_PATH;
use runner_types::types::ExecutionContext;

const STORAGE_MANIFEST_CLEANUP_TIMEOUT: Duration = Duration::from_secs(5);
const MAX_RECORDED_STORAGE_BATCHES: usize = 16;
const ORDERED_PAIR_PIPELINE_MIN_BYTES: usize = 4 * 1024 * 1024;
const ORDERED_PAIR_PIPELINE_MIN_DECODED_BYTES: usize = 2 * 1024 * 1024;

mod agent_instructions;
pub(super) use agent_instructions::{
    CompletedInstructionCheck, InstructionReuse, InstructionReusePlan, PreparedInstructionReuse,
    apply_agent_instructions, check_instruction_reuse, plan_instruction_reuse,
};

fn storage_helper_failure(failure: String, result: &sandbox::ExecResult) -> RunnerError {
    if matches!(
        result.termination,
        sandbox::ExecTermination::Exited {
            exit_code: guest_contracts::storage_manifest::TARGET_UNAVAILABLE_EXIT_CODE
        }
    ) {
        RunnerError::StorageTargetUnavailable(failure)
    } else {
        RunnerError::Internal(failure)
    }
}
pub(super) async fn publish_bootstrap_files(
    sandbox: &dyn Sandbox,
    files: &[sandbox::WriteFileEntry<'_>],
    telemetry: &mut JobTelemetry,
) -> RunnerResult<()> {
    let started = Instant::now();
    let result = sandbox.write_private_files(files).await;
    telemetry.record(
        "runner_bootstrap_private_publish",
        started.elapsed(),
        result.is_ok(),
        None,
    );
    result.map_err(Into::into)
}

// Runner-local INFO only. Keep API keys when cache delivery uses file://;
// this source list does not claim every source was downloaded in this batch.
fn r2_storage_sources(
    manifest: Option<&runner_types::storage_manifest::StorageManifest>,
) -> serde_json::Value {
    let sources = manifest
        .into_iter()
        .flat_map(|manifest| {
            manifest
                .storages
                .iter()
                .map(|entry| {
                    (
                        Some(entry.archive_url.as_str()),
                        entry.vas_storage_name.as_str(),
                        entry.vas_version_id.as_str(),
                        entry.mount_path.as_str(),
                    )
                })
                .chain(
                    manifest
                        .artifacts
                        .iter()
                        .filter(|entry| entry.empty != Some(true))
                        .map(|entry| {
                            (
                                entry.archive_url.as_deref(),
                                entry.vas_storage_name.as_str(),
                                entry.vas_version_id.as_str(),
                                entry.mount_path.as_str(),
                            )
                        }),
                )
        })
        .filter_map(|(url, name, version_id, mount_path)| {
            let key = runner_storage::r2_download::key_from_url(url?)?;
            Some(serde_json::json!({
                "name": name,
                "version_id": version_id,
                "mount_path": mount_path,
                "r2_key": key,
            }))
        })
        .collect();
    serde_json::Value::Array(sources)
}

pub(super) fn guest_storage_apply_command() -> String {
    format!("{STORAGE_APPLY_PATH} {STORAGE_MANIFEST_PATH}")
}

pub(super) fn guest_storage_manifest_cleanup_command() -> String {
    format!("rm -f -- {STORAGE_MANIFEST_PATH}")
}

pub(super) fn guest_storage_apply_env<'a>(
    run_id: &'a str,
    runtime_dir: &'a str,
) -> [(&'static str, &'a str); 2] {
    [
        (guest_contracts::env::RUN_ID_ENV, run_id),
        (
            guest_contracts::runtime_paths::CANONICAL_GUEST_RUNTIME_DIR_ENV,
            runtime_dir,
        ),
    ]
}

#[cfg(test)]
pub(super) async fn download_storages(
    sandbox: &dyn Sandbox,
    context: &ExecutionContext,
    manifest: &Manifest,
) -> RunnerResult<()> {
    let input = StorageInput::Json(manifest_json(manifest)?);
    let mut guest_duration_ms = None;
    let mut host_timing = StorageManifestTiming::default();
    apply_storage_input(
        sandbox,
        context,
        &input,
        &mut guest_duration_ms,
        &mut host_timing,
        false,
    )
    .await
    .map(|_| ())
}

#[cfg(test)]
pub(super) async fn download_storages_with_files(
    sandbox: &dyn Sandbox,
    context: &ExecutionContext,
    manifest: Manifest,
    files: &[(String, Arc<CachedFiles>)],
    telemetry: &mut JobTelemetry,
) -> RunnerResult<()> {
    download_storages_sequential(
        sandbox,
        context,
        manifest,
        files,
        telemetry,
        PendingGuestArchives::default(),
    )
    .await
}

#[derive(Default)]
struct BatchControl<'a> {
    cancel: Option<&'a tokio_util::sync::CancellationToken>,
    continuation_gate: Option<StorageManifestPipelineGate>,
}

pub(super) async fn download_storages_sequential(
    sandbox: &dyn Sandbox,
    context: &ExecutionContext,
    manifest: Manifest,
    files: &[(String, Arc<CachedFiles>)],
    telemetry: &mut JobTelemetry,
    pending_archives: PendingGuestArchives,
) -> RunnerResult<()> {
    download_storages_with_files_inner(
        sandbox,
        context,
        manifest,
        files,
        telemetry,
        BatchControl::default(),
        pending_archives,
    )
    .await
}

/// Stop later batches on a sibling failure without abandoning accepted Guest IO.
#[cfg(test)]
pub(super) async fn download_storages_with_files_until_cancelled(
    sandbox: &dyn Sandbox,
    context: &ExecutionContext,
    manifest: Manifest,
    files: &[(String, Arc<CachedFiles>)],
    telemetry: &mut JobTelemetry,
    cancel: &tokio_util::sync::CancellationToken,
    pending_archives: PendingGuestArchives,
) -> RunnerResult<()> {
    download_storages_with_files_inner(
        sandbox,
        context,
        manifest,
        files,
        telemetry,
        BatchControl {
            cancel: Some(cancel),
            continuation_gate: None,
        },
        pending_archives,
    )
    .await
}

async fn await_population_ready(
    wait_population: tokio::sync::oneshot::Receiver<bool>,
) -> RunnerResult<()> {
    let populated = wait_population
        .await
        .map_err(|_| RunnerError::Internal("storage population completion was lost".into()))?;
    if !populated {
        return Err(RunnerError::Cancelled);
    }
    Ok(())
}

/// Apply `apply_prepared_storage` output using bounded 1-deep `0x2A` pipelining
/// for post-population late handoffs and readiness-gated early-handoff continuations.
pub(super) async fn download_prepared_storage(
    sandbox: &dyn Sandbox,
    context: &ExecutionContext,
    input: GuestStorageInput,
    telemetry: &mut JobTelemetry,
    cancel: &tokio_util::sync::CancellationToken,
    wait_population: tokio::sync::oneshot::Receiver<bool>,
) -> RunnerResult<()> {
    let GuestStorageInput {
        initial,
        decoded_tail,
        pending_archives,
    } = input;

    if cancel.is_cancelled() {
        pending_archives.finish_without_staging(telemetry);
        return Err(RunnerError::Cancelled);
    }

    // Late handoff: host population already finished cleanly before sending
    // `GuestStorageInput`, so ungated sequential/pipelined delivery is safe.
    if decoded_tail.is_none() && initial.manifest.archive_readiness.is_none() {
        return download_storages_sequential(
            sandbox,
            context,
            initial.manifest,
            &initial.files,
            telemetry,
            pending_archives,
        )
        .await;
    }

    let Some(tail) = decoded_tail else {
        // Early-handoff non-split: gate any partitioned continuation (`batch[1..]`)
        // on `wait_population` so decoded batches overlap with `batch[0]` once
        // population succeeds while keeping single-batch early handoffs untouched.
        return download_storages_with_files_inner(
            sandbox,
            context,
            initial.manifest,
            &initial.files,
            telemetry,
            BatchControl {
                cancel: Some(cancel),
                continuation_gate: Some(StorageManifestPipelineGate {
                    batch_index: 1,
                    ready: wait_population,
                }),
            },
            pending_archives,
        )
        .await;
    };

    let has_cleanup = !initial.manifest.cleanup_paths.is_empty();
    let can_inline_decline = has_cleanup && !pending_archives.is_empty();
    let allow_inline = !pending_archives.is_empty()
        && PendingGuestArchives::mounts_allow_inline(&initial.manifest);

    if can_inline_decline
        || !initial.files.is_empty()
        || (!pending_archives.is_empty() && !allow_inline)
    {
        download_storages_with_files_inner(
            sandbox,
            context,
            initial.manifest,
            &initial.files,
            telemetry,
            BatchControl {
                cancel: Some(cancel),
                continuation_gate: None,
            },
            pending_archives,
        )
        .await?;
        await_population_ready(wait_population).await?;
        if cancel.is_cancelled() {
            return Err(RunnerError::Cancelled);
        }
        return download_storages_sequential(
            sandbox,
            context,
            tail.manifest,
            &tail.files,
            telemetry,
            PendingGuestArchives::default(),
        )
        .await;
    }

    let prepare_started = Instant::now();
    let initial_json = match manifest_json(&initial.manifest) {
        Ok(json) => json,
        Err(error) => {
            telemetry.record(
                "runner_storage_manifest_batch_prepare",
                prepare_started.elapsed(),
                false,
                Some("storage_batch_prepare_failed"),
            );
            pending_archives.finish_without_staging(telemetry);
            return Err(error);
        }
    };
    let tail_inputs = prepare_delivery(tail.manifest, &tail.files)
        .and_then(PreparedDelivery::into_ordinary_inputs);
    telemetry.record(
        "runner_storage_manifest_batch_prepare",
        prepare_started.elapsed(),
        tail_inputs.is_ok(),
        tail_inputs
            .as_ref()
            .err()
            .map(|_| "storage_batch_prepare_failed"),
    );
    let tail_inputs = match tail_inputs {
        Ok(inputs) => inputs,
        Err(error) => {
            pending_archives.finish_without_staging(telemetry);
            return Err(error);
        }
    };

    if cancel.is_cancelled() {
        pending_archives.finish_without_staging(telemetry);
        return Err(RunnerError::Cancelled);
    }

    let total_batches = 1 + tail_inputs.len();
    let mut wait_population = Some(wait_population);
    let (mut result, succeeded_batches, inlined_counts) = if pending_archives.is_empty() {
        let (result, succeeded_batches) = apply_prepared_split_batches(
            sandbox,
            context,
            StorageInput::Json(initial_json),
            tail_inputs,
            telemetry,
            cancel,
            &mut wait_population,
        )
        .await;
        pending_archives.finish_without_staging(telemetry);
        (result, succeeded_batches, (0, 0))
    } else {
        let inline_attempt = if let Some(vectored) = pending_archives.inline_input(&initial_json) {
            Ok(apply_prepared_split_batches(
                sandbox,
                context,
                binary_storage_input(vectored),
                tail_inputs,
                telemetry,
                cancel,
                &mut wait_population,
            )
            .await)
        } else {
            Err(tail_inputs)
        };
        match inline_attempt {
            Ok((result, succeeded_batches)) => {
                let counts = (
                    pending_archives.source_count(),
                    pending_archives.fresh_source_count(),
                );
                pending_archives.finish_without_staging(telemetry);
                (result, succeeded_batches, counts)
            }
            Err(tail_inputs) => {
                pending_archives.stage(sandbox, telemetry).await?;
                if cancel.is_cancelled() {
                    return Err(RunnerError::Cancelled);
                }
                let (result, succeeded_batches) = apply_prepared_split_batches(
                    sandbox,
                    context,
                    StorageInput::Json(initial_json),
                    tail_inputs,
                    telemetry,
                    cancel,
                    &mut wait_population,
                )
                .await;
                (result, succeeded_batches, (0, 0))
            }
        }
    };
    if succeeded_batches >= 1 && inlined_counts.0 > 0 {
        record_inline_archive_telemetry(telemetry, inlined_counts.0, inlined_counts.1);
    }
    record_storage_batch_count(telemetry, total_batches);
    if result.is_ok()
        && let Some(wait_population) = wait_population
    {
        result = await_population_ready(wait_population).await;
    }
    result
}

async fn apply_prepared_split_batches<'a>(
    sandbox: &dyn Sandbox,
    context: &ExecutionContext,
    initial_input: StorageInput<'a>,
    tail_inputs: Vec<PreparedBatch<'a>>,
    telemetry: &mut JobTelemetry,
    cancel: &tokio_util::sync::CancellationToken,
    wait_population: &mut Option<tokio::sync::oneshot::Receiver<bool>>,
) -> (RunnerResult<()>, usize) {
    let total_batches = 1 + tail_inputs.len();
    let mut target = StorageApplyTarget {
        sandbox,
        context,
        telemetry,
        cancel: Some(cancel),
    };
    let mut batches = Vec::with_capacity(total_batches);
    batches.push(PlannedBatch {
        input: initial_input,
        ordered_pair_encoding: None,
        allow_concurrent_with_predecessor: false,
    });
    batches.extend(tail_inputs.into_iter().map(|prepared| PlannedBatch {
        input: prepared.input.into_input(),
        ordered_pair_encoding: None,
        allow_concurrent_with_predecessor: prepared.allow_concurrent_with_predecessor,
    }));
    let gate = (total_batches >= 2)
        .then(|| wait_population.take())
        .flatten()
        .map(|ready| StorageManifestPipelineGate {
            batch_index: 1,
            ready,
        });
    apply_batch_sequence_with_gate(&mut target, batches, (0, total_batches), gate).await
}

async fn download_storages_with_files_inner(
    sandbox: &dyn Sandbox,
    context: &ExecutionContext,
    manifest: Manifest,
    files: &[(String, Arc<CachedFiles>)],
    telemetry: &mut JobTelemetry,
    control: BatchControl<'_>,
    pending_archives: PendingGuestArchives,
) -> RunnerResult<()> {
    let BatchControl {
        cancel,
        continuation_gate,
    } = control;
    // Complete all fallible preparation before the first Guest mutation.
    let prepare_started = Instant::now();
    let has_cleanup = !manifest.cleanup_paths.is_empty();
    let allow_inline =
        !pending_archives.is_empty() && PendingGuestArchives::mounts_allow_inline(&manifest);
    let allow_direct_inline = allow_inline && manifest.archive_readiness.is_none();
    let allow_multi_batch_inline =
        allow_direct_inline && cancel.is_none() && !pending_archives.is_fresh();
    let delivery = prepare_delivery(manifest, files);
    telemetry.record(
        "runner_storage_manifest_batch_prepare",
        prepare_started.elapsed(),
        delivery.is_ok(),
        delivery
            .as_ref()
            .err()
            .map(|_| "storage_batch_prepare_failed"),
    );
    let delivery = match delivery {
        Ok(delivery) => delivery,
        Err(error) => {
            pending_archives.finish_without_staging(telemetry);
            return Err(error);
        }
    };
    if pending_archives.is_empty() {
        let inputs = delivery.into_ordinary_inputs()?;
        return apply_ordinary_batches(
            sandbox,
            context,
            inputs,
            telemetry,
            cancel,
            continuation_gate,
        )
        .await;
    }
    if cancel.is_some_and(tokio_util::sync::CancellationToken::is_cancelled) {
        pending_archives.finish_without_staging(telemetry);
        return Err(RunnerError::Cancelled);
    }

    let partitioned = match delivery {
        PreparedDelivery::SingleMixed {
            manifest,
            files: prepared_files,
        } => {
            if allow_direct_inline {
                let mixed_started = Instant::now();
                if let Some(vectored) = pending_archives.inline_mixed_input(&prepared_files) {
                    let input = binary_storage_input(vectored);
                    let result = apply_storage_batch(
                        sandbox,
                        context,
                        input,
                        telemetry,
                        (0, 1),
                        mixed_started,
                        has_cleanup,
                    )
                    .await;
                    if !matches!(result, Ok(StorageApplyOutcome::StageArchives)) {
                        let source_count = pending_archives.source_count();
                        let fresh_count = pending_archives.fresh_source_count();
                        pending_archives.finish_without_staging(telemetry);
                        if result.is_ok() {
                            record_inline_archive_telemetry(telemetry, source_count, fresh_count);
                        }
                        record_storage_batch_count(telemetry, 1);
                        return result.map(|_| ());
                    }
                    telemetry.record(
                        "runner_storage_mixed_inline_declined",
                        mixed_started.elapsed(),
                        true,
                        None,
                    );
                    if cancel.is_some_and(tokio_util::sync::CancellationToken::is_cancelled) {
                        pending_archives.finish_without_staging(telemetry);
                        return Err(RunnerError::Cancelled);
                    }
                    pending_archives.stage(sandbox, telemetry).await?;
                    return apply_ordinary_batches(
                        sandbox,
                        context,
                        vec![PreparedBatch::serial(PreparedStorageInput::Files(
                            prepared_files,
                        ))],
                        telemetry,
                        cancel,
                        None,
                    )
                    .await;
                }
                match partition_manifest(manifest, files) {
                    Ok(partitioned) => partitioned,
                    Err(error) => {
                        pending_archives.finish_without_staging(telemetry);
                        return Err(error);
                    }
                }
            } else {
                pending_archives.stage(sandbox, telemetry).await?;
                return apply_ordinary_batches(
                    sandbox,
                    context,
                    vec![PreparedBatch::serial(PreparedStorageInput::Files(
                        prepared_files,
                    ))],
                    telemetry,
                    cancel,
                    None,
                )
                .await;
            }
        }
        PreparedDelivery::Partitioned(partitioned) => partitioned,
    };

    apply_partitioned_with_archives(
        sandbox,
        context,
        partitioned,
        telemetry,
        BatchControl {
            cancel,
            continuation_gate,
        },
        pending_archives,
        InlineDeliveryPolicy {
            has_cleanup,
            allow_inline,
            allow_direct_inline,
            allow_multi_batch_inline,
        },
    )
    .await
}

fn record_inline_archive_telemetry(
    telemetry: &mut JobTelemetry,
    source_count: usize,
    fresh_count: usize,
) {
    for _ in 0..fresh_count {
        telemetry.record(
            "storage_cache_fresh_delivery_inlined",
            Duration::ZERO,
            true,
            None,
        );
    }
    if source_count > fresh_count {
        telemetry.record(
            "storage_cache_warm_archives_inlined",
            Duration::ZERO,
            true,
            None,
        );
    }
}

struct InlineDeliveryPolicy {
    has_cleanup: bool,
    allow_inline: bool,
    allow_direct_inline: bool,
    allow_multi_batch_inline: bool,
}

fn should_split_ordered_pair(
    policy: &InlineDeliveryPolicy,
    cancel: Option<&tokio_util::sync::CancellationToken>,
    ordinary_manifest_len: usize,
    pending_archives: &PendingGuestArchives,
    decoded_batch: &storage_files::PreparedInput<'_>,
) -> bool {
    // Large decoded tails can arrive while the Guest applies the intact
    // archive phase. Cleanup still needs the combined path preflight.
    !policy.has_cleanup
        && cancel.is_none()
        && decoded_batch.payload_len() >= ORDERED_PAIR_PIPELINE_MIN_DECODED_BYTES
        && (decoded_batch.payload_len() >= ORDERED_PAIR_PIPELINE_MIN_BYTES
            || pending_archives
                .ordered_payload_len(ordinary_manifest_len, decoded_batch)
                .is_none_or(|len| len >= ORDERED_PAIR_PIPELINE_MIN_BYTES))
}

struct StorageApplyTarget<'a> {
    sandbox: &'a dyn Sandbox,
    context: &'a ExecutionContext,
    telemetry: &'a mut JobTelemetry,
    cancel: Option<&'a tokio_util::sync::CancellationToken>,
}

async fn apply_partitioned_with_archives<'a>(
    sandbox: &dyn Sandbox,
    context: &ExecutionContext,
    partitioned: PartitionedManifest<'a>,
    telemetry: &mut JobTelemetry,
    control: BatchControl<'_>,
    pending_archives: PendingGuestArchives,
    policy: InlineDeliveryPolicy,
) -> RunnerResult<()> {
    let BatchControl {
        cancel,
        continuation_gate,
    } = control;
    let PartitionedManifest { ordinary, decoded } = partitioned;
    let Some(ordinary) = ordinary else {
        pending_archives.stage(sandbox, telemetry).await?;
        let inputs = decoded
            .into_iter()
            .map(|batch| PreparedBatch::serial(PreparedStorageInput::Files(batch)))
            .collect();
        return apply_ordinary_batches(
            sandbox,
            context,
            inputs,
            telemetry,
            cancel,
            continuation_gate,
        )
        .await;
    };
    let ordinary_json = match manifest_json(&ordinary) {
        Ok(json) => json,
        Err(error) => {
            pending_archives.finish_without_staging(telemetry);
            return Err(error);
        }
    };
    let sources_ready = ordinary_sources_ready(&ordinary);

    if policy.allow_inline {
        // 1. Try a single-RPC ordered pair for ready archives and decoded files.
        if policy.allow_direct_inline
            && sources_ready
            && let [decoded_batch] = decoded.as_slice()
            && !should_split_ordered_pair(
                &policy,
                cancel,
                ordinary_json.len(),
                &pending_archives,
                decoded_batch,
            )
        {
            let encode_started = Instant::now();
            if let Some(vectored) =
                pending_archives.inline_ordered_input(&ordinary_json, decoded_batch)
            {
                let encoding_duration = encode_started.elapsed();
                let batch_started = Instant::now();
                let input = binary_storage_input(vectored);
                let result = apply_storage_batch(
                    sandbox,
                    context,
                    input,
                    telemetry,
                    (0, 1),
                    batch_started,
                    policy.has_cleanup,
                )
                .await;
                if matches!(result, Ok(StorageApplyOutcome::StageArchives)) {
                    return stage_and_replay_partitioned(
                        StorageApplyTarget {
                            sandbox,
                            context,
                            telemetry,
                            cancel,
                        },
                        pending_archives,
                        ordinary_json,
                        decoded,
                        batch_started,
                        continuation_gate,
                    )
                    .await;
                }
                let source_count = pending_archives.source_count();
                let fresh_count = pending_archives.fresh_source_count();
                pending_archives.finish_without_staging(telemetry);
                if result.is_ok() {
                    telemetry.record(
                        "runner_storage_manifest_ordered_pair",
                        encoding_duration,
                        true,
                        None,
                    );
                    record_inline_archive_telemetry(telemetry, source_count, fresh_count);
                }
                record_storage_batch_count(telemetry, 1);
                return result.map(|_| ());
            }
        }

        // 2. Try single-batch archive head + remaining decoded batches.
        if let Some(vectored) = pending_archives.inline_input(&ordinary_json) {
            let total_batches = 1 + decoded.len();
            if !policy.has_cleanup
                && !decoded.is_empty()
                && ((policy.allow_direct_inline && cancel.is_none()) || continuation_gate.is_some())
            {
                let (result, succeeded_batches) = {
                    let mut target = StorageApplyTarget {
                        sandbox,
                        context,
                        telemetry,
                        cancel,
                    };
                    let allow_first_decoded_concurrent =
                        !policy.has_cleanup && ordinary.archive_readiness.is_none();
                    let mut batches = Vec::with_capacity(total_batches);
                    batches.push(PlannedBatch {
                        input: binary_storage_input(vectored),
                        ordered_pair_encoding: None,
                        allow_concurrent_with_predecessor: false,
                    });
                    batches.extend(decoded.into_iter().enumerate().map(|(idx, decoded_batch)| {
                        PlannedBatch {
                            input: binary_storage_input(decoded_batch.into_vectored()),
                            ordered_pair_encoding: None,
                            allow_concurrent_with_predecessor: idx == 0
                                && allow_first_decoded_concurrent,
                        }
                    }));
                    apply_batch_sequence_with_gate(
                        &mut target,
                        batches,
                        (0, total_batches),
                        continuation_gate,
                    )
                    .await
                };
                let source_count = pending_archives.source_count();
                let fresh_count = pending_archives.fresh_source_count();
                pending_archives.finish_without_staging(telemetry);
                if succeeded_batches >= 1 {
                    record_inline_archive_telemetry(telemetry, source_count, fresh_count);
                }
                record_storage_batch_count(telemetry, total_batches);
                return result;
            }
            let batch_started = Instant::now();
            let input = binary_storage_input(vectored);
            let result = apply_storage_batch(
                sandbox,
                context,
                input,
                telemetry,
                (0, total_batches),
                batch_started,
                policy.has_cleanup,
            )
            .await;
            if matches!(result, Ok(StorageApplyOutcome::StageArchives)) {
                return stage_and_replay_partitioned(
                    StorageApplyTarget {
                        sandbox,
                        context,
                        telemetry,
                        cancel,
                    },
                    pending_archives,
                    ordinary_json,
                    decoded,
                    batch_started,
                    continuation_gate,
                )
                .await;
            }
            let source_count = pending_archives.source_count();
            let fresh_count = pending_archives.fresh_source_count();
            pending_archives.finish_without_staging(telemetry);
            if result.is_ok() {
                record_inline_archive_telemetry(telemetry, source_count, fresh_count);
            }
            record_storage_batch_count(telemetry, total_batches);
            result?;
            let tail_gate = match continuation_gate {
                Some(gate) if !decoded.is_empty() && gate.batch_index <= 1 => {
                    await_population_ready(gate.ready).await?;
                    if cancel.is_some_and(tokio_util::sync::CancellationToken::is_cancelled) {
                        return Err(RunnerError::Cancelled);
                    }
                    None
                }
                Some(gate) if !decoded.is_empty() => Some(StorageManifestPipelineGate {
                    batch_index: gate.batch_index - 1,
                    ready: gate.ready,
                }),
                _ => None,
            };
            let mut target = StorageApplyTarget {
                sandbox,
                context,
                telemetry,
                cancel,
            };
            if decoded.len() >= 2 && cancel.is_none() {
                let batches = decoded
                    .into_iter()
                    .map(|decoded_batch| PlannedBatch {
                        input: binary_storage_input(decoded_batch.into_vectored()),
                        ordered_pair_encoding: None,
                        allow_concurrent_with_predecessor: false,
                    })
                    .collect();
                return apply_batch_sequence_with_gate(
                    &mut target,
                    batches,
                    (1, total_batches),
                    tail_gate,
                )
                .await
                .0;
            }
            return apply_prepared_batches(
                target,
                decoded.into_iter().map(PreparedStorageInput::Files),
                (1, total_batches),
                tail_gate,
            )
            .await;
        }

        // 3. Try multi-batch inline archive delivery (<= 15 MiB per batch) when
        // warm archives exceed one 15 MiB frame.
        if policy.allow_multi_batch_inline {
            let planned = match plan_multi_batch_archives(&ordinary, &pending_archives) {
                Ok(planned) => planned,
                Err(error) => {
                    pending_archives.finish_without_staging(telemetry);
                    return Err(error);
                }
            };
            if let Some(archive_batches) = planned {
                return apply_multi_batch_archives(
                    StorageApplyTarget {
                        sandbox,
                        context,
                        telemetry,
                        cancel,
                    },
                    archive_batches,
                    ordinary_json,
                    decoded,
                    pending_archives,
                    policy.has_cleanup,
                )
                .await;
            }
        }
    }

    pending_archives.stage(sandbox, telemetry).await?;
    let allow_first_decoded_concurrent =
        !policy.has_cleanup && ordinary.archive_readiness.is_none();
    let inputs =
        ordinary_and_decoded_inputs(ordinary_json, decoded, allow_first_decoded_concurrent);
    apply_ordinary_batches(
        sandbox,
        context,
        inputs,
        telemetry,
        cancel,
        continuation_gate,
    )
    .await
}

async fn stage_and_replay_partitioned<'a>(
    target: StorageApplyTarget<'_>,
    pending_archives: PendingGuestArchives,
    ordinary_json: Vec<u8>,
    decoded: Vec<storage_files::PreparedInput<'a>>,
    declined_started: Instant,
    continuation_gate: Option<StorageManifestPipelineGate>,
) -> RunnerResult<()> {
    target.telemetry.record(
        "runner_storage_mixed_inline_declined",
        declined_started.elapsed(),
        true,
        None,
    );
    if target
        .cancel
        .is_some_and(tokio_util::sync::CancellationToken::is_cancelled)
    {
        pending_archives.finish_without_staging(target.telemetry);
        return Err(RunnerError::Cancelled);
    }
    pending_archives
        .stage(target.sandbox, target.telemetry)
        .await?;
    // Inline decline only occurs when cleanup paths are present on the ordinary batch.
    let inputs = ordinary_and_decoded_inputs(ordinary_json, decoded, false);
    apply_ordinary_batches(
        target.sandbox,
        target.context,
        inputs,
        target.telemetry,
        target.cancel,
        continuation_gate,
    )
    .await
}

async fn apply_multi_batch_archives<'a>(
    mut target: StorageApplyTarget<'_>,
    archive_batches: Vec<PlannedArchiveBatch>,
    ordinary_json: Vec<u8>,
    mut decoded: Vec<storage_files::PreparedInput<'a>>,
    pending_archives: PendingGuestArchives,
    has_cleanup: bool,
) -> RunnerResult<()> {
    let fold_last_ordered = archive_batches.len() >= 2
        && match (decoded.as_slice(), archive_batches.last()) {
            ([sole_decoded], Some(last)) => {
                let paths = last.source_path_refs();
                last.sources_ready
                    && pending_archives.fits_ordered_input_for_sources(
                        last.manifest_json.len(),
                        &paths,
                        sole_decoded,
                    )
            }
            _ => false,
        };
    let total_batches = archive_batches.len() + decoded.len() - usize::from(fold_last_ordered);
    let mut archive_iter = archive_batches.into_iter();
    let start_index = if has_cleanup {
        let Some(first_vectored) = archive_iter.next().and_then(|first_batch| {
            let first_paths = first_batch.source_path_refs();
            pending_archives.inline_input_for_sources(&first_batch.manifest_json, &first_paths)
        }) else {
            pending_archives.finish_without_staging(target.telemetry);
            return Err(RunnerError::Internal(
                "planned archive batch exceeded binary limit".into(),
            ));
        };

        let batch_started = Instant::now();
        let first_input = binary_storage_input(first_vectored);
        let first_result = apply_storage_batch(
            target.sandbox,
            target.context,
            first_input,
            target.telemetry,
            (0, total_batches),
            batch_started,
            true,
        )
        .await;
        if matches!(first_result, Ok(StorageApplyOutcome::StageArchives)) {
            return stage_and_replay_partitioned(
                target,
                pending_archives,
                ordinary_json,
                decoded,
                batch_started,
                None,
            )
            .await;
        }
        if let Err(error) = first_result {
            pending_archives.finish_without_staging(target.telemetry);
            record_storage_batch_count(target.telemetry, total_batches);
            return Err(error);
        }
        record_storage_batch_count(target.telemetry, total_batches);
        1
    } else {
        0
    };

    let remaining_archive_count = archive_iter.len();
    let build_and_apply: RunnerResult<(RunnerResult<()>, usize)> = {
        let mut planned_batches = Vec::with_capacity(remaining_archive_count + decoded.len());
        let mut build_error: Option<RunnerError> = None;
        let mut last_archive_allows_concurrent = false;
        for (offset, batch) in archive_iter.enumerate() {
            let is_last_archive = offset + 1 == remaining_archive_count;
            let batch_allows_concurrent = batch.allow_concurrent_followup;
            let paths = batch.source_path_refs();
            let built = if is_last_archive && fold_last_ordered {
                decoded
                    .pop()
                    .ok_or_else(|| {
                        RunnerError::Internal(
                            "ordered decoded batch missing during multi-batch apply".into(),
                        )
                    })
                    .and_then(|decoded_batch| {
                        let encode_started = Instant::now();
                        pending_archives
                            .inline_ordered_input_for_sources(
                                &batch.manifest_json,
                                &paths,
                                &decoded_batch,
                            )
                            .map(|vectored| PlannedBatch {
                                input: binary_storage_input(vectored),
                                ordered_pair_encoding: Some(encode_started.elapsed()),
                                allow_concurrent_with_predecessor: false,
                            })
                            .ok_or_else(|| {
                                RunnerError::Internal(
                                    "planned ordered archive batch exceeded binary limit".into(),
                                )
                            })
                    })
            } else {
                pending_archives
                    .inline_input_for_sources(&batch.manifest_json, &paths)
                    .map(|vectored| PlannedBatch {
                        input: binary_storage_input(vectored),
                        ordered_pair_encoding: None,
                        allow_concurrent_with_predecessor: false,
                    })
                    .ok_or_else(|| {
                        RunnerError::Internal("planned archive batch exceeded binary limit".into())
                    })
            };
            match built {
                Ok(planned) => {
                    if is_last_archive {
                        last_archive_allows_concurrent = batch_allows_concurrent;
                    }
                    planned_batches.push(planned);
                }
                Err(error) => {
                    build_error = Some(error);
                    break;
                }
            }
        }
        if let Some(error) = build_error {
            Err(error)
        } else {
            if !has_cleanup {
                record_storage_batch_count(target.telemetry, total_batches);
            }
            let allow_first_decoded_concurrent =
                !fold_last_ordered && remaining_archive_count > 0 && last_archive_allows_concurrent;
            planned_batches.extend(decoded.into_iter().enumerate().map(|(idx, decoded_batch)| {
                PlannedBatch {
                    input: binary_storage_input(decoded_batch.into_vectored()),
                    ordered_pair_encoding: None,
                    allow_concurrent_with_predecessor: idx == 0 && allow_first_decoded_concurrent,
                }
            }));
            Ok(
                apply_batch_sequence(&mut target, planned_batches, (start_index, total_batches))
                    .await,
            )
        }
    };

    let source_count = pending_archives.source_count();
    pending_archives.finish_without_staging(target.telemetry);
    let (apply_result, succeeded_batches) = build_and_apply?;
    if succeeded_batches >= remaining_archive_count {
        record_inline_archive_telemetry(target.telemetry, source_count, 0);
    }
    apply_result
}

struct PlannedBatch<'a> {
    input: StorageInput<'a>,
    ordered_pair_encoding: Option<Duration>,
    allow_concurrent_with_predecessor: bool,
}

async fn apply_batch_sequence<'a>(
    target: &mut StorageApplyTarget<'_>,
    batches: Vec<PlannedBatch<'a>>,
    range: (usize, usize),
) -> (RunnerResult<()>, usize) {
    apply_batch_sequence_with_gate(target, batches, range, None).await
}

async fn apply_batch_sequence_with_gate<'a>(
    target: &mut StorageApplyTarget<'_>,
    batches: Vec<PlannedBatch<'a>>,
    (start_index, total_batches): (usize, usize),
    gate: Option<StorageManifestPipelineGate>,
) -> (RunnerResult<()>, usize) {
    if batches.is_empty() {
        return (Ok(()), 0);
    }
    if target
        .cancel
        .is_some_and(tokio_util::sync::CancellationToken::is_cancelled)
    {
        return (Err(RunnerError::Cancelled), 0);
    }

    let can_pipeline = batches.len() >= 2
        && (target.cancel.is_none() || gate.is_some())
        && batches
            .iter()
            .all(|batch| batch.input.uses_dedicated_transport());

    if !can_pipeline {
        let mut gate = gate;
        let mut succeeded_batches = 0;
        for (offset, batch) in batches.into_iter().enumerate() {
            if let Some(active_gate) = gate.take_if(|active_gate| active_gate.batch_index == offset)
                && let Err(error) = await_population_ready(active_gate.ready).await
            {
                return (Err(error), succeeded_batches);
            }
            if target
                .cancel
                .is_some_and(tokio_util::sync::CancellationToken::is_cancelled)
            {
                return (Err(RunnerError::Cancelled), succeeded_batches);
            }
            let started = Instant::now();
            if let Err(error) = apply_storage_batch(
                target.sandbox,
                target.context,
                batch.input,
                target.telemetry,
                (start_index + offset, total_batches),
                started,
                false,
            )
            .await
            {
                return (Err(error), succeeded_batches);
            }
            succeeded_batches += 1;
            if let Some(encoding_duration) = batch.ordered_pair_encoding {
                target.telemetry.record(
                    "runner_storage_manifest_ordered_pair",
                    encoding_duration,
                    true,
                    None,
                );
            }
        }
        return (Ok(()), succeeded_batches);
    }

    let run_id = target.context.run_id.to_string();
    let runtime_dir = match guest_runtime_dir(target.context.run_id) {
        Ok(dir) => dir,
        Err(error) => return (Err(error), 0),
    };
    let r2_sources = r2_storage_sources(target.context.storage_manifest.as_ref());
    let Some(requests): Option<Vec<StorageManifestRequest<'_>>> = batches
        .iter()
        .map(|batch| match batch.input.transport() {
            StorageTransport::Dedicated(payload) => Some(StorageManifestRequest {
                payload,
                run_id: &run_id,
                runtime_dir: &runtime_dir,
                timeout: DEFAULT_EXEC_TIMEOUT,
                allow_concurrent_with_predecessor: batch.allow_concurrent_with_predecessor,
            }),
            StorageTransport::FallbackJson(_) => None,
        })
        .collect()
    else {
        return (
            Err(RunnerError::Internal(
                "non-dedicated storage input reached pipeline transport".into(),
            )),
            0,
        );
    };
    let mut timings = vec![StorageManifestTiming::default(); requests.len()];
    info!(
        run_id = %target.context.run_id,
        transport = "dedicated",
        batches = requests.len(),
        r2_storage_sources = %r2_sources,
        "downloading storages"
    );
    let (outcomes, continuation) = if gate.is_some() {
        let result = target
            .sandbox
            .apply_storage_manifest_gated_pipeline_with_timing(&requests, gate, &mut timings)
            .await;
        (result.outcomes, result.continuation)
    } else {
        (
            target
                .sandbox
                .apply_storage_manifest_pipeline_with_timing(&requests, &mut timings)
                .await,
            StorageManifestPipelineContinuation::Completed,
        )
    };

    let completed = outcomes.len();
    let mut succeeded_batches = 0;
    let mut first_error: Option<RunnerError> = None;
    for (offset, (outcome, (batch, timing))) in outcomes
        .into_iter()
        .zip(batches.iter().zip(timings.iter()))
        .enumerate()
    {
        let index = start_index + offset;
        let mut guest_duration_ms = None;
        let batch_result: RunnerResult<()> = match outcome.result {
            Ok(exec) => {
                guest_duration_ms = exec.guest_duration_ms;
                if helper_exec_succeeded(&exec) {
                    Ok(())
                } else {
                    Err(storage_helper_failure(
                        format_guest_storage_apply_failure(&exec),
                        &exec,
                    ))
                }
            }
            Err(error) => Err(error.into()),
        };

        if index < MAX_RECORDED_STORAGE_BATCHES
            || index + 1 == total_batches
            || batch_result.is_err()
        {
            target.telemetry.record_storage_apply_batch(
                outcome.duration,
                batch_result.is_ok(),
                guest_duration_ms,
                timing,
                StorageBatchDimensions {
                    transport_position: batch_outcome(&batch.input, index, total_batches),
                    manifest_size_bucket: manifest_size_bucket(batch.input.manifest_bytes()),
                    payload_size_bucket: batch.input.payload_size_bucket(),
                },
            );
        }

        if let Err(error) = batch_result {
            first_error = Some(error);
            break;
        }
        succeeded_batches += 1;
        if let Some(encoding_duration) = batch.ordered_pair_encoding {
            target.telemetry.record(
                "runner_storage_manifest_ordered_pair",
                encoding_duration,
                true,
                None,
            );
        }
    }

    if let Some(error) = first_error {
        return (Err(error), succeeded_batches);
    }
    match continuation {
        StorageManifestPipelineContinuation::Completed => {}
        StorageManifestPipelineContinuation::Declined => {
            return (Err(RunnerError::Cancelled), succeeded_batches);
        }
        StorageManifestPipelineContinuation::Lost => {
            return (
                Err(RunnerError::Internal(
                    "storage population completion was lost".into(),
                )),
                succeeded_batches,
            );
        }
    }
    if completed != batches.len() {
        return (
            Err(RunnerError::Internal(format!(
                "storage manifest pipeline returned {completed} outcomes for {} batches",
                batches.len()
            ))),
            succeeded_batches,
        );
    }
    (Ok(()), succeeded_batches)
}

fn binary_storage_input(input: storage_files::VectoredStorageInput<'_>) -> StorageInput<'_> {
    StorageInput::Files {
        payload_size_bucket: binary_payload_size_bucket(input.payload_len()),
        input,
    }
}

struct PreparedBatch<'a> {
    input: PreparedStorageInput<'a>,
    allow_concurrent_with_predecessor: bool,
}

impl<'a> PreparedBatch<'a> {
    fn serial(input: PreparedStorageInput<'a>) -> Self {
        Self {
            input,
            allow_concurrent_with_predecessor: false,
        }
    }
}

fn ordinary_and_decoded_inputs<'a>(
    ordinary_json: Vec<u8>,
    decoded: Vec<storage_files::PreparedInput<'a>>,
    allow_first_decoded_concurrent: bool,
) -> Vec<PreparedBatch<'a>> {
    let mut inputs = Vec::with_capacity(1 + decoded.len());
    inputs.push(PreparedBatch::serial(PreparedStorageInput::Json(
        ordinary_json,
    )));
    inputs.extend(
        decoded
            .into_iter()
            .enumerate()
            .map(|(idx, batch)| PreparedBatch {
                input: PreparedStorageInput::Files(batch),
                allow_concurrent_with_predecessor: idx == 0 && allow_first_decoded_concurrent,
            }),
    );
    inputs
}

async fn apply_ordinary_batches(
    sandbox: &dyn Sandbox,
    context: &ExecutionContext,
    inputs: Vec<PreparedBatch<'_>>,
    telemetry: &mut JobTelemetry,
    cancel: Option<&tokio_util::sync::CancellationToken>,
    continuation_gate: Option<StorageManifestPipelineGate>,
) -> RunnerResult<()> {
    let batch_count = inputs.len();
    record_storage_batch_count(telemetry, batch_count);
    let mut target = StorageApplyTarget {
        sandbox,
        context,
        telemetry,
        cancel,
    };
    if batch_count >= 2
        && (cancel.is_none() || continuation_gate.is_some())
        && inputs
            .iter()
            .all(|batch| batch.input.uses_dedicated_transport())
    {
        let batches = inputs
            .into_iter()
            .map(|prepared| PlannedBatch {
                input: prepared.input.into_input(),
                ordered_pair_encoding: None,
                allow_concurrent_with_predecessor: prepared.allow_concurrent_with_predecessor,
            })
            .collect();
        return apply_batch_sequence_with_gate(
            &mut target,
            batches,
            (0, batch_count),
            continuation_gate,
        )
        .await
        .0;
    }
    apply_prepared_batches(
        target,
        inputs.into_iter().map(|batch| batch.input),
        (0, batch_count),
        continuation_gate,
    )
    .await
}

async fn apply_prepared_batches<'a>(
    target: StorageApplyTarget<'_>,
    inputs: impl Iterator<Item = PreparedStorageInput<'a>> + Send,
    (start_index, batch_count): (usize, usize),
    mut gate: Option<StorageManifestPipelineGate>,
) -> RunnerResult<()> {
    // Only the current transport buffer is materialized across Guest IO.
    for (offset, prepared) in inputs.enumerate() {
        if let Some(active_gate) = gate.take_if(|active_gate| active_gate.batch_index == offset) {
            await_population_ready(active_gate.ready).await?;
        }
        if target
            .cancel
            .is_some_and(tokio_util::sync::CancellationToken::is_cancelled)
        {
            return Err(RunnerError::Cancelled);
        }
        let started = Instant::now();
        let input = prepared.into_input();
        apply_storage_batch(
            target.sandbox,
            target.context,
            input,
            target.telemetry,
            (start_index + offset, batch_count),
            started,
            false,
        )
        .await?;
    }
    Ok(())
}

fn record_storage_batch_count(telemetry: &mut JobTelemetry, count: usize) {
    telemetry.record_bounded_outcome(
        "runner_storage_manifest_batch_count",
        true,
        batch_count_bucket(count),
        None,
    );
}

async fn apply_storage_batch(
    sandbox: &dyn Sandbox,
    context: &ExecutionContext,
    input: StorageInput<'_>,
    telemetry: &mut JobTelemetry,
    (index, batch_count): (usize, usize),
    started: Instant,
    accept_inline_decline: bool,
) -> RunnerResult<StorageApplyOutcome> {
    let mut guest_duration_ms = None;
    let mut host_timing = StorageManifestTiming::default();
    let result = apply_storage_input(
        sandbox,
        context,
        &input,
        &mut guest_duration_ms,
        &mut host_timing,
        accept_inline_decline,
    )
    .await;
    // Keep the final or failing batch in addition to the first observed batches.
    if (index < MAX_RECORDED_STORAGE_BATCHES || index + 1 == batch_count || result.is_err())
        && !matches!(result, Ok(StorageApplyOutcome::StageArchives))
    {
        telemetry.record_storage_apply_batch(
            started.elapsed(),
            result.is_ok(),
            guest_duration_ms,
            &host_timing,
            StorageBatchDimensions {
                transport_position: batch_outcome(&input, index, batch_count),
                manifest_size_bucket: manifest_size_bucket(input.manifest_bytes()),
                payload_size_bucket: input.payload_size_bucket(),
            },
        );
    }
    // The caller may stage archives or build another batch as soon as this returns.
    drop(input);
    result
}

enum PreparedStorageInput<'a> {
    Json(Vec<u8>),
    Files(storage_files::PreparedInput<'a>),
}

impl<'a> PreparedStorageInput<'a> {
    fn uses_dedicated_transport(&self) -> bool {
        match self {
            Self::Files(_) => true,
            Self::Json(bytes) => bytes.len() <= guest_control_proto::MAX_EXEC_STDIN_BYTES,
        }
    }

    fn into_input(self) -> StorageInput<'a> {
        match self {
            Self::Json(bytes) => StorageInput::Json(bytes),
            Self::Files(input) => binary_storage_input(input.into_vectored()),
        }
    }
}

enum PreparedDelivery<'a> {
    SingleMixed {
        manifest: Manifest,
        files: storage_files::PreparedInput<'a>,
    },
    Partitioned(PartitionedManifest<'a>),
}

impl<'a> PreparedDelivery<'a> {
    fn into_ordinary_inputs(self) -> RunnerResult<Vec<PreparedBatch<'a>>> {
        match self {
            Self::SingleMixed { files, .. } => Ok(vec![PreparedBatch::serial(
                PreparedStorageInput::Files(files),
            )]),
            Self::Partitioned(PartitionedManifest { ordinary, decoded }) => {
                if let Some(ordinary) = ordinary {
                    let allow_first_decoded_concurrent =
                        ordinary.cleanup_paths.is_empty() && ordinary.archive_readiness.is_none();
                    Ok(ordinary_and_decoded_inputs(
                        manifest_json(&ordinary)?,
                        decoded,
                        allow_first_decoded_concurrent,
                    ))
                } else {
                    Ok(decoded
                        .into_iter()
                        .map(|batch| PreparedBatch::serial(PreparedStorageInput::Files(batch)))
                        .collect())
                }
            }
        }
    }
}

struct PartitionedManifest<'a> {
    ordinary: Option<Manifest>,
    decoded: Vec<storage_files::PreparedInput<'a>>,
}

struct PlannedArchiveBatch {
    manifest_json: Vec<u8>,
    source_paths: Vec<String>,
    sources_ready: bool,
    allow_concurrent_followup: bool,
}

impl PlannedArchiveBatch {
    fn source_path_refs(&self) -> Vec<&str> {
        self.source_paths.iter().map(String::as_str).collect()
    }
}

fn ordinary_sources_ready(manifest: &Manifest) -> bool {
    manifest.archive_readiness.is_none()
        && manifest
            .storages
            .iter()
            .filter(|entry| !entry.cached)
            .map(|entry| &entry.archive_url)
            .chain(
                manifest
                    .artifacts
                    .iter()
                    .filter(|entry| !entry.cached)
                    .map(|entry| &entry.archive_url),
            )
            .all(|url| url.as_deref().is_none_or(|url| url.starts_with("file://")))
}

fn plan_multi_batch_archives(
    ordinary: &Manifest,
    pending_archives: &PendingGuestArchives,
) -> RunnerResult<Option<Vec<PlannedArchiveBatch>>> {
    use guest_contracts::storage_files::{MAX_MANIFEST_BYTES, inline_archives};

    let expected_sources = pending_archives.source_count();
    if expected_sources == 0 || ordinary.archive_readiness.is_some() {
        return Ok(None);
    }

    let ordinary_mounts = ordinary
        .storages
        .iter()
        .map(|entry| entry.mount_path.as_str())
        .chain(
            ordinary
                .artifacts
                .iter()
                .map(|entry| entry.mount_path.as_str()),
        )
        .collect::<Vec<_>>();
    if !storage_files::conflicting_mounts(ordinary_mounts).is_empty() {
        return Ok(None);
    }

    struct PendingSourceGroup<'a> {
        guest_path: String,
        bytes: &'a [u8],
        storages: Vec<guest_contracts::storage_manifest::StorageEntry>,
        artifacts: Vec<guest_contracts::storage_manifest::ArtifactEntry>,
    }

    let mut base_manifest = Manifest {
        archive_readiness: None,
        storages: Vec::new(),
        artifacts: Vec::new(),
        cleanup_paths: ordinary.cleanup_paths.clone(),
    };
    let mut groups: Vec<PendingSourceGroup<'_>> = Vec::new();
    let mut group_index: HashMap<&str, usize> = HashMap::new();

    for entry in &ordinary.storages {
        if !entry.cached
            && let Some(path) = entry
                .archive_url
                .as_deref()
                .and_then(|url| url.strip_prefix("file://"))
            && let Some(bytes) = pending_archives.inline_source_bytes(path)
        {
            if let Some(group) = group_index.get(path).and_then(|&idx| groups.get_mut(idx)) {
                group.storages.push(entry.clone());
            } else {
                let idx = groups.len();
                group_index.insert(path, idx);
                groups.push(PendingSourceGroup {
                    guest_path: path.to_string(),
                    bytes,
                    storages: vec![entry.clone()],
                    artifacts: Vec::new(),
                });
            }
        } else {
            base_manifest.storages.push(entry.clone());
        }
    }
    for entry in &ordinary.artifacts {
        if !entry.cached
            && !entry.empty
            && let Some(path) = entry
                .archive_url
                .as_deref()
                .and_then(|url| url.strip_prefix("file://"))
            && let Some(bytes) = pending_archives.inline_source_bytes(path)
        {
            if let Some(group) = group_index.get(path).and_then(|&idx| groups.get_mut(idx)) {
                group.artifacts.push(entry.clone());
            } else {
                let idx = groups.len();
                group_index.insert(path, idx);
                groups.push(PendingSourceGroup {
                    guest_path: path.to_string(),
                    bytes,
                    storages: Vec::new(),
                    artifacts: vec![entry.clone()],
                });
            }
        } else {
            base_manifest.artifacts.push(entry.clone());
        }
    }

    if groups.len() != expected_sources {
        return Err(RunnerError::Internal(
            "pending inline archive source missing from ordinary manifest".into(),
        ));
    }

    let empty_bytes = manifest_json_size(&empty_storage_manifest())?;
    let mut current_manifest = base_manifest;
    let mut current_manifest_bytes = manifest_json_size(&current_manifest)?;
    if current_manifest_bytes > MAX_MANIFEST_BYTES {
        return Ok(None);
    }
    let mut current_sources: Vec<(String, &[u8])> = Vec::new();
    let mut batches = Vec::new();

    let finalize_batch = |manifest: Manifest,
                          sources: Vec<(String, &[u8])>|
     -> RunnerResult<Option<PlannedArchiveBatch>> {
        if sources.is_empty() {
            return Ok(None);
        }
        let json = manifest_json(&manifest)?;
        if json.len() > MAX_MANIFEST_BYTES {
            return Ok(None);
        }
        let sources_ready = ordinary_sources_ready(&manifest);
        let allow_concurrent_followup =
            manifest.cleanup_paths.is_empty() && manifest.archive_readiness.is_none();
        let source_paths = sources.into_iter().map(|(path, _)| path).collect();
        Ok(Some(PlannedArchiveBatch {
            manifest_json: json,
            source_paths,
            sources_ready,
            allow_concurrent_followup,
        }))
    };

    for mut group in groups {
        let group_manifest = Manifest {
            archive_readiness: None,
            storages: group.storages.clone(),
            artifacts: group.artifacts.clone(),
            cleanup_paths: Vec::new(),
        };
        let group_entry_bytes = manifest_json_size(&group_manifest)? - empty_bytes;
        let comma = usize::from(manifest_entry_count(&current_manifest) > 0);
        let manifest_fits =
            current_manifest_bytes + comma + group_entry_bytes <= MAX_MANIFEST_BYTES;
        let candidate_sources = current_sources
            .iter()
            .map(|(path, bytes)| (path.as_str(), *bytes))
            .chain(std::iter::once((group.guest_path.as_str(), group.bytes)))
            .collect::<Vec<_>>();
        let payload_fits =
            inline_archives::encoded_payload_len(candidate_sources.into_iter()).is_some();

        if !manifest_fits || !payload_fits {
            let Some(planned) = finalize_batch(
                std::mem::replace(&mut current_manifest, empty_storage_manifest()),
                std::mem::take(&mut current_sources),
            )?
            else {
                return Ok(None);
            };
            batches.push(planned);
            current_manifest_bytes = empty_bytes;

            let fits_fresh = empty_bytes + group_entry_bytes <= MAX_MANIFEST_BYTES
                && inline_archives::encoded_payload_len(
                    [(group.guest_path.as_str(), group.bytes)].into_iter(),
                )
                .is_some();
            if !fits_fresh {
                return Ok(None);
            }
        }

        current_manifest_bytes +=
            usize::from(manifest_entry_count(&current_manifest) > 0) + group_entry_bytes;
        current_manifest.storages.append(&mut group.storages);
        current_manifest.artifacts.append(&mut group.artifacts);
        current_sources.push((group.guest_path, group.bytes));
    }

    let Some(last) = finalize_batch(current_manifest, current_sources)? else {
        return Ok(None);
    };
    batches.push(last);
    Ok((batches.len() >= 2).then_some(batches))
}

enum StorageInput<'a> {
    Json(Vec<u8>),
    Files {
        input: storage_files::VectoredStorageInput<'a>,
        payload_size_bucket: &'static str,
    },
}

impl StorageInput<'_> {
    fn payload_size_bucket(&self) -> &'static str {
        match self {
            Self::Json(_) => "none",
            Self::Files {
                payload_size_bucket,
                ..
            } => payload_size_bucket,
        }
    }

    fn manifest_bytes(&self) -> usize {
        match self {
            Self::Json(bytes) => bytes.len(),
            Self::Files { input, .. } => input.manifest_len(),
        }
    }

    fn transport(&self) -> StorageTransport<'_> {
        match self {
            Self::Files { input, .. } => {
                StorageTransport::Dedicated(StorageManifestPayload::Binary(input))
            }
            Self::Json(bytes) if bytes.len() <= guest_control_proto::MAX_EXEC_STDIN_BYTES => {
                StorageTransport::Dedicated(StorageManifestPayload::Json(bytes))
            }
            Self::Json(bytes) => StorageTransport::FallbackJson(bytes),
        }
    }

    fn uses_dedicated_transport(&self) -> bool {
        matches!(self.transport(), StorageTransport::Dedicated(_))
    }
}

fn binary_payload_size_bucket(bytes: usize) -> &'static str {
    if bytes <= 4 * 1024 {
        "up_to_4_kib"
    } else if bytes <= 16 * 1024 {
        "4_to_16_kib"
    } else if bytes <= 64 * 1024 {
        "16_to_64_kib"
    } else if bytes <= 256 * 1024 {
        "64_to_256_kib"
    } else if bytes <= 1024 * 1024 {
        "256_kib_to_1_mib"
    } else if bytes <= 4 * 1024 * 1024 {
        "1_to_4_mib"
    } else {
        // The constructor has already enforced MAX_PAYLOAD_BYTES.
        "4_to_15_mib"
    }
}

fn batch_count_bucket(count: usize) -> &'static str {
    match count {
        0 => "zero",
        1 => "one",
        2 => "two",
        3 => "three",
        4..=8 => "four_to_eight",
        9..=16 => "nine_to_sixteen",
        _ => "seventeen_plus",
    }
}

fn manifest_size_bucket(bytes: usize) -> &'static str {
    match bytes {
        0..=4_096 => "at_most_4_kib",
        4_097..=16_384 => "4_to_16_kib",
        16_385..=32_768 => "16_to_32_kib",
        32_769..=65_536 => "32_to_64_kib",
        _ => "over_64_kib",
    }
}

fn batch_outcome(input: &StorageInput<'_>, index: usize, count: usize) -> &'static str {
    let position = if count == 1 {
        BatchPosition::Only
    } else if index == 0 {
        BatchPosition::First
    } else if index + 1 == count {
        BatchPosition::Last
    } else {
        BatchPosition::Middle
    };
    match (input.uses_dedicated_transport(), position) {
        (true, BatchPosition::Only) => "dedicated_only",
        (true, BatchPosition::First) => "dedicated_first",
        (true, BatchPosition::Middle) => "dedicated_middle",
        (true, BatchPosition::Last) => "dedicated_last",
        (false, BatchPosition::Only) => "fallback_only",
        (false, BatchPosition::First) => "fallback_first",
        (false, BatchPosition::Middle) => "fallback_middle",
        (false, BatchPosition::Last) => "fallback_last",
    }
}

enum BatchPosition {
    Only,
    First,
    Middle,
    Last,
}

fn manifest_json(manifest: &Manifest) -> RunnerResult<Vec<u8>> {
    serde_json::to_vec(manifest).map_err(|e| RunnerError::Internal(format!("manifest json: {e}")))
}

#[derive(Default)]
struct ManifestSize(usize);

impl Write for ManifestSize {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        self.0 = self
            .0
            .checked_add(bytes.len())
            .ok_or_else(|| io::Error::other("manifest JSON size overflow"))?;
        Ok(bytes.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

// Probe exact canonical bytes without retaining output that would be discarded
// when decoded input must split. Actual transport serialization remains below.
fn manifest_json_size(manifest: &Manifest) -> RunnerResult<usize> {
    let mut size = ManifestSize::default();
    serde_json::to_writer(&mut size, manifest)
        .map_err(|e| RunnerError::Internal(format!("manifest json: {e}")))?;
    Ok(size.0)
}

#[cfg(test)]
fn files_input<'a>(
    json: Vec<u8>,
    groups: Vec<(&'a str, &'a [StorageFile])>,
) -> RunnerResult<PreparedStorageInput<'a>> {
    storage_files::PreparedInput::new(json, groups)
        .map(PreparedStorageInput::Files)
        .map_err(|e| RunnerError::Internal(format!("storage files input: {e}")))
}

fn empty_storage_manifest() -> Manifest {
    Manifest {
        archive_readiness: None,
        storages: Vec::new(),
        artifacts: Vec::new(),
        cleanup_paths: Vec::new(),
    }
}

fn prepare_delivery<'a>(
    manifest: Manifest,
    files: &'a [(String, Arc<CachedFiles>)],
) -> RunnerResult<PreparedDelivery<'a>> {
    if files.is_empty() {
        return Ok(PreparedDelivery::Partitioned(PartitionedManifest {
            ordinary: Some(manifest),
            decoded: Vec::new(),
        }));
    }
    let groups = files
        .iter()
        .map(|(mount, files)| (mount.as_str(), files.files.as_slice()))
        .collect::<Vec<_>>();
    storage_files::validate_bindings(&manifest, groups.iter().map(|(mount, _)| *mount))
        .map_err(|e| RunnerError::Internal(format!("storage files bindings: {e}")))?;
    if manifest_json_size(&manifest)? <= storage_files::MAX_MANIFEST_BYTES {
        let prepared = storage_files::PreparedInput::new(manifest_json(&manifest)?, groups)
            .map_err(|e| RunnerError::Internal(format!("storage files input: {e}")))?;
        return Ok(PreparedDelivery::SingleMixed {
            manifest,
            files: prepared,
        });
    }
    Ok(PreparedDelivery::Partitioned(partition_manifest(
        manifest, files,
    )?))
}

fn partition_manifest<'a>(
    mut manifest: Manifest,
    files: &'a [(String, Arc<CachedFiles>)],
) -> RunnerResult<PartitionedManifest<'a>> {
    if files.is_empty() {
        return Ok(PartitionedManifest {
            ordinary: Some(manifest),
            decoded: Vec::new(),
        });
    }
    let groups = files
        .iter()
        .map(|(mount, files)| (mount.as_str(), files.files.as_slice()))
        .collect::<Vec<_>>();
    // A split request alone cannot see conflicts with entries in another batch.
    // Validate the aggregate selected-file and mount budget without copying the
    // complete payload. Each emitted batch is prepared and checked below.
    storage_files::encoded_payload_len(&groups)
        .map_err(|e| RunnerError::Internal(format!("storage files payload: {e}")))?;
    let files_by_mount = groups.into_iter().collect::<HashMap<_, _>>();
    let (decoded_storages, ordinary_storages) = std::mem::take(&mut manifest.storages)
        .into_iter()
        .partition(|entry| files_by_mount.contains_key(entry.mount_path.as_str()));
    let (decoded_artifacts, ordinary_artifacts) = std::mem::take(&mut manifest.artifacts)
        .into_iter()
        .partition(|entry| files_by_mount.contains_key(entry.mount_path.as_str()));
    manifest.storages = ordinary_storages;
    manifest.artifacts = ordinary_artifacts;
    // All cleanup, reused paths and unselected mounts stay
    // together and run before any decoded writes. Subsequent batches never
    // repeat cleanup.
    let ordinary = (!manifest.storages.is_empty()
        || !manifest.artifacts.is_empty()
        || !manifest.cleanup_paths.is_empty())
    .then_some(manifest);
    let mut decoded_entries: Vec<DecodedManifestEntry> = decoded_storages
        .into_iter()
        .map(DecodedManifestEntry::Storage)
        .chain(
            decoded_artifacts
                .into_iter()
                .map(DecodedManifestEntry::Artifact),
        )
        .collect();
    if decoded_entries.is_empty() {
        return Ok(PartitionedManifest {
            ordinary,
            decoded: Vec::new(),
        });
    }

    let empty_bytes = manifest_json_size(&empty_storage_manifest())?;
    let can_compact = decoded_entries.iter().all(|entry| {
        entry
            .archive_url()
            .is_some_and(|url| url.len() >= storage_files::PACKED_BATCH_START_URL.len())
    });

    // Check whether all decoded entries already fit in one uncompacted batch using
    // streaming byte counting (never allocating a contiguous sizing buffer).
    let mut uncompacted_bytes = empty_bytes;
    let mut fits_single_uncompacted = true;
    for (idx, entry) in decoded_entries.iter_mut().enumerate() {
        let entry_bytes = measure_decoded_entry(entry, empty_bytes)?;
        let comma_bytes = usize::from(idx > 0);
        uncompacted_bytes = uncompacted_bytes.saturating_add(comma_bytes + entry_bytes);
        if uncompacted_bytes > storage_files::MAX_MANIFEST_BYTES {
            fits_single_uncompacted = false;
            break;
        }
    }

    let mut decoded = Vec::new();
    if fits_single_uncompacted {
        let mut batch = empty_storage_manifest();
        for entry in decoded_entries {
            entry.push_into(&mut batch);
        }
        decoded.push(prepare_decoded_batch(&batch, &files_by_mount)?);
        return Ok(PartitionedManifest { ordinary, decoded });
    }

    if can_compact {
        // Compact decoded archive URLs BEFORE MAX_MANIFEST_BYTES splitting so
        // mounts with oversized presigned URLs pack into a single parallel sub-batch
        // (`PACKED_BATCH_START_URL`, then `PACKED_BATCH_FILE_URL`...) instead of
        // splitting into serial sub-batches.
        let mut batch = empty_storage_manifest();
        let mut batch_bytes = empty_bytes;
        for mut entry in decoded_entries {
            if manifest_entry_count(&batch) == 0 {
                entry.set_archive_url(storage_files::PACKED_BATCH_START_URL);
                let entry_bytes = measure_decoded_entry(&mut entry, empty_bytes)?;
                if empty_bytes + entry_bytes > storage_files::MAX_MANIFEST_BYTES {
                    return Err(RunnerError::Internal(
                        "decoded manifest entry exceeds manifest limit".into(),
                    ));
                }
                batch_bytes = empty_bytes + entry_bytes;
                entry.push_into(&mut batch);
            } else {
                entry.set_archive_url(storage_files::PACKED_BATCH_FILE_URL);
                let file_entry_bytes = measure_decoded_entry(&mut entry, empty_bytes)?;
                if batch_bytes + 1 + file_entry_bytes <= storage_files::MAX_MANIFEST_BYTES {
                    batch_bytes += 1 + file_entry_bytes;
                    entry.push_into(&mut batch);
                } else {
                    decoded.push(prepare_decoded_batch(&batch, &files_by_mount)?);
                    batch = empty_storage_manifest();
                    entry.set_archive_url(storage_files::PACKED_BATCH_START_URL);
                    let start_entry_bytes = measure_decoded_entry(&mut entry, empty_bytes)?;
                    if empty_bytes + start_entry_bytes > storage_files::MAX_MANIFEST_BYTES {
                        return Err(RunnerError::Internal(
                            "decoded manifest entry exceeds manifest limit".into(),
                        ));
                    }
                    batch_bytes = empty_bytes + start_entry_bytes;
                    entry.push_into(&mut batch);
                }
            }
        }
        if manifest_entry_count(&batch) > 0 {
            decoded.push(prepare_decoded_batch(&batch, &files_by_mount)?);
        }
        return Ok(PartitionedManifest { ordinary, decoded });
    }

    let mut batch = empty_storage_manifest();
    let mut batch_bytes = empty_bytes;
    for mut entry in decoded_entries {
        let entry_bytes = measure_decoded_entry(&mut entry, empty_bytes)?;
        if empty_bytes + entry_bytes > storage_files::MAX_MANIFEST_BYTES {
            return Err(RunnerError::Internal(
                "decoded manifest entry exceeds manifest limit".into(),
            ));
        }
        // Exact canonical array accounting, including escaped field contents.
        // The codec revalidates each final serialized batch against the cap.
        let comma_bytes = usize::from(manifest_entry_count(&batch) > 0);
        if batch_bytes + comma_bytes + entry_bytes > storage_files::MAX_MANIFEST_BYTES {
            decoded.push(prepare_decoded_batch(&batch, &files_by_mount)?);
            batch = empty_storage_manifest();
            batch_bytes = empty_bytes;
        }
        batch_bytes += usize::from(manifest_entry_count(&batch) > 0) + entry_bytes;
        entry.push_into(&mut batch);
    }
    if manifest_entry_count(&batch) > 0 {
        decoded.push(prepare_decoded_batch(&batch, &files_by_mount)?);
    }
    Ok(PartitionedManifest { ordinary, decoded })
}

enum DecodedManifestEntry {
    Storage(guest_contracts::storage_manifest::StorageEntry),
    Artifact(guest_contracts::storage_manifest::ArtifactEntry),
}

impl DecodedManifestEntry {
    fn archive_url(&self) -> Option<&str> {
        match self {
            Self::Storage(entry) => entry.archive_url.as_deref(),
            Self::Artifact(entry) => entry.archive_url.as_deref(),
        }
    }

    fn set_archive_url(&mut self, url: &str) {
        match self {
            Self::Storage(entry) => entry.archive_url = Some(url.to_owned()),
            Self::Artifact(entry) => entry.archive_url = Some(url.to_owned()),
        }
    }

    fn push_into(self, manifest: &mut Manifest) {
        match self {
            Self::Storage(entry) => manifest.storages.push(entry),
            Self::Artifact(entry) => manifest.artifacts.push(entry),
        }
    }
}

fn measure_decoded_entry(
    entry: &mut DecodedManifestEntry,
    empty_bytes: usize,
) -> RunnerResult<usize> {
    let mut single = empty_storage_manifest();
    let result = match entry {
        DecodedManifestEntry::Storage(storage) => {
            single.storages.push(std::mem::replace(
                storage,
                guest_contracts::storage_manifest::StorageEntry {
                    template_guidance: None,
                    mount_path: String::new(),
                    archive_url: None,
                    cached: false,
                    vas_storage_name: None,
                    vas_version_id: None,
                },
            ));
            let size = manifest_json_size(&single);
            if let Some(restored) = single.storages.pop() {
                *storage = restored;
            }
            size
        }
        DecodedManifestEntry::Artifact(artifact) => {
            single.artifacts.push(std::mem::replace(
                artifact,
                guest_contracts::storage_manifest::ArtifactEntry {
                    mount_path: String::new(),
                    archive_url: None,
                    empty: false,
                    cached: false,
                    vas_storage_name: None,
                    vas_storage_id: None,
                    vas_version_id: None,
                    missing_root_policy: None,
                },
            ));
            let size = manifest_json_size(&single);
            if let Some(restored) = single.artifacts.pop() {
                *artifact = restored;
            }
            size
        }
    };
    Ok(result? - empty_bytes)
}

fn manifest_entry_count(manifest: &Manifest) -> usize {
    manifest.storages.len() + manifest.artifacts.len()
}

fn prepare_decoded_batch<'a>(
    manifest: &Manifest,
    files: &HashMap<&'a str, &'a [StorageFile]>,
) -> RunnerResult<storage_files::PreparedInput<'a>> {
    let groups = manifest
        .storages
        .iter()
        .map(|entry| entry.mount_path.as_str())
        .chain(
            manifest
                .artifacts
                .iter()
                .map(|entry| entry.mount_path.as_str()),
        )
        .map(|entry| {
            files
                .get_key_value(entry)
                .map(|(mount, files)| (*mount, *files))
                .ok_or_else(|| RunnerError::Internal("decoded files absent".into()))
        })
        .collect::<RunnerResult<Vec<_>>>()?;
    storage_files::PreparedInput::new(manifest_json(manifest)?, groups)
        .map_err(|e| RunnerError::Internal(format!("storage files input: {e}")))
}

enum StorageApplyOutcome {
    Applied,
    StageArchives,
}

enum StorageTransport<'a> {
    Dedicated(StorageManifestPayload<'a>),
    FallbackJson(&'a [u8]),
}

async fn apply_storage_input(
    sandbox: &dyn Sandbox,
    context: &ExecutionContext,
    input: &StorageInput<'_>,
    guest_duration_ms: &mut Option<u32>,
    host_timing: &mut StorageManifestTiming,
    accept_inline_decline: bool,
) -> RunnerResult<StorageApplyOutcome> {
    let run_id = context.run_id.to_string();
    let runtime_dir = guest_runtime_dir(context.run_id)?;
    let transport_input = input.transport();
    let use_dedicated = matches!(transport_input, StorageTransport::Dedicated(_));
    let transport = if use_dedicated {
        "dedicated"
    } else {
        "fallback"
    };

    info!(
        run_id = %context.run_id,
        transport,
        r2_storage_sources = %r2_storage_sources(context.storage_manifest.as_ref()),
        "downloading storages"
    );
    // Stale-file removal must succeed before this attempt can write a manifest.
    if !use_dedicated {
        remove_fallback_storage_manifest(sandbox).await?;
    }
    let result: RunnerResult<StorageApplyOutcome> = async {
        let result = match transport_input {
            StorageTransport::Dedicated(payload) => {
                sandbox
                    .apply_storage_manifest_with_timing(
                        &StorageManifestRequest {
                            payload,
                            run_id: &run_id,
                            runtime_dir: &runtime_dir,
                            timeout: DEFAULT_EXEC_TIMEOUT,
                            allow_concurrent_with_predecessor: false,
                        },
                        host_timing,
                    )
                    .await?
            }
            StorageTransport::FallbackJson(manifest_json) => {
                sandbox
                    .write_file(STORAGE_MANIFEST_PATH, manifest_json)
                    .await?;
                let download_cmd = guest_storage_apply_command();
                let download_env = guest_storage_apply_env(&run_id, &runtime_dir);
                sandbox
                    .exec_with_diagnostic_label(
                        &ExecRequest {
                            cmd: &download_cmd,
                            timeout: DEFAULT_EXEC_TIMEOUT,
                            env: &download_env,
                            sudo: false,
                            expected_exit_codes: &[],
                            stdin_bytes: None,
                            output_limits: EXEC_OUTPUT_LIMIT_1_MIB,
                        },
                        "storage-download",
                    )
                    .await?
            }
        };

        *guest_duration_ms = result.guest_duration_ms;

        if accept_inline_decline
            && matches!(
                result.termination,
                sandbox::ExecTermination::Exited {
                    exit_code: storage_files::inline_archives::STAGING_REQUIRED_EXIT_CODE
                }
            )
        {
            return Ok(StorageApplyOutcome::StageArchives);
        }

        if !helper_exec_succeeded(&result) {
            return Err(storage_helper_failure(
                format_guest_storage_apply_failure(&result),
                &result,
            ));
        }
        Ok(StorageApplyOutcome::Applied)
    }
    .await;
    if !use_dedicated && result.is_err() {
        cleanup_fallback_storage_manifest_after_failure(sandbox, context).await;
    }
    result
}

async fn cleanup_fallback_storage_manifest_after_failure(
    sandbox: &dyn Sandbox,
    context: &ExecutionContext,
) {
    match remove_fallback_storage_manifest(sandbox).await {
        Ok(()) => {}
        Err(error) => {
            warn!(
                run_id = %context.run_id,
                error = %error,
                "failed to remove fallback storage manifest after fallback failure"
            );
        }
    }
}

async fn remove_fallback_storage_manifest(sandbox: &dyn Sandbox) -> RunnerResult<()> {
    let cleanup_cmd = guest_storage_manifest_cleanup_command();
    let result = sandbox
        .exec_with_diagnostic_label(
            &ExecRequest {
                cmd: &cleanup_cmd,
                timeout: STORAGE_MANIFEST_CLEANUP_TIMEOUT,
                env: &[],
                sudo: false,
                expected_exit_codes: &[],
                stdin_bytes: None,
                output_limits: EXEC_OUTPUT_LIMIT_64_KIB,
            },
            "storage-manifest-cleanup",
        )
        .await?;

    if !helper_exec_succeeded(&result) {
        return Err(RunnerError::Internal(format_helper_exec_failure(
            "storage manifest cleanup",
            &result,
        )));
    }

    Ok(())
}

pub(super) fn format_guest_storage_apply_failure(result: &sandbox::ExecResult) -> String {
    format_helper_exec_failure("storage download", result)
}

#[cfg(test)]
mod tests;

#[cfg(test)]
mod r2_log_tests;
