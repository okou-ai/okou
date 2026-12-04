package ai.okou.android.artifacts

import android.graphics.Bitmap
import coil3.memory.MemoryCache
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal const val ExternalImagePreviewPrefix = "external-image:"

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

/** Bounded reference/UI metadata. Coil owns retained images; the workspace owns finite reads. */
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

    private val entries = MutableStateFlow<Map<InlineImageRequest, Entry>>(emptyMap())
    private val refresh = MutableStateFlow(0L)
    private val denied = MutableStateFlow<Set<String>>(emptySet())
    private val reads = mutableMapOf<InlineImageRequest, Read>()

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observe(request: InlineImageRequest): Flow<InlineImageState?> =
        combine(refresh, denied) { revision, sources -> revision to (request.source in sources) }
            .distinctUntilChanged()
            .flatMapLatest { (revision, unavailable) ->
                val cached = get(request)
                if (unavailable) flowOf(InlineImageState(InlineImageStatus.Unavailable))
                else {
                    if (
                        entries.value[request]?.revision != revision ||
                            cached == null ||
                            cached.status == InlineImageStatus.Loading
                    )
                        startRead(request, revision, cached)
                    entries
                        .map { it[request] }
                        .distinctUntilChanged()
                        .onEach { if (it == null) startRead(request, revision, null) }
                        .map { render(it) }
                }
            }

    private fun startRead(request: InlineImageRequest, revision: Long, cached: InlineImageState?) {
        val previous = reads[request]
        if (previous?.revision == revision && previous.job.isActive) return
        previous?.job?.cancel()
        val cachedKey = entries.value[request]?.key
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
                    if (result.status == InlineImageStatus.Unavailable) deny(request.source)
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
            entries.value
                .filter { (request, entry) ->
                    request != reading &&
                        request.source == reading.source &&
                        entry.state.grant?.let {
                            if (originalOnly) it.originalVersion != grant.originalVersion
                            else it.version != grant.version
                        } == true
                }
                .keys
        removed.forEach { reads.remove(it)?.job?.cancel() }
        entries.value -= removed
    }

    fun get(request: InlineImageRequest): InlineImageState? =
        if (request.source in denied.value) InlineImageState(InlineImageStatus.Unavailable)
        else render(entries.value[request])?.copy(newlyLoaded = false)

    fun observeThumbnail(threadId: String, source: String) =
        entries.map { thumbnail(threadId, source) }.distinctUntilChanged()

    fun thumbnail(threadId: String, source: String): Bitmap? =
        entries.value.entries.firstNotNullOfOrNull { (request, entry) ->
            entry.key
                ?.takeIf {
                    request.threadId == threadId &&
                        request.source == source &&
                        source !in denied.value
                }
                ?.let(service.images::cachedBitmap)
        }

    fun unavailableSources(threadId: String): Set<String> =
        entries.value
            .filter { (request, entry) ->
                request.threadId == threadId &&
                    (request.source in denied.value ||
                        entry.state.status == InlineImageStatus.Unavailable)
            }
            .keys
            .mapTo(mutableSetOf()) { it.source }

    fun names(threadId: String) = entries.map { authorizedNames(threadId) }.distinctUntilChanged()

    fun authorizedNames(threadId: String): Map<String, String> =
        entries.value.entries
            .filter { it.key.threadId == threadId && it.key.source !in denied.value }
            .mapNotNull { (request, entry) ->
                entry.state.grant?.let { request.source to it.filename }
            }
            .toMap()

    fun revoke(source: String) {
        deny(source)
        reads.keys.filter { it.source == source }.forEach { reads.remove(it)?.job?.cancel() }
        entries.value =
            entries.value.mapValues { (request, entry) ->
                if (request.source == source)
                    entry.copy(state = InlineImageState(InlineImageStatus.Unavailable), key = null)
                else entry
            }
    }

    fun invalidate(threadIds: Set<String>? = null) {
        val removed =
            (entries.value.keys + reads.keys).filter {
                threadIds == null || it.threadId in threadIds
            }
        removed.forEach { reads.remove(it)?.job?.cancel() }
        denied.value -= removed.map { it.source }.toSet()
        entries.value -= removed.toSet()
        refresh.value++
    }

    fun revalidate() {
        refresh.value++
    }

    fun forgetVersion(version: String) {
        val removed = entries.value.filterValues { it.state.grant?.originalVersion == version }.keys
        removed.forEach { reads.remove(it)?.job?.cancel() }
        entries.value -= removed
        refresh.value++
    }

    fun revisit(threadId: String) {
        denied.value -=
            entries.value.keys.filter { it.threadId == threadId }.map { it.source }.toSet()
        refresh.value++
    }

    private fun put(request: InlineImageRequest, entry: Entry) {
        val next = (entries.value - request) + (request to entry)
        entries.value = if (next.size <= 256) next else next - next.keys.first()
    }

    private fun deny(source: String) {
        val next = (denied.value - source) + source
        denied.value = if (next.size <= 256) next else next - next.first()
    }
}
