package ai.okou.android

import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.chat.ChatCheckpoint
import ai.okou.android.chat.ChatCursor
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.cursor
import ai.okou.android.chat.replayChats
import kotlinx.serialization.json.Json

const val CHAT_PROJECT = "44444444-4444-4444-8444-444444444444"
const val CHAT_PERSONAL = "11111111-1111-4111-8111-111111111111"
const val CHAT_IN_PROJECT = "55555555-5555-4555-8555-555555555555"
const val CHAT_EVENT = "66666666-6666-4666-8666-666666666666"
const val CHAT_DATE = "2026-11-13T00:00:00.000Z"

fun chatEventWire(
    id: String = CHAT_EVENT,
    seq: Long = 17,
    thread: String = CHAT_PERSONAL,
    kind: String = "created",
    extra: String = "",
    title: String = "Personal chat",
): String {
    return """{"id":"$id","seqId":$seq,"kind":"$kind","chatThreadId":"$thread","title":"$title","selectedModel":null,"serviceTier":null,"computerUseHostId":null,"createdAt":"$CHAT_DATE"$extra}"""
}

object ChatReplayFixture {
    private val json = Json { ignoreUnknownKeys = true }

    fun uuid(i: Int) = "00000000-0000-4000-8000-${i.toString().padStart(12, '0')}"

    fun pad2(v: Int) = v.toString().padStart(2, '0')

    fun eventsJson(vararg wires: String) =
        """{"events":[${wires.joinToString(",")}],"hasMore":false}"""

    fun decodeEvents(vararg wires: String) =
        json.decodeFromString<ChatEvents>(eventsJson(*wires)).events

    fun event(
        seq: Int,
        kind: String,
        thread: String = CHAT_PERSONAL,
        title: String = "Personal chat",
        extra: String = "",
        at: String? = null,
    ): String {
        val raw = chatEventWire(uuid(seq), seq.toLong(), thread, kind, extra, title)
        return if (at != null) raw.replace(CHAT_DATE, at) else raw
    }

    fun chatRow(
        id: String,
        title: String,
        ts: String = CHAT_DATE,
        projectId: String? = null,
        pinnedAt: String? = null,
        pinOrder: String? = null,
        archived: Boolean = false,
        muted: Boolean = false,
    ) =
        ConfirmedChat(
            id = id,
            projectId = projectId,
            title = title,
            createdAt = ts,
            updatedAt = ts,
            sortAt = ts,
            pinnedAt = pinnedAt,
            pinOrder = pinOrder,
            archived = archived,
            renamedAt = null,
            hidden = false,
            muted = muted,
        )

    fun replay(vararg events: String): List<ConfirmedChat> {
        val rows = decodeEvents(*events)
        return replayChats(
            ChatCheckpoint(ChatArchive(emptyList()), ChatCursor(), rows, rows.last().cursor()),
        )
    }
}
