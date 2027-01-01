package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.SignedTransferHttpException
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatEventsEventsItem
import ai.okou.android.api.generated.ChatEventsEventsItemVariant1
import ai.okou.android.api.generated.ChatEventsEventsItemVariant1Kind
import ai.okou.android.api.generated.ChatSnapshot
import ai.okou.android.api.generated.ChatSnapshotVariant1
import ai.okou.android.api.generated.ChatSnapshotVariant2
import ai.okou.android.api.generated.SyncFrontierStreamAction
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Matches Web's signals/chat-database/event-log-policy.ts, independently of disk capacity.
private const val CHAT_THREAD_SNAPSHOT_REBASE_THRESHOLD = 100

/** A refresh publishes only a completely checked tail, with Web's forward-progress rules. */
class ChatListSync(
    private val service: ChatMetadataReader,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    data class Result(
        val checkpoint: ChatCheckpoint,
        val changed: Boolean,
        val shouldRebase: Boolean = false,
        val eventIdsBeforeRebase: Set<String> = emptySet(),
        val replacedSnapshot: Boolean = false,
        val deletedThreadIds: Set<String> = emptySet(),
    )

    suspend fun synchronize(cached: ChatCheckpoint?): Result =
        withContext(dispatcher) {
            val frontier = service.takeChatThreadsFrontier()
            if (frontier?.action == SyncFrontierStreamAction.UPTODATE && cached != null) {
                cached.validate()
                return@withContext Result(cached, changed = false)
            }
            if (frontier?.action == SyncFrontierStreamAction.SNAPSHOT) {
                val url = frontier.url
                if (url != null) {
                    val cursor = ChatCursor(frontier.latestEventId, frontier.throughSeq ?: 0L)
                    cursor.validate()
                    val archive = service.chatArchive(url)
                    val checkpoint =
                        ChatCheckpoint(archive, cursor, emptyList(), cursor).also { it.validate() }
                    if (frontier.hasTail == false) {
                        return@withContext Result(
                            checkpoint,
                            changed = true,
                            replacedSnapshot = true,
                        )
                    }
                    return@withContext tail(
                        checkpoint,
                        fromSnapshot = true,
                        confirmedSeqId = cached?.cursor?.seqId ?: 0,
                    )
                }
                if (frontier.hasTail == false) {
                    val empty =
                        ChatCheckpoint(
                                ChatArchive(emptyList()),
                                ChatCursor(),
                                emptyList(),
                                ChatCursor(),
                            )
                            .also { it.validate() }
                    return@withContext Result(empty, changed = true, replacedSnapshot = true)
                }
            }
            // Like Web, an empty cursor needs a fresh snapshot: the server may have
            // compacted creations since an earlier empty cache was written.
            val useCache = cached != null && cached.cursor.seqId > 0
            tail(
                if (useCache) checkNotNull(cached) else snapshot(),
                fromSnapshot = !useCache,
                confirmedSeqId = cached?.cursor?.seqId ?: 0,
            )
        }

    /** Optional maintenance after publishing the confirmed tail. */
    suspend fun rebase(confirmed: ChatCheckpoint): Result? =
        withContext(dispatcher) {
            val snapshot =
                try {
                    val descriptor = service.chatSnapshot()
                    // Only an advancing snapshot can compact this tail.
                    if (
                        descriptor !is ChatSnapshotVariant1 ||
                            (descriptor.latestSeqId ?: 0) <= confirmed.snapshotCursor.seqId
                    )
                        return@withContext null
                    snapshot(descriptor)
                } catch (error: ApiFailure.Http) {
                    if (error.status >= 500) return@withContext null
                    throw error
                } catch (error: SignedTransferHttpException) {
                    if (error.status >= 500) return@withContext null
                    throw error
                }
            val rebased =
                tail(snapshot, fromSnapshot = true, confirmedSeqId = confirmed.cursor.seqId)
            // A lagging snapshot must not roll back a tail already confirmed in this refresh.
            if (rebased.checkpoint.cursor.seqId < confirmed.cursor.seqId) null
            else
                rebased.copy(
                    eventIdsBeforeRebase =
                        confirmed.events.mapNotNullTo(hashSetOf()) { it.cursor().eventId },
                )
        }

    private suspend fun snapshot(): ChatCheckpoint = snapshot(service.chatSnapshot())

    private suspend fun snapshot(descriptor: ChatSnapshot): ChatCheckpoint {
        val archive: ChatArchive
        val cursor: ChatCursor
        when (descriptor) {
            is ChatSnapshotVariant1 -> {
                cursor = ChatCursor(descriptor.latestEventId, descriptor.latestSeqId ?: 0)
                cursor.validate()
                requireChatWire(descriptor.expiresInSeconds > 0)
                archive = service.chatArchive(descriptor.url)
            }
            is ChatSnapshotVariant2 -> {
                cursor = ChatCursor()
                archive = ChatArchive(emptyList())
            }
        }
        return ChatCheckpoint(archive, cursor, emptyList(), cursor).also { it.validate() }
    }

    private suspend fun tail(
        initial: ChatCheckpoint,
        fromSnapshot: Boolean,
        confirmedSeqId: Long,
    ): Result {
        initial.validate()
        var state = initial
        var cursor = state.cursor
        var events: MutableList<ChatEventsEventsItem>? = null
        val deleted = mutableSetOf<String>()
        var identities: HashSet<String>? = null
        var replacement = fromSnapshot
        var cursorFromSnapshot = fromSnapshot
        var hasMore = true
        while (hasMore) {
            val page =
                try {
                    service.chatEvents(cursor.seqId.takeIf { it > 0 })
                } catch (error: ApiFailure.Http) {
                    if (error.status != 410 || cursorFromSnapshot) throw error
                    state = snapshot()
                    // A snapshot omits hidden chats. Keep explicit deletions from earlier
                    // pages across compaction unless the snapshot contains the chat again.
                    if (deleted.isNotEmpty()) {
                        for (row in state.archive.chatThreads) deleted.remove(row.id)
                    }
                    cursor = state.cursor
                    events = null
                    identities = null
                    replacement = true
                    cursorFromSnapshot = true
                    continue
                }
            // Web ignores already covered rows; hasMore still requires actual forward progress.
            val incoming = page.events.filter { it.cursor().seqId > cursor.seqId }
            requireChatWire(!page.hasMore || incoming.isNotEmpty())
            if (incoming.isNotEmpty()) {
                val collected = events ?: state.events.toMutableList().also { events = it }
                val seen =
                    identities
                        ?: HashSet<String>((collected.size + incoming.size + 1) * 2).apply {
                            state.snapshotCursor.eventId?.let(::add)
                            for (existing in collected) add(checkNotNull(existing.cursor().eventId))
                            identities = this
                        }
                for (event in incoming) {
                    val next = validateChatEvent(event, cursor.seqId, seen)
                    if (next.seqId > confirmedSeqId && event is ChatEventsEventsItemVariant1) {
                        when (event.kind) {
                            ChatEventsEventsItemVariant1Kind.DELETED ->
                                deleted.add(event.chatThreadId)
                            ChatEventsEventsItemVariant1Kind.CREATED ->
                                deleted.remove(event.chatThreadId)
                            else -> Unit
                        }
                    }
                    collected.add(event)
                    cursor = next
                }
                cursorFromSnapshot = false
            }
            hasMore = page.hasMore
        }
        val appended = events
        val changed = replacement || appended != null
        val checkpoint =
            if (appended != null) state.extendValidated(appended.toList(), cursor) else state
        return Result(
            checkpoint,
            changed,
            shouldRebase =
                !replacement && checkpoint.events.size > CHAT_THREAD_SNAPSHOT_REBASE_THRESHOLD,
            replacedSnapshot = replacement,
            deletedThreadIds = deleted,
        )
    }
}
