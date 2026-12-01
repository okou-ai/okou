//! Reuse or apply the managed file supplied by a normalized Storage input.

use super::super::{
    DEFAULT_EXEC_TIMEOUT, JobTelemetry, RunnerError, RunnerResult, guest_runtime_dir,
};
use super::{format_helper_exec_failure, helper_exec_succeeded, storage_helper_failure};
use guest_contracts::agent_instructions::{
    InstructionApplication, InstructionCheck, InstructionCheckResult, InstructionOperation,
    MAX_METADATA_BYTES, instruction_paths,
};
use guest_contracts::env::CliAgentTypeSelection;
use guest_contracts::home_mount::HOME_DIR;
use guest_contracts::storage_manifest::member_memory_mount;
use runner_storage::storage_plan::{StoragePlan, build_storage_plan};
use runner_types::{storage_fingerprints::StorageFingerprints, types::ExecutionContext};
use sandbox::{AgentInstructionsRequest, ExecResult, Sandbox};
use std::{path::Path, time::Instant};

const _: () = assert!(MAX_METADATA_BYTES <= guest_control_proto::MAX_EXEC_STDIN_BYTES);

pub(in crate::executor) enum InstructionReuse {
    Apply,
    Reused {
        memory_root_present: bool,
    },
    /// Missing or replaced final files invalidate only this input's prior knowledge.
    Repair(StorageFingerprints),
}

pub(in crate::executor) struct CompletedInstructionCheck {
    pub(in crate::executor) check_memory_root: bool,
    pub(in crate::executor) result: Result<InstructionCheckResult, Box<RunnerError>>,
}

pub(in crate::executor) enum InstructionReusePlan {
    Apply,
    Repair,
    Check(InstructionCheck),
}

pub(in crate::executor) enum PreparedInstructionReuse {
    Planned(Result<InstructionReusePlan, Box<RunnerError>>),
    Checked(CompletedInstructionCheck),
}

pub(in crate::executor) fn plan_instruction_reuse(
    context: &ExecutionContext,
    previous: Option<&StorageFingerprints>,
    prepared_plan: Option<&StoragePlan>,
) -> RunnerResult<InstructionReusePlan> {
    let Some(instruction) = &context.instruction_file else {
        return Ok(InstructionReusePlan::Apply);
    };
    let entry = context
        .storage_manifest
        .as_ref()
        .and_then(|manifest| {
            manifest
                .storages
                .iter()
                .find(|entry| entry.mount_path == instruction.storage_mount)
        })
        .ok_or_else(|| RunnerError::Internal("Missing instruction Storage input".into()))?;
    let Some(previous) = previous else {
        return Ok(InstructionReusePlan::Apply);
    };
    if !previous
        .storages
        .get(&instruction.storage_mount)
        .is_some_and(|fingerprint| {
            fingerprint.matches(&entry.vas_storage_name, &entry.vas_version_id)
        })
    {
        return Ok(InstructionReusePlan::Apply);
    }
    let selection = CliAgentTypeSelection::parse(&context.cli_agent_type);
    let framework = selection.normalized_cli_agent_type();
    let target = instruction_paths(Path::new(HOME_DIR), framework)
        .ok_or_else(|| RunnerError::Internal("Unsupported instruction framework".into()))?
        .target;
    let owned_plan;
    let plan = if let Some(plan) = prepared_plan {
        plan
    } else {
        let manifest = context
            .storage_manifest
            .as_ref()
            .ok_or_else(|| RunnerError::Internal("Missing instruction Storage manifest".into()))?;
        owned_plan = build_storage_plan(manifest, Some(previous))?;
        &owned_plan
    };
    if plan.replaces_existing_file(&target, Path::new(HOME_DIR)) {
        return Ok(InstructionReusePlan::Repair);
    }
    let memory_mount = member_memory_mount(selection.framework());
    Ok(InstructionReusePlan::Check(InstructionCheck {
        framework: framework.into(),
        check_memory_root: plan.needs_only_memory_root_check(memory_mount),
    }))
}

