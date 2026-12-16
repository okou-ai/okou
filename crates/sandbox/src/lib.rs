//! Provider-neutral sandbox traits and shared types.
//!
//! This crate defines the API used by runners and higher-level orchestration
//! code to create, control, snapshot, and tear down isolated execution
//! environments. It does not start a sandbox by itself; concrete providers
//! implement these traits in separate crates.
//!
//! The main extension points are:
//!
//! - [`SandboxRuntime`], which owns provider-wide resources and creates
//!   [`SandboxFactory`] instances.
//! - [`SandboxFactory`], which creates and destroys [`Sandbox`] instances.
//! - [`Sandbox`], which represents a running isolated environment.
//! - [`SandboxControl`], which exposes host-side control operations.
//! - [`SnapshotProvider`], which creates provider-specific snapshots.
//!
//! Configuration, result, and error types are shared here so provider crates
//! can expose a consistent lifecycle and failure model.

mod backing_process;
mod config;
mod control;
mod create_custody;
mod dns_readiness;
mod error;
mod exec_env;
mod factory;
mod file_write_timing;
mod guest_activity;
mod guest_rpc;
pub mod helper_exec;
mod home_drive_pressure;
mod operation_cancellation;
mod request_timing;
mod runtime;
mod sandbox;
mod snapshot;
mod storage_manifest_timing;
mod types;

pub use backing_process::{BackingProcessIdentity, SandboxBackingProcess};
pub use config::{
    BlockRateLimits, DeviceRateLimits, FactoryConfig, HomeDriveConfig, HomeDriveSeedImage,
    HomeDriveSpaceReserve, HostCpuPlacementConfig, HostCpuPlacementMode, NetworkRateLimits,
    ResourceLimits, RuntimeConfig, SandboxConfig, SandboxId, SnapshotRef,
};
pub use control::{
    RemoteExecResult, RemoteKillResult, SandboxControl, SandboxControlError, SandboxControlTarget,
};
pub use create_custody::SandboxCreateCustody;
pub use dns_readiness::{SandboxDnsReadinessAttempt, SandboxDnsReadinessOutcome};
pub use error::{
    Result, SandboxError, SandboxGuestDnsReadinessReason, SandboxIdleTransition,
    SandboxInitializationPhase, SandboxInvalidStateContext, SandboxOperation,
    SandboxOperationReason, SandboxOperationTimeoutStage, SandboxOperationWriteStage,
};
pub use exec_env::validate_exec_env_keys;
pub use factory::{
    SandboxCreateObserver, SandboxCreateStage, SandboxFactory, SandboxNbdCowCreateOutcome,
    SandboxNbdCowCreateStage, SandboxNbdNetlinkConnectStage,
};
pub use file_write_timing::{FileWriteRequestTiming, FileWriteTiming};
pub use guest_activity::GuestActivityReader;
pub use guest_contracts::memory_snapshot::MemorySnapshot as GuestMemorySnapshot;
pub use guest_rpc::{AcceptedGuestRpc, GuestRpcAcceptor, GuestRpcStream, LazyGuestRpcEndpoint};
pub use home_drive_pressure::{
    HOME_DRIVE_RECLAIM_OBSERVATION, HomeDrivePressureFuture, HomeDrivePressurePolicy,
    home_drive_copy_peak_bytes, home_drive_copy_peak_bytes_from_file,
};
pub use operation_cancellation::{CancelledOperationOwner, OperationCancellationContext};
pub use request_timing::RequestTiming;
pub use runtime::{RuntimeProvider, SandboxRuntime};
pub use sandbox::{
    Sandbox, SandboxFinalExecParkHandoff, SandboxFinalExecParkHandoffPoint,
    SandboxFinalExecParkObserver, SandboxFinalExecParkOutcome, SandboxFinalExecParkStage,
    SandboxFinalExecParkSubstage, SandboxFinalExecParkSubstageOutcome,
    SandboxFinalExecParkTransitionOutcome, SandboxGuestConnectionPhase, SandboxIdleAdmission,
    SandboxParkNonReusableReason, SandboxParkOutcome, SandboxStartObserver, SandboxStartOutcome,
    SandboxStartStage, SandboxUnparkObserver, SandboxUnparkStage, SandboxUnparkStageOutcome,
    SevereMemoryRetentionDiagnostics,
};
pub use snapshot::{
    PendingSnapshotPublish, SnapshotCreateConfig, SnapshotError, SnapshotOutput, SnapshotProvider,
};
pub use storage_manifest_timing::{
    StorageManifestGuestTiming, StorageManifestRequestTiming, StorageManifestResources,
    StorageManifestTiming,
};
pub use types::{
    AgentInstructionsRequest, CopyFileOptions, CopyFileResult, DEFAULT_PROCESS_START_TIMEOUT,
    EXEC_OUTPUT_LIMIT_1_MIB, EXEC_OUTPUT_LIMIT_7_MIB, EXEC_OUTPUT_LIMIT_64_KIB, ExecOutputLimits,
    ExecRequest, ExecResult, ExecTermination, GuestAgentProcessHandle, GuestAgentStartTiming,
    GuestProcessCancelHandle, GuestProcessControlHandle, GuestProcessControlOutcomeFuture,
    GuestProcessHandle, GuestProcessWaiter, GuestStateRestoreRequest, GuestStateRestoreTimezone,
    ProcessControlAck, ProcessControlFailureKind, ProcessControlGuestStatus, ProcessControlOutcome,
    ProcessControlWriteState, ProcessExit, ProcessOutputChunk, ProcessOutputMode,
    ProcessOutputReceiver, StartAgentProcessRequest, StartProcessRequest,
    StorageManifestGatedPipelineResult, StorageManifestPayload,
    StorageManifestPipelineContinuation, StorageManifestPipelineGate,
    StorageManifestPipelineOutcome, StorageManifestRequest, WriteFileEntry,
};
