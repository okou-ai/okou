package ai.okou.android.artifacts

import ai.okou.android.chat.TrustedPlatformUrls
import android.graphics.Bitmap
import coil3.memory.MemoryCache
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

private const val MaxRecentImages = 256

fun inlineImageSource(destination: String): String? =
    when (val artifact = parseMessageArtifact(destination)) {
        is MessageArtifact.Reference ->
            artifact.canonicalLink.takeIf { artifact.mayRenderInlineMedia }
        is MessageArtifact.AuthenticatedFile ->
            artifact.canonicalLink.takeIf { artifact.mayRenderInlineMedia }
        is MessageArtifact.PublishedFile ->
            externalMediaPreviewId(artifact.url).takeIf { artifact.mayRenderInlineMedia }
        is MessageArtifact.PublishedSite,
        is MessageArtifact.HostedSite -> null
        null ->
            TrustedPlatformUrls.parseHttpUrl(destination)
                ?.takeIf {
                    it.url.isHttps &&
                        (!it.hasParentTraversal || parseMessageArtifact(it.url.toString()) == null)
                }
                ?.let { externalMediaPreviewId(it.url) }
    }

data class InlineImageRequest(
    val threadId: String,
    val source: String,
    val width: Int,
    val height: Int? = null,
) {
    companion object {
        // Decode limit for a width-only rendition of a long page.
        const val PAGE_HEIGHT = 8192
    }
}

data class InlineImageGrant(
    val previewId: String,
    val filename: String,
    val version: String? = null,
    val isVideo: Boolean = false,
) {
    val originalVersion: String?
        get() = version?.substringBefore('/')
}

enum class InlineImageStatus(val failed: Boolean = false) {
    Loading,
    Ready,
    MissingThumbnail(true),
    Unavailable(true),
}

data class InlineImageState(
    val status: InlineImageStatus,
    val grant: InlineImageGrant? = null,
    val bitmap: Bitmap? = null,
    val newlyLoaded: Boolean = false,
    val isAnimated: Boolean = false,
)

