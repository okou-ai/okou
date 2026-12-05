package ai.okou.android.artifacts

import android.graphics.Bitmap
import coil3.memory.MemoryCache
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal const val ExternalImagePreviewPrefix = "external-image:"
private const val MaxRecentImages = 256

internal fun inlineImageSource(destination: String): String? =
    messageArtifactLink(destination)?.takeIf { it.startsWith("/artifacts/") }
        ?: artifactHttpsUrl(destination)?.let { "$ExternalImagePreviewPrefix$it" }

internal data class InlineImageRequest(val threadId: String, val source: String, val width: Int)

internal data class InlineImageGrant(
    val previewId: String,
    val filename: String,
    val version: String? = null,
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
        val revision: Long,
    )

    private data class Read(val revision: Long, val job: Job)

    private val entries = linkedMapOf<InlineImageRequest, MutableStateFlow<Entry?>>()
    private val entryChanges = MutableStateFlow(0L)
    private val refresh = MutableStateFlow(0L)
    private val denied = MutableStateFlow<Set<String>>(emptySet())
    private val reads = mutableMapOf<InlineImageRequest, Read>()

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observe(request: InlineImageRequest): Flow<InlineImageState?> =
        combine(refresh, denied) { revision, sources -> revision to (request.source in sources) }
            .distinctUntilChanged()
            .flatMapLatest { (revision, unavailable) ->
                if (unavailable)
                    return@flatMapLatest flowOf(InlineImageState(InlineImageStatus.Unavailable))
                val slot = entries.getOrPut(request) { MutableStateFlow(null) }
                slot
                    .onSubscription {
                        val entry = slot.value ?: return@onSubscription
                        val cached = get(request)
                        if (
                            entry.revision != revision ||
                                cached?.status == InlineImageStatus.Loading
                        )
                            startRead(request, revision, cached)
                    }
                    .onEach { if (it == null) startRead(request, revision, null) }
                    .map(::render)
                    .onCompletion {
                        if (slot.value == null && slot.subscriptionCount.value == 0)
                            entries.remove(request, slot)
                        if (trimInactive()) entryChanges.value++
                    }
            }

    private fun startRead(request: InlineImageRequest, revision: Long, cached: InlineImageState?) {
        val previous = reads[request]
        if (previous?.revision == revision && previous.job.isActive) return
        previous?.job?.cancel()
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
                                        retireOtherVersions(request, authorized)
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
                                                    revision,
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
                            retireOtherVersions(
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
                    put(request, Entry(result.copy(bitmap = null), retainedKey, revision))
                    if (result.status == InlineImageStatus.Unavailable) revoke(request.source)
                } finally {
                    if (reads[request]?.job === current) reads.remove(request)
                }
            }
        reads[request] = Read(revision, job)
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

    private fun retireOtherVersions(
        reading: InlineImageRequest,
        grant: InlineImageGrant,
        originalOnly: Boolean = false,
    ) {
        val removed =
            entries
                .filter { (request, slot) ->
                    request != reading &&
                        request.source == reading.source &&
                        slot.value?.state?.grant?.let {
                            if (originalOnly) it.originalVersion != grant.originalVersion
                            else it.version != grant.version
                        } == true
                }
                .keys
        forget(removed)
    }

    fun get(request: InlineImageRequest): InlineImageState? =
        if (request.source in denied.value) InlineImageState(InlineImageStatus.Unavailable)
        else render(entries[request]?.value)?.copy(newlyLoaded = false)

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
        entries
            .filter { (request, slot) ->
                request.threadId == threadId &&
                    (request.source in denied.value ||
                        slot.value?.state?.status == InlineImageStatus.Unavailable)
            }
            .keys
            .mapTo(mutableSetOf()) { it.source }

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
        reads.keys.filter { it.source == source }.forEach { reads.remove(it)?.job?.cancel() }
        val unavailable =
            Entry(InlineImageState(InlineImageStatus.Unavailable), null, refresh.value)
        entries.filterKeys { it.source == source }.values.forEach { it.value = unavailable }
        entryChanges.value++
    }

    fun invalidate(threadIds: Set<String>? = null) {
        val removed =
            (entries.keys + reads.keys).filter {
                threadIds == null || it.threadId in threadIds
            }
        forget(removed)
        denied.value -= removed.map { it.source }.toSet()
        refresh.value++
    }

    fun revalidate() {
        refresh.value++
    }

    fun forgetVersion(version: String) {
        forget(entries.filterValues { it.value?.state?.grant?.originalVersion == version }.keys)
        refresh.value++
    }

    fun revisit(threadId: String) {
        if (denied.value.isNotEmpty()) {
            val retained = entries.keys.groupBy { it.source }
            denied.value =
                denied.value.filterTo(mutableSetOf()) { source ->
                    retained[source]?.none { it.threadId == threadId } == true
                }
        }
        refresh.value++
    }

    private fun forget(requests: Collection<InlineImageRequest>) {
        if (requests.isEmpty()) return
        for (request in requests) {
            reads.remove(request)?.job?.cancel()
            val slot = entries[request] ?: continue
            if (slot.subscriptionCount.value == 0) entries.remove(request) else slot.value = null
        }
        entryChanges.value++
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
