package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LivePageHost
import ai.okou.android.LivePredictiveBackSpec
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.WorkspacePageDirection
import ai.okou.android.chat.ChatArtifactActions
import ai.okou.android.chat.ChatDiagramViewer
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationCodeActions
import ai.okou.android.chat.ConversationCodeSource
import ai.okou.android.chat.ConversationCodeTarget
import ai.okou.android.chat.ConversationCodeVisit
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.ConversationLinkActions
import ai.okou.android.chat.ConversationMermaidRenderer
import ai.okou.android.chat.FullCodePage
import ai.okou.android.chat.LocalConversationMermaidRenderer
import ai.okou.android.chat.MermaidDiagramVisit
import ai.okou.android.chat.rememberFullCodePageState
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.openMailLink
import ai.okou.android.openWebLink
import ai.okou.android.retainLivePageContent
import ai.okou.android.state.ArtifactPreviewPageHistory
import ai.okou.android.state.rememberArtifactPageHolder
import ai.okou.android.state.rememberArtifactPageState
import ai.okou.android.state.rememberImageViewerExpanded
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.concurrent.atomic.AtomicLong
import okio.ByteString

internal const val MaxArtifactDocumentDepth = 16

private val nextDocumentLayerNumber = AtomicLong(1L)

internal data class ArtifactDocumentActions(
    val media: ChatArtifactActions,
    val links: ConversationLinkActions,
    val code: ConversationCodeActions,
) {
    val restoring: Boolean
        get() = media.restoreKey != null || code.returning != null
}

internal sealed interface ArtifactDocumentLayer {
    val layerId: Long
    val openerArtifactId: String
    val openerRevision: ByteString
    val openingFocus: String
    val initiallyExpanded: Boolean

    data class Visit(
        override val openerArtifactId: String,
        override val openerRevision: ByteString,
        override val openingFocus: String,
        val visit: ArtifactPreviewVisit,
        override val initiallyExpanded: Boolean,
        override val layerId: Long = nextDocumentLayerNumber.getAndIncrement(),
    ) : ArtifactDocumentLayer

    data class Diagram(
        override val openerArtifactId: String,
        override val openerRevision: ByteString,
        override val openingFocus: String,
        val diagram: MermaidDiagramVisit,
        val description: String,
        override val initiallyExpanded: Boolean,
        override val layerId: Long = nextDocumentLayerNumber.getAndIncrement(),
    ) : ArtifactDocumentLayer

    data class FullCode(
        override val openerArtifactId: String,
        override val openerRevision: ByteString,
        override val openingFocus: String,
        val target: ConversationCodeTarget,
        val previewOffsetPx: Int,
        override val initiallyExpanded: Boolean,
        override val layerId: Long = nextDocumentLayerNumber.getAndIncrement(),
    ) : ArtifactDocumentLayer
}

internal data class ArtifactDocumentReturn(
    val depth: Int,
    val artifactId: String,
    val revision: ByteString?,
    val openingFocus: String?,
    val fromSourceButton: Boolean = false,
)

internal data class ArtifactDocumentCodeReturn(
    val depth: Int,
    val artifactId: String,
    val revision: ByteString,
    val visit: ConversationCodeVisit,
)

internal data class ArtifactDocumentUnavailable(val depth: Int, val artifactId: String)

/** Flat bounded stack for readers, viewers and linked artifacts opened from Markdown documents. */
internal class ArtifactDocumentStack {
    var layers by mutableStateOf<List<ArtifactDocumentLayer>>(emptyList())
        private set

    var pendingReturn by mutableStateOf<ArtifactDocumentReturn?>(null)
        private set

    var pendingCodeReturn by mutableStateOf<ArtifactDocumentCodeReturn?>(null)
        private set

    var unavailableChat by mutableStateOf<ArtifactDocumentUnavailable?>(null)
        private set

    val layerHistory = ArtifactPreviewPageHistory()

    val top: ArtifactDocumentLayer?
        get() = layers.lastOrNull()

    val hasState: Boolean
        get() =
            layers.isNotEmpty() ||
                pendingReturn != null ||
                pendingCodeReturn != null ||
                unavailableChat != null

    val topVisit: ArtifactPreviewVisit?
        get() =
            layers
                .lastOrNull { it is ArtifactDocumentLayer.Visit }
                ?.let { (it as ArtifactDocumentLayer.Visit).visit }

