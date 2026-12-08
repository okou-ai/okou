package ai.okou.android.chat

import ai.okou.android.api.generated.ApiHeaders
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatEventsEventsItem
import ai.okou.android.api.generated.ProjectArchive
import ai.okou.android.api.generated.ProjectEventsEventsItem
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPage
import ai.okou.android.artifacts.ConfirmedArtifactCatalog
import ai.okou.android.artifacts.ConfirmedRelatedChatRead
import ai.okou.android.artifacts.ConfirmedRelatedChats
import ai.okou.android.artifacts.ConfirmedWorkflowResources
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.scopeHash
import ai.okou.android.auth.workspaceStorageKey
import android.content.Context
import android.util.AtomicFile
import android.util.Log
import androidx.room.Room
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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

private const val HISTORY_RECORD_BATCH_SIZE = 128

data class CachedChats(val checkpoint: ChatCheckpoint, val confirmedAt: Long)

data class CachedProjects(
    val checkpoint: ProjectCheckpoint,
    val confirmedAt: Long,
    internal val hasArchiveMetadata: Boolean,
    internal val rows: List<ConfirmedProject>? = null,
)

// Keep the existing related chat fields at the top level for older cache records.
@Serializable
private data class CachedChatRelations(
    val created: ConfirmedRelatedChatRead? = null,
    val communicating: ConfirmedRelatedChatRead? = null,
    val workflows: ConfirmedWorkflowResources? = null,
)

internal data class PreparedChatList(
    val identity: WorkspaceIdentity,
    val saved: CachedChats,
    val rows: ReplayedChats,
)

internal class HistoryCacheRevision(val threadId: String)

/** The message can start past the reading edge when a status row is partially visible below it. */
@Serializable internal data class ConversationAnchor(val eventId: String, val offsetDp: Float)

internal data class CachedHistory(
    val checkpoint: HistoryCheckpoint,
    val confirmedAt: Long,
    val cacheRevision: HistoryCacheRevision? = null,
)

