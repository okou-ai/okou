package ai.okou.android.artifacts

import ai.okou.android.api.isWorkspaceSessionFailure
import android.graphics.Bitmap
import coil3.memory.MemoryCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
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
    val title: String? = null,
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
    private val onRevoked: (String) -> Unit = {},
    private val onAuthorized: (String) -> Unit = {},
) {
    private data class Entry(
        val cover: MessageArtifactCover,
        val key: MemoryCache.Key? = null,
        val artifactId: String? = null,
        val needsRefresh: Boolean = false,
    )

    private data class AuthorizedCover(
        val known: MessageArtifactCover,
        val coverUrl: String?,
        val artifactId: String?,
    )

    private class ActiveRead(val job: Job, var artifactId: String? = null)

    private val slots = linkedMapOf<MessageCoverRequest, MutableStateFlow<Entry?>>()
    private val reads = mutableMapOf<MessageCoverRequest, ActiveRead>()
    private val revoked = MutableStateFlow<Map<String, MessageCoverStatus>>(emptyMap())
    private val entryChanges = MutableStateFlow(0L)

    /** The card's state as it is known now, so a card scrolled back never flashes its loading. */
    fun get(request: MessageCoverRequest): MessageArtifactCover =
        revoked.value[canonicalSource(request.link)]?.let(::MessageArtifactCover)
            ?: render(slots[request]?.value)

    /** Observes cached updates and revocations while a card is paused, without starting reads. */
    fun observeCached(request: MessageCoverRequest): Flow<MessageArtifactCover> =
        entryChanges.map { get(request) }.distinctUntilChanged()

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observe(request: MessageCoverRequest): Flow<MessageArtifactCover> {
        val source = canonicalSource(request.link)
        return revoked
            .map { it[source] }
            .distinctUntilChanged()
            .flatMapLatest { revokedStatus ->
                val slot = slots.getOrPut(request) { MutableStateFlow(null) }
                slot
                    .onSubscription {
                        if (revokedStatus != null) {
                            if (revoked.value[source] == revokedStatus) {
                                val revokedEntry = Entry(MessageArtifactCover(revokedStatus))
                                if (slot.value != revokedEntry) {
                                    slot.value = revokedEntry
                                    entryChanges.value++
                                }
                            }
                            return@onSubscription
                        }
                        val entry = slot.value
                        if (
                            entry == null ||
                                entry.needsRefresh ||
                                render(entry).status == MessageCoverStatus.Loading
                        ) {
                            start(request)
                        }
                    }
                    .map { entry -> revokedStatus?.let(::MessageArtifactCover) ?: render(entry) }
                    .onCompletion {
                        if (
                            slot.value == null &&
                                slot.subscriptionCount.value == 0 &&
                                reads[request]?.job?.isActive != true
                        ) {
                            slots.remove(request, slot)
                        }
                        trim()
                    }
            }
            .distinctUntilChanged()
    }

    fun retry(request: MessageCoverRequest) {
        if (slots[request]?.value?.cover?.status != MessageCoverStatus.Failed) return
        slots[request]?.value = null
        entryChanges.value++
        start(request)
    }

    /** Clears cached covers and blocks stale reads for [source] across chats and sizes. */
    fun revoke(source: String, problem: ArtifactProblem? = null) {
        revokeCanonical(canonicalSource(source), problem.toCoverRevokeStatus())
    }

    internal fun revokeArtifact(artifactId: String, problem: ArtifactProblem?) {
        val matched = requestsForArtifacts(setOf(artifactId))
        if (matched.isEmpty()) return
        val status = problem.toCoverRevokeStatus()
        val sources = matched.mapTo(mutableSetOf()) { canonicalSource(it.link) }
        val inlineSources = matched.mapNotNullTo(mutableSetOf()) { inlineRevokeSource(it.link) }
        sources.forEach { revokeCanonical(it, status) }
        inlineSources.forEach(onRevoked)
    }

    internal fun clearRevocation(source: String) {
        reconcileAuthorized(reading = null, source = canonicalSource(source))
    }

    /** Discards covers linked to deleted or unavailable artifacts for a fresh check. */
    internal fun evictArtifacts(
        artifactIds: Set<String>,
        canonicalLinks: Set<String> = emptySet(),
    ) {
        if (artifactIds.isEmpty() && canonicalLinks.isEmpty()) return
        val sources = mutableSetOf<String>()
        canonicalLinks.mapTo(sources, ::canonicalSource)
        requestsForArtifacts(artifactIds).mapTo(sources) { canonicalSource(it.link) }
        if (sources.isEmpty()) return
        val matching = (slots.keys + reads.keys).filter { canonicalSource(it.link) in sources }
        if (revoked.value.isNotEmpty()) {
            val next = revoked.value - sources
            if (next.size != revoked.value.size) {
                revoked.value = next
                entryChanges.value++
            }
        }
        refresh(matching, discard = true, discardInactive = true)
    }

    private fun requestsForArtifacts(artifactIds: Set<String>): Set<MessageCoverRequest> {
        if (artifactIds.isEmpty()) return emptySet()
        return buildSet {
            for ((request, slot) in slots) {
                if (slot.value?.artifactId in artifactIds) add(request)
            }
            for ((request, read) in reads) {
                if (read.artifactId in artifactIds) add(request)
            }
        }
    }

    /** Reads visible cards again; [discard] first drops what they show, as after losing access. */
    fun invalidate(threadIds: Set<String>?, discard: Boolean) {
        val matching =
            (slots.keys + reads.keys).filter { threadIds == null || it.threadId in threadIds }
        if (revoked.value.isNotEmpty() && (threadIds == null || !discard)) {
            val next =
                if (threadIds == null) emptyMap()
                else revoked.value - matching.mapTo(mutableSetOf()) { canonicalSource(it.link) }
            if (next.size != revoked.value.size) {
                revoked.value = next
                entryChanges.value++
            }
        }
        refresh(matching, discard = discard, discardInactive = true)
    }

    fun revalidate(excluding: Set<String>) {
        val matching = (slots.keys + reads.keys).filter { it.threadId !in excluding }
        refresh(matching, discard = false, discardInactive = false)
    }

    /** Reopening a chat tries the covers that could not be read before. */
    fun revisit(threadId: String) {
        var changed = false
        val toRestart = mutableListOf<MessageCoverRequest>()
        for ((request, slot) in slots.entries.toList()) {
            if (request.threadId != threadId) continue
            val status = slot.value?.cover?.status ?: continue
            if (status == MessageCoverStatus.Ready || status == MessageCoverStatus.Missing) continue
            slot.value = null
            changed = true
            if (slot.subscriptionCount.value > 0) toRestart += request
        }
        if (revoked.value.isNotEmpty()) {
            val retained = slots.keys.groupBy { canonicalSource(it.link) }
            val next =
                revoked.value.filterKeys { source ->
                    retained[source]?.none { it.threadId == threadId } == true
                }
            if (next.size != revoked.value.size) {
                revoked.value = next
                changed = true
            }
        }
        toRestart.forEach(::start)
        if (changed) entryChanges.value++
    }

    private fun refresh(
        requests: Collection<MessageCoverRequest>,
        discard: Boolean,
        discardInactive: Boolean,
    ) {
        if (requests.isEmpty()) return
        var changed = false
        for (request in requests) {
            reads.remove(request)?.job?.cancel()
            val slot = slots[request] ?: continue
            val revokedStatus = revoked.value[canonicalSource(request.link)]
            if (discard) {
                if (slot.subscriptionCount.value == 0) {
                    slots.remove(request, slot)
                } else if (revokedStatus != null) {
                    slot.value = Entry(MessageArtifactCover(revokedStatus))
                } else {
                    slot.value = null
                    start(request)
                }
                changed = true
                continue
            }
            if (slot.subscriptionCount.value == 0) {
                if (discardInactive) {
                    slots.remove(request, slot)
                    changed = true
                } else if (revokedStatus == null && slot.value != null) {
                    slot.value = slot.value?.copy(needsRefresh = true)
                    changed = true
                }
                continue
            }
            val status = slot.value?.cover?.status
            if (
                revokedStatus == null &&
                    (status == MessageCoverStatus.Denied ||
                        status == MessageCoverStatus.Unavailable ||
                        status == MessageCoverStatus.Failed)
            ) {
                slot.value = null
                changed = true
                start(request)
            } else if (revokedStatus == null) {
                slot.value = slot.value?.copy(needsRefresh = true)
                changed = true
                start(request)
            }
        }
        if (changed) entryChanges.value++
    }

    private fun start(request: MessageCoverRequest) {
        if (reads[request]?.job?.isActive == true) return
        val source = canonicalSource(request.link)
        lateinit var read: ActiveRead
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val previous = slots[request]?.value
                    val authorized =
                        try {
                            authorize(request, read)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            currentCoroutineContext().ensureActive()
                            if (reads[request] !== read) return@launch
                            handleOriginalFailure(request, source, error, previous)
                            return@launch
                        }
                    currentCoroutineContext().ensureActive()
                    if (reads[request] !== read) return@launch
                    reconcileAuthorized(request, source)
                    inlineRevokeSource(request.link)?.let(onAuthorized)
                    val entry =
                        if (request.hasPicture && authorized.coverUrl != null) {
                            try {
                                val image = readThumbnail(request, authorized.coverUrl)
                                if (image == null) {
                                    Entry(authorized.known, artifactId = authorized.artifactId)
                                } else {
                                    Entry(
                                        authorized.known.copy(
                                            status = MessageCoverStatus.Ready,
                                            bitmap = image.bitmap,
                                        ),
                                        image.memoryKey,
                                        artifactId = authorized.artifactId,
                                    )
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                currentCoroutineContext().ensureActive()
                                if (reads[request] !== read) return@launch
                                handleThumbnailFailure(
                                    request,
                                    source,
                                    error,
                                    authorized,
                                    previous,
                                ) ?: return@launch
                            }
                        } else {
                            Entry(authorized.known, artifactId = authorized.artifactId)
                        }
                    currentCoroutineContext().ensureActive()
                    if (reads[request] !== read) return@launch
                    put(request, entry)
                } finally {
                    if (reads[request] === read) reads.remove(request)
                }
            }
        read = ActiveRead(job)
        reads[request] = read
        job.start()
    }

    private suspend fun authorize(request: MessageCoverRequest, read: ActiveRead): AuthorizedCover {
        val info = service.info(request.link)
        currentCoroutineContext().ensureActive()
        if (reads[request] === read) read.artifactId = info.artifactId
        val file = info.resource as? ArtifactResource.File
        val known =
            MessageArtifactCover(
                MessageCoverStatus.Missing,
                filename = file?.name ?: info.item.title,
                title = info.catalogTitle,
                contentType = file?.type,
                sizeBytes = file?.sizeBytes ?: info.resolvedAccess?.sizeBytes,
            )
        val coverUrl =
            when (val resource = info.resource) {
                is ArtifactResource.Site ->
                    info.item.thumbnail ?: service.sitePreview(resource).coverUrl
                else ->
                    if (file != null) {
                        service.independentThumbnailUrl(info, info.resolvedAccess?.url)
                    } else info.item.thumbnail
            }
        return AuthorizedCover(known, coverUrl, info.artifactId)
    }

    private suspend fun readThumbnail(
        request: MessageCoverRequest,
        coverUrl: String,
    ): ArtifactContent.Image? {
        val width = request.maxWidth.coerceIn(1, MessageCoverRequest.MaxCoverWidth)
        val decodeHeight =
            request.maxHeight?.coerceAtLeast(1) ?: (width * 2).coerceAtMost(MaxDocumentCoverHeight)
        return service
            .thumbnail(
                coverUrl,
                edge = width,
                height = decodeHeight,
                widthOnlyResize = request.maxHeight == null,
            )
            ?.image
    }

    private fun handleOriginalFailure(
        request: MessageCoverRequest,
        source: String,
        error: Exception,
        previous: Entry?,
    ) {
        when (val problem = onFailure(error)) {
            ArtifactProblem.Denied,
            ArtifactProblem.Missing -> {
                revokeCanonical(source, problem.toCoverRevokeStatus())
                inlineRevokeSource(request.link)?.let(onRevoked)
            }
            else -> put(request, transientFailure(previous, authorized = null))
        }
    }

    private fun handleThumbnailFailure(
        request: MessageCoverRequest,
        source: String,
        error: Exception,
        authorized: AuthorizedCover,
        previous: Entry?,
    ): Entry? {
        val problem = onFailure(error)
        if (error.isWorkspaceSessionFailure()) {
            revokeCanonical(source, MessageCoverStatus.Denied)
            inlineRevokeSource(request.link)?.let(onRevoked)
            return null
        }
        return when (problem) {
            ArtifactProblem.Denied,
            ArtifactProblem.Missing -> Entry(authorized.known, artifactId = authorized.artifactId)
            else -> transientFailure(previous, authorized)
        }
    }

    private fun transientFailure(previous: Entry?, authorized: AuthorizedCover?): Entry {
        // A picture already read stays while a later check fails.
        val ready = previous?.takeIf { it.cover.status == MessageCoverStatus.Ready }
        if (ready != null) {
            return if (authorized == null) {
                ready.copy(needsRefresh = true)
            } else {
                ready.copy(
                    cover =
                        authorized.known.copy(
                            status = MessageCoverStatus.Ready,
                            bitmap = ready.cover.bitmap,
                        ),
                    artifactId = authorized.artifactId,
                    needsRefresh = true,
                )
            }
        }
        val cover =
            authorized?.known?.copy(status = MessageCoverStatus.Failed)
                ?: previous?.cover?.copy(status = MessageCoverStatus.Failed)
                ?: MessageArtifactCover(MessageCoverStatus.Failed)
        return Entry(cover, artifactId = authorized?.artifactId ?: previous?.artifactId)
    }

    private fun revokeCanonical(source: String, status: MessageCoverStatus) {
        val revokedEntry = Entry(MessageArtifactCover(status))
        reads.keys
            .filter { canonicalSource(it.link) == source }
            .forEach { reads.remove(it)?.job?.cancel() }
        for ((request, slot) in slots) {
            if (canonicalSource(request.link) == source) slot.value = revokedEntry
        }
        val next = LinkedHashMap(revoked.value)
        next.remove(source)
        next[source] = status
        if (next.size > MaxRecentCovers) next.remove(next.keys.first())
        revoked.value = next
        entryChanges.value++
    }

    private fun reconcileAuthorized(reading: MessageCoverRequest?, source: String) {
        var changed = false
        val toRestart = mutableListOf<MessageCoverRequest>()
        for ((request, slot) in slots.entries.toList()) {
            if (request == reading || canonicalSource(request.link) != source) continue
            val status = slot.value?.cover?.status ?: continue
            if (status != MessageCoverStatus.Denied && status != MessageCoverStatus.Unavailable) {
                continue
            }
            changed = true
            if (slot.subscriptionCount.value == 0) {
                slots.remove(request, slot)
            } else {
                slot.value = null
                toRestart += request
            }
        }
        if (source in revoked.value) {
            revoked.value = revoked.value - source
            changed = true
        }
        toRestart.forEach(::start)
        if (changed) entryChanges.value++
    }

    private fun inlineRevokeSource(link: String): String? =
        parsePreviewTarget(link, service::parseArtifact).inlineRevokeSource

    private fun canonicalSource(link: String): String =
        when (val target = parsePreviewTarget(link, service::parseArtifact)) {
            is PreviewTarget.ChatAttachment -> authenticatedFileIdentity(target.attachment.id)
            is PreviewTarget.ExternalMedia ->
                service.parseArtifact(target.rawUrl)?.coverSourceKey ?: target.rawUrl
            is PreviewTarget.MessageLink -> target.artifact.coverSourceKey
            is PreviewTarget.Artifact -> target.rawId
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
        entryChanges.value++
    }

    private fun trim() {
        val iterator = slots.entries.iterator()
        while (slots.size > MaxRecentCovers && iterator.hasNext()) {
            val (request, slot) = iterator.next()
            if (slot.subscriptionCount.value == 0 && reads[request]?.job?.isActive != true) {
                iterator.remove()
            }
        }
    }

    private companion object {
        const val MaxRecentCovers = 128
        const val MaxDocumentCoverHeight = 2048
    }
}

private fun ArtifactProblem?.toCoverRevokeStatus(): MessageCoverStatus =
    when (this) {
        ArtifactProblem.Denied -> MessageCoverStatus.Denied
        else -> MessageCoverStatus.Unavailable
    }
