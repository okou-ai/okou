package ai.okou.android.artifacts

import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.imageVersion
import coil3.disk.DiskCache
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.Files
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl

class PinnedDiskFile(
    val file: File,
    val cacheKey: String,
    val pin: () -> Closeable?,
    val discardUnreadable: suspend () -> Unit,
    val onRelease: (() -> Unit) -> Unit = {},
)

typealias ArtifactImageFile = PinnedDiskFile

typealias ArtifactPdfFile = PinnedDiskFile

typealias ArtifactZipFile = PinnedDiskFile

private fun DiskCache.Editor.linkWorkingFile(file: File): Boolean =
    try {
        // Only replace our disposable name. Coil owns the editor path through commit or eviction.
        val source = data.toFile().toPath()
        Files.deleteIfExists(file.toPath())
        Files.createLink(file.toPath(), source)
        true
    } catch (_: IOException) {
        false
    } catch (_: UnsupportedOperationException) {
        false
    }

private fun DiskCache.Editor.abortQuietly() {
    try {
        abort()
    } catch (_: IOException) {
        // Cleanup must not hide a transfer failure or block a working-file read.
    }
}

internal suspend fun retainDiskCacheFile(
    cache: DiskCache,
    key: String,
    file: File,
    download: (suspend () -> Unit)? = null,
): DiskCache.Snapshot? {
    val editor =
        try {
            cache.openEditor(key)
        } catch (_: IOException) {
            null
        }
    val linked =
        try {
            // Caller-owned uploads can still change. Only link a fresh download.
            val shared = download != null && editor != null && editor.linkWorkingFile(file)
            download?.invoke()
            shared
        } catch (error: Throwable) {
            editor?.abortQuietly()
            throw error
        }
    return try {
        if (editor == null) return cache.openSnapshot(key)
        if (!linked) {
            editor.data.toFile().outputStream().use { Files.copy(file.toPath(), it) }
        }
        editor.commitAndOpenSnapshot()
    } catch (_: IOException) {
        editor?.abortQuietly()
        null // Cache writes are optional; the working file still serves the viewer.
    }
}

