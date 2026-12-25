package ai.okou.android.chat

enum class PendingComposerEntryKind {
    FocusInput,
    StartVoice,
    TakePhoto,
    PickPhotos,
    PickFiles,
}

data class PendingComposerEntry(
    val id: String,
    val kind: PendingComposerEntryKind,
)
