package ai.okou.android

import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactChatReturn
import ai.okou.android.artifacts.ArtifactChatReturnChannel
import ai.okou.android.artifacts.ArtifactDocumentChatOrigin
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.artifactPreviewTransition
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ChatRowAction
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationCodeVisit
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.chat.ConversationHistoryModel
import ai.okou.android.chat.ConversationUiState
import ai.okou.android.chat.ProjectMovePicker
import ai.okou.android.chat.WorkspaceSearchModel
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.chat.projectMoveDestinations
import ai.okou.android.chat.rememberListedChat
import ai.okou.android.chat.rowActions
import ai.okou.android.state.ChatConnectorVisit
import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.WorkflowConnectorVisit
import ai.okou.android.state.WorkflowsMode
import ai.okou.android.state.WorkflowsRoute
import ai.okou.android.state.WorkspaceNavigation
import ai.okou.android.state.WorkspaceTarget
import ai.okou.android.workflows.WorkflowReadFailure
import ai.okou.android.workflows.WorkflowState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import okio.ByteString

internal fun <T : Any> routeBackStack(
    current: T,
    previous: T?,
    contentKey: (T) -> Any = { it },
): List<T> =
    if (previous != null && contentKey(previous) != contentKey(current)) {
        listOf(previous, current)
    } else {
        listOf(current)
    }

internal sealed interface WorkspaceScreen {
    val depth: Int

    val key: String
        get() =
            when (this) {
                is Workspace -> "workspace"
                is DirectConnector -> "direct-connector:$slug:$accountId:$openPermissions"
                is DirectWorkflow -> "direct-workflow:${route.id}"
                is Settings -> "settings-${page.overviewKey().name}"
            }

    data class Workspace(override val depth: Int) : WorkspaceScreen

    data class DirectConnector(
        val slug: String,
        val accountId: String?,
        override val depth: Int,
        val openPermissions: Boolean,
    ) : WorkspaceScreen

    data class DirectWorkflow(val route: WorkflowsRoute, override val depth: Int) : WorkspaceScreen

    data class Settings(val page: SettingsDestination, val baseDepth: Int) : WorkspaceScreen {
        override val depth: Int
            get() =
                baseDepth +
                    when (page) {
                        SettingsDestination.Overview,
                        SettingsDestination.Instructions -> 1
                        SettingsDestination.FeatureSwitches,
                        SettingsDestination.OpenSourceLicenseDetail -> 3
                        else -> 2
                    }
    }
}

internal fun SettingsDestination.overviewKey() =
    if (this == SettingsDestination.Instructions) SettingsDestination.Overview else this

internal fun workspaceScreenDirection(
    from: WorkspaceScreen,
    to: WorkspaceScreen,
): WorkspacePageDirection? =
    when {
        from.key == to.key -> null
        to.depth > from.depth -> WorkspacePageDirection.Push
        to.depth < from.depth -> WorkspacePageDirection.Pop
        else -> null
    }

internal sealed interface WorkspaceDetailPage {
    data class Hub(val kind: HubDetailKind) : WorkspaceDetailPage

    data class Main(val target: WorkspaceTarget, val composerKey: String?) : WorkspaceDetailPage

    data class Find(val visit: ConversationFindVisit) : WorkspaceDetailPage

    data class Resources(val threadId: String) : WorkspaceDetailPage

    data class InlineArtifact(
        val stateKey: String,
        val ownerKey: Any,
        val link: String,
        val threadId: String? = null,
        val visit: ArtifactPreviewVisit? = null,
        val opensImage: Boolean = false,
    ) : WorkspaceDetailPage

    data class FullCode(val visit: ConversationCodeVisit) : WorkspaceDetailPage
}

internal sealed interface WorkspaceDetailOrigin {
    data object ForYou : WorkspaceDetailOrigin

    data object HubArtifact : WorkspaceDetailOrigin

    data class Recovery(val target: WorkspaceTarget) : WorkspaceDetailOrigin
}

internal data class WorkspaceDetailRoute(
    val page: WorkspaceDetailPage,
    val linkDepth: Int,
    val linkGeneration: Int,
    val origin: WorkspaceDetailOrigin? = null,
) {
    val key: Any
        get() = page.key
}

internal val WorkspaceDetailPage.key: Any
    get() =
        when (this) {
            is WorkspaceDetailPage.Hub -> "hub:${kind.name}"
            is WorkspaceDetailPage.Main -> composerKey ?: this
            is WorkspaceDetailPage.InlineArtifact -> stateKey
            else -> this
        }

