package ai.okou.android.chat

import ai.okou.android.api.OkouJson
import ai.okou.android.api.finiteReadRetryDelays
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.scopeHash
import ai.okou.android.auth.workspaceStorageKey
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.share.SharedContentUriPolicy
import android.content.Context
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.time.AbstractLongTimeSource
import kotlin.time.DurationUnit
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream

enum class ComposerCommit {
    Committed,
    Superseded,
}

data class RestoredComposer(val journal: ComposerJournal, val durable: Boolean)

internal const val CAMERA_CAPTURES_DIRECTORY = "camera-captures"
internal const val CAMERA_CAPTURE_ORPHAN_MAX_AGE_MILLIS = 24L * 60L * 60L * 1000L

fun cameraCapturesRoot(cacheDir: File): File =
    cacheDir.resolve("chat-attachments").resolve(CAMERA_CAPTURES_DIRECTORY)

internal fun validCameraCaptureId(captureId: String): String? =
    try {
        UUID.fromString(captureId).toString()
    } catch (_: IllegalArgumentException) {
        null
    }

internal fun validCameraCaptureFilename(filename: String): String? =
    filename.trim().takeIf {
        it.isNotEmpty() &&
            it.length <= 255 &&
            it != "." &&
            it != ".." &&
            '/' !in it &&
            '\\' !in it &&
            it.none(Char::isISOControl)
    }

internal fun cameraCaptureFile(cacheDir: File, captureId: String, filename: String): File? {
    val id = validCameraCaptureId(captureId) ?: return null
    val name = validCameraCaptureFilename(filename) ?: return null
    return cameraCapturesRoot(cacheDir).resolve(id).resolve(name)
}

internal fun deleteCameraCapture(cacheDir: File, captureId: String) {
    val id = validCameraCaptureId(captureId) ?: return
    cameraCapturesRoot(cacheDir).resolve(id).deleteRecursively()
}