/** Session-owned transfers and pins; the underlying application disk cache outlives this owner. */
class PinnedDiskFiles(
    private val diskCache: () -> DiskCache,
    private val createReadFile: () -> File,
    private val transfers: SignedTransferClient,
    private val maxFileBytes: Long,
    private val closeMessage: String,
    private val onEvict: (String) -> Unit = {},
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reads = mutableMapOf<String, Read>()

    private class Read {
        val ready = CompletableDeferred<PinnedDiskFile?>()
        lateinit var job: Job
        var readers = 0
        val releaseListeners = mutableListOf<() -> Unit>()
        var released = false
    }

    suspend fun <T> withFile(
        url: HttpUrl,
        version: String?,
        cachedOnly: Boolean = false,
        fallbackCacheKey: String? = null,
        use: suspend (PinnedDiskFile) -> T,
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
                    if (!scope.isActive) throw CancellationException(closeMessage, error)
                    read.ready.completeExceptionally(error)
                }
            }
        read.job = job
        reads[key] = read
        job.invokeOnCompletion { cause ->
            if (cause != null) read.ready.completeExceptionally(cause)
            val listeners =
                synchronized(reads) {
                    if (reads[key] === read) reads.remove(key)
                    drainReleaseListenersLocked(read)
                }
            listeners.forEach { it() }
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
        val cache = diskCache()
        openValidSnapshot(cache, key)?.use {
            hold(read, key, it.data.toFile(), fallbackCacheKey = null)
        }
        if (fallbackCacheKey != null && fallbackCacheKey != key) {
            openValidSnapshot(cache, fallbackCacheKey)?.use {
                hold(read, key, it.data.toFile(), fallbackCacheKey = fallbackCacheKey)
            }
        }
        if (cachedOnly) {
            synchronized(reads) { if (reads[key] === read) reads.remove(key) }
            read.ready.complete(null)
            return
        }
        // A working file remains available even if disk pressure evicts the cache editor.
        val file = createReadFile()
        try {
            val snapshot =
                retainDiskCacheFile(cache, key, file) {
                    file.outputStream().use { output ->
                        transfers.download(url, maxFileBytes) { input -> input.copyTo(output) }
                    }
                    currentCoroutineContext().ensureActive()
                }
            snapshot?.use {
                file.delete()
                hold(read, key, it.data.toFile(), fallbackCacheKey = null)
            }
            hold(read, key, file, fallbackCacheKey = null)
        } finally {
            file.delete()
        }
    }

    private fun openValidSnapshot(cache: DiskCache, key: String): DiskCache.Snapshot? {
        val snapshot = openSnapshotOrNull(cache, key) ?: return null
        val cached = snapshot.data.toFile()
        if (cached.isFile && cached.length() > 0L) return snapshot
        try {
            snapshot.close()
        } catch (_: IOException) {}
        removeQuietly(cache, key)
        return null
    }

    private suspend fun hold(
        read: Read,
        key: String,
        file: File,
        fallbackCacheKey: String?,
    ): Nothing {
        read.ready.complete(
            PinnedDiskFile(
                file = file,
                cacheKey = key,
                pin = { pin(key, read) },
                discardUnreadable = { discardUnreadable(key, read, fallbackCacheKey) },
                onRelease = { onRelease(read, it) },
            ),
        )
        awaitCancellation()
    }

    private fun pin(key: String, read: Read): Closeable? =
        synchronized(reads) {
            if (reads[key] !== read || read.released || read.readers == 0 || !read.job.isActive) {
                return null
            }
            read.readers++
            val closed = AtomicBoolean()
            Closeable { if (closed.compareAndSet(false, true)) release(read) }
        }

    private fun onRelease(read: Read, listener: () -> Unit) {
        val runNow =
            synchronized(reads) {
                if (read.released) true
                else {
                    read.releaseListeners.add(listener)
                    false
                }
            }
        if (runNow) listener()
    }

    private fun drainReleaseListenersLocked(read: Read): List<() -> Unit> {
        if (read.released) return emptyList()
        read.released = true
        val snapshot = read.releaseListeners.toList()
        read.releaseListeners.clear()
        return snapshot
    }

    private fun release(read: Read) {
        val listeners =
            synchronized(reads) {
                if (--read.readers == 0) {
                    read.job.cancel()
                    drainReleaseListenersLocked(read)
                } else null
            }
        listeners?.forEach { it() }
    }

    private fun openSnapshotOrNull(cache: DiskCache, key: String): DiskCache.Snapshot? =
        try {
            cache.openSnapshot(key)
        } catch (_: IOException) {
            null // Cache storage failures degrade silently to working-file reads.
        }

    private fun removeQuietly(cache: DiskCache, key: String) {
        try {
            cache.remove(key)
        } catch (_: IOException) {
            // Cache storage failures stay silent in the UI; the active read still detaches.
        }
    }

    private fun evict(cache: DiskCache, key: String) {
        removeQuietly(cache, key)
        onEvict(key)
    }

    /** Corrupt bytes may be retried. Permission changes never evict local media. */
    private suspend fun discardUnreadable(key: String, read: Read, fallbackCacheKey: String?) {
        withContext(Dispatchers.IO) {
            synchronized(reads) {
                // A late opener failure must not evict a replacement for this snapshot.
                if (reads[key] !== read || !read.job.isActive) return@withContext
                val cache = diskCache()
                evict(cache, key)
                if (fallbackCacheKey != null && fallbackCacheKey != key) {
                    evict(cache, fallbackCacheKey)
                }
                reads.remove(key)
            }
        }
    }

    override fun close() {
        val listeners =
            synchronized(reads) {
                reads.values.flatMap(::drainReleaseListenersLocked)
            }
        scope.cancel()
        listeners.forEach { it() }
    }
}