internal fun workspaceDetailTransition(
    from: WorkspaceDetailRoute,
    to: WorkspaceDetailRoute,
): WorkspacePageTransition? {
    if (from.key == to.key) return null
    val source = from.page
    val destination = to.page
    val direction =
        when {
            isFindPair(source, destination) ->
                return WorkspacePageTransition(
                    if (destination is WorkspaceDetailPage.Find) WorkspacePageDirection.Push
                    else WorkspacePageDirection.Pop,
                    WorkspacePageMotion.FadeThrough,
                )
            to.linkGeneration == from.linkGeneration && to.linkDepth > from.linkDepth ->
                WorkspacePageDirection.Push
            to.linkGeneration == from.linkGeneration && to.linkDepth < from.linkDepth ->
                WorkspacePageDirection.Pop
            isConversationSubpage(source, destination) ->
                return artifactPreviewTransition(
                    WorkspacePageDirection.Push,
                    (destination as? WorkspaceDetailPage.InlineArtifact)?.opensImage == true,
                )
            isConversationSubpage(destination, source) ->
                return artifactPreviewTransition(
                    WorkspacePageDirection.Pop,
                    (source as? WorkspaceDetailPage.InlineArtifact)?.opensImage == true,
                )
            isContextualDestination(source, destination, to.origin) -> WorkspacePageDirection.Push
            isContextualDestination(destination, source, from.origin) -> WorkspacePageDirection.Pop
            else -> return null
        }
    return WorkspacePageTransition(direction)
}

private fun isFindPair(source: WorkspaceDetailPage, destination: WorkspaceDetailPage): Boolean =
    (source is WorkspaceDetailPage.Main &&
        destination is WorkspaceDetailPage.Find &&
        source.target == WorkspaceTarget.Chat(destination.visit.threadId)) ||
        (source is WorkspaceDetailPage.Find &&
            destination is WorkspaceDetailPage.Main &&
            destination.target == WorkspaceTarget.Chat(source.visit.threadId))

private fun isConversationSubpage(
    source: WorkspaceDetailPage,
    destination: WorkspaceDetailPage,
): Boolean {
    val main = source as? WorkspaceDetailPage.Main ?: return false
    val threadId = (main.target as? WorkspaceTarget.Chat)?.id
    return when (destination) {
        is WorkspaceDetailPage.Resources -> threadId == destination.threadId
        is WorkspaceDetailPage.FullCode -> threadId == destination.visit.threadId
        is WorkspaceDetailPage.InlineArtifact -> main.key == destination.ownerKey
        else -> false
    }
}

private fun isContextualDestination(
    source: WorkspaceDetailPage,
    destination: WorkspaceDetailPage,
    origin: WorkspaceDetailOrigin?,
): Boolean =
    when (origin) {
        WorkspaceDetailOrigin.ForYou ->
            source is WorkspaceDetailPage.Main &&
                source.target == WorkspaceTarget.ForYou &&
                destination is WorkspaceDetailPage.Main &&
                destination.target is WorkspaceTarget.Chat
        WorkspaceDetailOrigin.HubArtifact ->
            source == WorkspaceDetailPage.Hub(HubDetailKind.Artifact) &&
                destination is WorkspaceDetailPage.Main &&
                destination.target is WorkspaceTarget.Chat
        is WorkspaceDetailOrigin.Recovery ->
            source is WorkspaceDetailPage.Main &&
                source.target == origin.target &&
                destination is WorkspaceDetailPage.Main &&
                destination.target is WorkspaceTarget.NewChat
        null -> false
    }

/**
 * Route-owned handoff state for cross-route document-to-chat detours, keeping
 * [ArtifactCatalogModel] scoped to in-document overlays inside
 * [ai.okou.android.artifacts.ArtifactDocumentHost].
 */
internal class WorkspaceDocumentChatReturnState {
    private var hubDetour: ArtifactDocumentChatOrigin? = null
    private var suspendedHubDetour: ArtifactDocumentChatOrigin? = null
    private val chatDetours = mutableMapOf<Int, ArtifactDocumentChatOrigin>()

    private class ChannelState : ArtifactChatReturnChannel {
        override var pending by mutableStateOf<ArtifactChatReturn?>(null)

        override fun consumeFocus(returning: ArtifactChatReturn?) {
            if (returning == null) return
            val current = pending ?: return
            if (
                current.artifactId == returning.artifactId &&
                    current.revision == returning.revision &&
                    current.openingFocus == returning.openingFocus
            ) {
                pending = if (current.chatUnavailable) current.copy(openingFocus = null) else null
            }
        }