/** App-owned accepted writes survive presentation retirement. This is user intent, never cache. */
class ComposerJournalStore(
    context: Context,
    private val directory: File = context.noBackupFilesDir.resolve("chat-input"),
    internal val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    internal val sendClock: TimeSource =
        object : AbstractLongTimeSource(DurationUnit.NANOSECONDS) {
            override fun read() = SystemClock.elapsedRealtimeNanos()
        },
    internal val wallMillis: () -> Long = System::currentTimeMillis,
) {
    private val application = context.applicationContext
    internal val voicePrompt
        get() = application.getString(UiR.string.voice_message)

    internal val contentResolver = context.applicationContext.contentResolver
    internal val cacheDir: File = context.cacheDir
    private val attachmentCache = context.cacheDir.resolve("chat-attachments")

    fun attachmentDirectory(identity: WorkspaceIdentity) =
        attachmentCache.resolve(identity.workspaceStorageKey())

    fun workflowCacheFile(identity: WorkspaceIdentity) =
        directory
            .resolve("workflow-catalog")
            .resolve(
                scopeHash(listOf(identity.workspaceStorageKey(), identity.authorizationScope)),
            )

    internal suspend fun readAttachmentMetadataSources(sources: List<IncomingAttachmentSource>) =
        withContext(dispatcher) {
            val policy = SharedContentUriPolicy(application)
            val own =
                if (IntakeProbe.previous)
                    IntakeProbe.span("own") {
                        ai.okou.android.share.ownProviderAuthorities(application)
                    }
                else null
            sources.mapNotNull { source ->
                currentCoroutineContext().ensureActive()
                val allowed =
                    IntakeProbe.span("ownership") {
                        if (own != null)
                            ai.okou.android.share.isAllowedSharedUri(application, source.uri, own)
                        else policy.allows(source.uri)
                    }
                if (!allowed) return@mapNotNull null
                try {
                    IntakeProbe.span("metadata") {
                        contentResolver.resolveAttachmentMetadata(source)
                    }
                } finally {
                    IntakeProbe.cancelledReadDone.countDown()
                }
            }
        }

    internal suspend fun pruneAttachmentCache(identity: WorkspaceIdentity, retained: Set<String>) =
        withContext(dispatcher) {
            attachmentDirectory(identity).listFiles()?.forEach {
                if (it.name.removeSuffix(".copy") !in retained) it.delete()
            }
        }

    internal suspend fun pruneCameraCaptures() =
        withContext(dispatcher) {
            val root = attachmentCache.resolve(CAMERA_CAPTURES_DIRECTORY)
            val cutoff = wallMillis() - CAMERA_CAPTURE_ORPHAN_MAX_AGE_MILLIS
            root.listFiles()?.forEach { entry ->
                val newestModified =
                    if (entry.isDirectory) {
                        maxOf(
                            entry.lastModified(),
                            entry.listFiles()?.maxOfOrNull { it.lastModified() } ?: 0L,
                        )
                    } else {
                        entry.lastModified()
                    }
                if (newestModified <= cutoff) {
                    entry.deleteRecursively()
                }
            }
        }

    private class Write(val journal: ComposerJournal) {
        val ready = CompletableDeferred<Unit>()
        val done = CompletableDeferred<ComposerCommit>()
    }

    private data class FirstInputHandoff(
        val sessionId: String,
        val entries: Map<String, ComposerEntry>,
    )

    private val owner = SupervisorJob()
    private val scope = CoroutineScope(owner + dispatcher)
    private val io = Mutex()
    private val guard = Any()
    private val latest = mutableMapOf<String, Write>()
    private val openingWrites = mutableSetOf<Job>()
    private val editors = mutableMapOf<String, ChatComposerOwner>()
    // Main-thread file ownership outlives an editor while its remote uploads cancel.
    internal val attachmentJobs = mutableMapOf<Pair<String, String>, Job>()
    // Atomic first sends survive workspace-owner recreation within this process.
    private val detachedFirstInputs = mutableMapOf<String, FirstInputHandoff>()
    private var closed = false

    internal fun attach(identity: WorkspaceIdentity, connection: ChatComposerOwner.Connection) =
        editors
            .getOrPut(identity.workspaceStorageKey()) { ChatComposerOwner(this, identity) }
            .also { it.attach(connection) }

    internal fun detach(
        identity: WorkspaceIdentity,
        connection: ChatComposerOwner.Connection,
        editor: ChatComposerOwner,
    ) {
        if (editor.detach(connection)) releaseEditor(identity, editor)
    }

    internal fun resumeAttachment(workspaceKey: String, key: String) {
        editors[workspaceKey]?.resumeAttachment(key)
    }

    internal fun retainOpeningWrite(job: Job) {
        synchronized(guard) { openingWrites += job }
        job.invokeOnCompletion { synchronized(guard) { openingWrites -= job } }
    }

    internal fun releaseEditor(identity: WorkspaceIdentity, editor: ChatComposerOwner) {
        val key = identity.workspaceStorageKey()
        if (!editors.remove(key, editor)) return
        // The entry also owns the fork's model choice for editing after a rejection.
        val pending =
            editor.uiState.value.journal?.entries.orEmpty().filterValues {
                it.pending?.firstInput != null
            }
        if (pending.isNotEmpty())
            detachedFirstInputs[key] = FirstInputHandoff(identity.sessionId, pending)
    }

    internal fun takeFirstInputs(identity: WorkspaceIdentity): Map<String, ComposerEntry> =
        detachedFirstInputs
            .remove(identity.workspaceStorageKey())
            ?.takeIf { it.sessionId == identity.sessionId }
            ?.entries
            .orEmpty()

    fun discardFirstInputs(identity: WorkspaceIdentity) {
        val key = identity.workspaceStorageKey()
        if (detachedFirstInputs[key]?.sessionId == identity.sessionId)
            detachedFirstInputs.remove(key)
        editors[key]?.discardFirstInput(identity.sessionId)
    }

    fun persist(
        identity: WorkspaceIdentity,
        journal: ComposerJournal,
        debounce: Boolean = false,
    ): Deferred<ComposerCommit> {
        val key = identity.workspaceStorageKey()
        val write = Write(journal)
        synchronized(guard) {
            check(!closed) { "Composer journal is closed" }
            val previous = latest.put(key, write)
            // A later edit includes any structural changes that have yet to reach disk.
            if (
                !debounce ||
                    (previous != null && previous.ready.isCompleted && !previous.done.isCompleted)
            )
                write.ready.complete(Unit)
            previous?.ready?.complete(Unit)
            scope.launch {
                try {
                    if (!write.ready.isCompleted) withTimeoutOrNull(250) { write.ready.await() }
                    val result = commit(key, write)
                    synchronized(guard) { if (latest[key] === write) latest.remove(key) }
                    write.done.complete(result)
                } catch (cancelled: CancellationException) {
                    write.done.cancel(cancelled)
                    throw cancelled
                } catch (error: Exception) {
                    // Retain the accepted value for a replacement controller on IO failure.
                    write.done.completeExceptionally(error)
                }
            }
        }
        return write.done
    }

    /** Expedite accepted writes without blocking a lifecycle callback on disk IO. */
    fun flush() {
        synchronized(guard) { latest.values.toList() }.forEach { it.ready.complete(Unit) }
    }

    private suspend fun commit(key: String, write: Write): ComposerCommit {
        var failures = 0
        while (true) {
            try {
                return io.withLock {
                    if (synchronized(guard) { latest[key] !== write }) ComposerCommit.Superseded
                    else {
                        withContext(dispatcher) { write(key, write.journal) }
                        ComposerCommit.Committed
                    }
                }
            } catch (error: IOException) {
                val wait = finiteReadRetryDelays.getOrNull(failures++) ?: throw error
                delay(wait)
            }
        }
    }

    suspend fun load(identity: WorkspaceIdentity): RestoredComposer {
        val key = identity.workspaceStorageKey()
        while (true) {
            val pending = synchronized(guard) { latest[key] }
            if (pending != null) {
                pending.ready.complete(Unit)
                try {
                    pending.done.await()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (synchronized(guard) { latest[key] === pending })
                        return RestoredComposer(pending.journal, false)
                }
                continue
            }
            io.withLock {
                val saved = withContext(dispatcher) { read(key) }
                if (synchronized(guard) { latest[key] == null })
                    return RestoredComposer(saved, true)
            }
        }
    }

    private fun read(key: String): ComposerJournal {
        val file = directory.resolve("$key.json")
        val backup = directory.resolve("$key.json.bak")
        if (!file.exists()) return if (backup.exists()) decode(backup) else ComposerJournal()
        // An interrupted cleanup after rename can leave both files. Prefer the new journal.
        return try {
            decode(file)
        } catch (error: SerializationException) {
            if (!backup.exists()) throw error
            decode(backup)
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun decode(file: File): ComposerJournal =
        file
            .inputStream()
            .use { stream -> OkouJson.decodeFromStream<ComposerJournal>(stream) }
            .also {
                if (
                    it.format !in 1..CURRENT_COMPOSER_JOURNAL_FORMAT ||
                        it.format == 1 &&
                            it.entries.values.any { entry -> entry.recovery != null } ||
                        it.format < 3 && (it.drafts.isNotEmpty() || it.legacyDrafts.isNotEmpty())
                )
                    throw IOException("Unsupported composer journal format")
            }

    @OptIn(ExperimentalSerializationApi::class)
    private fun write(key: String, journal: ComposerJournal) {
        if (!directory.isDirectory && !directory.mkdirs())
            throw IOException("Cannot create composer journal")
        val file = directory.resolve("$key.json")
        val temp = directory.resolve("$key.json.new")
        try {
            temp.outputStream().use { stream ->
                OkouJson.encodeToStream(journal, stream)
                stream.fd.sync()
            }
            if (!temp.renameTo(file)) throw IOException("Could not replace composer journal")
        } catch (error: Exception) {
            temp.delete()
            throw error
        }
        directory.resolve("$key.json.bak").delete()
    }

    suspend fun close() {
        flush()
        while (true) {
            val pending = synchronized(guard) { openingWrites.toList() }
            if (pending.isEmpty()) break
            pending.joinAll()
        }
        synchronized(guard) {
            closed = true
            owner.complete()
        }
        flush()
        owner.join()
    }
}
