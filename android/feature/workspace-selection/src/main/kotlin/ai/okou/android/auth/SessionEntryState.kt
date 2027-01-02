package ai.okou.android.auth

enum class SessionStage {
    Restoring,
    InitializationFailed,
    SignIn,
    ChooseWorkspace,
    LoadingWorkspace,
    Ready,
    Unavailable,
    AccessRemoved,
    UpdateRequired,
}

/** The session snapshot needed to render entry, including the identity of the current picker. */
data class SessionEntryState(
    val stage: SessionStage,
    val entryPageGeneration: Long,
    val choices: EntryWorkspaces,
    val working: Boolean,
    val checkingWorkspace: Boolean,
    val entryFailure: SessionEntryFailure?,
    val entryReadFailed: Boolean,
    val retrying: Boolean,
    val signingOut: Boolean,
)