    fun ancestorDocumentIds(): MutableSet<String> =
        layers.mapTo(mutableSetOf()) { it.openerArtifactId }

    fun push(depth: Int, layer: ArtifactDocumentLayer): Boolean {
        if (depth != layers.size) return false
        if (
            layer is ArtifactDocumentLayer.Visit &&
                !layer.visit.imagesOnly &&
                layers.size >= MaxArtifactDocumentDepth
        ) {
            return false
        }
        pendingReturn = null
        pendingCodeReturn = null
        unavailableChat = null
        layers = layers + layer
        return true
    }

    fun pop(): ArtifactDocumentLayer? {
        val popped = layers.lastOrNull() ?: return null
        val nextDepth = layers.size - 1
        layers = layers.dropLast(1)
        unavailableChat = null
        when (popped) {
            is ArtifactDocumentLayer.FullCode -> {
                pendingReturn = null
                pendingCodeReturn =
                    ArtifactDocumentCodeReturn(
                        depth = nextDepth,
                        artifactId = popped.openerArtifactId,
                        revision = popped.openerRevision,
                        visit =
                            ConversationCodeVisit(
                                popped.openerArtifactId,
                                popped.target,
                                anchor = null,
                                previewOffsetPx = popped.previewOffsetPx,
                            ),
                    )
            }
            is ArtifactDocumentLayer.Visit,
            is ArtifactDocumentLayer.Diagram -> {
                pendingCodeReturn = null
                pendingReturn =
                    ArtifactDocumentReturn(
                        depth = nextDepth,
                        artifactId = popped.openerArtifactId,
                        revision = popped.openerRevision,
                        openingFocus = popped.openingFocus,
                    )
            }
        }
        return popped
    }

    fun openChat(
        depth: Int,
        artifactId: String,
        revision: ByteString,
        openingFocus: String,
    ): Boolean {
        if (depth != layers.size) return false
        pendingCodeReturn = null
        unavailableChat = null
        pendingReturn =
            ArtifactDocumentReturn(
                depth = depth,
                artifactId = artifactId,
                revision = revision,
                openingFocus = openingFocus,
                fromSourceButton = false,
            )
        return true
    }

    fun openSourceChat(depth: Int, artifactId: String) {
        if (depth != layers.size) return
        pendingCodeReturn = null
        unavailableChat = null
        pendingReturn =
            ArtifactDocumentReturn(
                depth = depth,
                artifactId = artifactId,
                revision = null,
                openingFocus = null,
                fromSourceButton = true,
            )
    }

    fun reportChatUnavailable(): Boolean {
        val current = pendingReturn ?: return false
        if (current.depth != layers.size) return false
        unavailableChat = ArtifactDocumentUnavailable(current.depth, current.artifactId)
        return true
    }

    fun consumeChatUnavailable(depth: Int, artifactId: String) {
        if (unavailableChat == ArtifactDocumentUnavailable(depth, artifactId)) {
            unavailableChat = null
        }
    }

    fun hasPendingReturn(depth: Int, artifactId: String): Boolean =
        pendingReturn?.let {
            !it.fromSourceButton && it.depth == depth && it.artifactId == artifactId
        } == true ||
            pendingCodeReturn?.let { it.depth == depth && it.artifactId == artifactId } == true

    fun finishReturn(returning: ArtifactDocumentReturn?) {
        if (returning != null && pendingReturn == returning) pendingReturn = null
    }

    fun finishCodeReturn(depth: Int, visit: ConversationCodeVisit) {
        val current = pendingCodeReturn ?: return
        if (current.depth == depth && current.visit == visit) pendingCodeReturn = null
    }

    fun clearPendingForOtherArtifact(depth: Int, artifactId: String?) {
        if (pendingReturn?.let { it.depth == depth && it.artifactId != artifactId } == true) {
            pendingReturn = null
        }
        if (pendingCodeReturn?.let { it.depth == depth && it.artifactId != artifactId } == true) {
            pendingCodeReturn = null
        }
        if (unavailableChat?.let { it.depth == depth && it.artifactId != artifactId } == true) {
            unavailableChat = null
        }
    }

