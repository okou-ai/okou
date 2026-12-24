package ai.okou.android.artifacts

import android.graphics.Bitmap
import coil3.memory.MemoryCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch

enum class MessageCoverStatus {
    Loading,
    Ready,
    /** The result has no picture of its own. */
    Missing,
    /** The read failed for now; opening the result or [MessageArtifactCovers.retry] tries again. */
    Failed,
    /** The result was deleted. */
    Unavailable,
    /** This account cannot open the result. */
    Denied,
}

/** What a result card shows beyond the link the message wrote: its picture, name and size. */
data class MessageArtifactCover(
    val status: MessageCoverStatus,
    val bitmap: Bitmap? = null,
    val filename: String? = null,
    val contentType: String? = null,
    val sizeBytes: Long? = null,
)

/**
 * One result card's read. [hasPicture] is false for a result whose card is its heading alone, which
 * then reads only its name and size. When [hasPicture] is true, [maxWidth] bounds the cover width
 * in pixels and [maxHeight] optionally bounds its height (used for fitted slides; null keeps full
 * width for top-cropped pages and documents).
 */
data class MessageCoverRequest(
    val threadId: String,
    val link: String,
    val hasPicture: Boolean = true,
    val maxWidth: Int = DefaultCoverWidth,
    val maxHeight: Int? = null,
) {
    companion object {
        /** The 400 dp card at 2x density, matching Web and iOS standard covers. */
        const val DefaultCoverWidth = 800
        const val MaxCoverWidth = 800
        const val MinCoverWidth = 256
        const val CoverWidthStep = 64

        /** Quantizes a rendered card width in pixels into bounded cache-friendly steps. */
        fun coverWidthBucket(widthPx: Int): Int {
            val bounded = widthPx.coerceIn(MinCoverWidth, MaxCoverWidth)
            return (((bounded + CoverWidthStep - 1) / CoverWidthStep) * CoverWidthStep)
                .coerceAtMost(MaxCoverWidth)
        }
    }
}

/**
 * The covers of the transcript's result cards, read through the same references and thumbnails as
 * the artifact list. It keeps metadata and a cache key on Main; Coil owns the retained pictures.
 */
