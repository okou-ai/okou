package ai.okou.android.artifacts

import ai.okou.android.OkouApplication
import ai.okou.android.api.SignedTransferClient
import android.content.Context
import coil3.disk.DiskCache
import java.io.Closeable
import java.io.File
import java.io.IOException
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

internal const val MAX_PDF_BYTES = 128L * 1024 * 1024

internal class ArtifactPdfFile(
    val file: File,
    val cacheKey: String,
    val pin: () -> Closeable?,
    val discardUnreadable: suspend () -> Unit,
    val onRelease: (() -> Unit) -> Unit = {},
)

/** Session-owned transfers and pins; the application-owned PDF disk cache outlives this owner. */
internal class ArtifactPdfFiles(
    private val diskCache: () -> DiskCache,
    private val createReadFile: () -> File,
    private val transfers: SignedTransferClient,
    private val maxFileBytes: Long = MAX_PDF_BYTES,
) : Closeable {
    constructor(
        context: () -> Context,
        transfers: SignedTransferClient,
        maxFileBytes: Long = MAX_PDF_BYTES,
    ) : this(
        diskCache = { (context().applicationContext as OkouApplication).pdfDiskCache },
        createReadFile = { (context().applicationContext as OkouApplication).createPdfReadFile() },
        transfers = transfers,
        maxFileBytes = maxFileBytes,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reads = mutableMapOf<String, Read>()

    private class Read {
        val ready = CompletableDeferred<ArtifactPdfFile?>()
        lateinit var job: Job
        var readers = 0
        val releaseListeners = mutableListOf<() -> Unit>()
        var released = false
    }

    suspend fun <T> withFile(
        url: HttpUrl,
        version: String?,
        cachedOnly: Boolean = false,
        use: suspend (ArtifactPdfFile) -> T,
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
                    if (!scope.isActive) throw CancellationException("PDF owner closed", error)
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

    private suspend fun serve(read: Read, key: String, url: HttpUrl, cachedOnly: Boolean) {
        val cache = diskCache()
        openSnapshotOrNull(cache, key)?.let { snapshot ->
            val cached = snapshot.data.toFile()
            if (cached.isFile && cached.length() > 0L) {
                snapshot.use { hold(read, key, cached) }
            } else {
                try {
                    snapshot.close()
                } catch (_: IOException) {}
                removeQuietly(cache, key)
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
            file.outputStream().use { output ->
                transfers.download(url, maxFileBytes) { input -> input.copyTo(output) }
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
            ArtifactPdfFile(
                file = file,
                cacheKey = key,
                pin = { pin(key, read) },
                discardUnreadable = { discardUnreadable(key, read) },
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

    /** Corrupt bytes may be retried. Permission changes never evict local media. */
    private suspend fun discardUnreadable(key: String, read: Read) {
        withContext(Dispatchers.IO) {
            synchronized(reads) {
                // A late opener failure must not evict a replacement for this snapshot.
                if (reads[key] !== read || !read.job.isActive) return@withContext
                removeQuietly(diskCache(), key)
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