@Serializable data class CachedUnread(val confirmedAt: Long, val unreadAt: Map<String, String>)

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

    private val lock = Mutex()
    private val unreadLock = Mutex()
    private val readingLock = Mutex()
    private val active = AtomicReference<Lease?>()
    private var database: ChatCacheDatabase? = null
    private val file = directory.resolve("chats.db")
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = true
        encodeDefaults = true
    }

    private fun ensureDirectory() {
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory)
            throw IOException("Cannot create chat cache")
    }

    // Called only under the IO mutex. Never open SQLite during construction or on Main.
    private fun database(): ChatCacheDatabase {
        database?.let {
            return it
        }
        ensureDirectory()
        return createDatabase(file).also { database = it }
    }

    fun open(identity: WorkspaceIdentity, authorized: () -> Boolean): Lease {
        val key = identity.workspaceStorageKey()
        val replacement = Lease(key, identity.authorizationScope, authorized)
        active.getAndSet(replacement)?.retired = true
        return replacement
    }

    /** Initialize the existing database without reading any workspace data. */
    internal suspend fun warmConnection() =
        withContext(dispatcher) {
            lock.withLock {
                if (database == null && file.exists()) {
                    database().useReaderConnection {}
                }
            }
        }

    // Called only under the store mutex. A read never changes the active lease.
    private suspend fun readChats(key: String, authorization: String): CachedChats? =
        database().useReaderConnection { connection ->
            connection.deferredTransaction {
                val dao = database().chats()
                val scope = dao.scope(key) ?: return@deferredTransaction null
                if (scope.authorization != authorization)
                    throw IOException("Chat cache authorization changed")
                val archive =
                    ChatArchive(
                        dao.snapshot(key).map { json.decodeFromString<ConfirmedChat>(it.payload) },
                    )
                val events =
                    dao.events(key).map { json.decodeFromString<ChatEventsEventsItem>(it.payload) }
                val snapshot = ChatCursor(scope.snapshotEventId, scope.snapshotSeqId)
                val checkpoint =
                    ChatCheckpoint(
                        archive,
                        snapshot,
                        events,
                        events.lastOrNull()?.cursor() ?: snapshot,
                    )
                CachedChats(checkpoint, scope.confirmedAt)
            }
        }

    internal suspend fun prepareChatList(
        identity: WorkspaceIdentity,
        projectionDispatcher: CoroutineDispatcher,
    ): PreparedChatList? {
        val saved =
            withContext(dispatcher) {
                lock.withLock {
                    if (database == null && !file.exists()) null
                    else readChats(identity.workspaceStorageKey(), identity.authorizationScope)
                }
            } ?: return null
        val rows = withContext(projectionDispatcher) { replayChatList(saved.checkpoint) }
        return PreparedChatList(identity, saved, rows)
    }

    /** Close the application resource after its consumers stop (also used by test teardown). */
    suspend fun close() =
        withContext(Dispatchers.IO) {
            active.getAndSet(null)?.retired = true
            lock.withLock {
                database?.close()
                database = null
            }
        }

    inner class Lease
    internal constructor(
        private val key: String,
        private val authorization: String,
        private val authorized: () -> Boolean,
    ) : AutoCloseable {
        @Volatile internal var retired = false
        private var rebuild = false
        private var rebuildProjects = false
        private val rebuildHistories = hashSetOf<String>()
        // Receipts own their tokens; the lease must not retain every history it has visited.
        // Replacing a prefix at the same cursor invalidates only that chat's live tokens.
        private val historyRevisions =
            Collections.newSetFromMap(WeakHashMap<HistoryCacheRevision, Boolean>())
        private val unreadFile = AtomicFile(directory.resolve("$key-unread.json"))

        private fun current() = !retired && active.get() === this && authorized()

        private fun checkCurrent() {
            if (!current()) throw CancellationException("Chat cache owner retired")
        }

        // Called only under the store mutex, together with the corresponding database operation.
        private fun isCurrentHistoryRevision(threadId: String, revision: HistoryCacheRevision?) =
            revision != null && revision.threadId == threadId && revision in historyRevisions

        private fun historyRevision(threadId: String, previous: HistoryCacheRevision? = null) =
            previous?.takeIf { isCurrentHistoryRevision(threadId, it) }
                ?: HistoryCacheRevision(threadId).also { historyRevisions.add(it) }

        internal suspend fun loadArtifactCatalog(threadId: String): ConfirmedArtifactCatalog? =
            withContext(dispatcher) {
                lock.withLock {
                    checkCurrent()
                    if (database == null && !file.exists()) return@withLock null
                    val db = database()
                    val snapshot = db.useReaderConnection { connection ->
                        connection.deferredTransaction {
                            val dao = db.chats()
                            val catalog = dao.artifactCatalog(key, threadId)
                            if (catalog?.authorization != authorization) {
                                return@deferredTransaction null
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
                    checkCurrent()
                    snapshot
                }
            }

        internal suspend fun saveArtifactCatalog(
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

        internal suspend fun deleteArtifactCatalog(threadId: String? = null) =
            withContext(dispatcher) {
                persist(clear = {}, saved = {}) { dao ->
                    if (threadId == null) dao.deleteArtifactCatalogs(key)
                    else dao.deleteArtifactCatalog(key, threadId)
                    true
                }
            }

        internal suspend fun loadRelatedResources(threadId: String): ConfirmedRelatedChats? =
            loadChatRelations(threadId)?.let {
                ConfirmedRelatedChats(it.created, it.communicating).takeIf { related ->
                    related.oldestConfirmation != null
                }
            }

        internal suspend fun loadWorkflowResources(threadId: String): ConfirmedWorkflowResources? =
            loadChatRelations(threadId)?.workflows

        private suspend fun loadChatRelations(threadId: String): CachedChatRelations? =
            withContext(dispatcher) {
                lock.withLock {
                    checkCurrent()
                    if (database == null && !file.exists()) return@withLock null
                    val record = readChatRelations(database().chats(), threadId)
                    checkCurrent()
                    record
                }
            }

        private suspend fun readChatRelations(dao: ChatCacheDao, threadId: String) =
            dao.relatedResources(key, threadId)
                ?.takeIf { it.authorization == authorization }
                ?.let {
                    try {
                        json.decodeFromString<CachedChatRelations>(it.payload)
                    } catch (_: SerializationException) {
                        Log.w("ChatCacheStore", "Ignoring unreadable chat resource cache")
                        null
                    }
                }

        internal suspend fun saveRelatedResources(threadId: String, data: ConfirmedRelatedChats?) =
            updateChatRelations(threadId) {
                it.copy(created = data?.created, communicating = data?.communicating)
            }

        internal suspend fun saveWorkflowResources(
            threadId: String,
            data: ConfirmedWorkflowResources,
        ) = updateChatRelations(threadId) { it.copy(workflows = data) }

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
                            json.encodeToString(data),
                        ),
                    )
                    true
                }
            }

        internal suspend fun deleteRelatedResources(threadId: String?) =
            withContext(dispatcher) {
                persist(clear = {}, saved = {}) { dao ->
                    dao.deleteRelatedResources(key, threadId)
                    true
                }
            }

        private fun readingFile(threadId: String) =
            AtomicFile(directory.resolve("${scopeHash(listOf(key, threadId))}-reading.json"))

        internal suspend fun loadReadingAnchor(threadId: String): ConversationAnchor? =
            withContext(dispatcher) {
                readingLock.withLock {
                    checkCurrent()
                    val anchor =
                        try {
                            json.decodeFromString<ConversationAnchor>(
                                readingFile(threadId).readFully().decodeToString(),
                            )
                        } catch (_: FileNotFoundException) {
                            null
                        } catch (_: IOException) {
                            Log.w("ChatCacheStore", "Could not read the conversation position")
                            null
                        } catch (_: SerializationException) {
                            Log.w("ChatCacheStore", "Could not decode the conversation position")
                            null
                        }
                    checkCurrent()
                    anchor?.takeIf { it.offsetDp.isFinite() && it.eventId.isNotEmpty() }
                }
            }

        internal suspend fun saveReadingAnchor(threadId: String, anchor: ConversationAnchor?) =
            withContext(dispatcher) {
                readingLock.withLock {
                    checkCurrent()
                    val file = readingFile(threadId)
                    if (anchor == null) {
                        file.delete()
                    } else {
                        try {
                            ensureDirectory()
                            val output = file.startWrite()
                            try {
                                output.write(json.encodeToString(anchor).encodeToByteArray())
                                currentCoroutineContext().ensureActive()
                                checkCurrent()
                                file.finishWrite(output)
                            } catch (error: Exception) {
                                file.failWrite(output)
                                throw error
                            }
                        } catch (_: IOException) {
                            Log.w("ChatCacheStore", "Could not save the conversation position")
                        }
                    }
                }
            }

        internal suspend fun loadUnread(): CachedUnread? =
            withContext(dispatcher) {
                unreadLock.withLock {
                    checkCurrent()
                    val record =
                        try {
                            json.decodeFromString<UnreadCacheRecord>(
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

        internal suspend fun saveUnread(snapshot: CachedUnread): Boolean =
            withContext(dispatcher) {
                unreadLock.withLock {
                    checkCurrent()
                    val data = json.encodeToString(UnreadCacheRecord(authorization, snapshot))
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

        internal suspend fun loadHistory(
            threadId: String,
            committed: CachedHistory? = null,
        ): CachedHistory? =
            withContext(dispatcher) {
                lock.withLock {
                    checkCurrent()
                    if (database == null && !file.exists()) return@withLock null
                    try {
                        database().useReaderConnection { connection ->
                            connection.deferredTransaction {
                                val dao = database().chats()
                                val stored =
                                    dao.historyScope(key, threadId)
                                        ?: return@deferredTransaction null
                                requireChatWire(
                                    stored.authorization == authorization &&
                                        stored.eventVersion == ApiHeaders.CHAT_EVENT_SCHEMA_VERSION,
                                )
                                val cursor = HistoryCursor(stored.eventId, stored.seqId)
                                val reusable =
                                    committed?.checkpoint?.takeIf {
                                        isCurrentHistoryRevision(
                                            threadId,
                                            committed.cacheRevision,
                                        ) && it.threadId == threadId && it.cursor == cursor
                                    }
                                val checkpoint =
                                    reusable
                                        ?: HistoryCheckpoint(
                                                threadId,
                                                dao.readHistoryRows(threadId),
                                                cursor,
                                            )
                                            .also {
                                                it.validate()
                                            }
                                currentCoroutineContext().ensureActive()
                                checkCurrent()
                                CachedHistory(
                                    checkpoint,
                                    stored.confirmedAt,
                                    historyRevision(threadId, committed?.cacheRevision),
                                )
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        rebuildHistories.add(threadId)
                        throw error
                    }
                }
            }

        /** Returns the decoded rows when this commit is known to contain the whole checkpoint. */
        internal suspend fun saveHistory(
            checkpoint: HistoryCheckpoint,
            confirmedAt: Long,
            baseline: CachedHistory? = null,
        ): CachedHistory? = writeHistory(checkpoint, confirmedAt, baseline) { true }

        suspend fun saveWarmedHistory(
            checkpoint: HistoryCheckpoint,
            confirmedAt: Long,
            expected: HistoryCursor?,
            selected: () -> String?,
        ) {
            writeHistory(checkpoint, confirmedAt) { stored ->
                selected() != checkpoint.threadId && usableHistoryCursor(stored) == expected
            }
        }

        private fun usableHistoryCursor(stored: HistoryScopeRecord?): HistoryCursor? {
            if (
                stored == null ||
                    stored.authorization != authorization ||
                    stored.eventVersion != ApiHeaders.CHAT_EVENT_SCHEMA_VERSION ||
                    stored.threadId in rebuildHistories
            )
                return null
            return HistoryCursor(stored.eventId, stored.seqId).also { it.validate() }
        }

        /** Read only cursor metadata; warming must not decode 100 complete histories per signal. */
        suspend fun historyCursors(threadIds: List<String>): Map<String, HistoryCursor> =
            withContext(dispatcher) {
                lock.withLock {
                    checkCurrent()
                    if (database == null && !file.exists()) return@withLock emptyMap()
                    database().useReaderConnection { connection ->
                        connection.deferredTransaction {
                            buildMap {
                                for (id in threadIds) usableHistoryCursor(
                                        database().chats().historyScope(key, id),
                                    )
                                    ?.let { put(id, it) }
                            }
                                .also { checkCurrent() }
                        }
                    }
                }
            }

        /** Compare the request baseline under the same transaction as the append. */
        suspend fun appendWarmedHistories(
            expected: Map<String, HistoryCursor>,
            events: Map<String, List<HistoryEvent>>,
            confirmedAt: Long,
            selected: () -> String?,
        ): Unit =
            withContext(dispatcher) {
                require(confirmedAt > 0)
                val written = hashSetOf<String>()
                val replaced = hashSetOf<String>()
                persist(
                    clear = { dao -> written.forEach { dao.deleteHistory(key, it) } },
                    saved = {
                        if (replaced.isNotEmpty())
                            historyRevisions.removeAll { it.threadId in replaced }
                        rebuildHistories.removeAll(written)
                    },
                ) { dao ->
                    for ((threadId, rows) in events) {
                        if (rows.isEmpty() || selected() == threadId) continue
                        val stored = dao.historyScope(key, threadId)
                        if (usableHistoryCursor(stored) != expected[threadId]) continue
                        if (expected[threadId] == null) {
                            if (stored != null) replaced.add(threadId)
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
                        dao.writeHistoryRows(threadId, rows.asSequence())
                        written.add(threadId)
                    }
                    written.isNotEmpty()
                }
            }

        suspend fun clearWarmedHistory(
            threadId: String,
            expected: HistoryCursor?,
            selected: () -> String?,
        ) =
            removeHistory(threadId) { dao ->
                selected() != threadId &&
                    usableHistoryCursor(dao.historyScope(key, threadId)) == expected
            }

        private suspend fun writeHistory(
            checkpoint: HistoryCheckpoint,
            confirmedAt: Long,
            baseline: CachedHistory? = null,
            accepts: (HistoryScopeRecord?) -> Boolean,
        ): CachedHistory? =
            withContext(dispatcher) {
                checkpoint.validate()
                require(confirmedAt > 0)
                val threadId = checkpoint.threadId
                var replacesPrefix = false
                var canReuseRows = false
                var committedRevision: HistoryCacheRevision? = null
                persist(
                    clear = { it.deleteHistory(key, threadId) },
                    saved = {
                        if (replacesPrefix) historyRevisions.removeAll { it.threadId == threadId }
                        rebuildHistories.remove(threadId)
                        if (canReuseRows)
                            committedRevision = historyRevision(threadId, baseline?.cacheRevision)
                    },
                ) { dao ->
                    val stored = dao.historyScope(key, threadId)
                    if (!accepts(stored)) return@persist false
                    val replacement =
                        checkpoint.replaced ||
                            threadId in rebuildHistories ||
                            stored?.authorization != authorization ||
                            stored.eventVersion != ApiHeaders.CHAT_EVENT_SCHEMA_VERSION
                    if (!replacement && stored.seqId > checkpoint.cursor.seqId) return@persist false
                    if (!replacement && stored.seqId == checkpoint.cursor.seqId)
                        requireChatWire(stored.eventId == checkpoint.cursor.eventId)
                    if (replacement) {
                        replacesPrefix = stored != null
                        dao.clearHistoryEvents(key, threadId)
                    }
                    // Room can already contain rows absent from the network baseline.
                    canReuseRows =
                        replacement ||
                            (baseline != null &&
                                isCurrentHistoryRevision(threadId, baseline.cacheRevision) &&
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
                                firstHistoryRowAfter(checkpoint.rows, checkNotNull(stored).seqId)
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

        suspend fun deleteHistory(threadId: String) = removeHistory(threadId) { true }

        private suspend fun removeHistory(
            threadId: String,
            accepts: suspend (ChatCacheDao) -> Boolean,
        ): Unit =
            withContext(dispatcher) {
                persist(
                    clear = { it.deleteHistory(key, threadId) },
                    saved = {
                        historyRevisions.removeAll { it.threadId == threadId }
                        rebuildHistories.remove(threadId)
                    },
                ) { dao ->
                    if (!accepts(dao)) return@persist false
                    dao.deleteHistory(key, threadId)
                    true
                }
            }

        suspend fun load(): CachedChats? =
            withContext(dispatcher) {
                lock.withLock {
                    checkCurrent()
                    if (database == null && !file.exists()) return@withLock null
                    try {
                        val saved = readChats(key, authorization)
                        currentCoroutineContext().ensureActive()
                        checkCurrent()
                        saved
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        rebuild = true
                        throw error
                    }
                }
            }

        suspend fun loadProjects(): CachedProjects? =
            withContext(dispatcher) {
                lock.withLock {
                    checkCurrent()
                    if (database == null && !file.exists()) return@withLock null
                    try {
                        database().useReaderConnection { connection ->
                            connection.deferredTransaction {
                                val dao = database().chats()
                                val scope = dao.projectScope(key) ?: return@deferredTransaction null
                                if (scope.authorization != authorization)
                                    throw IOException("Project cache authorization changed")
                                val checkpoint =
                                    ProjectCheckpoint(
                                        ProjectArchive(
                                            dao.projects(key).map {
                                                json.decodeFromString<ConfirmedProject>(it.payload)
                                            },
                                            scope.snapshotEventId,
                                            scope.snapshotSeqId,
                                        ),
                                        dao.projectEvents(key).map {
                                            json.decodeFromString<ProjectEventsEventsItem>(
                                                it.payload,
                                            )
                                        },
                                    )
                                val rows = replayProjects(checkpoint)
                                currentCoroutineContext().ensureActive()
                                checkCurrent()
                                CachedProjects(
                                    checkpoint,
                                    scope.confirmedAt,
                                    scope.hasArchiveMetadata,
                                    rows,
                                )
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        rebuildProjects = true
                        throw error
                    }
                }
            }

        /** Returns false when the transaction preserves a strictly newer chat checkpoint. */
        suspend fun save(checkpoint: ChatCheckpoint, confirmedAt: Long): Boolean =
            withContext(dispatcher) {
                checkpoint.validate()
                require(confirmedAt > 0)
                persist(clear = { it.deleteScope(key) }, saved = { rebuild = false }) { dao ->
                    val stored = dao.scope(key)
                    val sameAuthorization = stored?.authorization == authorization
                    val lastSeqId =
                        if (sameAuthorization)
                            dao.lastSeqId(key) ?: checkNotNull(stored).snapshotSeqId
                        else 0
                    if (sameAuthorization && !rebuild && lastSeqId > checkpoint.cursor.seqId)
                        return@persist false
                    val replacement =
                        rebuild ||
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
                                ChatSnapshotRecord(key, row.id, position, json.encodeToString(row))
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
                                    json.encodeToString(it),
                                )
                            },
                    )
                    true
                }
            }

        internal suspend fun renewChatConfirmation(saved: CachedChats) {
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
            withContext(dispatcher) {
                checkpoint.validate()
                require(confirmedAt > 0)
                persist(
                    clear = { it.deleteProjectScope(key) },
                    saved = { rebuildProjects = false },
                ) { dao ->
                    val stored = dao.projectScope(key)
                    val sameAuthorization = stored?.authorization == authorization
                    val lastSeqId =
                        if (sameAuthorization)
                            dao.lastProjectSeqId(key) ?: checkNotNull(stored).snapshotSeqId
                        else 0
                    if (
                        sameAuthorization && !rebuildProjects && lastSeqId > checkpoint.cursor.seqId
                    )
                        return@persist false
                    val replacement =
                        rebuildProjects ||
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
                                ChatProjectRecord(key, row.id, position, json.encodeToString(row))
                            },
                        )
                    }
                    dao.putProjectEvents(
                        checkpoint.events
                            .filter { replacement || it.seqId > lastSeqId }
                            .map {
                                ProjectEventRecord(key, it.id, it.seqId, json.encodeToString(it))
                            },
                    )
                    true
                }
            }

        /** Both datasets observe physical commit/rollback before a replacement lease can read. */
        private suspend fun persist(
            clear: suspend (ChatCacheDao) -> Unit,
            saved: () -> Unit,
            write: suspend (ChatCacheDao) -> Boolean,
        ): Boolean = lock.withLock {
            checkCurrent()
            val db = database()
            val caller = currentCoroutineContext()
            var writing = false
            var committed = false
            withContext(NonCancellable) {
                try {
                    db.useWriterConnection { connection ->
                        connection.immediateTransaction {
                            caller.ensureActive()
                            checkCurrent()
                            writing = write(db.chats())
                            caller.ensureActive()
                            checkCurrent()
                        }
                    }
                    committed = true
                    if (writing) saved()
                } finally {
                    if (writing && committed && !current()) clear(db.chats())
                }
            }
            currentCoroutineContext().ensureActive()
            checkCurrent()
            writing
        }

        override fun close() {
            retired = true
            active.compareAndSet(this, null)
        }
    }
}

private fun firstHistoryRowAfter(rows: List<HistoryEvent>, seqId: Long): Int {
    if (rows.isEmpty() || rows.last().seqId <= seqId) return rows.size
    var lo = 0
    var hi = rows.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (rows[mid].seqId <= seqId) lo = mid + 1 else hi = mid
    }
    return lo
}

private fun chatDatabaseFactory(
    application: Context,
    dispatcher: CoroutineDispatcher,
): (File) -> ChatCacheDatabase = { file ->
    Room.databaseBuilder(application, ChatCacheDatabase::class.java, file.absolutePath)
        // Native statements avoid CursorWindow's per-row limit for canonical metadata.
        .setDriver(BundledSQLiteDriver())
        .setQueryCoroutineContext(dispatcher)
        .addMigrations(chatCacheMigration2To3, chatCacheMigration3To4)
        // Only rebuildable server data belongs here, never drafts or credentials.
        .fallbackToDestructiveMigration(dropAllTables = true)
        .build()
}
