package ai.okou.android.entry

import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.listDraftFlags
import ai.okou.android.chat.projectUnreadChatIds
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull

// Session metadata can change while both models stay live. Compare the models before building
// flows.
internal data class WorkspaceHomeScreenInputs(
    private val chats: ChatListModel,
    private val composer: ChatComposerModel,
) : HomeScreenInputs {
    override fun confirmedChats() =
        chats.uiState.mapNotNull { state ->
            val confirmedAt = state.confirmedAt ?: return@mapNotNull null
            HomeScreenChatSnapshot(
                input =
                    HomeScreenChatInput(
                        threads = state.threads,
                        projects = state.projects,
                        indicators = state.indicators?.threads.orEmpty(),
                        unreadChatIds = state.projectUnreadChatIds(),
                    ),
                confirmation =
                    HomeScreenConfirmation(
                        confirmedAt = confirmedAt,
                        draftListReadOrder = state.draftListReadOrder,
                        confirmationRevision = state.confirmationRevision,
                    ),
            )
        }

    override fun draftFlags() =
        composer.uiState.map { state ->
            val flags = state.listDraftFlags()
            HomeScreenDraftFlags(saved = flags.saved, overrides = flags.overrides)
        }
}
