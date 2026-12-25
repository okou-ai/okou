package ai.okou.android.chat

import ai.okou.android.api.OkouPersistenceJson
import ai.okou.android.api.generated.ApiHeaders
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatEventsEventsItem
import ai.okou.android.api.generated.ProjectArchive
import ai.okou.android.api.generated.ProjectEventsEventsItem
import ai.okou.android.artifacts.ArtifactCatalogCache
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPage
import ai.okou.android.artifacts.ConfirmedArtifactCatalog
import ai.okou.android.artifacts.ConfirmedRelatedChatRead
import ai.okou.android.artifacts.ConfirmedRelatedChats
import ai.okou.android.artifacts.ConfirmedWorkflowResources
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.workspaceStorageKey
import android.content.Context
import android.database.SQLException
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.util.AtomicFile
import android.util.Log
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.deferredTransaction
import androidx.room.immediateTransaction
import androidx.room.useReaderConnection
import androidx.room.useWriterConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

private const val HISTORY_RECORD_BATCH_SIZE = 128
// Reserve one of 999 SQLite bind parameters for the workspace scope.
private const val HISTORY_SCOPE_BATCH_SIZE = 998
private const val MAX_READING_ANCHORS = 200
private val SQLITE_ERROR_CODE = Regex("^Error code: ([0-9]+)(?:,|$)")

// Keep the existing related chat fields at the top level for older cache records.
@Serializable
private data class CachedChatRelations(
    val created: ConfirmedRelatedChatRead? = null,
    val communicating: ConfirmedRelatedChatRead? = null,
)

@Serializable
private data class WorkflowCacheRecord(
    val authorization: String,
    val snapshot: ConfirmedWorkflowResources,
)

@Serializable
private data class UnreadCacheRecord(val authorization: String, val snapshot: CachedUnread)