    fun reconcile(
        artifactId: String,
        markdownRevision: ByteString?,
        hasContent: Boolean,
        unavailable: Boolean,
    ): List<ArtifactDocumentLayer> {
        val cutIndex = layers.indexOfFirst { layer ->
            layer.openerArtifactId == artifactId &&
                (unavailable || (hasContent && layer.openerRevision != markdownRevision))
        }
        val removed =
            if (cutIndex >= 0) {
                val dropped = layers.subList(cutIndex, layers.size).toList()
                layers = layers.subList(0, cutIndex).toList()
                dropped
            } else emptyList()
        val currentReturn = pendingReturn
        if (currentReturn != null) {
            val truncated = currentReturn.depth > layers.size
            val invalidated =
                currentReturn.artifactId == artifactId &&
                    (unavailable ||
                        (currentReturn.revision != null &&
                            hasContent &&
                            currentReturn.revision != markdownRevision))
            if (truncated || invalidated) pendingReturn = null
        }
        val currentCode = pendingCodeReturn
        if (currentCode != null) {
            val truncated = currentCode.depth > layers.size
            val invalidated =
                currentCode.artifactId == artifactId &&
                    (unavailable || (hasContent && currentCode.revision != markdownRevision))
            if (truncated || invalidated) pendingCodeReturn = null
        }
        val currentUnavailable = unavailableChat
        if (
            currentUnavailable != null &&
                (currentUnavailable.depth > layers.size ||
                    (currentUnavailable.artifactId == artifactId && unavailable))
        ) {
            unavailableChat = null
        }
        return removed
    }

    fun invalidate(ids: Set<String>): List<ArtifactDocumentLayer> {
        if (ids.isEmpty()) return emptyList()
        val cutIndex = layers.indexOfFirst { it.openerArtifactId in ids }
        val removed =
            if (cutIndex >= 0) {
                val dropped = layers.subList(cutIndex, layers.size).toList()
                layers = layers.subList(0, cutIndex).toList()
                dropped
            } else emptyList()
        if (pendingReturn?.let { it.depth > layers.size || it.artifactId in ids } == true) {
            pendingReturn = null
        }
        if (pendingCodeReturn?.let { it.depth > layers.size || it.artifactId in ids } == true) {
            pendingCodeReturn = null
        }
        if (unavailableChat?.let { it.depth > layers.size || it.artifactId in ids } == true) {
            unavailableChat = null
        }
        return removed
    }

    fun clear(): List<ArtifactDocumentLayer> {
        val removed = layers
        layers = emptyList()
        pendingReturn = null
        pendingCodeReturn = null
        unavailableChat = null
        return removed
    }
}

internal fun artifactDocumentImageScope(id: String): String = "document:$id"

private const val RootDocumentLayerKey = 0L

private fun ArtifactDocumentLayer?.usesImageTransition(): Boolean =
    when (this) {
        is ArtifactDocumentLayer.Diagram -> !initiallyExpanded
        is ArtifactDocumentLayer.Visit -> visit.opensImage && !initiallyExpanded
        is ArtifactDocumentLayer.FullCode,
        null -> false
    }

