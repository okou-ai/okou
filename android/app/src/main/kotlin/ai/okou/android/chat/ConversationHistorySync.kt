package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

internal data class HistorySyncResult(
    val checkpoint: HistoryCheckpoint,
    val appendedInSinglePage: Boolean,
)

class ConversationHistorySync(
    private val service: ConversationHistoryService,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    suspend fun synchronize(
        threadId: String,
        cached: HistoryCheckpoint?,
        onThreadRequest: (startsSnapshot: Boolean) -> Unit = {},
    ): HistoryCheckpoint = read(threadId, cached, onThreadRequest).checkpoint

    internal suspend fun read(
        threadId: String,
        cached: HistoryCheckpoint?,
        onThreadRequest: (startsSnapshot: Boolean) -> Unit = {},
    ): HistorySyncResult =
        withContext(dispatcher) {
            var state =
                cached?.also {
                    it.validate()
                    requireChatWire(it.threadId == threadId)
                } ?: snapshot(threadId, onThreadRequest)
            var fromSnapshot = cached == null
            var paginated = false
            var confirmColdTail = fromSnapshot
            var rebuilt = false
            var cursor = state.cursor
            var ids: HashSet<String>? = null
            var rows: MutableList<HistoryEvent>? = null
            var more = true
            while (more) {
                val page =
                    try {
                        onThreadRequest(false)
                        service.historyRows(threadId, cursor)
                    } catch (error: ApiFailure.Http) {
                        if (error.status != 410) throw error
                        // Match Web's rejection of immediately stale snapshots, with a bounded
                        // rebuild.
                        requireChatWire(!fromSnapshot && !rebuilt)
                        state = snapshot(threadId, onThreadRequest)
                        cursor = state.cursor
                        rows = null
                        ids = null
                        fromSnapshot = true
                        confirmColdTail = true
                        rebuilt = true
                        continue
                    }
                if (page.rows.isNotEmpty()) {
                    val collected = rows ?: state.rows.toMutableList().also { rows = it }
                    val seen =
                        ids
                            ?: HashSet<String>((collected.size + page.rows.size) * 2).apply {
                                for (existing in collected) add(existing.id)
                                ids = this
                            }
                    for (row in page.rows) {
                        requireChatWire(
                            row.threadId == threadId &&
                                row.seqId > cursor.seqId &&
                                seen.add(row.id),
                        )
                        collected.add(row)
                        cursor = HistoryCursor(row.id, row.seqId)
                    }
                }
                page.cursor.validate()
                requireChatWire(page.cursor == cursor && (!page.hasMore || page.rows.isNotEmpty()))
                paginated = paginated || page.hasMore
                // Web keeps cursorFromServer until this catch-up finishes.
                more = page.hasMore || confirmColdTail
                confirmColdTail = false
            }
            // A validated tail with no new rows keeps the original checkpoint and its projection.
            val appended = rows
            HistorySyncResult(
                if (appended == null) state else state.extendValidated(appended.toList(), cursor),
                appended != null && !fromSnapshot && !paginated,
            )
        }

    private suspend fun snapshot(
        threadId: String,
        onThreadRequest: (startsSnapshot: Boolean) -> Unit,
    ): HistoryCheckpoint {
        onThreadRequest(true)
        val descriptor =
            try {
                service.historySnapshot(threadId)
            } catch (error: ApiFailure.Http) {
                if (error.status != 404 || error.code != "CHAT_EVENT_SNAPSHOT_NOT_FOUND")
                    throw error
                return HistoryCheckpoint(threadId, emptyList(), HistoryCursor(), replaced = true)
                    .also { it.validate() }
            }
        val wire = historyJson.encodeToJsonElement(descriptor).jsonObject
        val cursor =
            HistoryCursor(
                wire.getValue("lastEventId").jsonPrimitive.contentOrNull,
                wire.getValue("lastSeqId").jsonPrimitive.long,
            )
        val rows = service.historyArchive(wire.getValue("url").jsonPrimitive.content)
        return HistoryCheckpoint(threadId, rows, cursor, replaced = true).also { it.validate() }
    }
}