        override fun consumeUnavailable(artifactId: String) {
            val current = pending ?: return
            if (current.chatUnavailable && current.artifactId == artifactId) {
                pending =
                    if (current.openingFocus != null) current.copy(chatUnavailable = false)
                    else null
            }
        }

        override fun clearSourceChat(artifactId: String) {
            val current = pending ?: return
            if (
                current.artifactId == artifactId &&
                    current.openingFocus == null &&
                    !current.chatUnavailable
            ) {
                pending = null
            }
        }

        override fun clearOnOverlayOpen() {
            pending = null
        }

        override fun onArtifactSelected(artifactId: String?) {
            if (pending?.artifactId != artifactId) {
                pending = null
            }
        }

        override fun reconcile(
            artifactId: String,
            markdownRevision: ByteString?,
            hasContent: Boolean,
            unavailable: Boolean,
        ) {
            val current = pending ?: return
            if (
                current.artifactId == artifactId &&
                    current.isStale(markdownRevision, hasContent, unavailable)
            ) {
                pending = null
            }
        }
    }

    private val hubState = ChannelState()
    private val chatState = ChannelState()

    val hub: ArtifactChatReturnChannel
        get() = hubState

    val chat: ArtifactChatReturnChannel
        get() = chatState

    fun beginHubDetour(origin: ArtifactDocumentChatOrigin) {
        hubDetour = origin
        hubState.pending = null
    }

    fun completeHubDetour(
        chatUnavailable: Boolean = false,
        fallbackArtifactId: String? = null,
    ): Boolean {
        val origin = hubDetour
        hubDetour = null
        if (origin != null) {
            hubState.pending =
                ArtifactChatReturn(
                    artifactId = origin.artifactId,
                    revision = origin.revision,
                    openingFocus = origin.openingFocus,
                    chatUnavailable = chatUnavailable,
                )
            return true
        }
        if (chatUnavailable && fallbackArtifactId != null) {
            hubState.pending =
                ArtifactChatReturn(
                    artifactId = fallbackArtifactId,
                    chatUnavailable = true,
                )
            return true
        }
        return false
    }

    fun abandonHubDetour() {
        hubDetour = null
        hubState.pending = null
    }

    fun suspendHubDetour() {
        suspendedHubDetour = hubDetour
        hubDetour = null
        hubState.pending = null
    }

    fun finishSuspendedHubDetour(restore: Boolean) {
        val retained = suspendedHubDetour
        suspendedHubDetour = null
        if (restore) {
            hubDetour = retained
            hubState.pending = null
        }
    }

    fun recordChatDetour(stackIndex: Int, origin: ArtifactDocumentChatOrigin) {
        chatDetours[stackIndex] = origin
        chatState.pending = null
    }

    fun completeChatDetour(
        stackIndex: Int,
        chatUnavailable: Boolean = false,
        fallbackArtifactId: String? = null,
    ): Boolean {
        val origin = chatDetours.remove(stackIndex)
        if (origin != null) {
            chatState.pending =
                ArtifactChatReturn(
                    artifactId = origin.artifactId,
                    revision = origin.revision,
                    openingFocus = origin.openingFocus,
                    chatUnavailable = chatUnavailable,
                )
            return true
        }
        if (chatUnavailable && fallbackArtifactId != null) {
            chatState.pending =
                ArtifactChatReturn(
                    artifactId = fallbackArtifactId,
                    chatUnavailable = true,
                )
            return true
        }
        return false
    }

    fun retireLeadingChatDetours(count: Int) {
        if (count <= 0 || chatDetours.isEmpty()) return
        val shifted = mutableMapOf<Int, ArtifactDocumentChatOrigin>()
        for ((index, origin) in chatDetours) {
            if (index >= count) shifted[index - count] = origin
        }
        chatDetours.clear()
        chatDetours.putAll(shifted)
    }

    fun clearChatPending() {
        chatState.pending = null
    }

    fun clearAllChatDetours() {
        chatDetours.clear()
        chatState.pending = null
    }

    fun clearAll() {
        hubDetour = null
        suspendedHubDetour = null
        hubState.pending = null
        clearAllChatDetours()
    }
}

internal fun resourcesPageKey(id: String) = "chat-resources:$id"

internal data class WorkflowDraftError(val workflowId: String?, val message: Int)

internal data class ListNavigationError(val inSearch: Boolean, val receipt: FeedbackReceipt<String>)

