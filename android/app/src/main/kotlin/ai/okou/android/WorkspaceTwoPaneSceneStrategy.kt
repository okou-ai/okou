package ai.okou.android

import ai.okou.android.artifacts.artifactPreviewTransition
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.scene.Scene
import androidx.navigation3.scene.SceneStrategy
import androidx.navigation3.scene.SceneStrategyScope
import androidx.navigation3.scene.SinglePaneSceneStrategy

internal enum class WorkspacePane(val start: Boolean) {
    Start(true),
    ContextualHub(true),
    Detail(false),
    HubDetail(false),
    ExpandedCode(false),
    ImagePreview(false),
}

internal class WorkspacePaneBack(val previous: WorkspacePane, val onBack: () -> Unit)

internal sealed interface WorkspacePaneEntry {
    val pane: WorkspacePane
    val composerKey: String?
    val wide: Boolean
    val contentKey: String

    data class List(
        override val pane: WorkspacePane,
        override val composerKey: String?,
        override val wide: Boolean,
    ) : WorkspacePaneEntry {
        override val contentKey: String
            get() = if (pane == WorkspacePane.ContextualHub) "contextual_hub" else "list"
    }

    data class Detail(
        override val pane: WorkspacePane,
        override val composerKey: String?,
        override val wide: Boolean,
    ) : WorkspacePaneEntry {
        override val contentKey: String
            get() =
                if (
                    !wide &&
                        (pane == WorkspacePane.HubDetail || pane == WorkspacePane.ImagePreview)
                ) {
                    "hub_detail"
                } else {
                    "detail"
                }
    }

    data class ExpandedCode(override val composerKey: String?) : WorkspacePaneEntry {
        override val pane: WorkspacePane
            get() = WorkspacePane.ExpandedCode

        override val wide: Boolean
            get() = true

        override val contentKey: String
            get() = "expanded_code"
    }
}

internal class WideDetailExpandHost {
    private var activeTokens by mutableStateOf<Set<Any>>(emptySet())

    val expanded: Boolean
        get() = activeTokens.isNotEmpty()

    fun acquire(): Any = Any().also { token -> activeTokens = activeTokens + token }

    fun release(token: Any) {
        if (token in activeTokens) activeTokens = activeTokens - token
    }
}

internal val LocalWideDetailExpandHost = compositionLocalOf<WideDetailExpandHost?> { null }

private class WideListFocusPresence {
    var hasFocus = false
}

private val WidePaneHitTarget = Modifier.pointerInput(Unit) {}

internal class WorkspaceTwoPaneScene(
    override val key: WorkspacePane,
    val listWidth: Int,
    private val listEntry: NavEntry<WorkspacePaneEntry>,
    private val detailEntry: NavEntry<WorkspacePaneEntry>?,
    override val previousEntries: List<NavEntry<WorkspacePaneEntry>>,
    private val expandHost: WideDetailExpandHost,
    private val isPaneActive: (WorkspacePane) -> Boolean,
) : Scene<WorkspacePaneEntry> {
    override val entries: List<NavEntry<WorkspacePaneEntry>> = listOfNotNull(listEntry, detailEntry)

    override val content: @Composable () -> Unit = {
        val detailExpanded = detailEntry != null && isPaneActive(key) && expandHost.expanded
        Box(Modifier.fillMaxSize()) {
            val listFocus = LocalFocusManager.current
            val listFocusPresence = remember { WideListFocusPresence() }
            LaunchedEffect(detailExpanded) {
                if (detailExpanded && listFocusPresence.hasFocus) {
                    listFocus.clearFocus(force = true)
                }
            }
            val listModifier =
                Modifier.width((listWidth - 1).dp)
                    .fillMaxHeight()
                    .align(Alignment.CenterStart)
                    .then(
                        if (detailExpanded) {
                            Modifier.clearAndSetSemantics { hideFromAccessibility() }
                        } else {
                            Modifier
                        },
                    )
                    .onFocusChanged { listFocusPresence.hasFocus = it.hasFocus }
                    .focusProperties {
                        canFocus = false
                        if (detailExpanded) onEnter = { cancelFocusChange() }
                    }
                    .focusGroup()
            Box(listModifier) {
                listEntry.Content()
                if (detailExpanded) {
                    Spacer(Modifier.matchParentSize().then(WidePaneHitTarget))
                }
            }
            if (!detailExpanded) {
                VerticalDivider(
                    modifier = Modifier.align(Alignment.CenterStart).offset(x = (listWidth - 1).dp),
                    color = MaterialTheme.colorScheme.outlineVariant,
                )
            }
            if (detailEntry != null) {
                val detailModifier =
                    Modifier.fillMaxSize()
                        .padding(start = if (detailExpanded) 0.dp else listWidth.dp)
                        .then(if (detailExpanded) WidePaneHitTarget else Modifier)
                Box(detailModifier) { detailEntry.Content() }
            }
        }
    }

    override fun equals(other: Any?): Boolean =
        this === other ||
            (other is WorkspaceTwoPaneScene &&
                key == other.key &&
                listWidth == other.listWidth &&
                entries == other.entries &&
                previousEntries == other.previousEntries)

    override fun hashCode(): Int {
        var result = key.hashCode()
        result = 31 * result + listWidth
        result = 31 * result + entries.hashCode()
        result = 31 * result + previousEntries.hashCode()
        return result
    }
}

