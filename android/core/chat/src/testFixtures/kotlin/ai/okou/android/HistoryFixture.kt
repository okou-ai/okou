package ai.okou.android

import ai.okou.android.chat.HistoryCheckpoint
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryEvent
import kotlinx.serialization.json.*

const val HISTORY_LAST_EVENT = "88888888-8888-4888-8888-888888888888"
const val HISTORY_RUN = "99999999-9999-4999-8999-999999999999"

private const val DEFAULT_REPLY = "{\"content\":\"**Native history** reply\"}"

fun testHistoryCheckpoint(
    rows: List<HistoryEvent> = listOf(testHistoryEvent()),
    replaced: Boolean = false,
): HistoryCheckpoint {
    val last = rows.last()
    return HistoryCheckpoint(last.threadId, rows, HistoryCursor(last.id, last.seqId), replaced)
}

fun testHistory(range: IntRange, thread: String = CHAT_PERSONAL): HistoryCheckpoint =
    testHistoryCheckpoint(range.map { testHistoryEvent("$thread-$it", it.toLong(), thread) })

fun testHistoryEvent(
    id: String = HISTORY_LAST_EVENT,
    seq: Long = 37,
    thread: String = CHAT_PERSONAL,
    type: String = "output.message",
    payload: String = DEFAULT_REPLY,
    run: String? = HISTORY_RUN,
    revoke: String? = null,
    createdAt: String = CHAT_DATE,
): HistoryEvent =
    HistoryEvent.decode(historyEventWire(id, seq, thread, type, payload, run, revoke, createdAt))

fun historyEventWire(
    id: String = HISTORY_LAST_EVENT,
    seq: Long = 37,
    thread: String = CHAT_PERSONAL,
    type: String = "output.message",
    payload: String = DEFAULT_REPLY,
    run: String? = HISTORY_RUN,
    revoke: String? = null,
    createdAt: String = CHAT_DATE,
): String =
    """{"id":"$id","chatThreadId":"$thread","runId":${run?.let { "\"$it\"" } ?: "null"},"revokesEventId":${revoke?.let { "\"$it\"" } ?: "null"},"contextType":"web","contextId":null,"runEventSequenceNumber":null,"runEventId":null,"seqId":$seq,"createdAt":"$createdAt","eventType":"$type","payload":$payload}"""

fun failedEventWire(
    reason: String,
    seq: Long = 37,
    id: String = HISTORY_LAST_EVENT,
    run: String = HISTORY_RUN,
): String {
    val row =
        Json.parseToJsonElement(
                historyEventWire(
                    id,
                    seq,
                    type = "run.failed",
                    payload = """{"error":"Provider diagnostic"}""",
                    run = run,
                ),
            )
            .jsonObject
    return JsonObject(row + ("failureReason" to JsonPrimitive(reason))).toString()
}

fun completedEventWire(
    id: String = HISTORY_LAST_EVENT,
    seq: Long = 37,
    thread: String = CHAT_PERSONAL,
    run: String? = HISTORY_RUN,
    createdAt: String = CHAT_DATE,
) = historyEventWire(id, seq, thread, "run.completed", "null", run = run, createdAt = createdAt)

fun promptPayloadWire(id: String, seq: Long, payload: String, run: String? = HISTORY_RUN) =
    historyEventWire(id, seq, type = "input.prompt", payload = payload, run = run)

fun promptPartsPayload(parts: String) = """{"userMessage":{"version":1,"parts":[$parts]}}"""

fun promptEventWire(
    id: String,
    seq: Long,
    text: String,
    thread: String = CHAT_PERSONAL,
    run: String? = HISTORY_RUN,
    revoke: String? = null,
    createdAt: String = CHAT_DATE,
) =
    historyEventWire(
        id,
        seq,
        thread,
        "input.prompt",
        payload =
            """{"userMessage":{"version":1,"parts":[{"type":"text","text":${JsonPrimitive(text)}}]}}""",
        run = run,
        revoke = revoke,
        createdAt = createdAt,
    )

fun replyEventWire(
    id: String = HISTORY_LAST_EVENT,
    seq: Long = 37,
    text: String,
    thread: String = CHAT_PERSONAL,
    run: String? = HISTORY_RUN,
    createdAt: String = CHAT_DATE,
) =
    historyEventWire(
        id,
        seq,
        thread,
        payload = """{"content":${JsonPrimitive(text)}}""",
        run = run,
        createdAt = createdAt,
    )
