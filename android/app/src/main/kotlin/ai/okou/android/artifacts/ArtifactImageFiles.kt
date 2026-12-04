package ai.okou.android.artifacts

import ai.okou.android.api.SignedTransferClient
import ai.okou.android.auth.scopeHash
import android.content.Context
import android.graphics.Bitmap
import coil3.BitmapImage
import coil3.disk.DiskCache
import coil3.imageLoader
import coil3.memory.MemoryCache
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.size.Scale
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl

internal fun HttpUrl.withoutImageSignature(): HttpUrl =
    if ("X-Amz-Signature" in queryParameterNames)
        newBuilder()
            .removeAllQueryParameters("X-Amz-Algorithm")
            .removeAllQueryParameters("X-Amz-Credential")
            .removeAllQueryParameters("X-Amz-Date")
            .removeAllQueryParameters("X-Amz-Expires")
            .removeAllQueryParameters("X-Amz-Security-Token")
            .removeAllQueryParameters("X-Amz-Signature")
            .removeAllQueryParameters("X-Amz-SignedHeaders")
            .build()
    else this

/** A file ID can survive an edit, and signatures can rotate for the same stored object. */
internal fun imageVersion(identity: String, url: HttpUrl): String =
    scopeHash(listOf(identity, url.withoutImageSignature().toString()))

internal class ArtifactImageFile(
    val file: File,
    val cacheKey: String,
    val pin: () -> Closeable?,
)

/**
 * One workspace session owns in-flight transfers. Readers pin Coil's disk snapshot through zoom.
 */
