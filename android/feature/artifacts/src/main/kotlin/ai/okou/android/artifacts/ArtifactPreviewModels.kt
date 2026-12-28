package ai.okou.android.artifacts

import ai.okou.android.chat.ConversationCodeSource
import ai.okou.android.chat.ConversationCodeTarget
import ai.okou.android.chat.MermaidDiagramVisit
import ai.okou.android.state.ArtifactPreviewPageHistory
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextStyle
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import okio.ByteString

private val nextDocumentOverlayNumber = AtomicLong(1L)

interface ArtifactCatalogCache {
    suspend fun loadArtifactCatalog(threadId: String): ConfirmedArtifactCatalog?

    suspend fun saveArtifactCatalog(
        threadId: String,
        snapshot: ConfirmedArtifactCatalog,
        appendedTo: ConfirmedArtifactCatalog?,
    )

    suspend fun deleteArtifactCatalog(threadId: String? = null)

    suspend fun invalidateArtifactCatalogs(ids: Set<String>)

    suspend fun loadRelatedResources(threadId: String): ConfirmedRelatedChats?

    suspend fun saveRelatedResources(threadId: String, data: ConfirmedRelatedChats?)

    suspend fun loadWorkflowResources(): ConfirmedWorkflowResources?

    suspend fun saveWorkflowResources(data: ConfirmedWorkflowResources?)

    suspend fun deleteRelatedResources(threadId: String?)
}

data class ArtifactCatalogChange(
    override val resync: Boolean = false,
    override val list: Boolean = false,
    override val messageThreads: Set<String> = emptySet(),
    override val artifactThreads: Set<String> = emptySet(),
    override val workflowThreads: Set<String> = emptySet(),
) : ArtifactCatalogChanges

interface ArtifactMarkdownContent {
    val revision: ByteString
    val images: List<Pair<String, ArtifactPreviewEntry>>
    val hasInlineMedia: Boolean
    val hasHtmlPreviews: Boolean

    fun codeAt(target: ConversationCodeTarget): ConversationCodeSource?

    @Composable fun Content(style: TextStyle, actions: ArtifactDocumentActions?)
}

data class ArtifactPreviewEntry(
    val source: String,
    val description: String,
    val localFile: File? = null,
    val item: ArtifactItem? = null,
    val diagram: MermaidDiagramVisit? = null,
) {
    private val knownKind: ArtifactKind?
        get() = item?.kind ?: parsePreviewTarget(source).directKind

    val isVideo: Boolean
        get() = knownKind?.isVideoKind == true

    val isPdf: Boolean
        get() = knownKind == ArtifactKind.Pdf

    val isHosted: Boolean
        get() = knownKind?.isHostedWebKind == true

    val isImage: Boolean
        get() = knownKind == ArtifactKind.Image || (item == null && knownKind == null)

    val previewMode: ArtifactPreviewMode
        get() =
            when {
                isVideo -> ArtifactPreviewMode.Video
                isPdf -> ArtifactPreviewMode.Pdf
                isHosted -> ArtifactPreviewMode.HostedWeb
                isImage -> ArtifactPreviewMode.Image
                else -> ArtifactPreviewMode.Standard
            }
}

enum class ArtifactPreviewEdge {
    Idle,
    Loading,
    Failed,
    Denied,
}

class ArtifactPreviewMediaState(
    val opened: MutableState<Boolean> = mutableStateOf(false),
    val position: MutableLongState = mutableLongStateOf(0L),
    val speed: MutableFloatState = mutableFloatStateOf(1f),
    val muted: MutableState<Boolean> = mutableStateOf(false),
)

class ArtifactPreviewVisit(
    val threadId: String?,
    entries: List<ArtifactPreviewEntry>,
    start: Int,
    val query: ArtifactQuery? = null,
    cursor: String? = null,
    autoPlayInitial: Boolean = false,
    @param:StringRes val scopeTitleRes: Int? = null,
    val countMode: ViewerCountMode = ViewerCountMode.Visible,
) {
    private val mediaStates = mutableMapOf<String, ArtifactPreviewMediaState>()
    private val webScrollStates = mutableMapOf<String, MutableIntState>()
    val initialLink = entries[start].source
    val opensImage = entries[start].isImage
    internal val readingHistory = ArtifactPreviewPageHistory()
    var selectedIndex = start
    var entries by mutableStateOf(entries)
        private set

    // Fixed galleries can repeat a URL. Keep each occurrence's opening index across removals.
    private var originalIndices: List<Int>? = null
    private var autoPlayKey = if (autoPlayInitial) pageKey(start) else null

    internal fun pageKey(index: Int): Any =
        if (query == null) originalIndices?.get(index) ?: index else entries[index].source

    private val retired = mutableSetOf<String>()
    internal var removals by mutableStateOf(0)
        private set

    internal fun retire(ids: Set<String>) {
        retired.addAll(ids)
        if (entries[selectedIndex].source in ids) {
            denyAccess()
            return
        }
        if (entries.none { it.source in ids }) return
        val kept = entries.indices.filter { entries[it].source !in ids }
        if (query == null) originalIndices = kept.map { originalIndices?.get(it) ?: it }
        selectedIndex = kept.indexOf(selectedIndex)
        entries = kept.map(entries::get)
        removals++
    }

    var nextCursor by mutableStateOf(cursor)
        private set

    var edge by mutableStateOf(ArtifactPreviewEdge.Idle)
        private set

    internal var receivedPage by mutableStateOf<ArtifactPage?>(null)
        private set

    internal val imagesOnly: Boolean =
        (cursor == null || query?.filter == ArtifactFilter.Images) && entries.all { it.isImage }
    internal val canHostDocumentOverlay: Boolean =
        cursor != null || entries.any { !it.isImage && !it.isVideo }
    internal val hasPaging = entries.size > 1 || cursor != null

    internal fun mediaState(source: String): ArtifactPreviewMediaState =
        mediaStates.getOrPut(source) { ArtifactPreviewMediaState() }

    internal fun webScrollState(source: String): MutableIntState =
        webScrollStates.getOrPut(source) { mutableIntStateOf(0) }

    fun consumeInitialAutoPlay(index: Int): Boolean {
        if (autoPlayKey == null || pageKey(index) != autoPlayKey) return false
        autoPlayKey = null
        return true
    }

    internal fun beginAppend(): Boolean {
        if (edge != ArtifactPreviewEdge.Idle || receivedPage != null) return false
        edge = ArtifactPreviewEdge.Loading
        return true
    }

    internal fun receive(page: ArtifactPage) {
        receivedPage = page
    }

    internal fun applyAppend() {
        val page = receivedPage ?: return
        val ids = entries.mapTo(mutableSetOf()) { it.source }
        entries =
            entries +
                page.items
                    .filter {
                        it.kind != ArtifactKind.Unavailable && it.id !in retired && ids.add(it.id)
                    }
                    .map(ArtifactItem::previewEntry)
        nextCursor = page.nextCursor
        receivedPage = null
        edge = ArtifactPreviewEdge.Idle
    }

    internal fun failAppend() {
        edge = ArtifactPreviewEdge.Failed
    }

    internal fun denyAccess() {
        receivedPage = null
        edge = ArtifactPreviewEdge.Denied
    }

    internal fun cancelAppend() {
        if (edge == ArtifactPreviewEdge.Loading && receivedPage == null) {
            edge = ArtifactPreviewEdge.Idle
        }
    }

    internal fun clearEdgeFailure() {
        if (edge == ArtifactPreviewEdge.Failed) edge = ArtifactPreviewEdge.Idle
    }
}