class MessageArtifactCovers
internal constructor(
    private val service: ArtifactService,
    private val scope: CoroutineScope,
    private val onFailure: (Exception) -> ArtifactProblem,
) {
    private data class Entry(
        val cover: MessageArtifactCover,
        val key: MemoryCache.Key? = null,
        val needsRefresh: Boolean = false,
    )

    private val slots = linkedMapOf<MessageCoverRequest, MutableStateFlow<Entry?>>()
    private val reads = mutableMapOf<MessageCoverRequest, Job>()

    /** The card's state as it is known now, so a card scrolled back never flashes its loading. */
    fun get(request: MessageCoverRequest): MessageArtifactCover = render(slots[request]?.value)

    fun observe(request: MessageCoverRequest): Flow<MessageArtifactCover> = flow {
        val slot = slots.getOrPut(request) { MutableStateFlow(null) }
        emitAll(
            slot
                .onSubscription {
                    val entry = slot.value
                    if (
                        entry == null ||
                            entry.needsRefresh ||
                            render(entry).status == MessageCoverStatus.Loading
                    )
                        start(request)
                }
                .onCompletion { trim() },
        )
    }
        .map(::render)
        .distinctUntilChanged()

    fun retry(request: MessageCoverRequest) {
        if (slots[request]?.value?.cover?.status != MessageCoverStatus.Failed) return
        slots[request]?.value = null
        start(request)
    }

    /** Reads visible cards again; [discard] first drops what they show, as after losing access. */
    fun invalidate(threadIds: Set<String>?, discard: Boolean) {
        refresh(discard) { threadIds == null || it.threadId in threadIds }
    }

    fun revalidate(excluding: Set<String>) {
        refresh(discard = false) { it.threadId !in excluding }
    }

    /** Reopening a chat tries the covers that could not be read before. */
    fun revisit(threadId: String) {
        for ((request, slot) in slots.entries.toList()) {
            if (request.threadId != threadId) continue
            val status = slot.value?.cover?.status ?: continue
            if (status == MessageCoverStatus.Ready || status == MessageCoverStatus.Missing) continue
            slot.value = null
            if (slot.subscriptionCount.value > 0) start(request)
        }
    }

    private fun refresh(discard: Boolean, matches: (MessageCoverRequest) -> Boolean) {
        for (request in (slots.keys + reads.keys).filter(matches)) {
            reads.remove(request)?.cancel()
            val slot = slots[request] ?: continue
            if (discard) slot.value = null else slot.value = slot.value?.copy(needsRefresh = true)
            if (slot.subscriptionCount.value > 0) start(request)
            else if (discard) slots.remove(request)
        }
    }

    private fun start(request: MessageCoverRequest) {
        if (reads[request]?.isActive == true) return
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                val current = currentCoroutineContext()[Job]
                try {
                    val previous = slots[request]?.value
                    val entry =
                        try {
                            read(request)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            failure(error, previous)
                        }
                    currentCoroutineContext().ensureActive()
                    put(request, entry)
                } finally {
                    if (reads[request] === current) reads.remove(request)
                }
            }
        reads[request] = job
        job.start()
    }

    private suspend fun read(request: MessageCoverRequest): Entry {
        val info = service.info(request.link)
        val file = info.resource as? ArtifactResource.File
        val known =
            MessageArtifactCover(
                MessageCoverStatus.Missing,
                filename = file?.name ?: info.item.title,
                contentType = file?.type,
                sizeBytes = file?.sizeBytes ?: info.resolvedAccess?.sizeBytes,
            )
        val image =
            if (request.hasPicture) {
                val width = request.maxWidth.coerceIn(1, MessageCoverRequest.MaxCoverWidth)
                val decodeHeight =
                    request.maxHeight?.coerceAtLeast(1)
                        ?: (width * 2).coerceAtMost(MaxDocumentCoverHeight)
                service
                    .thumbnail(
                        coverUrl(info, file),
                        edge = width,
                        height = decodeHeight,
                        widthOnlyResize = request.maxHeight == null,
                    )
                    ?.image
            } else null
        return if (image == null) Entry(known)
        else
            Entry(
                known.copy(status = MessageCoverStatus.Ready, bitmap = image.bitmap),
                image.memoryKey,
            )
    }

    private suspend fun coverUrl(info: ArtifactInfo, file: ArtifactResource.File?): String? =
        when (val resource = info.resource) {
            is ArtifactResource.Site ->
                info.item.thumbnail ?: service.sitePreview(resource).coverUrl
            else ->
                if (file != null) service.independentThumbnailUrl(info, info.resolvedAccess?.url)
                else info.item.thumbnail
        }

    private fun failure(error: Exception, previous: Entry?): Entry =
        when (onFailure(error)) {
            ArtifactProblem.Denied -> Entry(MessageArtifactCover(MessageCoverStatus.Denied))
            ArtifactProblem.Missing -> Entry(MessageArtifactCover(MessageCoverStatus.Unavailable))
            // A picture already read stays while a later check fails.
            else ->
                previous
                    ?.takeIf { it.cover.status == MessageCoverStatus.Ready }
                    ?.copy(needsRefresh = true)
                    ?: Entry(
                        previous?.cover?.copy(status = MessageCoverStatus.Failed)
                            ?: MessageArtifactCover(MessageCoverStatus.Failed),
                    )
        }

    private fun render(entry: Entry?): MessageArtifactCover {
        entry ?: return MessageArtifactCover(MessageCoverStatus.Loading)
        if (entry.cover.status != MessageCoverStatus.Ready || entry.cover.bitmap != null)
            return entry.cover
        val bitmap =
            entry.key?.let(service.images::cachedBitmap)
                ?: return entry.cover.copy(status = MessageCoverStatus.Loading)
        return entry.cover.copy(bitmap = bitmap)
    }

    private fun put(request: MessageCoverRequest, entry: Entry) {
        val slot: MutableStateFlow<Entry?> = slots.remove(request) ?: MutableStateFlow(null)
        slots[request] = slot
        // An uncached picture has no key to come back from, so its entry holds it.
        slot.value =
            if (entry.key == null) entry else entry.copy(cover = entry.cover.copy(bitmap = null))
        trim()
    }

    private fun trim() {
        val iterator = slots.values.iterator()
        while (slots.size > MaxRecentCovers && iterator.hasNext()) {
            val slot = iterator.next()
            if (slot.subscriptionCount.value == 0) iterator.remove()
        }
    }

    private companion object {
        const val MaxRecentCovers = 128
        const val MaxDocumentCoverHeight = 2048
    }
}