internal data class NotificationRouteOrigin(
    val navigation: WorkspaceNavigation,
    val workflowMode: WorkflowsMode,
    val chatConnectorVisit: ChatConnectorVisit?,
    val workflowConnectorVisit: WorkflowConnectorVisit?,
    val findVisit: ConversationFindVisit?,
    val codeVisit: ConversationCodeVisit?,
)

internal val WorkflowState?.allowsTriggerLinks: Boolean
    get() = this != null && catalogFailure != WorkflowReadFailure.Unavailable

internal data class WorkspaceWorkflowGuards(
    val editing: Boolean,
    val writing: Boolean,
    val dirty: Boolean,
)

internal fun WorkflowState.workspaceGuards() =
    WorkspaceWorkflowGuards(editing != null, writing, editing?.draft?.changed == true)

@Composable
internal fun WorkspaceSearchLifecycleEffect(
    search: WorkspaceSearchModel?,
    keyword: String,
    type: WorkspaceSearchType,
    artifactsAvailable: Boolean,
    visible: Boolean,
) {
    if (search == null) return
    val active =
        visible &&
            LocalLifecycleOwner.current.lifecycle
                .currentStateAsState()
                .value
                .isAtLeast(Lifecycle.State.RESUMED)
    LaunchedEffect(search, keyword, type, artifactsAvailable, active) {
        search.update(keyword, type, artifactsAvailable = artifactsAvailable, visible = active)
    }
    DisposableEffect(search) { onDispose { search.pauseReads() } }
}

@Composable
internal fun FindSnapshotHydrator(
    visit: ConversationFindVisit,
    history: ConversationHistoryModel,
    read: State<ConversationUiState>,
    artifacts: ArtifactCatalogModel?,
    actionOrgId: String?,
    actionUserId: String?,
) {
    val transcript = read.value.takeIf { it.thread?.id == visit.threadId }?.transcript
    LaunchedEffect(visit, transcript, history, artifacts, actionOrgId, actionUserId) {
        if (visit.needsSnapshot && transcript != null) {
            visit.hydrateSnapshot(
                transcript,
                history.checkpoint(visit.threadId)?.rows.orEmpty(),
                artifacts != null,
                artifacts?.inlineImages?.names(visit.threadId),
                actionOrgId = actionOrgId,
                actionUserId = actionUserId,
            )
        }
    }
}

internal fun List<ConfirmedChat>.visibleChat(id: String) = firstOrNull {
    it.id == id && it.hidden != true
}

internal data class WorkspaceChatNavigation(
    val thread: ConfirmedChat?,
    val awaitingCreatedChat: Boolean,
    val missingFromReadyList: Boolean,
)

@Composable
internal fun rememberWorkspaceChatNavigation(
    listState: State<ChatListUiState>,
    threadId: String?,
): State<WorkspaceChatNavigation> {
    val listedChat by rememberListedChat(listState, threadId)
    return remember(listState, threadId) {
        derivedStateOf(structuralEqualityPolicy()) {
            val thread = listedChat?.takeUnless { it.hidden == true }
            val absent = threadId != null && thread == null
            WorkspaceChatNavigation(
                thread,
                awaitingCreatedChat =
                    absent && listState.value.acceptedNewChats.any { it.threadId == threadId },
                missingFromReadyList = absent && listState.value.listPhase == ChatReadPhase.Ready,
            )
        }
    }
}

@Composable
internal fun WorkspaceChatMovePicker(
    threadId: String,
    listState: State<ChatListUiState>,
    dismiss: () -> Unit,
    move: (String?) -> Unit,
    nameProject: () -> Unit,
) {
    val list = listState.value
    val chat = list.threads.firstOrNull { it.id == threadId && it.hidden != true }
    if (
        chat != null &&
            ChatRowAction.MoveProject in list.rowActions(chat) &&
            threadId !in list.pendingRowActions
    ) {
        ProjectMovePicker(
            list.projectMoveDestinations(chat),
            canMoveOutside = chat.projectId != null,
            dismiss = dismiss,
            move = move,
            nameProject = nameProject,
        )
    } else {
        LaunchedEffect(threadId) { dismiss() }
    }
}

/** Returns the persistent list width in dp when the window has room for both panes. */
internal fun workspaceListPaneWidth(widthDp: Int, heightDp: Int): Int? =
    when {
        !supportsWorkspacePanes(widthDp, heightDp) -> null
        widthDp >= 1100 -> 344
        else -> 320
    }
