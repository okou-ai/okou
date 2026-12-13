package ai.okou.android.artifacts

import ai.okou.android.chat.TrustedPlatformUrls
import android.graphics.Bitmap
import coil3.memory.MemoryCache
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal const val ExternalImagePreviewPrefix = "external-image:"
private const val MaxRecentImages = 256

internal fun inlineImageSource(destination: String): String? =
    when (val artifact = parseMessageArtifact(destination)) {
        is MessageArtifact.Reference ->
            artifact.canonicalLink.takeIf { artifact.mayRenderInlineMedia }
        is MessageArtifact.AuthenticatedFile ->
            artifact.canonicalLink.takeIf { artifact.mayRenderInlineMedia }
        is MessageArtifact.PublishedFile ->
            "$ExternalImagePreviewPrefix${artifact.url}".takeIf { artifact.mayRenderInlineMedia }
        is MessageArtifact.PublishedSite,
        is MessageArtifact.HostedSite -> null
        null ->
            TrustedPlatformUrls.parseHttpUrl(destination)
                ?.takeIf {
                    it.url.isHttps &&
                        (!it.hasParentTraversal || parseMessageArtifact(it.url.toString()) == null)
                }
                ?.let { "$ExternalImagePreviewPrefix${it.url}" }
    }

internal data class InlineImageRequest(val threadId: String, val source: String, val width: Int)

internal data class InlineImageGrant(
    val previewId: String,
    val filename: String,
    val version: String? = null,
    val isVideo: Boolean = false,
) {
    val originalVersion: String?
        get() = version?.substringBefore('/')
}

internal enum class InlineImageStatus {
    Loading,
    Ready,
    MissingThumbnail,
    Unavailable,
}

internal data class InlineImageState(
    val status: InlineImageStatus,
    val grant: InlineImageGrant? = null,
    val bitmap: Bitmap? = null,
    val newlyLoaded: Boolean = false,
)

