package ai.okou.android.chat

import ai.okou.android.artifacts.ArtifactService
import ai.okou.android.remotedevices.RemoteDeviceDirectoryService
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

internal class ComposerMentions(
    val chats: StateFlow<ChatListUiState>,
    val computers: RemoteDeviceDirectoryService?,
    val artifacts: ArtifactService,
    val invalidations: Flow<ChatChanges>,
    val authorized: () -> Boolean,
    val sessionFailure: (Exception) -> Unit,
)

internal fun ChatListModel.composerSendActions() =
    ComposerSendActions(
        showOutgoingActivity = ::showOutgoingActivity,
        acknowledgeOutgoingActivity = ::acknowledgeOutgoingActivity,
        refreshAfterSendFailure = ::refreshAfterSendFailure,
        invalidateProjectMetadata = ::invalidateProjectMetadata,
        retainChat = { retainAcceptedNewChats(listOf(it)) },
        restoreChats = { retainAcceptedNewChats(it, restored = true) },
        missingAcceptedChats = missingAcceptedChats,
    )
