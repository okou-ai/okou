package ai.okou.android.artifacts

import ai.okou.android.api.SignedTransferClient
import ai.okou.android.auth.scopeHash
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl

internal const val PDF_CACHE_MAX_BYTES = 128L * 1024 * 1024
internal const val MAX_PDF_BYTES = 128L * 1024 * 1024

internal class ArtifactPdfFile(
    val file: File,
    val cacheKey: String,
    val generation: Long = 0L,
    val pin: () -> Closeable?,
    val discardUnreadable: suspend () -> Unit,
)

/**
 * Session- and workspace-scoped bounded app-private disk cache for remote PDF previews.
 *
 * Cached files live only in [cacheDirectory], enforce [maxBytes] LRU eviction while protecting
 * actively pinned readers, and are deleted when this owner is closed or when access is revoked.
 */
internal class ArtifactPdfFiles(
    private val cacheDirectory: () -> File,
    private val transfers: SignedTransferClient,
    private val maxBytes: Long = PDF_CACHE_MAX_BYTES,
    private val maxFileBytes: Long = MAX_PDF_BYTES,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    // In-memory state only; never perform filesystem I/O while holding lock.
    private val lock = Any()
    // Serializes disk mutations and cache reconciliation on dispatcher; never acquired under lock.
    private val ioMutex = Mutex()
    private val reads = mutableMapOf<String, Read>()
    private val accessOrder = LinkedHashMap<String, Long>(16, 0.75f, true)
    private val fileEpochs = mutableMapOf<String, Long>()
    private var generation = 0L
    private val pendingEvictions = mutableSetOf<String>()
    private var pendingEvictAll = false
    private var pendingEvictToLimit = false
    private var maintenanceJob: Job? = null
    private val tempCounter = AtomicLong()
    private var resolvedDirectory: File? = null
    private var closed = false
    private val closeDone = CompletableDeferred<Unit>()

    private class Read(val fileKey: String, var verifiedOnDisk: Boolean = true) {
        val ready = CompletableDeferred<ArtifactPdfFile?>()
        lateinit var job: Job
        var readers = 0
        var fileEpoch = 0L
        var evicted = false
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
            val (read, needsDiskCheck) =
                synchronized(lock) {
                    if (closed) throw CancellationException("PDF cache closed")
                    val previous = reads[key]
                    if (previous != null && previous.readers > 0 && previous.job.isActive) {
                        previous.readers++
                        previous to !previous.verifiedOnDisk
                    } else {
                        val next = start(key, url, cachedOnly, previous?.job)
                        next.readers++
                        next to false
                    }
                }
            try {
                if (needsDiskCheck && !verifyPinnedHold(key, read)) {
                    continue
                }
                val file = read.ready.await()
                if (file != null) return use(file)
                if (cachedOnly) return null
                // A selected viewer can join a cache-only neighbor lookup which missed.
            } finally {
                release(read)
            }
        }
    }

    private suspend fun verifyPinnedHold(key: String, read: Read): Boolean =
        withContext(dispatcher) {
            ioMutex.withLock {
                val dir =
                    synchronized(lock) {
                        if (closed) throw CancellationException("PDF cache closed")
                        if (read.evicted || reads[key] !== read || !read.job.isActive) {
                            return@withLock false
                        }
                        if (read.verifiedOnDisk) return@withLock true
                        resolvedDirectory
                    } ?: return@withLock false
                flushPendingEvictions(dir, read.fileKey)
                val cached = dir.resolve("${read.fileKey}.pdf")
                val exists = cached.isFile && cached.length() > 0L
                val size = if (exists) cached.length() else 0L
                val jobToCancel =
                    synchronized(lock) {
                        if (closed) throw CancellationException("PDF cache closed")
                        if (read.evicted || reads[key] !== read || !read.job.isActive) {
                            return@withLock false
                        }
                        if (exists) {
                            read.verifiedOnDisk = true
                            accessOrder[read.fileKey] = size
                            null
                        } else {
                            read.evicted = true
                            if (fileEpochs[read.fileKey] == read.fileEpoch) {
                                fileEpochs.remove(read.fileKey)
                                accessOrder.remove(read.fileKey)
                            }
                            if (reads[key] === read) reads.remove(key)
                            read.job
                        }
                    }
                if (jobToCancel != null) {
                    jobToCancel.cancel()
                    false
                } else {
                    true
                }
            }
        }

    internal fun isValid(file: ArtifactPdfFile): Boolean =
        synchronized(lock) {
            if (closed || file.generation == 0L) return false
            val fileKey = safeFileKey(file.cacheKey)
            !pendingEvictAll &&
                fileKey !in pendingEvictions &&
                fileEpochs[fileKey] == file.generation &&
                (accessOrder[fileKey] ?: 0L) > 0L
        }

    private fun start(key: String, url: HttpUrl, cachedOnly: Boolean, previous: Job?): Read {
        val fileKey = safeFileKey(key)
        val read = Read(fileKey)
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    previous?.join()
                    serve(read, key, fileKey, url, cachedOnly)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (!scope.isActive) throw CancellationException("PDF cache closed", error)
                    read.ready.completeExceptionally(error)
                }
            }
        read.job = job
        reads[key] = read
        job.invokeOnCompletion { cause ->
            if (cause != null) read.ready.completeExceptionally(cause)
            synchronized(lock) { if (reads[key] === read) reads.remove(key) }
        }
        job.start()
        return read
    }

    private suspend fun serve(
        read: Read,
        key: String,
        fileKey: String,
        url: HttpUrl,
        cachedOnly: Boolean,
    ) {
        val dir = directory()
        val cached = dir.resolve("$fileKey.pdf")
        val existing = ioMutex.withLock {
            synchronized(lock) {
                if (closed || read.evicted || reads[key] !== read || !read.job.isActive) {
                    throw CancellationException("PDF read cancelled")
                }
            }
            flushPendingEvictions(dir, fileKey)
            val exists = cached.isFile && cached.length() > 0L
            val size = if (exists) cached.length() else 0L
            synchronized(lock) {
                if (closed || read.evicted || reads[key] !== read || !read.job.isActive) {
                    throw CancellationException("PDF read cancelled")
                }
                if (exists) {
                    val epoch = fileEpochs.getOrPut(fileKey) { ++generation }
                    read.fileEpoch = epoch
                    read.verifiedOnDisk = true
                    accessOrder[fileKey] = size
                    cached
                } else null
            }
        }
        if (existing != null) hold(read, key, existing)
        if (cachedOnly) {
            synchronized(lock) { if (reads[key] === read) reads.remove(key) }
            read.ready.complete(null)
            return
        }
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("Cannot create PDF cache directory")
        }
        val temp = dir.resolve("$fileKey-${tempCounter.incrementAndGet()}.tmp")
        try {
            temp.outputStream().buffered().use { output ->
                transfers.download(url, maxFileBytes) { input -> input.copyTo(output) }
            }
            currentCoroutineContext().ensureActive()
            val committed = commit(dir, key, read, fileKey, temp, cached)
            hold(read, key, committed)
        } finally {
            temp.delete()
        }
    }

    private suspend fun commit(
        dir: File,
        key: String,
        read: Read,
        fileKey: String,
        temp: File,
        target: File,
    ): File = ioMutex.withLock {
        synchronized(lock) {
            if (closed || read.evicted || reads[key] !== read || !read.job.isActive) {
                throw CancellationException("PDF read cancelled")
            }
        }
        flushPendingEvictions(dir, fileKey)
        if (target.exists() && !target.delete()) {
            throw IOException("Cannot replace cached PDF")
        }
        if (!temp.renameTo(target)) {
            throw IOException("Cannot commit cached PDF")
        }
        val size = target.length()
        val committed =
            synchronized(lock) {
                if (closed || read.evicted || reads[key] !== read || !read.job.isActive) {
                    false
                } else {
                    val epoch = ++generation
                    read.fileEpoch = epoch
                    read.verifiedOnDisk = true
                    fileEpochs[fileKey] = epoch
                    accessOrder[fileKey] = size
                    true
                }
            }
        if (!committed) {
            target.delete()
            throw CancellationException("PDF read cancelled")
        }
        evictToLimit(dir, protectedFileKey = fileKey)
        target
    }

    private fun flushPendingEvictions(dir: File, fileKey: String? = null) {
        val (evictAll, keysToDelete) =
            synchronized(lock) {
                if (pendingEvictAll) {
                    pendingEvictAll = false
                    pendingEvictions.clear()
                    true to emptyList()
                } else if (fileKey != null) {
                    if (pendingEvictions.remove(fileKey)) false to listOf(fileKey)
                    else false to emptyList()
                } else if (pendingEvictions.isNotEmpty()) {
                    val keys = pendingEvictions.toList()
                    pendingEvictions.clear()
                    false to keys
                } else {
                    false to emptyList()
                }
            }
        if (evictAll) {
            dir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".pdf") }
                ?.forEach { it.delete() }
            return
        }
        keysToDelete.forEach { keyToDelete -> dir.resolve("$keyToDelete.pdf").delete() }
    }

    private fun evictToLimit(dir: File, protectedFileKey: String?) {
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".pdf") }.orEmpty()
        val byKey = files.associateBy { it.name.removeSuffix(".pdf") }
        val sortedKeysByMtime = byKey.entries.sortedBy { it.value.lastModified() }.map { it.key }
        val sizes = byKey.mapValues { it.value.length() }
        val victims =
            synchronized(lock) {
                if (closed) return
                // Reconcile tracked entries with actual files on disk.
                accessOrder.keys.retainAll(byKey.keys)
                fileEpochs.keys.retainAll(byKey.keys)
                for (key in sortedKeysByMtime) {
                    if (!pendingEvictAll && key !in pendingEvictions && key !in accessOrder) {
                        accessOrder[key] = sizes.getValue(key)
                    }
                }
                var total = sizes.values.sum()
                if (total <= maxBytes) return
                val pinned =
                    reads.values.filter { it.readers > 0 }.mapTo(mutableSetOf()) { it.fileKey }
                if (protectedFileKey != null) pinned.add(protectedFileKey)
                val chosen = mutableListOf<Pair<String, File>>()
                val candidates = accessOrder.keys.toList()
                for (candidate in candidates) {
                    if (total <= maxBytes) break
                    if (candidate in pinned) continue
                    val file = byKey[candidate]
                    val size = sizes[candidate] ?: 0L
                    accessOrder.remove(candidate)
                    fileEpochs.remove(candidate)
                    total -= size
                    if (file != null) chosen.add(candidate to file)
                }
                chosen
            }
        val failed = mutableListOf<String>()
        for ((candidate, file) in victims) {
            if (!file.delete() && file.exists()) {
                failed.add(candidate)
            }
        }
        if (failed.isNotEmpty()) {
            synchronized(lock) {
                if (!closed && !pendingEvictAll) {
                    pendingEvictions.addAll(failed)
                }
            }
        }
    }

    private fun handle(read: Read, key: String, file: File): ArtifactPdfFile =
        ArtifactPdfFile(
            file = file,
            cacheKey = key,
            generation = read.fileEpoch,
            pin = { pin(key, read) },
            discardUnreadable = { discardUnreadable(key, read) },
        )

    private suspend fun hold(read: Read, key: String, file: File): Nothing {
        currentCoroutineContext().ensureActive()
        read.ready.complete(handle(read, key, file))
        awaitCancellation()
    }

    private fun pin(key: String, read: Read): Closeable? =
        synchronized(lock) {
            if (closed || read.evicted || read.fileEpoch == 0L) return null
            val active =
                when {
                    reads[key] === read && read.readers > 0 && read.job.isActive -> read
                    !pendingEvictAll &&
                        read.fileKey !in pendingEvictions &&
                        fileEpochs[read.fileKey] == read.fileEpoch &&
                        (accessOrder[read.fileKey] ?: 0L) > 0L -> {
                        val current = reads[key]?.takeIf { it.readers > 0 && it.job.isActive }
                        when {
                            current == null -> {
                                val dir = resolvedDirectory ?: return null
                                startPinnedHoldLocked(key, read.fileKey, read.fileEpoch, dir)
                            }
                            current.fileEpoch == read.fileEpoch -> current
                            else -> return null
                        }
                    }
                    else -> return null
                }
            active.readers++
            val released = AtomicBoolean()
            Closeable { if (released.compareAndSet(false, true)) release(active) }
        }

    private fun startPinnedHoldLocked(
        key: String,
        fileKey: String,
        fileEpoch: Long,
        dir: File,
    ): Read {
        val holdRead = Read(fileKey, verifiedOnDisk = false).also { it.fileEpoch = fileEpoch }
        val file = dir.resolve("$fileKey.pdf")
        holdRead.ready.complete(handle(holdRead, key, file))
        val job = scope.launch(start = CoroutineStart.LAZY) { awaitCancellation() }
        holdRead.job = job
        reads[key] = holdRead
        job.invokeOnCompletion { cause ->
            if (cause != null) holdRead.ready.completeExceptionally(cause)
            synchronized(lock) { if (reads[key] === holdRead) reads.remove(key) }
        }
        job.start()
        return holdRead
    }

    private fun release(read: Read) {
        val jobToCancel =
            synchronized(lock) {
                if (--read.readers == 0) {
                    if (
                        !closed && resolvedDirectory != null && accessOrder.values.sum() > maxBytes
                    ) {
                        scheduleMaintenanceLocked(evictToLimit = true)
                    }
                    read.job
                } else null
            }
        jobToCancel?.cancel()
    }

    private suspend fun discardUnreadable(key: String, read: Read) {
        withContext(dispatcher) {
            ioMutex.withLock {
                val dir = synchronized(lock) { resolvedDirectory } ?: return@withLock
                val jobToCancel =
                    synchronized(lock) {
                        if (
                            closed ||
                                read.fileEpoch == 0L ||
                                fileEpochs[read.fileKey] != read.fileEpoch
                        ) {
                            return@withLock
                        }
                        read.evicted = true
                        fileEpochs.remove(read.fileKey)
                        accessOrder.remove(read.fileKey)
                        pendingEvictions.remove(read.fileKey)
                        val current = reads[key]
                        if (current != null && current.fileEpoch == read.fileEpoch) {
                            current.evicted = true
                            reads.remove(key)
                            current.job
                        } else null
                    }
                dir.resolve("${read.fileKey}.pdf").delete()
                jobToCancel?.cancel()
            }
        }
    }

    internal fun evict(keys: Collection<String>) {
        if (keys.isEmpty()) return
        val jobsToCancel = mutableListOf<Job>()
        synchronized(lock) {
            for (key in keys) {
                val fileKey = safeFileKey(key)
                if (resolvedDirectory != null && !pendingEvictAll) pendingEvictions.add(fileKey)
                reads.remove(key)?.let { read ->
                    read.evicted = true
                    fileEpochs.remove(read.fileKey)
                    if (resolvedDirectory != null && !pendingEvictAll) {
                        pendingEvictions.add(read.fileKey)
                    }
                    jobsToCancel.add(read.job)
                }
                fileEpochs.remove(fileKey)
                accessOrder.remove(fileKey)
            }
            if (resolvedDirectory != null && (pendingEvictAll || pendingEvictions.isNotEmpty())) {
                scheduleMaintenanceLocked()
            }
        }
        jobsToCancel.forEach { it.cancel() }
    }

    internal fun evictAll() {
        val jobsToCancel = mutableListOf<Job>()
        synchronized(lock) {
            reads.values.forEach { read ->
                read.evicted = true
                jobsToCancel.add(read.job)
            }
            reads.clear()
            fileEpochs.clear()
            accessOrder.clear()
            pendingEvictions.clear()
            if (resolvedDirectory != null) {
                pendingEvictAll = true
                scheduleMaintenanceLocked()
            }
        }
        jobsToCancel.forEach { it.cancel() }
    }

    private fun scheduleMaintenanceLocked(evictToLimit: Boolean = false) {
        if (closed) return
        if (evictToLimit) pendingEvictToLimit = true
        if (maintenanceJob != null) return
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                val self = currentCoroutineContext()[Job]
                while (true) {
                    val (dir, shouldTrim) =
                        synchronized(lock) {
                            if (closed) {
                                if (maintenanceJob === self) maintenanceJob = null
                                return@launch
                            }
                            val directory = resolvedDirectory
                            val hasWork =
                                directory != null &&
                                    (pendingEvictAll ||
                                        pendingEvictions.isNotEmpty() ||
                                        pendingEvictToLimit)
                            if (!hasWork) {
                                if (maintenanceJob === self) maintenanceJob = null
                                return@launch
                            }
                            val trim = pendingEvictToLimit
                            pendingEvictToLimit = false
                            checkNotNull(directory) to trim
                        }
                    ioMutex.withLock {
                        if (synchronized(lock) { closed }) return@withLock
                        flushPendingEvictions(dir)
                        if (shouldTrim) evictToLimit(dir, protectedFileKey = null)
                    }
                }
            }
        maintenanceJob = job
        job.invokeOnCompletion {
            synchronized(lock) { if (maintenanceJob === job) maintenanceJob = null }
        }
        job.start()
    }

    internal suspend fun awaitMaintenance() {
        while (true) {
            val job = synchronized(lock) { maintenanceJob } ?: return
            job.join()
        }
    }

    override fun close() {
        val dir =
            synchronized(lock) {
                if (closed) return
                closed = true
                reads.values.forEach { it.evicted = true }
                reads.clear()
                fileEpochs.clear()
                accessOrder.clear()
                pendingEvictions.clear()
                pendingEvictAll = false
                pendingEvictToLimit = false
                resolvedDirectory
            }
        val activeJob = scope.coroutineContext[Job]
        scope.cancel()
        CoroutineScope(SupervisorJob() + dispatcher).launch {
            try {
                activeJob?.join()
                ioMutex.withLock {
                    val finalDir = dir ?: synchronized(lock) { resolvedDirectory }
                    finalDir?.deleteRecursively()
                }
            } finally {
                closeDone.complete(Unit)
            }
        }
    }

    internal suspend fun awaitClosed() {
        closeDone.await()
    }

    private suspend fun directory(): File {
        synchronized(lock) { resolvedDirectory }
            ?.let {
                return it
            }
        return ioMutex.withLock {
            synchronized(lock) { resolvedDirectory }
                ?.let {
                    return@withLock it
                }
            val created = cacheDirectory()
            synchronized(lock) {
                resolvedDirectory ?: created.also { resolvedDirectory = it }
            }
        }
    }

    private fun safeFileKey(key: String): String = scopeHash(listOf("pdf", key))
}
