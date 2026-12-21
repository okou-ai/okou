package ai.okou.android

const val HISTORY_LAST_EVENT = "88888888-8888-4888-8888-888888888888"
const val HISTORY_RUN = "99999999-9999-4999-8999-999999999999"

fun historyEventWire(
    id: String = HISTORY_LAST_EVENT,
    seq: Long = 37,
    thread: String = CHAT_PERSONAL,
    type: String = "output.message",
    payload: String = "{\"content\":\"**Native history** reply\"}",
    run: String? = HISTORY_RUN,
    revoke: String? = null,
    createdAt: String = CHAT_DATE,
): String =
    """{"id":"$id","chatThreadId":"$thread","runId":${run?.let { "\"$it\"" } ?: "null"},"revokesEventId":${revoke?.let { "\"$it\"" } ?: "null"},"contextType":"web","contextId":null,"runEventSequenceNumber":null,"runEventId":null,"seqId":$seq,"createdAt":"$createdAt","eventType":"$type","payload":$payload}"""