/** The catalog owns reference metadata on Main. Coil owns the retained image bytes. */
class InlineArtifactImages(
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
    /** The result cards' covers, dropped and read again with the pictures of the same chats. */
    val covers =
        MessageArtifactCovers(
            service,
            scope,
            onFailure,
            onRevoked = ::revokeInline,
            onAuthorized = ::clearInlineRevocation,
        )

    // Revocation drops the upload from this session. Clearing a failure to retry must
    // not make a still-pending message's staged file readable again.
    fun canUseUploadedVisual(source: String): Boolean =
        source !in denied.value && service.uploadedPreviewMemoryKey(source) != null

    private fun uploadedPreviewEntry(source: String): Pair<InlineImageState, MemoryCache.Key>? {
        if (source in denied.value) return null
        val key = service.uploadedPreviewMemoryKey(source) ?: return null
        val cached = service.images.cachedImage(key) ?: return null
        return InlineImageState(
            InlineImageStatus.Loading,
            bitmap = cached.bitmap,
            isAnimated = cached.isAnimated,
        ) to key
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observe(request: InlineImageRequest): Flow<InlineImageState?> =
        denied
            .map { request.source in it }
            .distinctUntilChanged()
            .flatMapLatest { unavailable ->
                val slot = entries.getOrPut(request) { MutableStateFlow(null) }
                var initialEntry: Entry? = null
                slot
                    .onSubscription {
                        initialEntry = slot.value
                        if (unavailable) {
                            // A revisit must also recheck denials first reported in another scope.
                            if (request.source in denied.value) slot.value = unavailableEntry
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
                    .map { entry ->
                        if (unavailable) unavailableEntry.state
                        else
                            render(entry)?.let { state ->
                                if (entry === initialEntry) state.copy(newlyLoaded = false)
                                else state
                            } ?: uploadedPreviewEntry(request.source)?.first
                    }
                    .onCompletion {
                        if (slot.value == null && slot.subscriptionCount.value == 0)
                            entries.remove(request, slot)
                        if (trimInactive()) entryChanges.value++
                    }
            }

    private fun startRead(request: InlineImageRequest, cached: InlineImageState?) {
        if (reads[request]?.isActive == true) return
        val initialPreview =
            if (entries[request]?.value?.key == null && cached?.bitmap != null)
                uploadedPreviewEntry(request.source)
            else null
        val cachedKey = entries[request]?.value?.key ?: initialPreview?.second
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                val current = currentCoroutineContext()[Job]
                var fallback = cached
                var fallbackKey = cachedKey
                var grant = fallback?.grant
                var key: MemoryCache.Key? = null
                try {
                    if (fallback?.bitmap == null && request.source !in denied.value) {
                        var localKey: MemoryCache.Key? = null
                        val localBitmap =
                            service.readCachedUploadedVisual(request.source, request.width) {
                                localKey = it
                            }
                        if (localBitmap != null && localKey != null) {
                            currentCoroutineContext().ensureActive()
                            if (canUseUploadedVisual(request.source)) {
                                val localState =
                                    InlineImageState(
                                        InlineImageStatus.Loading,
                                        grant = fallback?.grant,
                                        bitmap = localBitmap,
                                    )
                                fallback = localState
                                fallbackKey = localKey
                                put(request, Entry(localState.copy(bitmap = null), localKey))
                            }
                        }
                    }
                    var revokedProblem: ArtifactProblem? = null
                    val result =
                        try {
                            val bitmap =
                                service.readInlineImage(
                                    request.source,
                                    request.width,
                                    height = request.height,
                                    onAuthorized = { authorized ->
                                        current?.ensureActive()
                                        grant = authorized
                                        reconcileGrant(request, authorized)
                                        covers.clearRevocation(request.source)
                                        val previousGrant = fallback?.grant
                                        val versionChanged =
                                            previousGrant != null &&
                                                previousGrant.version != authorized.version
                                        if (fallback?.bitmap == null || versionChanged) {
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
                                        } else {
                                            val updated =
                                                fallback!!.copy(
                                                    grant = authorized,
                                                    newlyLoaded = false,
                                                )
                                            fallback = updated
                                            put(
                                                request,
                                                Entry(updated.copy(bitmap = null), fallbackKey),
                                            )
                                        }
                                    },
                                    onCached = { key = it },
                                )
                            InlineImageState(
                                if (bitmap == null) InlineImageStatus.MissingThumbnail
                                else InlineImageStatus.Ready,
                                grant,
                                bitmap,
                                newlyLoaded = bitmap != null && bitmap !== fallback?.bitmap,
                            )
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (unavailable: InlineCoverTemporarilyUnavailable) {
                            reconcileGrant(request, unavailable.originalGrant, originalOnly = true)
                            covers.clearRevocation(request.source)
                            if (
                                fallback != null &&
                                    fallback.bitmap != null &&
                                    (fallback.grant == null ||
                                        fallback.grant?.originalVersion ==
                                            unavailable.originalGrant.originalVersion)
                            )
                                fallback.copy(
                                    grant =
                                        fallback.grant?.copy(
                                            filename = unavailable.originalGrant.filename,
                                        ) ?: unavailable.originalGrant,
                                )
                            else
                                InlineImageState(
                                    InlineImageStatus.MissingThumbnail,
                                    unavailable.originalGrant,
                                )
                        } catch (error: Exception) {
                            when (val problem = onFailure(error)) {
                                ArtifactProblem.Denied,
                                ArtifactProblem.Missing -> {
                                    revokedProblem = problem
                                    InlineImageState(InlineImageStatus.Unavailable)
                                }
                                ArtifactProblem.Temporary ->
                                    fallback?.takeIf {
                                        it.bitmap != null &&
                                            (it.grant == null ||
                                                it.grant.originalVersion == grant?.originalVersion)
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
                            ?: fallbackKey.takeIf {
                                result.bitmap != null && result.bitmap === fallback?.bitmap
                            }
                    put(request, Entry(result.copy(bitmap = null), retainedKey))
                    if (result.status == InlineImageStatus.Unavailable) {
                        revokeInline(request.source)
                        revokedProblem?.let { covers.revoke(request.source, it) }
                    }
                } finally {
                    if (reads[request] === current) reads.remove(request)
                }
            }
        reads[request] = job
        job.start()
    }

    private fun render(entry: Entry?): InlineImageState? {
        entry ?: return null
        val cached = entry.key?.let(service.images::cachedImage)
        return entry.state.copy(
            status =
                if (entry.state.status == InlineImageStatus.Ready && cached == null)
                    InlineImageStatus.Loading
                else entry.state.status,
            bitmap = cached?.bitmap,
            isAnimated = cached?.isAnimated == true,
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
        else
            render(entries[request]?.value)?.copy(newlyLoaded = false)
                ?: uploadedPreviewEntry(request.source)?.first

    // A Back preview must see revocations without subscribing to a slot that triggers reads.
    fun observeCached(request: InlineImageRequest) =
        entryChanges.map { get(request) }.distinctUntilChanged()

    fun observeThumbnail(threadId: String, source: String) =
        entryChanges.map { thumbnail(threadId, source) }.distinctUntilChanged()

    fun thumbnail(threadId: String, source: String): Bitmap? {
        var matched = false
        val cached = entries.firstNotNullOfOrNull { (request, slot) ->
            if (request.threadId != threadId || request.source != source)
                return@firstNotNullOfOrNull null
            val entry = slot.value ?: return@firstNotNullOfOrNull null
            matched = true
            entry.key?.takeIf { source !in denied.value }?.let(service.images::cachedBitmap)
        }
        return cached ?: if (matched) null else uploadedPreviewEntry(source)?.first?.bitmap
    }

    fun unavailableSources(threadId: String): Set<String> =
        entries.mapNotNullTo(denied.value.toMutableSet()) { (request, slot) ->
            request.source.takeIf {
                request.threadId == threadId &&
                    slot.value?.state?.status == InlineImageStatus.Unavailable
            }
        }

    fun knownVisualKind(source: String, threadId: String? = null): ArtifactKind? {
        if (parsePreviewTarget(source).isVideo) {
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

    fun revoke(source: String, problem: ArtifactProblem? = null) {
        revokeInline(source)
        covers.revoke(source, problem)
    }

    private fun revokeInline(source: String) {
        val clearedKey = service.forgetUploadedVisual(source)
        val next = (denied.value - source) + source
        denied.value = if (next.size <= MaxRecentImages) next else next - next.first()
        reads.keys.filter { it.source == source }.forEach { reads.remove(it)?.cancel() }
        entries.filterKeys { it.source == source }.values.forEach { it.value = unavailableEntry }
        if (clearedKey != null) clearUploadedPreviewKeys(setOf(clearedKey))
        entryChanges.value++
    }

    internal fun clearRevocation(source: String) {
        clearInlineRevocation(source)
        covers.clearRevocation(source)
    }

    private fun clearInlineRevocation(source: String) {
        var changed = false
        if (source in denied.value) {
            denied.value -= source
            changed = true
        }
        for ((request, slot) in entries.entries.toList()) {
            if (request.source != source) continue
            if (slot.value?.state?.status != InlineImageStatus.Unavailable) continue
            discardEntry(request, slot)
            changed = true
        }
        if (changed) entryChanges.value++
    }

    fun invalidate(
        threadIds: Set<String>? = null,
        discardActive: Boolean = true,
        clearUploadedPreviews: Boolean = discardActive && threadIds == null,
    ) {
        covers.invalidate(threadIds, discard = discardActive)
        val removed =
            (entries.keys + reads.keys).filter {
                threadIds == null || it.threadId in threadIds
            }
        val sources = removed.mapTo(mutableSetOf()) { it.source }
        val clearedKeys =
            when {
                clearUploadedPreviews -> service.clearUploadedVisuals()
                discardActive -> sources.mapNotNullTo(mutableSetOf(), service::forgetUploadedVisual)
                else -> emptySet()
            }
        denied.value -= sources
        val refreshed = refresh(removed, discard = discardActive, discardInactive = true)
        val clearedEntries = clearUploadedPreviewKeys(clearedKeys)
        if (clearedEntries || (clearedKeys.isNotEmpty() && !refreshed)) entryChanges.value++
    }

    private fun clearUploadedPreviewKeys(keys: Set<String>): Boolean {
        if (keys.isEmpty()) return false
        var changed = false
        for (slot in entries.values) {
            val current = slot.value ?: continue
            if (current.key?.key in keys) {
                slot.value = current.copy(key = null)
                changed = true
            }
        }
        return changed
    }

    fun revalidate(excluding: Set<String>) {
        covers.revalidate(excluding)
        refresh((entries.keys + reads.keys).filterNot { it.threadId in excluding })
    }

    fun forgetVersion(version: String) {
        refresh(
            entries.filterValues { it.value?.state?.grant?.originalVersion == version }.keys,
            discard = true,
        )
    }

    // A successful preview can follow a failed thumbnail even without a tap on that tile
    // (e.g. paging from another image). Back does not trigger a thread revisit.
    fun retryFailedThumbnails(source: String) {
        if (!source.startsWith(ChatAttachmentPreviewPrefix)) return
        val failed = entries.filter { (request, slot) ->
            request.source == source &&
                slot.value?.state?.status?.failed == true &&
                reads[request]?.isActive != true
        }
        denied.value -= source
        refresh(failed.keys, discard = true)
    }

    fun revisit(threadId: String) {
        covers.revisit(threadId)
        if (denied.value.isNotEmpty()) {
            val retained = entries.keys.groupBy { it.source }
            denied.value =
                denied.value.filterTo(mutableSetOf()) { source ->
                    retained[source]?.none { it.threadId == threadId } == true
                }
        }
        refresh((entries.keys + reads.keys).filter { it.threadId == threadId })
    }

    private fun refresh(
        requests: Collection<InlineImageRequest>,
        discard: Boolean = false,
        discardInactive: Boolean = discard,
    ): Boolean {
        if (requests.isEmpty()) return false
        var changed = false
        for (request in requests) {
            reads.remove(request)?.cancel()
            val slot = entries[request] ?: continue
            if (discard) {
                discardEntry(request, slot)
                changed = true
                continue
            }
            if (slot.subscriptionCount.value == 0) {
                if (discardInactive) {
                    entries.remove(request, slot)
                    changed = true
                } else {
                    slot.value =
                        slot.value?.let {
                            it.copy(state = it.state.copy(newlyLoaded = false), needsRefresh = true)
                        }
                }
                continue
            }
            if (slot.value?.state?.status == InlineImageStatus.Unavailable) {
                slot.value = null
                changed = true
                if (request.source !in denied.value) startRead(request, null)
            } else {
                slot.value =
                    slot.value?.let {
                        it.copy(state = it.state.copy(newlyLoaded = false), needsRefresh = true)
                    }
                if (request.source !in denied.value) startRead(request, get(request))
            }
        }
        if (changed) entryChanges.value++
        return changed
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