fun ArtifactItem.previewEntry() = ArtifactPreviewEntry(id, title, item = this)

fun List<ArtifactItem>.artifactVisit(
    selectedId: String,
    query: ArtifactQuery? = null,
    cursor: String? = null,
): ArtifactPreviewVisit? {
    val available = filterNot { it.kind == ArtifactKind.Unavailable }
    val start = available.indexOfFirst { it.id == selectedId }
    return if (start < 0) null
    else {
        ArtifactPreviewVisit(
            query?.chatThreadId,
            available.map(ArtifactItem::previewEntry),
            start,
            query,
            cursor,
        )
    }
}

sealed interface ArtifactDocumentOverlay {
    val overlayId: Long
    val openerArtifactId: String
    val openerRevision: ByteString
    val initiallyExpanded: Boolean
    val openingFocus: String?
        get() = null

    data class Visit(
        override val openerArtifactId: String,
        override val openerRevision: ByteString,
        override val openingFocus: String,
        val visit: ArtifactPreviewVisit,
        override val initiallyExpanded: Boolean,
        override val overlayId: Long = nextDocumentOverlayNumber.getAndIncrement(),
    ) : ArtifactDocumentOverlay {
        // Opening an archive entry temporarily removes the linked page from composition.
        internal val findStore = PreviewFindStore()
    }

    data class Diagram(
        override val openerArtifactId: String,
        override val openerRevision: ByteString,
        override val openingFocus: String,
        val diagram: MermaidDiagramVisit,
        val description: String,
        override val initiallyExpanded: Boolean,
        override val overlayId: Long = nextDocumentOverlayNumber.getAndIncrement(),
    ) : ArtifactDocumentOverlay

    data class FullCode(
        override val openerArtifactId: String,
        override val openerRevision: ByteString,
        val target: ConversationCodeTarget,
        val previewOffsetPx: Int,
        override val initiallyExpanded: Boolean,
        override val overlayId: Long = nextDocumentOverlayNumber.getAndIncrement(),
    ) : ArtifactDocumentOverlay
}

data class ArtifactDocumentCodeReturn(
    val artifactId: String,
    val target: ConversationCodeTarget,
    val previewOffsetPx: Int,
)

data class ArtifactDocumentReturn(
    val artifactId: String,
    val revision: ByteString? = null,
    val openingFocus: String? = null,
    val codeReturn: ArtifactDocumentCodeReturn? = null,
)

data class ArtifactDocumentChatOrigin(
    val artifactId: String,
    val revision: ByteString? = null,
    val openingFocus: String? = null,
)

data class ArtifactChatReturn(
    val artifactId: String,
    val revision: ByteString? = null,
    val openingFocus: String? = null,
    val chatUnavailable: Boolean = false,
) {
    fun isStale(
        markdownRevision: ByteString?,
        hasContent: Boolean,
        unavailable: Boolean,
    ): Boolean = unavailable || (revision != null && hasContent && revision != markdownRevision)

    fun hasPendingFocus(
        id: String,
        markdownRevision: ByteString?,
        hasContent: Boolean,
        unavailable: Boolean,
    ): Boolean =
        artifactId == id &&
            openingFocus != null &&
            !isStale(markdownRevision, hasContent, unavailable)
}

interface ArtifactChatReturnChannel {
    val pending: ArtifactChatReturn?

    fun consumeFocus(returning: ArtifactChatReturn?)

    fun consumeUnavailable(artifactId: String)

    fun clearSourceChat(artifactId: String)

    fun clearOnOverlayOpen()

    fun onArtifactSelected(artifactId: String?)

    fun reconcile(
        artifactId: String,
        markdownRevision: ByteString?,
        hasContent: Boolean,
        unavailable: Boolean,
    )
}

internal const val DocumentImageScopePrefix = "document:"

fun artifactDocumentImageScope(id: String): String = "$DocumentImageScopePrefix$id"