/** One application-owned Room database. Leases fence consumers, not database lifetime. */
class ChatCacheStore
internal constructor(
    private val directory: File,
    private val dispatcher: CoroutineDispatcher,
    private val createDatabase: (File) -> ChatCacheDatabase,
) {
    constructor(
        context: Context,
        directory: File = context.noBackupFilesDir.resolve("chat-list"),
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        directory,
        dispatcher,
        chatDatabaseFactory(context.applicationContext, dispatcher),
    )

    private val lifecycle = Mutex()
    private val databaseUsers = MutableStateFlow(0)
    private val writeLock = Mutex()

    private class PendingWrite(val lease: Lease, val warming: Set<String>) {
        val finished = CompletableDeferred<Set<String>>()
    }

    @Volatile private var writer: PendingWrite? = null
    private val unreadLock = Mutex()
    private val workflowsLock = Mutex()
    private val readingLock = Mutex()
    private val removalDirectory = directory.resolve("history-removals")
    @Volatile private var removals = HistoryRemovals(removalDirectory)
    private val active = AtomicReference<Lease?>()
    private var database: ChatCacheDatabase? = null
    @Volatile private var databaseEpoch = 0L
    private val file = directory.resolve("chats.db")

    internal fun removeLegacyReadingAnchors() {
        val legacy = Regex("""[0-9a-f]{64}-reading\.json(?:\.(?:bak|new))?""")
        directory.listFiles()?.forEach { if (legacy.matches(it.name) && it.isFile) it.delete() }
    }

    private fun ensureDirectory() {
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory)
            throw IOException("Cannot create chat cache")
    }

    // Admission is short. Close and recovery stop new admissions while existing users drain.
    private suspend fun <T> withDatabase(
        lease: Lease? = null,
        create: Boolean = false,
        operation: suspend (ChatCacheDatabase) -> T,
    ): T? {
        var retried = false
        while (true) {
            var epoch = databaseEpoch
            try {
                val db = lifecycle.withLock {
                    lease?.checkCurrent()
                    epoch = databaseEpoch
                    val opened =
                        database
                            ?: run {
                                if (!create && !retried && !file.exists()) return null
                                ensureDirectory()
                                createDatabase(file).also { database = it }
                            }
                    databaseUsers.update { it + 1 }
                    opened
                }
                try {
                    return operation(db)
                } finally {
                    databaseUsers.update { it - 1 }
                }
            } catch (error: Exception) {
                if (retried || !isCorruptDatabaseError(error)) throw error
                currentCoroutineContext().ensureActive()
                lifecycle.withLock {
                    if (databaseEpoch == epoch) {
                        databaseUsers.first { it == 0 }
                        resetCorruptDatabase()
                    }
                }
                retried = true
            }
        }
    }

    private suspend fun <T> readDatabase(
        lease: Lease?,
        read: suspend (ChatCacheDatabase) -> T,
    ): T? {
        // A replacement must not see a retired writer's commit before its cleanup. Wait
        // outside admission so the writer can still drain the database for recovery.
        writer?.takeUnless { it.lease === lease }?.finished?.await()
        val result = withDatabase(lease, operation = read)
        currentCoroutineContext().ensureActive()
        lease?.checkCurrent()
        return result
    }

    private suspend fun <T> readSnapshot(lease: Lease?, read: suspend (ChatCacheDao) -> T): T? =
        readDatabase(lease) { db ->
            db.useReaderConnection { connection ->
                connection.deferredTransaction { read(db.chats()) }
            }
        }

    private fun resetCorruptDatabase() {
        Log.w("ChatCacheStore", "Recreating a corrupt chat cache database")
        val existing = database
        database = null
        databaseEpoch++
        try {
            existing?.close()
        } catch (_: Exception) {
            Log.w("ChatCacheStore", "Could not close corrupt chat cache database")
        }
        // Keep the main file until sidecars are gone so a partial cleanup cannot reopen it
        // as a new database alongside an old journal.
        for (cacheFile in listOf("-wal", "-shm", "-journal").map { File(file.path + it) } + file) {
            if (!cacheFile.delete() && cacheFile.exists()) {
                throw IOException("Could not remove corrupt chat cache files")
            }
        }
    }

    internal fun open(identity: WorkspaceIdentity, authorized: () -> Boolean): Lease {
        val key = identity.workspaceStorageKey()
        val replacement = Lease(key, identity.authorizationScope, authorized)
        active.getAndSet(replacement)?.retired = true
        return replacement
    }

    /** Initialize the existing database without reading any workspace data. */
    internal suspend fun warmConnection() =
        withContext(dispatcher) {
            withDatabase { it.useReaderConnection {} }
        }

    private suspend fun readChats(
        key: String,
        authorization: String,
        lease: Lease? = null,
    ): CachedChats? =
        readSnapshot(lease) { dao ->
            val scope = dao.scope(key) ?: return@readSnapshot null
            if (scope.authorization != authorization) return@readSnapshot null
            val archive =
                ChatArchive(
                    dao.snapshot(key).map {
                        OkouPersistenceJson.decodeFromString<ConfirmedChat>(it)
                    },
                )
            val events =
                dao.events(key).map {
                    OkouPersistenceJson.decodeFromString<ChatEventsEventsItem>(it.payload)
                }
            val snapshot = ChatCursor(scope.snapshotEventId, scope.snapshotSeqId)
            val checkpoint =
                ChatCheckpoint(archive, snapshot, events, events.lastOrNull()?.cursor() ?: snapshot)
            CachedChats(checkpoint, scope.confirmedAt, databaseEpoch)
        }

    internal suspend fun prepareChatList(
        identity: WorkspaceIdentity,
        projectionDispatcher: CoroutineDispatcher,
    ): PreparedChatList? {
        val saved =
            withContext(dispatcher) {
                readChats(identity.workspaceStorageKey(), identity.authorizationScope)
            } ?: return null
        val rows = withContext(projectionDispatcher) { replayChatList(saved.checkpoint) }
        return PreparedChatList(identity, saved, rows)
    }

    /** Close the application resource after its consumers stop (also used by test teardown). */
    suspend fun close(): Unit =
        withContext(Dispatchers.IO) {
            lifecycle.withLock {
                active.getAndSet(null)?.retired = true
                databaseUsers.first { it == 0 }
                database?.close()
                database = null
                databaseEpoch++
                // Files may be restored while the store is closed. Rebuild the removal
                // index lazily from the same files that the next user will open.
                removals = HistoryRemovals(removalDirectory)
            }
        }

    private sealed interface Dataset {
        data object Chats : Dataset

        data object Projects : Dataset

        data class History(val threadId: String) : Dataset
    }

    private class SnapshotReads {
        var active = 0
        var failed = false
    }

    private class HistoryReadState(
        val cacheIds: MutableSet<String>,
        val deletionOverlapIds: MutableSet<String>? = null,
        var detailAccessConfirmed: Boolean = false,
    )

    internal inner class Lease(
        private val key: String,
        private val authorization: String,
        private val authorized: () -> Boolean,
    ) :
        AutoCloseable,
        ChatListCache,
        ProjectListCache,
        ConversationHistoryCache,
        ChatHistoryWarmingCache,
        ArtifactCatalogCache {
        @Volatile internal var retired = false
        private val leaseGuard = Any()
        private val reads = mutableMapOf<Dataset, SnapshotReads>()

        // Each request owns its registration. Invalidating a chat touches one set per
        // live batch, without scanning the other chats or retaining past requests.
        private var historyRequestOrder = 0L
        private val historyReads = WeakHashMap<HistoryReadRequest, HistoryReadState>()
        // Receipts own their tokens; the lease must not retain every history it has visited.
        // A changed tail or a replaced prefix invalidates only that chat's live tokens.
        private val historyRevisions =
            Collections.newSetFromMap(WeakHashMap<HistoryCacheRevision, Boolean>())
        private val unreadFile = AtomicFile(directory.resolve("$key-unread.json"))
        private val workflowsFile = AtomicFile(directory.resolve("$key-workflows.json"))

        // Confirmed lists compare this with their last persisted snapshot's epoch.
        override val databaseEpoch: Long
            get() = this@ChatCacheStore.databaseEpoch

        private fun leaseActive() = !retired && active.get() === this

        private fun current() = leaseActive() && authorized()

        internal fun checkCurrent() {
            if (!current()) throw CancellationException("Chat cache owner retired")
        }

        // A commit detaches the old readers for just this dataset. A late error from their
        // WAL snapshot must not let an older checkpoint overwrite a newer, healthy one.
        private suspend fun <T> readCheckpoint(dataset: Dataset, read: suspend () -> T): T {
            val snapshot =
                synchronized(leaseGuard) {
                    reads.getOrPut(dataset) { SnapshotReads() }.also { it.active++ }
                }
            var failed = false
            try {
                return read()
            } catch (error: Exception) {
                failed = error !is CancellationException
                throw error
            } finally {
                synchronized(leaseGuard) {
                    if (failed) snapshot.failed = true
                    snapshot.active--
                    if (snapshot.active == 0 && !snapshot.failed) reads.remove(dataset, snapshot)
                }
            }
        }

        private fun needsRebuild(dataset: Dataset) =
            synchronized(leaseGuard) { reads[dataset]?.failed == true }

        // Revision membership and rebuild flags are protected by leaseGuard, never held over IO.
        private fun isCurrentHistoryRevision(threadId: String, revision: HistoryCacheRevision?) =
            revision != null &&
                revision.databaseEpoch == databaseEpoch &&
                revision.threadId == threadId &&
                revision in historyRevisions

        override fun trackPendingHistory(history: CachedHistory, baseline: CachedHistory?) =
            synchronized(leaseGuard) {
                val observed =
                    baseline?.cacheRevision ?: historyRevision(history.checkpoint.threadId)
                PendingHistory(history, observed)
            }

        // Selection excludes subsequent warming writes. Only the current transaction could
        // already have checked selection and still be invisible to a WAL reader.
        override fun pendingWarmWrite(threadId: String): Deferred<Set<String>>? =
            writer?.takeIf { it.lease === this && threadId in it.warming }?.finished

        private fun historyRevision(threadId: String, previous: HistoryCacheRevision? = null) =
            previous?.takeIf { isCurrentHistoryRevision(threadId, it) }
                ?: HistoryCacheRevision(threadId, databaseEpoch).also { historyRevisions.add(it) }

        override suspend fun loadArtifactCatalog(threadId: String): ConfirmedArtifactCatalog? =
            withContext(dispatcher) {
                readSnapshot(this@Lease) { dao ->
                    val catalog = dao.artifactCatalog(key, threadId)
                    if (catalog?.authorization != authorization) {
                        return@readSnapshot null
                    }
                    val items =
                        dao.artifactItems(key, threadId).map {
                            ArtifactItem(
                                it.id,
                                it.title,
                                ArtifactKind.valueOf(it.kind),
                                it.createdAt,
                            )
                        }
                    ConfirmedArtifactCatalog(
                        ArtifactPage(items, catalog.nextCursor),
                        catalog.confirmedAt,
                    )
                }
            }

        override suspend fun saveArtifactCatalog(
            threadId: String,
            snapshot: ConfirmedArtifactCatalog,
            appendedTo: ConfirmedArtifactCatalog?,
        ) {
            withContext(dispatcher) {
                persist(
                    clear = { it.deleteArtifactCatalog(key, threadId) },
                    saved = {},
                ) { dao ->
                    val stored = dao.artifactCatalog(key, threadId)
                    val previousSize =
                        if (
                            appendedTo != null &&
                                stored?.authorization == authorization &&
                                stored.confirmedAt == appendedTo.confirmedAt &&
                                stored.nextCursor == appendedTo.page.nextCursor
                        )
                            appendedTo.page.items.size
                        else {
                            dao.deleteArtifactCatalog(key, threadId)
                            0
                        }
                    dao.putArtifactCatalog(
                        ChatArtifactCatalogRecord(
                            key,
                            threadId,
                            authorization,
                            snapshot.confirmedAt,
                            snapshot.page.nextCursor,
                        ),
                    )
                    dao.putArtifactItems(
                        snapshot.page.items.drop(previousSize).mapIndexed { index, item ->
                            ChatArtifactItemRecord(
                                key,
                                threadId,
                                previousSize + index,
                                item.id,
                                item.title,
                                item.kind.name,
                                checkNotNull(item.createdAt),
                            )
                        },
                    )
                    true
                }
            }
        }

        override suspend fun invalidateArtifactCatalogs(ids: Set<String>) {
            withContext(dispatcher) {
                persist(clear = {}, saved = {}) { dao ->
                    ids.chunked(500).forEach { dao.invalidateArtifactCatalogs(key, it) }
                    true
                }
            }
        }

        override suspend fun deleteArtifactCatalog(threadId: String?) {
            withContext(dispatcher) {
                persist(clear = {}, saved = {}) { dao ->
                    if (threadId == null) dao.deleteArtifactCatalogs(key)
                    else dao.deleteArtifactCatalog(key, threadId)
                    true
                }
            }
        }

        override suspend fun loadRelatedResources(threadId: String): ConfirmedRelatedChats? =
            loadChatRelations(threadId)?.let {
                ConfirmedRelatedChats(it.created, it.communicating).takeIf { related ->
                    related.oldestConfirmation != null
                }
            }

        override suspend fun loadWorkflowResources(): ConfirmedWorkflowResources? =
            withContext(dispatcher) {
                workflowsLock.withLock {
                    checkCurrent()
                    val record =
                        try {
                            OkouPersistenceJson.decodeFromString<WorkflowCacheRecord>(
                                workflowsFile.readFully().decodeToString(),
                            )
                        } catch (_: FileNotFoundException) {
                            return@withLock null
                        } catch (_: IOException) {
                            Log.w("ChatCacheStore", "Could not read workflow resources cache")
                            return@withLock null
                        } catch (_: SerializationException) {
                            Log.w("ChatCacheStore", "Could not decode workflow resources cache")
                            return@withLock null
                        }
                    checkCurrent()
                    record.snapshot.takeIf { record.authorization == authorization }
                }
            }

        private suspend fun loadChatRelations(threadId: String): CachedChatRelations? =
            withContext(dispatcher) {
                readDatabase(this@Lease) { db -> readChatRelations(db.chats(), threadId) }
            }

        private suspend fun readChatRelations(dao: ChatCacheDao, threadId: String) =
            dao.relatedResources(key, threadId)
                ?.takeIf { it.authorization == authorization }
                ?.let {
                    try {
                        OkouPersistenceJson.decodeFromString<CachedChatRelations>(it.payload)
                    } catch (_: SerializationException) {
                        Log.w("ChatCacheStore", "Ignoring unreadable chat resource cache")
                        null
                    }
                }

        override suspend fun saveRelatedResources(threadId: String, data: ConfirmedRelatedChats?) {
            updateChatRelations(threadId) {
                it.copy(created = data?.created, communicating = data?.communicating)
            }
        }

        override suspend fun saveWorkflowResources(data: ConfirmedWorkflowResources?) {
            withContext(dispatcher) {
                workflowsLock.withLock {
                    if (data == null) {
                        if (!leaseActive()) throw CancellationException("Chat cache owner retired")
                        workflowsFile.delete()
                        if (workflowsFile.baseFile.exists()) {
                            throw IOException("Could not remove workflow resources cache")
                        }
                        return@withLock
                    }
                    checkCurrent()
                    val encoded =
                        OkouPersistenceJson.encodeToString(
                            WorkflowCacheRecord(authorization, data),
                        )
                    ensureDirectory()
                    val output = workflowsFile.startWrite()
                    var committed = false
                    try {
                        output.write(encoded.encodeToByteArray())
                        currentCoroutineContext().ensureActive()
                        checkCurrent()
                        workflowsFile.finishWrite(output)
                        committed = true
                        if (!current()) workflowsFile.delete()
                        checkCurrent()
                    } finally {
                        if (!committed) workflowsFile.failWrite(output)
                    }
                }
            }
        }

        private suspend fun updateChatRelations(
            threadId: String,
            update: (CachedChatRelations) -> CachedChatRelations,
        ) =
            withContext(dispatcher) {
                persist(clear = { it.deleteRelatedResources(key, threadId) }, saved = {}) { dao ->
                    val data = update(readChatRelations(dao, threadId) ?: CachedChatRelations())
                    dao.putRelatedResources(
                        ChatRelatedResourceRecord(
                            key,
                            threadId,
                            authorization,
                            OkouPersistenceJson.encodeToString(data),
                        ),
                    )
                    true
                }
            }

        override suspend fun deleteRelatedResources(threadId: String?) {
            withContext(dispatcher) {
                persist(clear = {}, saved = {}) { dao ->
                    dao.deleteRelatedResources(key, threadId)
                    true
                }
            }
        }

        private val readingFile = AtomicFile(directory.resolve("reading-$key.json"))
        private var readingAnchors: LinkedHashMap<String, ConversationAnchor>? = null

        // Access order is persisted on the next change, without writing on every read.
        private fun anchors(): LinkedHashMap<String, ConversationAnchor>? {
            readingAnchors?.let {
                return it
            }
            val positions = LinkedHashMap<String, ConversationAnchor>(16, 0.75f, true)
            try {
                val saved =
                    OkouPersistenceJson.decodeFromString<Map<String, ConversationAnchor>>(
                        readingFile.readFully().decodeToString(),
                    )
                for ((id, anchor) in saved) {
                    if (anchor.offsetDp.isFinite() && anchor.eventId.isNotEmpty())
                        positions[id] = anchor
                }
                while (positions.size > MAX_READING_ANCHORS) positions.remove(
                    positions.keys.first(),
                )
            } catch (_: FileNotFoundException) {
                if (readingFile.baseFile.exists()) return null
            } catch (_: IOException) {
                Log.w("ChatCacheStore", "Could not read conversation positions")
                return null
            } catch (_: SerializationException) {
                Log.w("ChatCacheStore", "Could not decode conversation positions")
            }
            readingAnchors = positions
            return positions
        }

        override suspend fun loadReadingAnchor(threadId: String): ConversationAnchor? =
            withContext(dispatcher) {
                readingLock.withLock {
                    checkCurrent()
                    val anchor = if (removal(threadId) == null) anchors()?.get(threadId) else null
                    checkCurrent()
                    anchor
                }
            }

        private suspend fun deleteReadingAnchor(threadId: String) =
            saveReadingAnchor(threadId, null)

        override suspend fun saveReadingAnchor(
            threadId: String,
            anchor: ConversationAnchor?,
        ): Boolean =
            withContext(dispatcher) {
                readingLock.withLock {
                    checkCurrent()
                    val positions = anchors() ?: return@withLock false
                    if (anchor == null) {
                        if (positions.remove(threadId) == null) return@withLock true
                    } else {
                        positions[threadId] = anchor
                        if (positions.size > MAX_READING_ANCHORS)
                            positions.remove(positions.keys.first())
                    }
                    // A failed rewrite must not make a later removal look complete in memory.
                    readingAnchors = null
                    try {
                        ensureDirectory()
                        val bytes =
                            OkouPersistenceJson.encodeToString<Map<String, ConversationAnchor>>(
                                    positions,
                                )
                                .encodeToByteArray()
                        val output = readingFile.startWrite()
                        try {
                            output.write(bytes)
                            currentCoroutineContext().ensureActive()
                            checkCurrent()
                            readingFile.finishWrite(output)
                        } catch (error: Exception) {
                            readingFile.failWrite(output)
                            throw error
                        }
                        // AtomicFile can log a failed rename without throwing. Verify an
                        // actual removal before lifting the history barrier.
                        if (anchor == null && !readingFile.readFully().contentEquals(bytes))
                            throw IOException("Could not remove conversation position")
                        readingAnchors = positions
                        true
                    } catch (_: IOException) {
                        Log.w("ChatCacheStore", "Could not save conversation positions")
                        false
                    }
                }
            }

        override suspend fun loadUnread(): CachedUnread? =
            withContext(dispatcher) {
                unreadLock.withLock {
                    checkCurrent()
                    val record =
                        try {
                            OkouPersistenceJson.decodeFromString<UnreadCacheRecord>(
                                unreadFile.readFully().decodeToString(),
                            )
                        } catch (_: FileNotFoundException) {
                            return@withLock null
                        } catch (_: IOException) {
                            Log.w("ChatCacheStore", "Could not read the unread snapshot")
                            return@withLock null
                        } catch (_: SerializationException) {
                            Log.w("ChatCacheStore", "Could not decode the unread snapshot")
                            return@withLock null
                        }
                    checkCurrent()
                    record.snapshot.takeIf { record.authorization == authorization }
                }
            }

        override suspend fun saveUnread(snapshot: CachedUnread): Boolean =
            withContext(dispatcher) {
                unreadLock.withLock {
                    checkCurrent()
                    val data =
                        OkouPersistenceJson.encodeToString(
                            UnreadCacheRecord(authorization, snapshot),
                        )
                    try {
                        // The Room writer can create this parent concurrently on first use.
                        ensureDirectory()
                        val output = unreadFile.startWrite()
                        var committed = false
                        try {
                            output.write(data.encodeToByteArray())
                            currentCoroutineContext().ensureActive()
                            checkCurrent()
                            unreadFile.finishWrite(output)
                            committed = true
                            if (!current()) unreadFile.delete()
                            checkCurrent()
                        } finally {
                            if (!committed) unreadFile.failWrite(output)
                        }
                        true
                    } catch (_: IOException) {
                        Log.w("ChatCacheStore", "Could not update the unread snapshot")
                        false
                    }
                }
            }

        private fun registerHistoryRead(
            threadIds: List<String>,
            detailOnly: Boolean,
            detailThreadId: String? = null,
        ): HistoryReadRequest {
            val activeIds = threadIds.toMutableSet()
            return synchronized(leaseGuard) {
                var overlapIds: MutableSet<String>? = null
                val iterator = activeIds.iterator()
                while (iterator.hasNext()) {
                    val id = iterator.next()
                    if (removals.running(key, id)) {
                        iterator.remove()
                        (overlapIds ?: mutableSetOf<String>().also { overlapIds = it }).add(id)
                    }
                }
                HistoryReadRequest(++historyRequestOrder, detailOnly, detailThreadId).also {
                    historyReads[it] = HistoryReadState(activeIds, overlapIds)
                }
            }
        }

        override fun beginDetailRead(threadId: String) =
            registerHistoryRead(listOf(threadId), detailOnly = true, detailThreadId = threadId)

        override fun beginHistoryRead(threadId: String) =
            registerHistoryRead(listOf(threadId), detailOnly = false)

        // A later page makes a fresh access check. It cannot make an earlier, superseded
        // prefix safe to publish again. Keep the original cursor for overlapping writes.
        override fun beginRecoveryRequest(
            previous: HistoryWarmBaseline,
            startsSnapshot: Boolean,
        ) =
            synchronized(leaseGuard) {
                val id = previous.threadId
                HistoryWarmBaseline(
                    id,
                    previous.cursor,
                    beginHistoryRead(id),
                    canPublish =
                        startsSnapshot ||
                            (previous.canPublish && acceptsHistoryRead(id, previous.request)),
                )
            }

        override fun acceptsHistoryRead(threadId: String, request: HistoryReadRequest): Boolean =
            synchronized(leaseGuard) {
                threadId in historyReads[request]?.cacheIds.orEmpty()
            }

        override fun isDetailAccessSuperseded(request: HistoryReadRequest): Boolean =
            synchronized(leaseGuard) { historyReads[request]?.detailAccessConfirmed == true }

        // A successful detail check supersedes older detail checks only. It cannot
        // establish that the history endpoint still grants access.
        override fun confirmAccess(threadId: String, request: HistoryReadRequest) =
            retireHistoryReads(threadId, request, confirmedAccess = true)

        // Decide at network confirmation, before SQLite writes. Foreground history
        // confirmation and accepted removal retire all outstanding reads for this chat.
        private fun retireHistoryReads(
            threadId: String,
            before: HistoryReadRequest? = null,
            confirmedAccess: Boolean = false,
        ) =
            synchronized(leaseGuard) {
                val caller = before?.let(historyReads::get)
                val accepted = before == null || caller != null && threadId in caller.cacheIds
                val confirmsAccess =
                    confirmedAccess &&
                        (accepted || caller?.deletionOverlapIds?.contains(threadId) == true)
                if (!accepted && !confirmsAccess) return@synchronized
                for ((request, state) in historyReads) {
                    if (before != null && request.order >= before.order) continue
                    if (before?.detailOnly == true && !request.detailOnly) continue
                    if (accepted) state.cacheIds.remove(threadId)
                    state.deletionOverlapIds?.remove(threadId)
                    if (
                        confirmsAccess && request.detailOnly && request.detailThreadId == threadId
                    ) {
                        state.detailAccessConfirmed = true
                    }
                }
            }

        private fun removal(threadId: String) = removals.current(key, threadId)

        override suspend fun restoreHistory(
            threadId: String,
            retained: CachedHistory?,
            pending: PendingHistory?,
        ): CachedHistory? {
            checkCurrent()
            val observed = pending?.observed ?: retained?.cacheRevision
            if (synchronized(leaseGuard) { isCurrentHistoryRevision(threadId, observed) })
                return pending?.history ?: retained
            return loadHistory(threadId, pending?.history?.checkpoint?.cursor) ?: pending?.history
        }

        override suspend fun loadHistory(
            threadId: String,
            minimum: HistoryCursor?,
        ): CachedHistory? =
            withContext(dispatcher) {
                checkCurrent()
                // WAL readers could still see denied rows until a queued delete commits.
                if (removal(threadId) != null) return@withContext null
                readCheckpoint(Dataset.History(threadId)) {
                    readSnapshot(this@Lease) { dao ->
                        // Register before the first query pins the WAL snapshot. A replacement
                        // at the same cursor must invalidate even a still-decoding reader.
                        val revision = synchronized(leaseGuard) { historyRevision(threadId) }
                        val stored = dao.historyScope(key, threadId) ?: return@readSnapshot null
                        if (
                            stored.authorization != authorization ||
                                stored.eventVersion != ApiHeaders.CHAT_EVENT_SCHEMA_VERSION
                        )
                            return@readSnapshot null
                        // A later commit can rebuild the prefix at the same cursor, but a
                        // partial catch-up must not displace a more advanced network result.
                        val cursor = HistoryCursor(stored.eventId, stored.seqId)
                        if (minimum != null && cursor.seqId <= minimum.seqId && cursor != minimum)
                            return@readSnapshot null
                        val checkpoint =
                            HistoryCheckpoint(
                                threadId,
                                dao.readHistoryRows(threadId),
                                cursor,
                            )
                        checkpoint.validate()
                        CachedHistory(checkpoint, stored.confirmedAt, revision)
                    }
                }
            }

        /** Returns the decoded rows when this commit is known to contain the whole checkpoint. */
        override suspend fun saveHistory(
            checkpoint: HistoryCheckpoint,
            confirmedAt: Long,
            baseline: CachedHistory?,
        ): CachedHistory? {
            // The server has confirmed access even if the disk write later fails.
            retireHistoryReads(checkpoint.threadId, confirmedAccess = true)
            return writeHistory(checkpoint, confirmedAt, baseline) { true }
        }

        override suspend fun saveWarmedHistory(
            checkpoint: HistoryCheckpoint,
            confirmedAt: Long,
            expected: HistoryWarmBaseline,
            selected: () -> String?,
        ) {
            require(expected.threadId == checkpoint.threadId)
            confirmAccess(checkpoint.threadId, expected.request)
            if (!expected.canPublish) return
            writeHistory(checkpoint, confirmedAt, warming = setOf(checkpoint.threadId)) { stored ->
                selected() != checkpoint.threadId &&
                    acceptsHistoryRead(checkpoint.threadId, expected.request) &&
                    expected.continuationIndex(warmCursor(stored), checkpoint.rows) != null
            }
        }

        private fun warmCursor(stored: HistoryScopeRecord?): HistoryCursor? {
            if (stored == null) return null
            return if (
                stored.authorization == authorization &&
                    stored.eventVersion == ApiHeaders.CHAT_EVENT_SCHEMA_VERSION &&
                    removal(stored.threadId) == null &&
                    !needsRebuild(Dataset.History(stored.threadId))
            )
                HistoryCursor(stored.eventId, stored.seqId).also { it.validate() }
            else null
        }

        /** Warming only needs scope metadata, even for a batch of 100 histories. */
        override suspend fun historyBaselines(
            threadIds: List<String>,
        ): Map<String, HistoryWarmBaseline> =
            withContext(dispatcher) {
                // Register before pinning the WAL snapshot, including on a cold database.
                val request = registerHistoryRead(threadIds, detailOnly = false)
                val cursors =
                    readSnapshot(this@Lease) { dao ->
                        if (threadIds.size == 1) {
                            val id = threadIds.single()
                            return@readSnapshot mapOf(id to warmCursor(dao.historyScope(key, id)))
                        }
                        buildMap {
                            for (batch in threadIds.chunked(HISTORY_SCOPE_BATCH_SIZE)) {
                                for (row in dao.historyScopes(key, batch)) {
                                    put(row.threadId, warmCursor(row))
                                }
                            }
                        }
                    }
                threadIds.associateWith { HistoryWarmBaseline(it, cursors?.get(it), request) }
            }

        /** Compare the request baseline under the same transaction as the append. */
        override suspend fun appendWarmedHistories(
            expected: Map<String, HistoryWarmBaseline>,
            events: Map<String, List<HistoryEvent>>,
            confirmedAt: Long,
            selected: () -> String?,
        ): Unit =
            withContext(dispatcher) {
                require(confirmedAt > 0)
                checkCurrent()
                // A validated empty tail also confirms access. Missing threads are in a
                // separate partition and still need their individual snapshot response.
                for (id in events.keys) {
                    val baseline = expected.getValue(id)
                    require(baseline.threadId == id)
                    confirmAccess(id, baseline.request)
                }
                if (events.values.all { it.isEmpty() }) return@withContext
                val written = hashSetOf<String>()
                val repairs = mutableMapOf<String, CompletableDeferred<Unit>>()
                persist(
                    warming = events.keys,
                    clear = { dao -> written.forEach { dao.deleteHistory(key, it) } },
                    saved = {
                        historyRevisions.removeAll { it.threadId in written }
                        written.forEach { reads.remove(Dataset.History(it)) }
                    },
                    afterCommit = {
                        for ((id, repair) in repairs) finishRepair(id, repair)
                        written
                    },
                ) { dao ->
                    written.clear()
                    repairs.clear()
                    for ((threadId, rows) in events) {
                        if (rows.isEmpty() || selected() == threadId) continue
                        val baseline = expected.getValue(threadId)
                        if (!acceptsHistoryRead(threadId, baseline.request)) continue
                        val current = warmCursor(dao.historyScope(key, threadId))
                        val start = baseline.continuationIndex(current, rows) ?: continue
                        if (start == rows.size) continue
                        if (current == null) {
                            removal(threadId)
                                ?.takeIf { it.isCompleted }
                                ?.let { repairs[threadId] = it }
                            dao.clearHistoryEvents(key, threadId)
                        }
                        val last = rows.last()
                        dao.putHistoryScope(
                            HistoryScopeRecord(
                                key,
                                threadId,
                                authorization,
                                ApiHeaders.CHAT_EVENT_SCHEMA_VERSION,
                                confirmedAt,
                                last.id,
                                last.seqId,
                            ),
                        )
                        val tail = if (start == 0) rows else rows.subList(start, rows.size)
                        dao.writeHistoryRows(threadId, tail.asSequence())
                        written.add(threadId)
                    }
                    written.isNotEmpty()
                }
            }

        private suspend fun finishRepair(threadId: String, repair: CompletableDeferred<Unit>) {
            // An interrupted cleanup may have recorded the denial before removing the position.
            if (deleteReadingAnchor(threadId))
                removals.clear(HistoryRemovals.id(key, threadId), repair)
        }

        private suspend fun writeHistory(
            checkpoint: HistoryCheckpoint,
            confirmedAt: Long,
            baseline: CachedHistory? = null,
            warming: Set<String> = emptySet(),
            accepts: (HistoryScopeRecord?) -> Boolean,
        ): CachedHistory? =
            withContext(dispatcher) {
                checkpoint.validate()
                require(confirmedAt > 0)
                val threadId = checkpoint.threadId
                val repair = removal(threadId)
                repair?.await()
                var changesHistory = false
                var canReuseRows = false
                var committedRevision: HistoryCacheRevision? = null
                persist(
                    warming = warming,
                    clear = { it.deleteHistory(key, threadId) },
                    saved = {
                        if (changesHistory) historyRevisions.removeAll { it.threadId == threadId }
                        reads.remove(Dataset.History(threadId))
                        if (canReuseRows)
                            committedRevision = historyRevision(threadId, baseline?.cacheRevision)
                    },
                    afterCommit = {
                        if (repair != null) finishRepair(threadId, repair)
                        warming
                    },
                ) { dao ->
                    changesHistory = false
                    canReuseRows = false
                    val stored = dao.historyScope(key, threadId)
                    if (!accepts(stored)) return@persist false
                    val replacement =
                        checkpoint.replaced ||
                            repair != null ||
                            needsRebuild(Dataset.History(threadId)) ||
                            stored?.authorization != authorization ||
                            stored.eventVersion != ApiHeaders.CHAT_EVENT_SCHEMA_VERSION
                    if (!replacement && stored.seqId > checkpoint.cursor.seqId) return@persist false
                    if (!replacement && stored.seqId == checkpoint.cursor.seqId)
                        requireChatWire(stored.eventId == checkpoint.cursor.eventId)
                    changesHistory = replacement || stored.seqId != checkpoint.cursor.seqId
                    if (replacement) dao.clearHistoryEvents(key, threadId)
                    // Room can already contain rows absent from the network baseline.
                    canReuseRows =
                        replacement ||
                            (baseline != null &&
                                synchronized(leaseGuard) {
                                    isCurrentHistoryRevision(threadId, baseline.cacheRevision)
                                } &&
                                baseline.checkpoint.threadId == threadId &&
                                baseline.checkpoint.cursor.seqId == stored.seqId &&
                                baseline.checkpoint.cursor.eventId == stored.eventId)
                    dao.putHistoryScope(
                        HistoryScopeRecord(
                            key,
                            threadId,
                            authorization,
                            ApiHeaders.CHAT_EVENT_SCHEMA_VERSION,
                            confirmedAt,
                            checkpoint.cursor.eventId,
                            checkpoint.cursor.seqId,
                        ),
                    )
                    val toWrite =
                        if (replacement) checkpoint.rows
                        else {
                            val start =
                                firstHistoryRowAfter(
                                    checkpoint.rows,
                                    checkNotNull(stored).seqId,
                                )
                            checkpoint.rows.subList(start, checkpoint.rows.size)
                        }
                    dao.writeHistoryRows(threadId, toWrite.asSequence())
                    true
                }
                committedRevision?.let {
                    CachedHistory(checkpoint.withoutReplaced(), confirmedAt, it)
                }
            }

        // Each page is read in the caller's transaction. Keep only the decoded rows across pages.
        private suspend fun ChatCacheDao.readHistoryRows(threadId: String): List<HistoryEvent> {
            val rows = mutableListOf<HistoryEvent>()
            var start = Long.MIN_VALUE
            while (true) {
                currentCoroutineContext().ensureActive()
                val page = historyEventsPage(key, threadId, start, HISTORY_RECORD_BATCH_SIZE)
                for (entry in page) {
                    val decoded = HistoryEvent.decode(entry.payload)
                    requireChatWire(decoded.id == entry.id && decoded.seqId == entry.seqId)
                    rows.add(decoded)
                }
                if (page.size < HISTORY_RECORD_BATCH_SIZE) return rows
                val last = page.last().seqId
                if (last == Long.MAX_VALUE) return rows
                start = last + 1
            }
        }

        private suspend fun ChatCacheDao.writeHistoryRows(
            threadId: String,
            rows: Sequence<HistoryEvent>,
        ) {
            for (batch in rows.chunked(HISTORY_RECORD_BATCH_SIZE)) {
                putHistoryEvents(
                    batch.map {
                        HistoryEventRecord(key, threadId, it.id, it.seqId, it.archiveJson())
                    },
                )
            }
        }

        override suspend fun deleteHistory(
            threadId: String,
            expected: HistoryReadRequest?,
            precedingPositionWrite: Job?,
            onAccepted: () -> Unit,
        ) {
            checkCurrent()
            val id = HistoryRemovals.id(key, threadId)
            val removal = CompletableDeferred<Unit>()
            val previous =
                synchronized(leaseGuard) {
                    if (expected != null && !acceptsHistoryRead(threadId, expected)) return
                    retireHistoryReads(threadId)
                    removals.begin(id, removal)
                }
            try {
                onAccepted()
                withContext(NonCancellable + dispatcher) {
                    previous?.await()
                    removals.record(id)
                }
                // A queued scroll save must not recreate the old position after cleanup.
                precedingPositionWrite?.join()
                val positionCleared = deleteReadingAnchor(threadId)
                withContext(dispatcher) {
                    persist(
                        clear = { it.deleteHistory(key, threadId) },
                        saved = {
                            historyRevisions.removeAll { it.threadId == threadId }
                            reads.remove(Dataset.History(threadId))
                        },
                    ) { dao ->
                        dao.deleteHistory(key, threadId)
                        true
                    }
                    if (positionCleared) removals.clear(id, removal)
                }
            } finally {
                // Keep failed removals blocked until fresh rows replace them.
                removal.complete(Unit)
            }
        }

        override suspend fun load(): CachedChats? =
            withContext(dispatcher) {
                readCheckpoint(Dataset.Chats) { readChats(key, authorization, this@Lease) }
            }

        override suspend fun loadProjects(): CachedProjects? =
            withContext(dispatcher) {
                readCheckpoint(Dataset.Projects) {
                    readSnapshot(this@Lease) { dao ->
                        val scope = dao.projectScope(key) ?: return@readSnapshot null
                        if (scope.authorization != authorization) return@readSnapshot null
                        val checkpoint =
                            ProjectCheckpoint(
                                ProjectArchive(
                                    dao.projects(key).map {
                                        OkouPersistenceJson.decodeFromString<ConfirmedProject>(
                                            it.payload,
                                        )
                                    },
                                    scope.snapshotEventId,
                                    scope.snapshotSeqId,
                                ),
                                dao.projectEvents(key).map {
                                    OkouPersistenceJson.decodeFromString<ProjectEventsEventsItem>(
                                        it.payload,
                                    )
                                },
                            )
                        val rows = replayProjects(checkpoint)
                        CachedProjects(
                            checkpoint,
                            scope.confirmedAt,
                            scope.hasArchiveMetadata,
                            rows,
                            databaseEpoch,
                        )
                    }
                }
            }

        /** Returns false when the transaction preserves a strictly newer chat checkpoint. */
        suspend fun save(checkpoint: ChatCheckpoint, confirmedAt: Long): Boolean =
            saveWithEpoch(checkpoint, confirmedAt) != null

        override suspend fun saveWithEpoch(checkpoint: ChatCheckpoint, confirmedAt: Long): Long? =
            withContext(dispatcher) {
                checkpoint.validate()
                require(confirmedAt > 0)
                var committedEpoch: Long? = null
                persist(
                    clear = { it.deleteScope(key) },
                    saved = {
                        reads.remove(Dataset.Chats)
                        committedEpoch = databaseEpoch
                    },
                ) { dao ->
                    committedEpoch = null
                    val stored = dao.scope(key)
                    val sameAuthorization = stored?.authorization == authorization
                    val lastSeqId =
                        if (sameAuthorization)
                            dao.lastSeqId(key) ?: checkNotNull(stored).snapshotSeqId
                        else 0
                    val needsRebuild = needsRebuild(Dataset.Chats)
                    if (sameAuthorization && !needsRebuild && lastSeqId > checkpoint.cursor.seqId)
                        return@persist false
                    val replacement =
                        needsRebuild ||
                            !sameAuthorization ||
                            stored.snapshotEventId != checkpoint.snapshotCursor.eventId ||
                            stored.snapshotSeqId != checkpoint.snapshotCursor.seqId
                    dao.putScope(
                        ChatScopeRecord(
                            key,
                            authorization,
                            confirmedAt,
                            checkpoint.snapshotCursor.eventId,
                            checkpoint.snapshotCursor.seqId,
                        ),
                    )
                    if (replacement) {
                        dao.clearEvents(key)
                        dao.clearSnapshot(key)
                        dao.putSnapshot(
                            checkpoint.archive.chatThreads.mapIndexed { position, row ->
                                ChatSnapshotRecord(
                                    key,
                                    row.id,
                                    position,
                                    OkouPersistenceJson.encodeToString(row),
                                )
                            },
                        )
                    }
                    dao.putEvents(
                        checkpoint.events
                            .filter { replacement || it.cursor().seqId > lastSeqId }
                            .map {
                                val cursor = it.cursor()
                                ChatEventRecord(
                                    key,
                                    checkNotNull(cursor.eventId),
                                    cursor.seqId,
                                    OkouPersistenceJson.encodeToString(it),
                                )
                            },
                    )
                    true
                }
                committedEpoch
            }

        override suspend fun renewChatConfirmation(saved: CachedChats) {
            withContext(dispatcher) {
                try {
                    // A metadata-only write can leave the already-authorized data in place on
                    // retirement.
                    persist(clear = {}, saved = {}) { dao ->
                        val checkpoint = saved.checkpoint
                        dao.renewChatConfirmation(
                            key,
                            authorization,
                            checkpoint.snapshotCursor.eventId,
                            checkpoint.snapshotCursor.seqId,
                            checkpoint.cursor.seqId,
                            saved.confirmedAt,
                        ) != 0
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    Log.w("ChatCacheStore", "Could not renew the chat list confirmation")
                }
            }
        }

        /** Returns false when the transaction preserves a strictly newer Project checkpoint. */
        suspend fun saveProjects(checkpoint: ProjectCheckpoint, confirmedAt: Long): Boolean =
            saveProjectsWithEpoch(checkpoint, confirmedAt) != null

        override suspend fun saveProjectsWithEpoch(
            checkpoint: ProjectCheckpoint,
            confirmedAt: Long,
        ): Long? =
            withContext(dispatcher) {
                checkpoint.validate()
                require(confirmedAt > 0)
                var committedEpoch: Long? = null
                persist(
                    clear = { it.deleteProjectScope(key) },
                    saved = {
                        reads.remove(Dataset.Projects)
                        committedEpoch = databaseEpoch
                    },
                ) { dao ->
                    committedEpoch = null
                    val stored = dao.projectScope(key)
                    val sameAuthorization = stored?.authorization == authorization
                    val lastSeqId =
                        if (sameAuthorization)
                            dao.lastProjectSeqId(key) ?: checkNotNull(stored).snapshotSeqId
                        else 0
                    val needsRebuild = needsRebuild(Dataset.Projects)
                    if (sameAuthorization && !needsRebuild && lastSeqId > checkpoint.cursor.seqId)
                        return@persist false
                    val replacement =
                        needsRebuild ||
                            !sameAuthorization ||
                            !stored.hasArchiveMetadata ||
                            stored.snapshotEventId != checkpoint.snapshotCursor.eventId ||
                            stored.snapshotSeqId != checkpoint.snapshotCursor.seqId
                    dao.putProjectScope(
                        ProjectScopeRecord(
                            key,
                            authorization,
                            confirmedAt,
                            checkpoint.snapshotCursor.eventId,
                            checkpoint.snapshotCursor.seqId,
                            hasArchiveMetadata = true,
                        ),
                    )
                    if (replacement) {
                        dao.clearProjectEvents(key)
                        dao.clearProjects(key)
                        dao.putProjects(
                            checkpoint.archive.projects.mapIndexed { position, row ->
                                ChatProjectRecord(
                                    key,
                                    row.id,
                                    position,
                                    OkouPersistenceJson.encodeToString(row),
                                )
                            },
                        )
                    }
                    dao.putProjectEvents(
                        checkpoint.events
                            .filter { replacement || it.seqId > lastSeqId }
                            .map {
                                ProjectEventRecord(
                                    key,
                                    it.id,
                                    it.seqId,
                                    OkouPersistenceJson.encodeToString(it),
                                )
                            },
                    )
                    true
                }
                committedEpoch
            }

        /** Both datasets observe physical commit/rollback before a replacement lease can read. */
        private suspend fun persist(
            warming: Set<String> = emptySet(),
            clear: suspend (ChatCacheDao) -> Unit,
            saved: () -> Unit,
            afterCommit: suspend () -> Set<String> = { emptySet() },
            write: suspend (ChatCacheDao) -> Boolean,
        ): Boolean = writeLock.withLock {
            checkCurrent()
            val caller = currentCoroutineContext()
            val pending = PendingWrite(this, warming)
            var warmed = emptySet<String>()
            writer = pending
            try {
                val written =
                    withDatabase(this, create = true) { db ->
                        caller.ensureActive()
                        checkCurrent()
                        withContext(NonCancellable) {
                            val didWrite = db.useWriterConnection { connection ->
                                connection.immediateTransaction {
                                    caller.ensureActive()
                                    checkCurrent()
                                    val changed = write(db.chats())
                                    caller.ensureActive()
                                    checkCurrent()
                                    changed
                                }
                            }
                            if (didWrite) {
                                try {
                                    synchronized(leaseGuard) { saved() }
                                } finally {
                                    if (!current()) clear(db.chats())
                                }
                            }
                            didWrite
                        }
                    }
                // Publish only committed chats, after any removal barrier has been repaired.
                if (written == true) warmed = afterCommit()
                caller.ensureActive()
                checkCurrent()
                checkNotNull(written)
            } finally {
                writer = null
                pending.finished.complete(warmed)
            }
        }

        override fun close() {
            retired = true
            active.compareAndSet(this, null)
        }
    }
}

