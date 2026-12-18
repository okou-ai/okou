package ai.okou.android.artifacts

import ai.okou.android.chat.ConversationCodeSource
import ai.okou.android.chat.ConversationCodeTarget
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

    suspend fun loadRelatedResources(threadId: String): ConfirmedRelatedChats?

    suspend fun saveRelatedResources(threadId: String, data: ConfirmedRelatedChats?)

    suspend fun loadWorkflowResources(threadId: String): ConfirmedWorkflowResources?

    suspend fun saveWorkflowResources(threadId: String, data: ConfirmedWorkflowResources)

    suspend fun deleteRelatedResources(threadId: String?)
}

interface ArtifactCatalogChanges {
    val resync: Boolean
    val list: Boolean
    val messageThreads: Set<String>
    val artifactThreads: Set<String>
}

data class ArtifactCatalogChange(
    override val resync: Boolean = false,
    override val list: Boolean = false,
    override val messageThreads: Set<String> = emptySet(),
    override val artifactThreads: Set<String> = emptySet(),
) : ArtifactCatalogChanges

interface ArtifactDocumentActions {
    val restoring: Boolean

    fun withReplyFallback(requestTitleFocus: () -> Boolean): ArtifactDocumentActions
}

interface ArtifactDiagramVisit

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
    val diagram: ArtifactDiagramVisit? = null,
) {
    private val knownKind: ArtifactKind?
        get() = item?.kind ?: parsePreviewTarget(source).directKind

    val isVideo: Boolean
        get() = knownKind?.isVideoKind == true

    val isPdf: Boolean
        get() = knownKind == ArtifactKind.Pdf

    val isHostedPresentation: Boolean
        get() = knownKind == ArtifactKind.Presentation

    val isImage: Boolean
        get() = knownKind == ArtifactKind.Image || (item == null && knownKind == null)

    val previewMode: ArtifactPreviewMode
        get() =
            when {
                isVideo -> ArtifactPreviewMode.Video
                isPdf -> ArtifactPreviewMode.Pdf
                isHostedPresentation -> ArtifactPreviewMode.Presentation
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
) {
    private val initialIndex = start
    private var pendingAutoPlay = autoPlayInitial
    private val mediaStates = mutableMapOf<String, ArtifactPreviewMediaState>()
    private val webScrollStates = mutableMapOf<String, MutableIntState>()
    val initialLink = entries[start].source
    val opensImage = entries[start].isImage
    val readingHistory = ArtifactPreviewPageHistory()
    var selectedIndex = start
    var entries by mutableStateOf(entries)
        private set

    var nextCursor by mutableStateOf(cursor)
        private set

    var edge by mutableStateOf(ArtifactPreviewEdge.Idle)
        private set

    var receivedPage by mutableStateOf<ArtifactPage?>(null)
        private set

    val imagesOnly: Boolean =
        (cursor == null || query?.filter == ArtifactFilter.Images) && entries.all { it.isImage }
    val canHostDocumentOverlay: Boolean =
        cursor != null || entries.any { !it.isImage && !it.isVideo }
    val hasPaging = entries.size > 1 || cursor != null

    fun mediaState(source: String): ArtifactPreviewMediaState =
        mediaStates.getOrPut(source) { ArtifactPreviewMediaState() }

    fun webScrollState(source: String): MutableIntState =
        webScrollStates.getOrPut(source) { mutableIntStateOf(0) }

    fun consumeInitialAutoPlay(index: Int): Boolean {
        if (!pendingAutoPlay || index != initialIndex) return false
        pendingAutoPlay = false
        return true
    }

    fun beginAppend(): Boolean {
        if (edge != ArtifactPreviewEdge.Idle || receivedPage != null) return false
        edge = ArtifactPreviewEdge.Loading
        return true
    }

    fun receive(page: ArtifactPage) {
        receivedPage = page
    }

    fun applyAppend() {
        val page = receivedPage ?: return
        val ids = entries.mapTo(mutableSetOf()) { it.source }
        entries = entries + page.items.filter { ids.add(it.id) }.map(ArtifactItem::previewEntry)
        nextCursor = page.nextCursor
        receivedPage = null
        edge = ArtifactPreviewEdge.Idle
    }

    fun failAppend() {
        edge = ArtifactPreviewEdge.Failed
    }

    fun denyAccess() {
        receivedPage = null
        edge = ArtifactPreviewEdge.Denied
    }

    fun cancelAppend() {
        if (edge == ArtifactPreviewEdge.Loading && receivedPage == null) {
            edge = ArtifactPreviewEdge.Idle
        }
    }

    fun clearEdgeFailure() {
        if (edge == ArtifactPreviewEdge.Failed) edge = ArtifactPreviewEdge.Idle
    }
}

fun ArtifactItem.previewEntry() = ArtifactPreviewEntry(id, title, item = this)

fun List<ArtifactItem>.artifactVisit(
    selectedId: String,
    query: ArtifactQuery? = null,
    cursor: String? = null,
): ArtifactPreviewVisit? {
    val start = indexOfFirst { it.id == selectedId }
    return if (start < 0) null
    else {
        ArtifactPreviewVisit(
            query?.chatThreadId,
            map(ArtifactItem::previewEntry),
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
    ) : ArtifactDocumentOverlay

    data class Diagram(
        override val openerArtifactId: String,
        override val openerRevision: ByteString,
        override val openingFocus: String,
        val diagram: ArtifactDiagramVisit,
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

fun artifactDocumentImageScope(id: String): String = "document:$id"