/** The catalog owns reference metadata on Main. Coil owns the retained image bytes. */
internal class InlineArtifactImages(
    private val service: ArtifactService,
    private val scope: CoroutineScope,
    private val onFailure: (Exception) -> ArtifactProblem,
) {
    private data class Entry(
        val state: InlineImageState,
        val key: MemoryCache.Key?,
        val needsRefresh: Boolean = false,
    )

    private val entries = linkedMapOf<InlineImageRequest, MutableStateFlow<Entry?>>()
    private val entryChanges = MutableStateFlow(0L)
    private val denied = MutableStateFlow<Set<String>>(emptySet())
    private val unavailableEntry = Entry(InlineImageState(InlineImageStatus.Unavailable), null)
    private val reads = mutableMapOf<InlineImageRequest, Job>()

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observe(request: InlineImageRequest): Flow<InlineImageState?> =
        denied
            .map { request.source in it }
            .distinctUntilChanged()
            .flatMapLatest { unavailable ->
                val slot = entries.getOrPut(request) { MutableStateFlow(null) }
                slot
                    .onSubscription {
                        if (unavailable) {
                            // A revisit must also recheck denials first reported in another scope.
                            slot.value = unavailableEntry
                            return@onSubscription
                        }
                        val cached = get(request)
                        if (
                            cached == null ||
                                slot.value?.needsRefresh == true ||
                                cached.status == InlineImageStatus.Loading
                        )
                            startRead(request, cached)
                    }
                    .map(::render)
                    .onCompletion {
                        if (slot.value == null && slot.subscriptionCount.value == 0)
                            entries.remove(request, slot)
                        if (trimInactive()) entryChanges.value++
                    }
            }

    private fun startRead(request: InlineImageRequest, cached: InlineImageState?) {
        if (reads[request]?.isActive == true) return
        val cachedKey = entries[request]?.value?.key
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                val current = currentCoroutineContext()[Job]
                var grant = cached?.grant
                var key: MemoryCache.Key? = null
                try {
                    val result =
                        try {
                            val bitmap =
                                service.readInlineImage(
                                    request.source,
                                    request.width,
                                    onAuthorized = { authorized ->
                                        current?.ensureActive()
                                        grant = authorized
                                        reconcileGrant(request, authorized)
                                        if (
                                            cached?.bitmap == null ||
                                                cached.grant?.version != authorized.version
                                        )
                                            put(
                                                request,
                                                Entry(
                                                    InlineImageState(
                                                        InlineImageStatus.Loading,
                                                        authorized,
                                                    ),
                                                    null,
                                                ),
                                            )
                                    },
                                    onCached = { key = it },
                                )
                            InlineImageState(
                                if (bitmap == null) InlineImageStatus.MissingThumbnail
                                else InlineImageStatus.Ready,
                                grant,
                                bitmap,
                                newlyLoaded = bitmap != null && bitmap !== cached?.bitmap,
                            )
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (unavailable: InlineCoverTemporarilyUnavailable) {
                            reconcileGrant(
                                request,
                                unavailable.originalGrant,
                                originalOnly = true,
                            )
                            if (
                                cached != null &&
                                    cached.bitmap != null &&
                                    cached.grant?.originalVersion ==
                                        unavailable.originalGrant.originalVersion
                            )
                                cached.copy(
                                    grant =
                                        cached.grant?.copy(
                                            filename = unavailable.originalGrant.filename,
                                        ),
                                )
                            else
                                InlineImageState(
                                    InlineImageStatus.MissingThumbnail,
                                    unavailable.originalGrant,
                                )
                        } catch (error: Exception) {
                            when (onFailure(error)) {
                                ArtifactProblem.Denied,
                                ArtifactProblem.Missing ->
                                    InlineImageState(InlineImageStatus.Unavailable)
                                ArtifactProblem.Temporary ->
                                    cached?.takeIf {
                                        it.bitmap != null &&
                                            it.grant?.originalVersion == grant?.originalVersion
                                    } ?: InlineImageState(InlineImageStatus.MissingThumbnail, grant)
                                else ->
                                    InlineImageState(
                                        if (grant == null) InlineImageStatus.Unavailable
                                        else InlineImageStatus.MissingThumbnail,
                                        grant,
                                    )
                            }
                        }
                    currentCoroutineContext().ensureActive()
                    val retainedKey =
                        key
                            ?: cachedKey.takeIf {
                                result.bitmap != null && result.bitmap === cached?.bitmap
                            }
                    put(request, Entry(result.copy(bitmap = null), retainedKey))
                    if (result.status == InlineImageStatus.Unavailable) revoke(request.source)
                } finally {
                    if (reads[request] === current) reads.remove(request)
                }
            }
        reads[request] = job
        job.start()
    }

    private fun render(entry: Entry?): InlineImageState? {
        entry ?: return null
        val bitmap = entry.key?.let(service.images::cachedBitmap)
        return entry.state.copy(
            status =
                if (entry.state.status == InlineImageStatus.Ready && bitmap == null)
                    InlineImageStatus.Loading
                else entry.state.status,
            bitmap = bitmap,
        )
    }

    private fun reconcileGrant(
        reading: InlineImageRequest,
        grant: InlineImageGrant,
        originalOnly: Boolean = false,
    ) {
        val obsolete = entries.filter { (request, slot) ->
            if (request == reading || request.source != reading.source) return@filter false
            val state = slot.value?.state ?: return@filter false
            val previous =
                state.grant ?: return@filter state.status == InlineImageStatus.Unavailable
            if (originalOnly) previous.originalVersion != grant.originalVersion
            else previous.version != grant.version
        }
        if (obsolete.isEmpty()) return
        for ((request, slot) in obsolete) {
            // A denied tile can already be retrying its lookup. Only an obsolete grant
            // has version-specific work to cancel.
            if (slot.value?.state?.grant != null) reads.remove(request)?.cancel()
            discardEntry(request, slot)
        }
        entryChanges.value++
    }

    fun get(request: InlineImageRequest): InlineImageState? =
        if (request.source in denied.value) unavailableEntry.state
        else render(entries[request]?.value)?.copy(newlyLoaded = false)

    // A Back preview must see revocations without subscribing to a slot that triggers reads.
    fun observeCached(request: InlineImageRequest) =
        entryChanges.map { get(request) }.distinctUntilChanged()

    fun observeThumbnail(threadId: String, source: String) =
        entryChanges.map { thumbnail(threadId, source) }.distinctUntilChanged()

    fun thumbnail(threadId: String, source: String): Bitmap? =
        entries.firstNotNullOfOrNull { (request, slot) ->
            slot.value
                ?.key
                ?.takeIf {
                    request.threadId == threadId &&
                        request.source == source &&
                        source !in denied.value
                }
                ?.let(service.images::cachedBitmap)
        }

    fun unavailableSources(threadId: String): Set<String> =
        entries.mapNotNullTo(denied.value.toMutableSet()) { (request, slot) ->
            request.source.takeIf {
                request.threadId == threadId &&
                    slot.value?.state?.status == InlineImageStatus.Unavailable
            }
        }

    fun knownVisualKind(source: String, threadId: String? = null): ArtifactKind? {
        if (
            isExternalVideoSource(source) ||
                isChatAttachmentVideo(source) ||
                parseMessageArtifact(source)?.kind == ArtifactKind.Video
        ) {
            return ArtifactKind.Video
        }
        val grant =
            entries.firstNotNullOfOrNull { (request, slot) ->
                slot.value?.state?.grant?.takeIf {
                    (threadId == null || request.threadId == threadId) &&
                        request.source == source &&
                        source !in denied.value
                }
            } ?: return null
        return if (grant.isVideo) ArtifactKind.Video else ArtifactKind.Image
    }

    fun isKnownVideo(threadId: String, source: String): Boolean =
        knownVisualKind(source, threadId) == ArtifactKind.Video

    fun names(threadId: String) =
        entryChanges.map { authorizedNames(threadId) }.distinctUntilChanged()

    fun authorizedNames(threadId: String): Map<String, String> =
        entries.entries
            .filter { it.key.threadId == threadId && it.key.source !in denied.value }
            .mapNotNull { (request, slot) ->
                slot.value?.state?.grant?.let { request.source to it.filename }
            }
            .toMap()

    fun revoke(source: String) {
        val next = (denied.value - source) + source
        denied.value = if (next.size <= MaxRecentImages) next else next - next.first()
        reads.keys.filter { it.source == source }.forEach { reads.remove(it)?.cancel() }
        entries.filterKeys { it.source == source }.values.forEach { it.value = unavailableEntry }
        entryChanges.value++
    }

    fun invalidate(threadIds: Set<String>? = null) {
        val removed =
            (entries.keys + reads.keys).filter {
                threadIds == null || it.threadId in threadIds
            }
        refresh(removed, discard = true)
        denied.value -= removed.map { it.source }.toSet()
    }

    fun revalidate(excluding: Set<String>) {
        refresh((entries.keys + reads.keys).filterNot { it.threadId in excluding })
    }

    fun forgetVersion(version: String) {
        refresh(
            entries.filterValues { it.value?.state?.grant?.originalVersion == version }.keys,
            discard = true,
        )
    }

    fun revisit(threadId: String) {
        refresh((entries.keys + reads.keys).filter { it.threadId == threadId })
        if (denied.value.isNotEmpty()) {
            val retained = entries.keys.groupBy { it.source }
            denied.value =
                denied.value.filterTo(mutableSetOf()) { source ->
                    retained[source]?.none { it.threadId == threadId } == true
                }
        }
    }

    private fun refresh(requests: Collection<InlineImageRequest>, discard: Boolean = false) {
        if (requests.isEmpty()) return
        for (request in requests) {
            reads.remove(request)?.cancel()
            val slot = entries[request] ?: continue
            if (discard) {
                discardEntry(request, slot)
                continue
            }
            slot.value = slot.value?.copy(needsRefresh = true)
            if (slot.subscriptionCount.value > 0 && request.source !in denied.value)
                startRead(request, get(request))
        }
        if (discard) entryChanges.value++
    }

    private fun discardEntry(request: InlineImageRequest, slot: MutableStateFlow<Entry?>) {
        if (slot.subscriptionCount.value == 0) entries.remove(request, slot)
        else {
            slot.value = null
            if (request.source !in denied.value) startRead(request, null)
        }
    }

    private fun put(request: InlineImageRequest, entry: Entry) {
        val slot = entries.remove(request) ?: MutableStateFlow<Entry?>(null)
        entries[request] = slot
        slot.value = entry
        trimInactive()
        entryChanges.value++
    }

    private fun trimInactive(): Boolean {
        val before = entries.size
        if (before <= MaxRecentImages) return false
        val iterator = entries.values.iterator()
        while (entries.size > MaxRecentImages && iterator.hasNext()) {
            val slot = iterator.next()
            if (slot.value != null && slot.subscriptionCount.value == 0) iterator.remove()
        }
        return entries.size < before
    }
}