private fun isCorruptDatabaseError(error: Exception): Boolean {
    for (cause in generateSequence<Throwable>(error) { it.cause }.take(16)) {
        when (cause) {
            is CancellationException -> return false
            is SQLiteDatabaseCorruptException -> return true
            is SQLException -> {
                val code = SQLITE_ERROR_CODE.find(cause.message.orEmpty())?.groupValues?.get(1)
                // SQLite extended result codes keep the primary code in the low byte.
                when (code?.toIntOrNull()?.and(0xff)) {
                    11,
                    26 -> return true // SQLITE_CORRUPT and SQLITE_NOTADB
                }
            }
        }
    }
    return false
}

private fun chatDatabaseFactory(
    application: Context,
    dispatcher: CoroutineDispatcher,
): (File) -> ChatCacheDatabase = { file ->
    Room.databaseBuilder(application, ChatCacheDatabase::class.java, file.absolutePath)
        // Native statements avoid CursorWindow's per-row limit for canonical metadata.
        .setDriver(BundledSQLiteDriver())
        .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
        .setQueryCoroutineContext(dispatcher)
        .addMigrations(chatCacheMigration2To3, chatCacheMigration3To4)
        // Only rebuildable server data belongs here, never drafts or credentials.
        .fallbackToDestructiveMigration(dropAllTables = true)
        .build()
}
