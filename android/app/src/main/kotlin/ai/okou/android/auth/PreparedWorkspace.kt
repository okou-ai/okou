package ai.okou.android.auth

import ai.okou.android.api.generated.Organization
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ProjectExpansionModel
import ai.okou.android.chat.RunControlOwners
import ai.okou.android.chat.composerMentions
import ai.okou.android.foryou.ForYouModel
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

/** The same presentation can start with local data or open directly with verified access. */
internal class PreparedWorkspace(
    private val store: ViewModelStore,
    private val owner: WorkspaceSession,
    private val identity: WorkspaceIdentity,
    private val role: String,
    private val chats: WorkspaceChatModels,
    private val expansion: ProjectExpansionModel,
    private val forYou: ForYouModel?,
    private val entries: WorkspaceEntryModels,
    private val authorized: () -> Boolean,
    private val onFailure: (Exception) -> Unit,
) {
    fun cached(draft: ChatComposerModel): OpeningWorkspace.Cached {
        // Keep the startup editor and its draft while membership verification is pending.
        draft.bindCachedMentions(
            owner.artifacts.directoryAvailable,
            composerMentions(
                chats = chats.list.uiState,
                computers = null,
                artifacts = owner.artifacts,
                switches = entries.featureSwitches,
                invalidations = emptyFlow(),
                authorized = authorized,
                sessionFailure = onFailure,
                localOnly = true,
            ),
        )
        return OpeningWorkspace.Cached(
            identity,
            chats.list,
            chats.history,
            expansion,
            draft,
            forYou,
            entries,
            store.workspaceNamePresentation(),
        )
    }

    fun authorize(
        organization: Organization?,
        runControlOwners: RunControlOwners,
        dispatcher: CoroutineDispatcher,
        foreground: StateFlow<Boolean>,
        composerJournal: ComposerJournalStore,
        onMessageAccepted: () -> Unit,
    ): OpeningWorkspace.Authorized {
        val (controls, recovery) =
            store.workspaceRuns(
                owner,
                identity,
                chats,
                runControlOwners,
                authorized,
                onFailure,
                dispatcher,
                foreground,
            )
        val (composer, actionCards) =
            store.workspaceConversation(
                owner,
                identity,
                chats,
                entries,
                expansion,
                recovery,
                composerJournal,
                foreground,
                authorized,
                onFailure,
                onMessageAccepted,
            )
        return OpeningWorkspace.Authorized(
            identity,
            role,
            organization,
            chats.list,
            chats.history,
            expansion,
            composer,
            controls,
            recovery,
            entries,
            store.workspaceNamePresentation(),
            forYou,
            actionCards,
        )
    }
}
