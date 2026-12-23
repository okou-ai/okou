package ai.okou.android.chat

import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal fun ChatListModel.composerMentions() =
    ComposerMentions(
        current = { uiState.value.let { composerMentionSource(it.projects, it.confirmedThreads) } },
        changes =
            uiState
                .map { it.projects to it.confirmedThreads }
                .distinctUntilChanged()
                .map { (projects, chats) -> composerMentionSource(projects, chats) }
                .distinctUntilChanged(),
    )

internal fun ChatListModel.composerSendActions() =
    ComposerSendActions(
        showOutgoingActivity = ::showOutgoingActivity,
        acknowledgeOutgoingActivity = ::acknowledgeOutgoingActivity,
        refreshAfterSendFailure = ::refreshAfterSendFailure,
        refreshAfterSend = ::refreshAfterSend,
        invalidateProjectMetadata = ::invalidateProjectMetadata,
        retainChat = { retainAcceptedNewChats(listOf(it)) },
        restoreChats = { retainAcceptedNewChats(it, restored = true) },
        missingAcceptedChats = missingAcceptedChats,
    )
