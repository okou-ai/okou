package ai.okou.android

import ai.okou.android.api.generated.*
import ai.okou.android.chat.*
import kotlinx.serialization.json.Json

const val CHAT_PROJECT = "44444444-4444-4444-8444-444444444444"
const val CHAT_PERSONAL = "11111111-1111-4111-8111-111111111111"
const val CHAT_IN_PROJECT = "55555555-5555-4555-8555-555555555555"
const val CHAT_EVENT = "66666666-6666-4666-8666-666666666666"
const val CHAT_DATE = "2026-11-13T00:00:00.000Z"

fun testConfirmedChat(
    id: String = CHAT_PERSONAL,
    title: String? = "Chat",
    projectId: String? = null,
    sortAt: String = CHAT_DATE,
    createdAt: String = sortAt,
    pinnedAt: String? = null,
    pinOrder: String? = null,
    archived: Boolean = false,
    hidden: Boolean? = null,
    muted: Boolean? = false,
    selectedModel: String? = null,
    serviceTier: ChatArchiveChatThreadsItemServiceTier? = null,
): ConfirmedChat =
    ConfirmedChat(
        id = id,
        projectId = projectId,
        title = title,
        sortAt = sortAt,
        createdAt = createdAt,
        updatedAt = sortAt,
        pinnedAt = pinnedAt,
        pinOrder = pinOrder,
        archived = archived,
        hidden = hidden,
        muted = muted,
        renamedAt = null,
        selectedModel = selectedModel,
        serviceTier = serviceTier,
    )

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

fun renamedChatWire(id: String, seq: Long, title: String, thread: String = CHAT_PERSONAL) =
    chatEventWire(id, seq, thread, "renamed", title = title)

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

    fun projection(vararg rows: ConfirmedChat) =
        ChatListProjection().apply {
            val checkpoint = snapshot(rows.toList())
            restore(checkpoint, replayChatList(checkpoint))
        }

    fun snapshot(rows: List<ConfirmedChat>, seq: Long = 100): ChatCheckpoint {
        val cursor = ChatCursor(uuid(100_000 + seq.toInt()), seq)
        return ChatCheckpoint(ChatArchive(rows), cursor, emptyList(), cursor)
    }

    fun row(index: Int, pinOrder: String? = null) =
        ConfirmedChat(
            id = uuid(index),
            title = "Thread $index",
            sortAt = time(index),
            createdAt = time(index),
            updatedAt = time(index),
            pinnedAt = time(0).takeIf { pinOrder != null },
            pinOrder = pinOrder,
            archived = false,
            renamedAt = null,
        )

    fun edit(thread: Int, event: Int, action: ChatRowAction, value: String? = null) =
        ChatRowEdit(uuid(thread), uuid(event), action, value)

    fun time(minute: Int) = "2026-11-13T00:${pad2(minute)}:00.000Z"

    fun tail(vararg wires: String): ChatCheckpoint {
        val rows = decodeEvents(*wires)
        return ChatCheckpoint(ChatArchive(emptyList()), ChatCursor(), rows, rows.last().cursor())
    }

    fun deferredProjectTail(): ChatCheckpoint {
        val projectUpdate =
            event(17, "project_updated", extra = ""","projectId":"$CHAT_PROJECT"""", at = time(1))
        val savedHost =
            event(
                18,
                "computer_use_host_updated",
                extra = ""","cloudBrowserEnabled":false""",
                at = time(2),
            )
        return tail(projectUpdate, savedHost)
    }

    fun replay(vararg events: String): List<ConfirmedChat> = replayChats(tail(*events))
}