pub(in crate::executor) async fn check_instruction_reuse(
    sandbox: &dyn Sandbox,
    context: &ExecutionContext,
    previous: Option<&StorageFingerprints>,
    prepared_plan: Option<&StoragePlan>,
    prepared_reuse: Option<PreparedInstructionReuse>,
    telemetry: &mut JobTelemetry,
) -> RunnerResult<InstructionReuse> {
    // The fused check belongs to this attempt and used its accepted Storage plan.
    let (checked, check_memory_root) = match prepared_reuse {
        Some(PreparedInstructionReuse::Checked(completed)) => (
            completed.result.map_err(|error| *error)?,
            completed.check_memory_root,
        ),
        planned => {
            let plan = match planned {
                Some(PreparedInstructionReuse::Planned(plan)) => plan.map_err(|error| *error)?,
                _ => plan_instruction_reuse(context, previous, prepared_plan)?,
            };
            let input = match plan {
                InstructionReusePlan::Apply => return Ok(InstructionReuse::Apply),
                InstructionReusePlan::Repair => return repair(context, previous),
                InstructionReusePlan::Check(input) => input,
            };
            let checked = check_instruction_target(sandbox, context, &input, telemetry).await?;
            (checked, input.check_memory_root)
        }
    };
    if checked.instructions_current {
        Ok(InstructionReuse::Reused {
            memory_root_present: check_memory_root && checked.memory_root_present,
        })
    } else {
        repair(context, previous)
    }
}

fn repair(
    context: &ExecutionContext,
    previous: Option<&StorageFingerprints>,
) -> RunnerResult<InstructionReuse> {
    let (previous, instruction) = previous
        .zip(context.instruction_file.as_ref())
        .ok_or_else(|| RunnerError::Internal("Missing instruction Storage to repair".into()))?;
    let mut repaired = previous.clone();
    repaired.storages.remove(&instruction.storage_mount);
    Ok(InstructionReuse::Repair(repaired))
}

async fn check_instruction_target(
    sandbox: &dyn Sandbox,
    context: &ExecutionContext,
    input: &InstructionCheck,
    telemetry: &mut JobTelemetry,
) -> RunnerResult<InstructionCheckResult> {
    let started = Instant::now();
    let result = exec(sandbox, context, InstructionOperation::Check, input).await;
    let guest_duration_ms = result
        .as_ref()
        .ok()
        .and_then(|result| result.guest_duration_ms);
    let checked = result.and_then(|result| {
        if !helper_exec_succeeded(&result) {
            return Err(storage_helper_failure(
                format_helper_exec_failure("instruction file check", &result),
                &result,
            ));
        }
        serde_json::from_slice(&result.stdout)
            .map_err(|_| RunnerError::Internal("Invalid instruction file check response".into()))
    });
    telemetry.record_instructions_check(started.elapsed(), checked.is_ok(), guest_duration_ms);
    checked
}

pub(in crate::executor) async fn apply_agent_instructions(
    sandbox: &dyn Sandbox,
    context: &ExecutionContext,
    telemetry: &mut JobTelemetry,
) -> RunnerResult<()> {
    let started = Instant::now();
    let result = async {
        let input = InstructionApplication {
            framework: super::super::cli_framework::normalized_cli_agent_type(
                &context.cli_agent_type,
            )
            .into(),
        };
        let result = exec(sandbox, context, InstructionOperation::Apply, &input).await?;
        if !helper_exec_succeeded(&result) {
            return Err(storage_helper_failure(
                format_helper_exec_failure("Agent instruction application", &result),
                &result,
            ));
        }
        Ok(())
    }
    .await;
    let error = result.as_ref().err().map(ToString::to_string);
    telemetry.record(
        "runner_agent_instructions_apply",
        started.elapsed(),
        result.is_ok(),
        error.as_deref(),
    );
    result
}

async fn exec(
    sandbox: &dyn Sandbox,
    context: &ExecutionContext,
    operation: InstructionOperation,
    input: &impl serde::Serialize,
) -> RunnerResult<ExecResult> {
    let runtime = guest_runtime_dir(context.run_id)?;
    let metadata = serde_json::to_vec(input)
        .map_err(|_| RunnerError::Internal("Instruction metadata encoding failed".into()))?;
    if metadata.len() > MAX_METADATA_BYTES {
        return Err(RunnerError::Internal(
            "Instruction metadata exceeds bound".into(),
        ));
    }
    Ok(sandbox
        .run_agent_instructions(&AgentInstructionsRequest {
            operation,
            timeout: DEFAULT_EXEC_TIMEOUT,
            run_id: &context.run_id.to_string(),
            runtime_dir: &runtime,
            metadata: &metadata,
        })
        .await?)
}
