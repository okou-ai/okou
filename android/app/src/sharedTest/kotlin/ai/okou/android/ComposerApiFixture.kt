package ai.okou.android

import java.io.Closeable
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*

/** Isolated external HTTP content; installed session, transport and native consumers are real. */
class ComposerApiFixture(
    private val simulateHistory: Boolean = true,
    val chats: ChatListApiFixture = ChatListApiFixture(),
) : ComposerApiResponses(chats), Closeable {
    val workspace
        get() = chats.service

    val service
        get() = workspace.composer

    val identity
        get() = chats.identity

    @Volatile var beforeListReturn: (containsCreatedChat: Boolean) -> Unit = {}
    @Volatile
    internal var additionalCreatedChatListEvent:
        (createdChats: List<JsonObject>, since: Long) -> String? =
        { _, _ ->
            null
        }
    @Volatile var beforeHistoryReturn: (String) -> Unit = {}

    init {
        chats.interceptCommandPath("/api/artifact-mention-candidates", "GET") {
            """{"artifacts":[]}""".toJsonResponse()
        }
        chats.events = { request ->
            val since = request.requestUrl?.queryParameter("sinceSeqId")?.toLongOrNull() ?: 0
            val rows = mutableListOf<JsonObject>()
            if (since < 17) rows += parseJsonObject(chatEventWire())
            if (since < 23)
                rows +=
                    parseJsonObject(
                        chatEventWire(
                            id = "77777777-7777-4777-8777-777777777777",
                            seq = 23,
                            thread = CHAT_IN_PROJECT,
                            extra = ",\"projectId\":\"$CHAT_PROJECT\"",
                            title = "Project chat",
                        ),
                    )

            val existingRows = rows.size
            val createdChats = created.toList()
            createdChats.forEachIndexed { index, body ->
                val seq = 30L + index
                if (seq > since)
                    rows +=
                        parseJsonObject(
                            chatEventWire(
                                id = body.str("eventId"),
                                seq = seq,
                                thread = body.str("clientThreadId"),
                                title = "New conversation",
                                extra = body["projectId"]?.let { ",\"projectId\":$it" }.orEmpty(),
                            ),
                        )
            }
            val containsCreatedChat = rows.size > existingRows
            additionalCreatedChatListEvent(createdChats, since)?.let { rows += parseJsonObject(it) }
            beforeListReturn(containsCreatedChat)
            """{"events":${JsonArray(rows)},"hasMore":false}""".toJsonResponse()
        }
        chats.isAdditionalHistoryThread = ::isCreatedThread
        chats.historyRows = ::rowsResponse
        chats.historyCatchUp = ::catchUpResponse
    }

    private fun isCreatedThread(thread: String): Boolean = created.any {
        it.str("clientThreadId") == thread
    }

    private fun catchUpResponse(request: RecordedRequest): MockResponse {
        val events =
            Json.parseToJsonElement(request.body.clone().readUtf8()).jsonArray.associate {
                val tuple = it.jsonArray
                val thread = tuple[0].jsonPrimitive.content
                val since = tuple[1].jsonPrimitive.long
                val rows =
                    when {
                        chats.hasHistoryEvents(thread) -> chats.historyEventsAfter(thread, since)
                        simulateHistory || isCreatedThread(thread) ->
                            JsonArray(history(thread, since))
                        else -> chats.historyEventsAfter(thread, since)
                    }
                thread to rows
            }
        return """{"events":${JsonObject(events)},"notFoundThreads":[]}""".toJsonResponse()
    }

    private fun history(thread: String, since: Long): List<JsonObject> =
        inputOrder
            .mapNotNull(inputs::get)
            .filter { it["threadId"]?.jsonPrimitive?.content == thread }
            .mapIndexed { index, body ->
                parseJsonObject(
                    historyEventWire(
                        id = body.str("clientEventId"),
                        seq = 40L + index,
                        thread = thread,
                        type = "input.prompt",
                        payload = "{\"userMessage\":${body.getValue("userMessage")}}",
                        run = null,
                    ),
                )
            }
            .filter { it.str("seqId").toLong() > since }

    private fun rowsResponse(request: RecordedRequest): MockResponse {
        val thread = checkNotNull(request.requestUrl).pathSegments[2]
        return when {
            chats.hasHistoryEvents(thread) -> {
                beforeHistoryReturn(thread)
                chats.historyRowsResponse(request)
            }
            simulateHistory || isCreatedThread(thread) -> rows(request)
            else -> chats.historyRowsResponse(request)
        }
    }

    private fun rows(request: RecordedRequest): MockResponse {
        val url = checkNotNull(request.requestUrl)
        val thread = url.pathSegments[2]
        val since = checkNotNull(url.queryParameter("sinceSeqId")).toLong()
        val rows = history(thread, since)
        beforeHistoryReturn(thread)
        val cursor =
            rows.lastOrNull()?.let {
                "{\"lastEventId\":${it.getValue("id")},\"lastSeqId\":${it.getValue("seqId")}}"
            }
                ?: "{\"lastEventId\":${url.queryParameter("sinceEventId")?.let { "\"$it\"" } ?: "null"},\"lastSeqId\":$since}"
        return """{"rows":${JsonArray(rows)},"cursor":$cursor,"hasMore":false}""".toJsonResponse()
    }

    override fun close() = chats.close()
}
