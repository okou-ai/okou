package ai.okou.android.artifacts

import ai.okou.android.OkouApplication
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
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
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

/** Immutable file/delivery identity, independent of a storage grant's signature. */
internal fun imageVersion(identity: String, url: HttpUrl): String =
    scopeHash(listOf(identity, url.withoutImageSignature().toString()))

internal class ArtifactImageFile(
    val file: File,
    val cacheKey: String,
    val pin: () -> Closeable?,
    val discardUnreadable: suspend () -> Unit,
)

/** Session-owned transfers and pins; the application-owned Coil cache outlives this owner. */
internal class ArtifactImageFiles(
    private val context: () -> Context,
    private val transfers: SignedTransferClient,
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reads = mutableMapOf<String, Read>()
    private val disk
        get() = checkNotNull(context().imageLoader.diskCache)

    private class Read {
        val ready = CompletableDeferred<ArtifactImageFile?>()
        lateinit var job: Job
        var readers = 0
    }

    suspend fun <T> withFile(
        url: HttpUrl,
        version: String?,
        cachedOnly: Boolean = false,
        use: suspend (ArtifactImageFile) -> T,
    ): T? {
        val key = version ?: imageVersion("url", url)
        while (true) {
            currentCoroutineContext().ensureActive()
            val read =
                synchronized(reads) {
                    val previous = reads[key]
                    val next =
                        previous?.takeIf { it.readers > 0 && it.job.isActive }
                            ?: start(key, url, cachedOnly, previous?.job)
                    next.readers++
                    next
                }
            try {
                val file = read.ready.await()
                if (file != null) return use(file)
                if (cachedOnly) return null
                // The selected page can join a cache-only neighbor lookup which missed.
            } finally {
                release(read)
            }
        }
    }

    private fun start(key: String, url: HttpUrl, cachedOnly: Boolean, previous: Job?): Read {
        val read = Read()
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    previous?.join()
                    serve(read, key, url, cachedOnly)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (!scope.isActive) throw CancellationException("Image owner closed", error)
                    read.ready.completeExceptionally(error)
                }
            }
        read.job = job
        reads[key] = read
        job.invokeOnCompletion { cause ->
            if (cause != null) read.ready.completeExceptionally(cause)
            synchronized(reads) { if (reads[key] === read) reads.remove(key) }
        }
        job.start()
        return read
    }

    private suspend fun serve(read: Read, key: String, url: HttpUrl, cachedOnly: Boolean) {
        val cache = disk
        cache.openSnapshot(key)?.use { hold(read, key, it.data.toFile()) }
        if (cachedOnly) {
            synchronized(reads) { if (reads[key] === read) reads.remove(key) }
            read.ready.complete(null)
            return
        }
        // A working file remains available even if disk pressure evicts Coil's editor.
        val file = (context().applicationContext as OkouApplication).createImageReadFile()
        try {
            file.outputStream().use { output ->
                transfers.download(url, MAX_IMAGE_BYTES) { input -> input.copyTo(output) }
            }
            currentCoroutineContext().ensureActive()
            retain(cache, key, file)?.use {
                file.delete()
                hold(read, key, it.data.toFile())
            }
            hold(read, key, file)
        } finally {
            file.delete()
        }
    }

    private suspend fun hold(read: Read, key: String, file: File): Nothing {
        read.ready.complete(
            ArtifactImageFile(
                file,
                key,
                pin = { pin(key, read) },
                discardUnreadable = { discardUnreadable(key, read) },
            ),
        )
        awaitCancellation()
    }

    private fun pin(key: String, read: Read): Closeable? =
        synchronized(reads) {
            if (reads[key] !== read || read.readers == 0 || !read.job.isActive) return null
            read.readers++
            val closed = AtomicBoolean()
            Closeable { if (closed.compareAndSet(false, true)) release(read) }
        }

    fun pinActiveRead(key: String): Closeable? =
        synchronized(reads) { reads[key]?.let { pin(key, it) } }

    private fun release(read: Read) =
        synchronized(reads) {
            if (--read.readers == 0) read.job.cancel()
        }

    private fun retain(cache: DiskCache, key: String, file: File): DiskCache.Snapshot? =
        try {
            val editor = cache.openEditor(key)
            if (editor == null) cache.openSnapshot(key)
            else {
                try {
                    file.copyTo(editor.data.toFile(), overwrite = true)
                } catch (error: Throwable) {
                    editor.abort()
                    throw error
                }
                editor.commitAndOpenSnapshot()
            }
        } catch (_: IOException) {
            null // Cache writes are optional; the working file still serves the viewer.
        }

    suspend fun bitmap(
        url: HttpUrl,
        version: String?,
        edge: Int,
        onCached: (MemoryCache.Key) -> Unit = {},
    ): Bitmap? {
        currentCoroutineContext().ensureActive()
        val key = thumbnailKey(version ?: imageVersion("url", url), edge)
        cachedBitmap(key)?.let {
            onCached(key)
            return it
        }
        return withFile(url, version) { source ->
            val app = context()
            val request =
                ImageRequest.Builder(app)
                    .data(source.file)
                    .memoryCacheKey(key)
                    .size(edge, edge)
                    .scale(Scale.FIT)
                    .allowHardware(false)
                    .build()
            val result = app.imageLoader.execute(request) as? SuccessResult
            val bitmap = (result?.image as? BitmapImage)?.bitmap
            if (bitmap == null) source.discardUnreadable()
            result?.memoryCacheKey?.let(onCached)
            bitmap
        }
    }

    private fun thumbnailKey(sourceKey: String, edge: Int) =
        MemoryCache.Key(sourceKey, mapOf("thumbnail-edge" to edge.toString()))

    fun cachedBitmap(key: MemoryCache.Key): Bitmap? =
        (context().imageLoader.memoryCache?.get(key)?.image as? BitmapImage)?.bitmap

    fun cachedBitmap(sourceKey: String, edge: Int): Bitmap? =
        cachedBitmap(thumbnailKey(sourceKey, edge))

    /** Corrupt bytes may be retried. Permission changes never evict local media. */
    private suspend fun discardUnreadable(key: String, read: Read) {
        withContext(Dispatchers.IO) {
            synchronized(reads) {
                // A late decoder failure must not evict a replacement for this snapshot.
                if (reads[key] !== read || !read.job.isActive) return@withContext
                disk.remove(key)
                context().imageLoader.memoryCache?.let { cache ->
                    cache.keys.filter { it.key == key }.forEach(cache::remove)
                }
                reads.remove(key)
            }
        }
    }

    override fun close() {
        scope.cancel()
    }
}
