package ai.okou.android.chat

import ai.okou.android.api.isWorkspaceSessionFailure
import kotlinx.coroutines.CancellationException

/** Initial playback and URL renewal use the same workspace-scoped access checks. */
internal fun workspaceVoicePlayback(
    service: VoiceService,
    workspace: String,
    authorized: () -> Boolean,
    onSessionFailure: (Exception) -> Unit,
    sentVoiceSeconds: (String) -> Int?,
): VoicePlayback =
    VoicePlayback(workspace, sentVoiceSeconds) { fileId ->
        fun requireAccess() {
            if (!authorized()) throw CancellationException("Voice playback retired")
        }

        requireAccess()
        val source =
            try {
                service.resolve(fileId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                requireAccess()
                if (!error.isWorkspaceSessionFailure()) throw error
                onSessionFailure(error)
                throw CancellationException("Voice playback session failed", error)
            }
        requireAccess()
        source
    }