internal class WorkspaceTwoPaneSceneStrategy(
    private val listWidth: Int?,
    private val expandHost: WideDetailExpandHost,
    private val isPaneActive: (WorkspacePane) -> Boolean = { true },
) : SceneStrategy<WorkspacePaneEntry> {
    override fun SceneStrategyScope<WorkspacePaneEntry>.calculateScene(
        entries: List<NavEntry<WorkspacePaneEntry>>,
    ): Scene<WorkspacePaneEntry>? {
        val width = listWidth ?: return null
        val topEntry = entries.lastOrNull() ?: return null
        return when (val topRoute = topEntry.okouNavRoute()) {
            is WorkspacePaneEntry.Detail -> {
                if (!topRoute.wide) return null
                val previousEntry = entries.dropLast(1).lastOrNull() ?: return null
                val previousRoute = previousEntry.okouNavRoute() as? WorkspacePaneEntry.List
                if (
                    previousRoute == null ||
                        !previousRoute.wide ||
                        previousRoute.pane != topRoute.pane
                ) {
                    return null
                }
                WorkspaceTwoPaneScene(
                    key = previousRoute.pane,
                    listWidth = width,
                    listEntry = previousEntry,
                    detailEntry = topEntry,
                    previousEntries = entries.dropLast(2),
                    expandHost = expandHost,
                    isPaneActive = isPaneActive,
                )
            }
            is WorkspacePaneEntry.List -> {
                if (!topRoute.wide) return null
                WorkspaceTwoPaneScene(
                    key = topRoute.pane,
                    listWidth = width,
                    listEntry = topEntry,
                    detailEntry = null,
                    previousEntries = entries.dropLast(1),
                    expandHost = expandHost,
                    isPaneActive = isPaneActive,
                )
            }
            is WorkspacePaneEntry.ExpandedCode,
            null -> null
        }
    }
}

@Composable
internal fun WorkspaceTwoPaneLayout(
    listWidth: Int?,
    showList: Boolean,
    showDetail: Boolean,
    modifier: Modifier = Modifier,
    contextualHub: Boolean = false,
    hubDetail: Boolean = false,
    hubImagePreview: Boolean = false,
    composerKey: String? = null,
    showingFullCode: Boolean = false,
    animateNavigation: Boolean = true,
    predictiveBack: WorkspacePaneBack? = null,
    expandedCodeContent: (@Composable (Modifier) -> Unit)? = null,
    list: @Composable (Modifier) -> Unit,
    detail: @Composable (Modifier) -> Unit,
) {
    val expandedCode =
        listWidth != null && showingFullCode && !showList && expandedCodeContent != null
    val pane =
        when {
            expandedCode -> WorkspacePane.ExpandedCode
            showList && contextualHub -> WorkspacePane.ContextualHub
            showList -> WorkspacePane.Start
            hubDetail && hubImagePreview -> WorkspacePane.ImagePreview
            hubDetail -> WorkspacePane.HubDetail
            else -> WorkspacePane.Detail
        }
    val backStack =
        buildWorkspacePaneBackStack(
            listWidth = listWidth,
            pane = pane,
            showDetail = showDetail,
            composerKey = composerKey,
            previousPane = predictiveBack?.previous,
            contextualHub = contextualHub,
        )
    val expandHost = remember { WideDetailExpandHost() }
    val currentPaneState = rememberUpdatedState(pane)
    val twoPaneSceneStrategy =
        remember(listWidth, expandHost) {
            WorkspaceTwoPaneSceneStrategy(listWidth, expandHost) { candidate ->
                currentPaneState.value == candidate
            }
        }
    val sceneStrategies =
        remember(twoPaneSceneStrategy) {
            listOf(twoPaneSceneStrategy, SinglePaneSceneStrategy<WorkspacePaneEntry>())
        }
    OkouNavDisplay(
        backStack = backStack,
        modifier = modifier.fillMaxSize(),
        enabled = animateNavigation,
        contentKey = WorkspacePaneEntry::contentKey,
        onBack = predictiveBack?.onBack,
        // Keep the pane mounted when switching chats or detail modes, but retire the old gesture.
        backVisitKey = pane to composerKey,
        pauseOnDrag = hubDetail,
        sceneStrategies = sceneStrategies,
        transition = { from, to ->
            when {
                from.wide != to.wide -> null
                listWidth == null -> workspacePhoneTransition(from, to)
                from.pane == WorkspacePane.ExpandedCode &&
                    to.pane == WorkspacePane.Start &&
                    !showingFullCode -> WorkspacePageTransition(WorkspacePageDirection.Pop)
                else -> null
            }
        },
    ) { entry ->
        val active = entry.pane == pane
        when (entry) {
            is WorkspacePaneEntry.ExpandedCode -> {
                val codeContent = retainLivePageContent(active, expandedCodeContent)
                codeContent?.invoke(Modifier.fillMaxSize())
            }
            is WorkspacePaneEntry.List -> {
                val listContent = retainLivePageContent(active, list)
                listContent(Modifier.fillMaxSize())
            }
            is WorkspacePaneEntry.Detail -> {
                val detailContent = retainLivePageContent(active, detail)
                CompositionLocalProvider(LocalWideDetailExpandHost provides expandHost) {
                    detailContent(Modifier.fillMaxSize())
                }
            }
        }
    }
}