/** Single flat navigation host for readers, viewers and linked artifacts above one root preview. */
@Composable
internal fun ArtifactDocumentHost(
    model: ArtifactCatalogModel,
    wide: Boolean,
    threads: List<ConfirmedChat>,
    onSource: ((ConversationLink.Chat) -> Unit)?,
    root: @Composable () -> Unit,
) {
    val interactive = LocalDestinationInteractive.current
    val stack = retainLivePageContent(interactive, model.documentStack)
    val layers = retainLivePageContent(interactive, stack.layers)
    val currentLayer = layers.lastOrNull()
    val destination = currentLayer?.layerId ?: RootDocumentLayerKey
    val previous =
        when {
            layers.isEmpty() -> null
            layers.size == 1 -> RootDocumentLayerKey
            else -> layers[layers.size - 2].layerId
        }
    val back = { model.popDocumentLayer() }
    val rootReading = rememberArtifactPageHolder()
    // Retain layer metadata while LivePageHost animates an exiting layer out.
    val retainedLayers = remember(stack) { mutableMapOf<Long, Pair<Int, ArtifactDocumentLayer>>() }
    val activeKeys = remember(stack) { mutableSetOf<Long>() }
    for ((index, layer) in layers.withIndex()) {
        retainedLayers[layer.layerId] = (index + 1) to layer
    }
    stack.layerHistory.Content { pushedReading ->
        SideEffect {
            val staleKeys =
                retainedLayers.keys.filter { key ->
                    key !in activeKeys && layers.none { it.layerId == key }
                }
            for (staleKey in staleKeys) {
                retainedLayers.remove(staleKey)
                pushedReading.removeState(staleKey)
            }
        }
        LivePageHost(
            destination,
            currentWindowSizeDp(),
            Modifier.fillMaxSize(),
            pauseOnDrag = true,
            predictiveBack = if (previous != null) LivePredictiveBackSpec(previous, back) else null,
            transition = { from, to ->
                val fromEntry = retainedLayers[from]
                val toEntry = retainedLayers[to]
                val fromDepth = fromEntry?.first ?: 0
                val toDepth = toEntry?.first ?: 0
                when {
                    toDepth > fromDepth ->
                        artifactPreviewTransition(
                            WorkspacePageDirection.Push,
                            toEntry?.second.usesImageTransition(),
                        )
                    toDepth < fromDepth ->
                        artifactPreviewTransition(
                            WorkspacePageDirection.Pop,
                            fromEntry?.second.usesImageTransition(),
                        )
                    else -> null
                }
            },
        ) { pageKey ->
            if (pageKey == RootDocumentLayerKey) {
                rootReading.SaveableStateProvider("root") { root() }
            } else {
                val entry = retainedLayers[pageKey] ?: return@LivePageHost
                val (depth, layer) = entry
                DisposableEffect(stack, pageKey) {
                    activeKeys.add(pageKey)
                    onDispose {
                        activeKeys.remove(pageKey)
                        if (stack.layers.none { it.layerId == pageKey }) {
                            retainedLayers.remove(pageKey)
                            pushedReading.removeState(pageKey)
                        }
                    }
                }
                pushedReading.SaveableStateProvider(pageKey) {
                    when (layer) {
                        is ArtifactDocumentLayer.FullCode -> {
                            val state by model.state.collectAsStateWithLifecycle()
                            val preview = state.preview(layer.openerArtifactId)
                            val document = (preview?.content as? ArtifactContent.Text)?.markdown
                            val code = document?.codeAt(layer.target)
                            val retire = code == null && preview?.problem != null
                            LaunchedWhenInteractive(retire) {
                                if (retire && stack.top === layer) back()
                            }
                            val source =
                                retainLivePageContent(LocalDestinationInteractive.current, code)
                            DocumentCodePage(
                                source,
                                wide,
                                layer.initiallyExpanded,
                                back,
                            )
                        }
                        is ArtifactDocumentLayer.Diagram -> {
                            ChatDiagramViewer(
                                layer.diagram,
                                layer.description,
                                wide,
                                back,
                                current = { stack.top === layer },
                                initiallyExpanded = layer.initiallyExpanded,
                            )
                        }
                        is ArtifactDocumentLayer.Visit -> {
                            val pageState = rememberArtifactPageState()
                            ArtifactPreviewSequence(
                                model = model,
                                visit = layer.visit,
                                wide = wide,
                                onBack = back,
                                backLabel = R.string.artifact_return_preview,
                                page = pageState,
                                saveLauncher = rememberArtifactSaveLauncher(model, pageState),
                                threads = threads,
                                onSource = onSource,
                                initiallyExpanded = layer.initiallyExpanded,
                                depth = depth,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun rememberDocumentActions(
    model: ArtifactCatalogModel,
    id: String,
    depth: Int,
    revision: ByteString,
    expanded: Boolean,
    export: ArtifactExportControls,
    threads: List<ConfirmedChat>,
    onSource: ((ConversationLink.Chat) -> Unit)?,
    active: Boolean,
): ArtifactDocumentActions {
    val context = LocalContext.current
    val sharedMermaid = LocalConversationMermaidRenderer.current
    val mermaid =
        sharedMermaid
            ?: remember(context.applicationContext) {
                ConversationMermaidRenderer(context.applicationContext)
            }
    val interactive = active && LocalDestinationInteractive.current
    val latestInteractive by rememberUpdatedState(interactive)
    val latestExpanded by rememberUpdatedState(expanded)
    val stack = model.documentStack
    val returning =
        stack.pendingReturn?.takeIf {
            interactive &&
                !it.fromSourceButton &&
                it.depth == depth &&
                it.artifactId == id &&
                it.revision == revision
        }
    val returningCode =
        stack.pendingCodeReturn
            ?.takeIf {
                interactive && it.depth == depth && it.artifactId == id && it.revision == revision
            }
            ?.visit
    fun failure(message: Int) {
        export.onLinkCopyFeedback(CopyFeedbackNotice(message, isError = true))
    }
    val restore = returning?.openingFocus
    val restored = { stack.finishReturn(returning) }
    fun open(visit: ArtifactPreviewVisit, focus: String) {
        if (!latestInteractive) return
        if (model.openDocumentVisit(depth, id, focus, visit, latestExpanded)) {
            export.leavePreview()
        } else {
            failure(R.string.artifact_link_unavailable)
        }
    }
    fun openArtifact(item: MessageArtifact, focus: String) {
        if (!latestInteractive) return
        val destination = item.previewLink
        if (destination == id) {
            failure(R.string.artifact_link_unavailable)
            return
        }
        val entry = ArtifactItem(destination, item.defaultTitle, item.kind, null).previewEntry()
        open(ArtifactPreviewVisit(null, listOf(entry), 0), focus)
    }
    fun artifact(link: String, focus: String) {
        if (!latestInteractive) return
        val item = model.parseArtifact(link)
        if (item == null) {
            failure(R.string.artifact_link_unavailable)
            return
        }
        openArtifact(item, focus)
    }
    return ArtifactDocumentActions(
        ChatArtifactActions(
            open = ::artifact,
            openPreview = ::open,
            openInlineImage = { _, focus ->
                if (
                    latestInteractive && model.openDocumentImages(depth, id, focus, latestExpanded)
                ) {
                    export.leavePreview()
                }
            },
            openInlineVideo = { _, focus ->
                if (
                    latestInteractive &&
                        model.openDocumentImages(depth, id, focus, latestExpanded, autoPlay = true)
                ) {
                    export.leavePreview()
                }
            },
            restoreKey = restore,
            restored = restored,
            images = model.inlineImages,
            threadId = artifactDocumentImageScope(id),
        ),
        ConversationLinkActions(
            open = { link, focus ->
                if (!latestInteractive) return@ConversationLinkActions
                when (link) {
                    is ConversationLink.Web -> {
                        val destination = model.parseArtifact(link)
                        if (destination != null) openArtifact(destination, focus)
                        else if (!openWebLink(context, link.url)) export.onBrowserLaunchFailure()
                    }
                    is ConversationLink.Chat -> {
                        if (
                            onSource != null &&
                                threads.any { it.id == link.threadId && it.hidden != true } &&
                                model.openDocumentChat(depth, id, focus)
                        ) {
                            export.leavePreview()
                            onSource(link)
                        } else failure(R.string.conversation_link_unavailable)
                    }
                    is ConversationLink.Mail ->
                        if (!openMailLink(context, link.uri)) failure(R.string.mail_app_unavailable)
                    is ConversationLink.Workflow -> failure(R.string.conversation_link_unavailable)
                }
            },
            restoreKey = restore,
            restored = restored,
        ),
        ConversationCodeActions(
            open = { target, offset ->
                if (
                    latestInteractive &&
                        model.openDocumentFullCode(depth, id, target, offset, latestExpanded)
                ) {
                    export.leavePreview()
                }
            },
            returning = returningCode,
            restored = { visit -> stack.finishCodeReturn(depth, visit) },
            feedback = export.onLinkCopyFeedback,
            mermaid = mermaid,
        ),
    )
}

@Composable
private fun DocumentCodePage(
    source: ConversationCodeSource?,
    wide: Boolean,
    initiallyExpanded: Boolean,
    back: () -> Unit,
) {
    var expanded by rememberImageViewerExpanded(initiallyExpanded)
    // The expanded viewer has its own Dialog composition. Keep the reader above both windows.
    val state = rememberFullCodePageState()
    ImageViewerSurface(
        wide,
        expanded,
        {
            state.beforeMove()
            expanded = it
        },
        back,
        toolbar = { _, _ -> },
    ) { modifier ->
        Box(modifier.fillMaxSize()) {
            FullCodePage(
                source,
                wide,
                expanded,
                back,
                expand = { expanded = !expanded },
                state = state,
            )
        }
    }
}
