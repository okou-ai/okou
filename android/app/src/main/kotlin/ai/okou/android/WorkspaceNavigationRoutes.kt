package ai.okou.android

import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactChatReturn
import ai.okou.android.artifacts.ArtifactChatReturnChannel
import ai.okou.android.artifacts.ArtifactDocumentChatOrigin
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.artifactPreviewTransition
import ai.okou.android.chat.ChatDraftPreviewTarget
import ai.okou.android.chat.ChatDraftPreviewVisit
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ChatRowAction
import ai.okou.android.chat.ComposerTarget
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
import ai.okou.android.state.ConversationLinkReturn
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

/**
 * Keep the latest occurrence of each content key while preserving back-stack order, so cyclic
 * return chains (such as Chat A -> Chat B -> Chat A) never emit duplicate Nav3 entry keys.
 */
internal fun <T : Any> deduplicateBackStack(
    entries: List<T>,
    contentKey: (T) -> Any = { it },
): List<T> {
    if (entries.size <= 1) return entries
    val seen = HashSet<Any>(entries.size)
    val reversed = ArrayList<T>(entries.size)
    for (index in entries.lastIndex downTo 0) {
        val entry = entries[index]
        if (seen.add(contentKey(entry))) {
            reversed.add(entry)
        }
    }
    reversed.reverse()
    return reversed
}

internal fun buildLinkAncestorRoutes(
    linkReturns: List<ConversationLinkReturn>,
    linkDepth: Int,
    linkGeneration: Int,
    currentMainKey: Any,
    resolvePage: (ConversationLinkReturn) -> WorkspaceDetailPage?,
    mainPage: (WorkspaceTarget) -> WorkspaceDetailPage.Main,
): List<WorkspaceDetailRoute> {
    if (linkReturns.isEmpty()) return emptyList()
    val ancestors = ArrayList<WorkspaceDetailRoute>(linkReturns.size + 2)
    var reachedRoot = true
    for (i in linkReturns.lastIndex downTo 0) {
        val entry = linkReturns[i]
        val resolvedPage = resolvePage(entry)
        if (resolvedPage == null) {
            reachedRoot = false
            break
        }
        // Same-chat anchor jumps keep the same detail key; Back scrolls within this chat
        // rather than exposing an older destination below it.
        if (i == linkReturns.lastIndex && resolvedPage.key == currentMainKey) {
            reachedRoot = false
            break
        }
        val entryDepth = (linkDepth - (linkReturns.size - i)).coerceAtLeast(0)
        ancestors.add(WorkspaceDetailRoute(resolvedPage, entryDepth, linkGeneration))
        if (
            resolvedPage is WorkspaceDetailPage.Resources ||
                resolvedPage is WorkspaceDetailPage.InlineArtifact
        ) {
            ancestors.add(
                WorkspaceDetailRoute(
                    mainPage(WorkspaceTarget.Chat(entry.threadId)),
                    entryDepth,
                    linkGeneration,
                ),
            )
        }
    }
    if (reachedRoot) {
        val rootEntry = linkReturns.first()
        val rootOrigin =
            when {
                rootEntry.navigation.artifacts?.sourceId != null ->
                    WorkspaceDetailPage.Hub(HubDetailKind.Artifact)
                rootEntry.navigation.forYouReturnThread == rootEntry.threadId ->
                    mainPage(WorkspaceTarget.ForYou)
                else -> null
            }
        if (rootOrigin != null) {
            val rootDepth = (linkDepth - linkReturns.size).coerceAtLeast(0)
            ancestors.add(WorkspaceDetailRoute(rootOrigin, rootDepth, linkGeneration))
        }
    }
    ancestors.reverse()
    return ancestors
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

    data class Resources(
        val threadId: String,
        val retainedPreviewVisit: ArtifactPreviewVisit? = null,
    ) : WorkspaceDetailPage

    data class InlineArtifact(
        val stateKey: String,
        val ownerKey: Any,
        val link: String,
        val threadId: String? = null,
        val visit: ArtifactPreviewVisit? = null,
        val opensImage: Boolean = false,
    ) : WorkspaceDetailPage

    data class DraftPreview(
        val ownerKey: Any,
        val target: ComposerTarget,
        val visit: ChatDraftPreviewVisit,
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
            is WorkspaceDetailPage.Resources -> resourcesPageKey(threadId)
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
                    destination.opensImageViewer(),
                )
            isConversationSubpage(destination, source) ->
                return artifactPreviewTransition(
                    WorkspacePageDirection.Pop,
                    source.opensImageViewer(),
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

private fun WorkspaceDetailPage.opensImageViewer(): Boolean =
    when (this) {
        is WorkspaceDetailPage.InlineArtifact -> opensImage
        is WorkspaceDetailPage.DraftPreview -> visit.target is ChatDraftPreviewTarget.Images
        else -> false
    }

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
        is WorkspaceDetailPage.DraftPreview -> main.key == destination.ownerKey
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
 * Transient pending return signal delivered to the active artifact document after popping back from
 * a linked source chat. Route-level [ArtifactDocumentChatOrigin] state lives directly on
 * [ai.okou.android.state.ArtifactsDestination] and [ai.okou.android.state.ConversationLinkReturn].
 */
internal class ArtifactChatReturnState : ArtifactChatReturnChannel {
    override var pending by mutableStateOf<ArtifactChatReturn?>(null)
        private set

    fun completeReturn(
        origin: ArtifactDocumentChatOrigin?,
        chatUnavailable: Boolean = false,
        fallbackArtifactId: String? = null,
    ): Boolean {
        if (origin != null) {
            pending =
                ArtifactChatReturn(
                    artifactId = origin.artifactId,
                    revision = origin.revision,
                    openingFocus = origin.openingFocus,
                    chatUnavailable = chatUnavailable,
                )
            return true
        }
        if (chatUnavailable && fallbackArtifactId != null) {
            pending =
                ArtifactChatReturn(
                    artifactId = fallbackArtifactId,
                    chatUnavailable = true,
                )
            return true
        }
        pending = null
        return false
    }

    fun clearPending() {
        pending = null
    }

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
                if (current.openingFocus != null) current.copy(chatUnavailable = false) else null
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
    val draftPreviewVisit: ChatDraftPreviewVisit?,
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
