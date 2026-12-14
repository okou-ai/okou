package ai.okou.android.artifacts

import ai.okou.android.OkouApplication
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.auth.scopeHash
import android.content.Context
import android.graphics.Bitmap
import coil3.BitmapImage
import coil3.asImage
import coil3.disk.DiskCache
import coil3.imageLoader
import coil3.memory.MemoryCache
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.size.Scale
import coil3.video.VideoFrameDecoder
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import okhttp3.HttpUrl

private const val UPLOADED_PREVIEW_EDGE = 720
private const val UPLOADED_VIDEO_POSTER_EDGE = 960
private const val UPLOADED_VIDEO_POSTER_JPEG_QUALITY = 88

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

/** Immutable cache key for locally uploaded chat attachment image bytes. */
internal fun uploadedAttachmentImageKey(fileId: String): String =
    scopeHash(listOf("chat-attachment-upload", fileId))

/** Immutable cache key for a locally extracted poster frame of an uploaded chat video. */
internal fun uploadedAttachmentVideoPosterKey(fileId: String): String =
    scopeHash(listOf("chat-attachment-video-poster", fileId))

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

    fun uploadedPreviewKey(cacheKey: String): MemoryCache.Key = MemoryCache.Key(cacheKey)

    fun removeMemoryPreview(cacheKey: String) {
        context().imageLoader.memoryCache?.remove(uploadedPreviewKey(cacheKey))
    }

    suspend fun retainLocalFile(
        cacheKey: String,
        file: File,
        maxDiskBytes: Long = MAX_IMAGE_BYTES,
    ): Boolean =
        withContext(Dispatchers.IO) {
            try {
                if (!file.isFile) return@withContext false
                val length = file.length()
                if (length <= 0L) return@withContext false
                if (length > maxDiskBytes) {
                    warmUploadedPreview(cacheKey, file)
                    return@withContext false
                }
                val cache = disk
                val snapshot = cache.openSnapshot(cacheKey) ?: retain(cache, cacheKey, file)
                if (snapshot != null) {
                    snapshot.use { warmUploadedPreview(cacheKey, it.data.toFile()) }
                    true
                } else {
                    warmUploadedPreview(cacheKey, file)
                    false
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        }

    suspend fun retainLocalVideoPoster(cacheKey: String, file: File): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val cache = disk
                cache.openSnapshot(cacheKey)?.use {
                    warmUploadedPreview(cacheKey, it.data.toFile())
                    return@withContext true
                }
                if (!file.isFile || !file.canRead()) return@withContext false
                val app = context()
                val request =
                    ImageRequest.Builder(app)
                        .data(file)
                        // Staged attachments use extensionless UUID filenames; their kind is known.
                        .decoderFactory { result, options, _ ->
                            VideoFrameDecoder(result.source, options)
                        }
                        .size(UPLOADED_VIDEO_POSTER_EDGE, UPLOADED_VIDEO_POSTER_EDGE)
                        .scale(Scale.FIT)
                        .allowHardware(false)
                        .memoryCachePolicy(CachePolicy.DISABLED)
                        .diskCachePolicy(CachePolicy.DISABLED)
                        .build()
                val result = app.imageLoader.execute(request) as? SuccessResult
                val bitmap = (result?.image as? BitmapImage)?.bitmap ?: return@withContext false
                val retained = retainBitmapAsJpeg(cache, cacheKey, bitmap)
                app.imageLoader.memoryCache?.set(
                    uploadedPreviewKey(cacheKey),
                    MemoryCache.Value(bitmap.asImage()),
                )
                retained
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        }

    private suspend fun warmUploadedPreview(cacheKey: String, file: File) {
        val key = uploadedPreviewKey(cacheKey)
        if (cachedBitmap(key) != null) return
        val app = context()
        val request =
            ImageRequest.Builder(app)
                .data(file)
                .memoryCacheKey(key)
                .size(UPLOADED_PREVIEW_EDGE, UPLOADED_PREVIEW_EDGE)
                .scale(Scale.FIT)
                .allowHardware(false)
                .build()
        app.imageLoader.execute(request)
    }

    suspend fun cachedBitmapFromDisk(
        sourceKey: String,
        memorySourceKey: String,
        edge: Int,
        onCached: (MemoryCache.Key) -> Unit = {},
    ): Bitmap? {
        currentCoroutineContext().ensureActive()
        val key = thumbnailKey(memorySourceKey, edge)
        cachedBitmap(key)?.let {
            onCached(key)
            return it
        }
        if (memorySourceKey != sourceKey) {
            aliasCachedThumbnail(sourceKey, key, edge)?.let {
                onCached(key)
                return it
            }
        }
        val (bitmap, cachedKey) =
            withContext(Dispatchers.IO) {
                val cache = disk
                val snapshot = cache.openSnapshot(sourceKey) ?: return@withContext null to null
                var unreadable = false
                val result = snapshot.use {
                    val app = context()
                    val request =
                        ImageRequest.Builder(app)
                            .data(it.data.toFile())
                            .memoryCacheKey(key)
                            .size(edge, edge)
                            .scale(Scale.FIT)
                            .allowHardware(false)
                            .build()
                    val success = app.imageLoader.execute(request) as? SuccessResult
                    val decoded = (success?.image as? BitmapImage)?.bitmap
                    if (decoded == null) unreadable = true
                    decoded to success?.memoryCacheKey
                }
                if (unreadable) evictDiskAndMemory(sourceKey)
                result
            }
        cachedKey?.let(onCached)
        return bitmap
    }

    suspend fun <T> withFile(
        url: HttpUrl,
        version: String?,
        cachedOnly: Boolean = false,
        fallbackCacheKey: String? = null,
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
                            ?: start(key, url, cachedOnly, fallbackCacheKey, previous?.job)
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

    private fun start(
        key: String,
        url: HttpUrl,
        cachedOnly: Boolean,
        fallbackCacheKey: String?,
        previous: Job?,
    ): Read {
        val read = Read()
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    previous?.join()
                    serve(read, key, url, cachedOnly, fallbackCacheKey)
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

    private suspend fun serve(
        read: Read,
        key: String,
        url: HttpUrl,
        cachedOnly: Boolean,
        fallbackCacheKey: String?,
    ) {
        val cache = disk
        cache.openSnapshot(key)?.use { hold(read, key, it.data.toFile(), fallbackCacheKey = null) }
        if (fallbackCacheKey != null && fallbackCacheKey != key) {
            cache.openSnapshot(fallbackCacheKey)?.use {
                hold(read, key, it.data.toFile(), fallbackCacheKey = fallbackCacheKey)
            }
        }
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
                hold(read, key, it.data.toFile(), fallbackCacheKey = null)
            }
            hold(read, key, file, fallbackCacheKey = null)
        } finally {
            file.delete()
        }
    }

    private suspend fun hold(
        read: Read,
        key: String,
        file: File,
        fallbackCacheKey: String?,
    ): Nothing {
        read.ready.complete(
            ArtifactImageFile(
                file,
                key,
                pin = { pin(key, read) },
                discardUnreadable = { discardUnreadable(key, read, fallbackCacheKey) },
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

    private fun retainBitmapAsJpeg(cache: DiskCache, key: String, bitmap: Bitmap): Boolean =
        try {
            val editor = cache.openEditor(key)
            if (editor == null) cache.openSnapshot(key)?.use { true } == true
            else {
                val compressed =
                    try {
                        editor.data.toFile().outputStream().use { output ->
                            bitmap.compress(
                                Bitmap.CompressFormat.JPEG,
                                UPLOADED_VIDEO_POSTER_JPEG_QUALITY,
                                output,
                            )
                        }
                    } catch (error: Throwable) {
                        editor.abort()
                        throw error
                    }
                if (compressed) {
                    editor.commitAndOpenSnapshot()?.use { true } == true
                } else {
                    editor.abort()
                    false
                }
            }
        } catch (_: IOException) {
            false
        }

    suspend fun bitmap(
        url: HttpUrl,
        version: String?,
        edge: Int,
        fallbackCacheKey: String? = null,
        onCached: (MemoryCache.Key) -> Unit = {},
    ): Bitmap? {
        currentCoroutineContext().ensureActive()
        val targetKey = version ?: imageVersion("url", url)
        val key = thumbnailKey(targetKey, edge)
        cachedBitmap(key)?.let {
            onCached(key)
            return it
        }
        if (fallbackCacheKey != null && fallbackCacheKey != targetKey) {
            aliasCachedThumbnail(fallbackCacheKey, key, edge)?.let {
                onCached(key)
                return it
            }
        }
        return withFile(url, version, fallbackCacheKey = fallbackCacheKey) { source ->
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

    private fun aliasCachedThumbnail(
        sourceKey: String,
        targetKey: MemoryCache.Key,
        edge: Int,
    ): Bitmap? {
        val bitmap = cachedBitmap(thumbnailKey(sourceKey, edge)) ?: return null
        context().imageLoader.memoryCache?.set(targetKey, MemoryCache.Value(bitmap.asImage()))
        return bitmap
    }

    private fun thumbnailKey(sourceKey: String, edge: Int) =
        MemoryCache.Key(sourceKey, mapOf("thumbnail-edge" to edge.toString()))

    fun cachedBitmap(key: MemoryCache.Key): Bitmap? =
        (context().imageLoader.memoryCache?.get(key)?.image as? BitmapImage)?.bitmap

    fun cachedBitmap(sourceKey: String, edge: Int): Bitmap? =
        cachedBitmap(thumbnailKey(sourceKey, edge))

    private fun evictDiskAndMemory(cacheKey: String) {
        disk.remove(cacheKey)
        context().imageLoader.memoryCache?.let { cache ->
            cache.keys.filter { it.key == cacheKey }.forEach(cache::remove)
        }
    }

    /** Corrupt bytes may be retried. Permission changes never evict local media. */
    private suspend fun discardUnreadable(key: String, read: Read, fallbackCacheKey: String?) {
        withContext(Dispatchers.IO) {
            synchronized(reads) {
                // A late decoder failure must not evict a replacement for this snapshot.
                if (reads[key] !== read || !read.job.isActive) return@withContext
                evictDiskAndMemory(key)
                if (fallbackCacheKey != null && fallbackCacheKey != key) {
                    evictDiskAndMemory(fallbackCacheKey)
                }
                reads.remove(key)
            }
        }
    }

    override fun close() {
        scope.cancel()
    }
}
