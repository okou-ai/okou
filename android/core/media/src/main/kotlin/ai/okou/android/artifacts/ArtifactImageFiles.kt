package ai.okou.android.artifacts

import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.imageVersion
import ai.okou.android.api.scopeHash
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl

private const val UPLOADED_PREVIEW_EDGE = 720
private const val UPLOADED_VIDEO_POSTER_EDGE = 960
private const val UPLOADED_VIDEO_POSTER_JPEG_QUALITY = 88
private const val ANIMATED_IMAGE_EXTRA = "okou#animated_image"

data class CachedImageBitmap(
    val bitmap: Bitmap,
    val isAnimated: Boolean = false,
)

/** Immutable cache key for locally uploaded chat attachment image bytes. */
fun uploadedAttachmentImageKey(fileId: String): String =
    scopeHash(listOf("chat-attachment-upload", fileId))

/** Immutable cache key for a locally extracted poster frame of an uploaded chat video. */
fun uploadedAttachmentVideoPosterKey(fileId: String): String =
    scopeHash(listOf("chat-attachment-video-poster", fileId))

/** Session-owned transfers and pins; the application-owned Coil cache outlives this owner. */
class ArtifactImageFiles(
    private val context: () -> Context,
    transfers: SignedTransferClient,
) : Closeable {
    private val disk
        get() = checkNotNull(context().imageLoader.diskCache)

    private val pinned =
        PinnedDiskFiles(
            diskCache = { disk },
            createReadFile = {
                (context().applicationContext as ArtifactMediaHost).createImageReadFile()
            },
            transfers = transfers,
            maxFileBytes = MAX_IMAGE_BYTES,
            closeMessage = "Image owner closed",
            onEvict = ::removeMemoryPreview,
        )

    fun uploadedPreviewKey(cacheKey: String): MemoryCache.Key = MemoryCache.Key(cacheKey)

    fun removeMemoryPreview(cacheKey: String) = removeMemoryPreviews(setOf(cacheKey))

    fun removeMemoryPreviews(cacheKeys: Set<String>) {
        val cache = context().imageLoader.memoryCache ?: return
        for (key in cache.keys) {
            if (key.key in cacheKeys) cache.remove(key)
        }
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
                val snapshot =
                    cache.openSnapshot(cacheKey) ?: retainDiskCacheFile(cache, cacheKey, file)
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
        val animated = isAnimatedImage(file)
        val app = context()
        val request =
            ImageRequest.Builder(app)
                .data(file)
                .memoryCacheKey(key)
                .size(UPLOADED_PREVIEW_EDGE, UPLOADED_PREVIEW_EDGE)
                .scale(Scale.FIT)
                .allowHardware(false)
                .build()
        val result = app.imageLoader.execute(request) as? SuccessResult
        tagMemoryCacheAnimated(result?.memoryCacheKey, animated)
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
                    val file = it.data.toFile()
                    val animated = isAnimatedImage(file)
                    val app = context()
                    val request =
                        ImageRequest.Builder(app)
                            .data(file)
                            .memoryCacheKey(key)
                            .size(edge, edge)
                            .scale(Scale.FIT)
                            .allowHardware(false)
                            .build()
                    val success = app.imageLoader.execute(request) as? SuccessResult
                    val decoded = (success?.image as? BitmapImage)?.bitmap
                    if (decoded == null) {
                        unreadable = true
                    } else {
                        tagMemoryCacheAnimated(success.memoryCacheKey, animated)
                    }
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
    ): T? =
        pinned.withFile(
            url = url,
            version = version,
            cachedOnly = cachedOnly,
            fallbackCacheKey = fallbackCacheKey,
            use = use,
        )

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
        height: Int? = null,
        onCached: (MemoryCache.Key) -> Unit = {},
    ): Bitmap? {
        currentCoroutineContext().ensureActive()
        val targetKey = version ?: imageVersion("url", url)
        val key = thumbnailKey(targetKey, edge, height)
        cachedBitmap(key)?.let {
            onCached(key)
            return it
        }
        if (fallbackCacheKey != null && fallbackCacheKey != targetKey) {
            aliasCachedThumbnail(fallbackCacheKey, key, edge, height)?.let {
                onCached(key)
                return it
            }
        }
        return withFile(url, version, fallbackCacheKey = fallbackCacheKey) { source ->
            val animated = withContext(Dispatchers.IO) { isAnimatedImage(source.file) }
            val app = context()
            val request =
                ImageRequest.Builder(app)
                    .data(source.file)
                    .memoryCacheKey(key)
                    .size(edge, height ?: edge)
                    .scale(Scale.FIT)
                    .allowHardware(false)
                    .build()
            val result = app.imageLoader.execute(request) as? SuccessResult
            val bitmap = (result?.image as? BitmapImage)?.bitmap
            if (bitmap == null) {
                source.discardUnreadable()
            } else {
                tagMemoryCacheAnimated(result.memoryCacheKey, animated)
            }
            result?.memoryCacheKey?.let(onCached)
            bitmap
        }
    }

    private fun tagMemoryCacheAnimated(key: MemoryCache.Key?, isAnimated: Boolean) {
        if (key == null || !isAnimated) return
        val cache = context().imageLoader.memoryCache ?: return
        val existing = cache[key] ?: return
        if (existing.extras[ANIMATED_IMAGE_EXTRA] == true) return
        cache[key] = existing.copy(extras = existing.extras + (ANIMATED_IMAGE_EXTRA to true))
    }

    private fun aliasCachedThumbnail(
        sourceKey: String,
        targetKey: MemoryCache.Key,
        edge: Int,
        height: Int? = null,
    ): Bitmap? {
        val cache = context().imageLoader.memoryCache ?: return null
        val cached = cache[thumbnailKey(sourceKey, edge, height)] ?: return null
        val bitmap = (cached.image as? BitmapImage)?.bitmap ?: return null
        cache[targetKey] = cached.copy(image = bitmap.asImage())
        return bitmap
    }

    private fun thumbnailKey(sourceKey: String, edge: Int, height: Int? = null): MemoryCache.Key {
        val size = if (height == null || height == edge) edge.toString() else "${edge}x$height"
        return MemoryCache.Key(sourceKey, mapOf("thumbnail-edge" to size))
    }

    fun cachedImage(key: MemoryCache.Key): CachedImageBitmap? {
        val value = context().imageLoader.memoryCache?.get(key) ?: return null
        val bitmap = (value.image as? BitmapImage)?.bitmap ?: return null
        val isAnimated = value.extras[ANIMATED_IMAGE_EXTRA] == true
        return CachedImageBitmap(bitmap, isAnimated)
    }

    fun cachedImage(sourceKey: String, edge: Int): CachedImageBitmap? =
        cachedImage(thumbnailKey(sourceKey, edge))

    fun cachedBitmap(key: MemoryCache.Key): Bitmap? = cachedImage(key)?.bitmap

    fun cachedBitmap(sourceKey: String, edge: Int): Bitmap? =
        cachedBitmap(thumbnailKey(sourceKey, edge))

    private fun evictDiskAndMemory(cacheKey: String) {
        disk.remove(cacheKey)
        removeMemoryPreview(cacheKey)
    }

    override fun close() = pinned.close()
}