internal class ArtifactImageFiles(
    private val context: () -> Context,
    private val transfers: SignedTransferClient,
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reads = mutableMapOf<String, Read>()

    // Only this session can resolve a confirmed version to its opaque Coil key.
    private class Entry(val version: String?) {
        val key = UUID.randomUUID().toString()
        var file: File? = null
    }

    private val entries = mutableMapOf<String, Entry>()
    private var nextPrune = 256
    private val disk
        get() = checkNotNull(context().imageLoader.diskCache)

    private class Read {
        val ready = CompletableDeferred<ArtifactImageFile?>()
        lateinit var job: Job
        var readers = 0
        var retired = false
    }

    suspend fun <T> withFile(
        url: HttpUrl,
        version: String?,
        cachedOnly: Boolean = false,
        use: suspend (ArtifactImageFile) -> T,
    ): T? {
        if (version == null && cachedOnly) return null
        while (true) {
            currentCoroutineContext().ensureActive()
            val read =
                synchronized(reads) {
                    val entry =
                        when {
                            version == null -> Entry(null)
                            cachedOnly -> entries[version] ?: return null
                            else -> entries.getOrPut(version) { Entry(version) }
                        }
                    val key = entry.key
                    val previous = reads[key]
                    val next =
                        previous?.takeIf { it.readers > 0 && it.job.isActive }
                            ?: start(entry, url, cachedOnly, previous?.job)
                    next.readers++
                    next
                }
            try {
                val file = read.ready.await()
                if (file != null) return use(file)
                if (cachedOnly) return null
                // A cache-only neighbor lookup missed just as the selected page joined it.
            } finally {
                release(read)
            }
        }
    }

    private fun start(
        entry: Entry,
        url: HttpUrl,
        cachedOnly: Boolean,
        previous: Job?,
    ): Read {
        val key = entry.key
        val read = Read()
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    previous?.join()
                    serve(read, entry, url, cachedOnly)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    read.ready.completeExceptionally(error)
                }
            }
        read.job = job
        reads[key] = read
        job.invokeOnCompletion { cause ->
            if (cause != null) read.ready.completeExceptionally(cause)
            synchronized(reads) {
                if (reads[key] === read) {
                    reads.remove(key)
                    if (entry.file == null && entries[entry.version] === entry)
                        entries.remove(entry.version)
                }
            }
        }
        job.start()
        return read
    }

    private suspend fun serve(read: Read, entry: Entry, url: HttpUrl, cachedOnly: Boolean) {
        val cache = disk
        if (entry.version != null)
            cache.openSnapshot(entry.key)?.use {
                hold(read, entry, it.data.toFile())
            }
        if (cachedOnly) {
            synchronized(reads) { if (reads[entry.key] === read) reads.remove(entry.key) }
            read.ready.complete(null)
            return
        }
        // An LRU can evict an in-progress editor when other large images are being drawn.
        // Keep the working file private to its readers until the last one releases it.
        val file = File.createTempFile("read-", ".image", workingDirectory(context()))
        try {
            file.outputStream().use { output ->
                transfers.download(url, MAX_IMAGE_BYTES) { input -> input.copyTo(output) }
            }
            currentCoroutineContext().ensureActive()
            try {
                hold(read, entry, file)
            } finally {
                if (entry.version != null) retain(cache, entry, file)
            }
        } finally {
            file.delete()
        }
    }

    private suspend fun hold(read: Read, entry: Entry, file: File): Nothing {
        synchronized(reads) {
            if (entry.version != null && entries[entry.version] !== entry)
                throw CancellationException("Image access changed")
            entry.file = file
            read.ready.complete(ArtifactImageFile(file, entry.key) { pin(read) })
        }
        pruneEvictedEntries()
        awaitCancellation()
    }

    // Coil trims the shared disk and bitmap caches independently of this session's lookup table.
    private fun pruneEvictedEntries() {
        val candidates =
            synchronized(reads) {
                if (entries.size < nextPrune) return
                nextPrune = entries.size * 2
                entries.filterValues { it.key !in reads }
            }
        val decoded =
            context().imageLoader.memoryCache?.keys.orEmpty().mapTo(hashSetOf()) { it.key }
        val evicted = candidates.filterValues { it.key !in decoded && it.file?.exists() != true }
        synchronized(reads) {
            for ((version, entry) in evicted) {
                if (entries[version] === entry && entry.key !in reads) entries.remove(version)
            }
            nextPrune = maxOf(256, entries.size * 2)
        }
    }

    private fun pin(read: Read): Closeable? =
        synchronized(reads) {
            if (read.readers == 0 || read.retired || !read.job.isActive) return null
            read.readers++
            val closed = AtomicBoolean()
            Closeable { if (closed.compareAndSet(false, true)) release(read) }
        }

    private fun release(read: Read) =
        synchronized(reads) {
            if (--read.readers == 0) read.job.cancel()
        }

    private fun retain(cache: DiskCache, entry: Entry, file: File) {
        if (synchronized(reads) { entries[entry.version] !== entry }) return
        try {
            val editor = cache.openEditor(entry.key) ?: return
            try {
                val destination = editor.data.toFile()
                if (!file.renameTo(destination)) file.copyTo(destination, overwrite = true)
            } catch (error: Throwable) {
                editor.abort()
                throw error
            }
            editor.commitAndOpenSnapshot()?.use { snapshot ->
                val current =
                    synchronized(reads) {
                        entry.file = snapshot.data.toFile()
                        entries[entry.version] === entry
                    }
                if (!current) cache.remove(entry.key)
            }
        } catch (_: IOException) {
            // A cache write is optional after all readers have received the original.
        }
    }

    suspend fun bitmap(
        url: HttpUrl,
        version: String?,
        edge: Int,
        onCached: (MemoryCache.Key) -> Unit = {},
    ): Bitmap? {
        currentCoroutineContext().ensureActive()
        val retainedKey = synchronized(reads) { entries[version]?.key }
        if (retainedKey != null) {
            val key = thumbnailKey(retainedKey, edge)
            cachedBitmap(version, key)?.let { bitmap ->
                onCached(key)
                return bitmap
            }
        }
        return withFile(url, version) { source ->
            val app = context()
            val request =
                ImageRequest.Builder(app)
                    .data(source.file)
                    .memoryCacheKey(thumbnailKey(source.cacheKey, edge))
                    .size(edge, edge)
                    .scale(Scale.FIT)
                    .allowHardware(false)
                    .build()
            val result = app.imageLoader.execute(request) as? SuccessResult
            val bitmap = (result?.image as? BitmapImage)?.bitmap
            if (bitmap == null) discardUnreadable(version, source.cacheKey)
            result?.memoryCacheKey?.let(onCached)
            bitmap
        }
    }

    private fun thumbnailKey(sourceKey: String, edge: Int) =
        MemoryCache.Key(sourceKey, mapOf("thumbnail-edge" to edge.toString()))

    fun cachedBitmap(version: String?, key: MemoryCache.Key): Bitmap? {
        if (version != null && synchronized(reads) { entries[version]?.key } != key.key) return null
        return (context().imageLoader.memoryCache?.get(key)?.image as? BitmapImage)?.bitmap
    }

    /** Drop all derived sizes before a fresh grant can acquire the same version again. */
    fun invalidate(version: String? = null) = invalidate(version, expectedKey = null)

    fun discardUnreadable(version: String?, cacheKey: String) {
        if (version != null) invalidate(version, expectedKey = cacheKey)
    }

    private fun invalidate(version: String?, expectedKey: String?) {
        val removed =
            synchronized(reads) {
                if (expectedKey != null && entries[version]?.key != expectedKey) return
                val keys = entries.filterKeys {
                    version == null || it == version || it.startsWith("$version/")
                }
                for ((id, entry) in keys) {
                    entries.remove(id)
                    // Readers which have already received a snapshot keep it pinned for drawing.
                    reads[entry.key]?.let {
                        it.retired = true
                        if (!it.ready.isCompleted) it.job.cancel()
                    }
                }
                keys.values.mapTo(mutableSetOf()) { it.key }
            }
        if (removed.isEmpty()) return
        evictionScope.launch {
            val loader = context().imageLoader
            for (key in removed) {
                try {
                    loader.diskCache?.remove(key)
                } catch (_: IOException) {
                    /* The session has already discarded its lookup key. */
                }
            }
            loader.memoryCache?.let { cache ->
                cache.keys.filter { it.key in removed }.forEach(cache::remove)
            }
        }
    }

    override fun close() {
        invalidate()
        scope.cancel()
    }

    private companion object {
        val evictionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private var initializedDirectory: File? = null

        @Synchronized
        fun workingDirectory(context: Context): File {
            val directory = File(context.cacheDir, "artifact-image-reads")
            if (initializedDirectory != directory) {
                directory.listFiles()?.forEach { it.delete() }
                initializedDirectory = directory
            }
            directory.mkdirs()
            return directory
        }
    }
}