internal fun buildWorkspacePaneBackStack(
    listWidth: Int?,
    pane: WorkspacePane,
    showDetail: Boolean,
    composerKey: String?,
    previousPane: WorkspacePane?,
    contextualHub: Boolean = false,
): List<WorkspacePaneEntry> {
    if (listWidth == null) {
        val current = compactPaneEntry(pane, composerKey)
        val stack = buildList {
            when {
                pane == WorkspacePane.ContextualHub &&
                    (previousPane == null || previousPane == WorkspacePane.Detail) -> {
                    add(compactPaneEntry(WorkspacePane.Start, composerKey))
                    add(compactPaneEntry(WorkspacePane.Detail, composerKey))
                }
                (pane == WorkspacePane.HubDetail || pane == WorkspacePane.ImagePreview) &&
                    (previousPane == WorkspacePane.ContextualHub ||
                        (previousPane == null && contextualHub)) -> {
                    add(compactPaneEntry(WorkspacePane.Start, composerKey))
                    add(compactPaneEntry(WorkspacePane.Detail, composerKey))
                    add(compactPaneEntry(WorkspacePane.ContextualHub, composerKey))
                }
                pane == WorkspacePane.Detail && previousPane == null ->
                    add(compactPaneEntry(WorkspacePane.Start, composerKey))
                (pane == WorkspacePane.HubDetail || pane == WorkspacePane.ImagePreview) &&
                    previousPane == null -> add(compactPaneEntry(WorkspacePane.Start, composerKey))
                previousPane != null -> add(compactPaneEntry(previousPane, composerKey))
            }
            add(current)
        }
        return deduplicateBackStack(stack, WorkspacePaneEntry::contentKey)
    }
    if (pane == WorkspacePane.ExpandedCode) {
        val previous = previousPane?.takeIf { it.start }
        return if (previous != null) {
            listOf(
                WorkspacePaneEntry.List(previous, composerKey, wide = true),
                WorkspacePaneEntry.Detail(previous, composerKey, wide = true),
                WorkspacePaneEntry.ExpandedCode(composerKey),
            )
        } else {
            listOf(WorkspacePaneEntry.ExpandedCode(composerKey))
        }
    }
    return if (pane.start) {
        buildList {
            add(WorkspacePaneEntry.List(pane, composerKey, wide = true))
            if (showDetail) {
                add(WorkspacePaneEntry.Detail(pane, composerKey, wide = true))
            }
        }
    } else {
        listOf(WorkspacePaneEntry.Detail(pane, composerKey, wide = true))
    }
}

private fun compactPaneEntry(pane: WorkspacePane, composerKey: String?): WorkspacePaneEntry =
    when {
        pane == WorkspacePane.ExpandedCode -> WorkspacePaneEntry.ExpandedCode(composerKey)
        pane.start -> WorkspacePaneEntry.List(pane, composerKey, wide = false)
        else -> WorkspacePaneEntry.Detail(pane, composerKey, wide = false)
    }

internal fun workspacePhoneTransition(
    from: WorkspacePaneEntry,
    to: WorkspacePaneEntry,
): WorkspacePageTransition? {
    if (from.wide || to.wide) return null
    val direction =
        when {
            from.pane == WorkspacePane.Detail && to.pane == WorkspacePane.ContextualHub ->
                WorkspacePageDirection.Push
            from.pane == WorkspacePane.ContextualHub && to.pane == WorkspacePane.Detail -> {
                // A search result can leave the contextual hub for a different conversation.
                if (from.composerKey == null || from.composerKey != to.composerKey) return null
                WorkspacePageDirection.Pop
            }
            from.pane.start == to.pane.start -> return null
            from.pane.start -> WorkspacePageDirection.Push
            else -> WorkspacePageDirection.Pop
        }
    return artifactPreviewTransition(
        direction,
        from.pane == WorkspacePane.ImagePreview || to.pane == WorkspacePane.ImagePreview,
    )
}
