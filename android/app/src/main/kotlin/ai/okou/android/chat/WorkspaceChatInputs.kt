package ai.okou.android.chat

import ai.okou.android.artifacts.ArtifactService
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.remotedevices.ChromeProfile
import ai.okou.android.remotedevices.RemoteDeviceDirectoryService
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

fun interface ChromeProfileDiscovery {
    suspend fun list(host: String, checkOwner: suspend () -> Unit): List<ChromeProfile>
}

internal class ChromeProfileSource(
    val switches: WorkspaceFeatureSwitches,
    val discovery: ChromeProfileDiscovery,
)

internal class ComposerMentions(
    val chats: StateFlow<ChatListUiState>,
    val computers: RemoteDeviceDirectoryService?,
    val artifacts: ArtifactService,
    val invalidations: Flow<ChatChanges>,
    val authorized: () -> Boolean,
    val sessionFailure: (Exception) -> Unit,
    val chrome: ChromeProfileSource? = null,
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
