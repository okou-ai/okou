package ai.okou.android

import ai.okou.android.chat.plainDraftDocument
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy

/** Isolated external HTTP content; installed session, transport and native consumers are real. */
class ComposerApiFixture(private val simulateHistory: Boolean = true) : Closeable {
    val chats = ChatListApiFixture()
    val service
        get() = chats.service

    val identity
        get() = chats.identity

    val requests = CopyOnWriteArrayList<RecordedRequest>()
    val inputs = ConcurrentHashMap<String, JsonObject>()
    private val inputOrder = CopyOnWriteArrayList<String>()
    val created = CopyOnWriteArrayList<JsonObject>()
    @Volatile var rejectCreate = false
    @Volatile var disconnectSend = false
    @Volatile var rejectSend = false
    @Volatile var beforeCreateReturn: () -> Unit = {}
    @Volatile var beforeSendReturn: () -> Unit = {}
    @Volatile var beforeListReturn: (containsCreatedChat: Boolean) -> Unit = {}
    @Volatile
    internal var additionalCreatedChatListEvent:
        (createdChats: List<JsonObject>, since: Long) -> String? =
        { _, _ ->
            null
        }
    @Volatile var beforeHistoryReturn: (String) -> Unit = {}
    @Volatile var beforeContextReturn: () -> Unit = {}
    @Volatile var beforeInputStatusReturn: () -> Unit = {}
    @Volatile var inputDisposition = "queued"
    val drafts = ConcurrentHashMap<String, JsonObject>()
    @Volatile var beforeDraftRead: (String) -> Unit = {}
    @Volatile var beforeDraftWrite: (String) -> Unit = {}
    @Volatile var draftReadStatus = 200

    init {
        chats.commandResponse = response@{ request ->
            val path = request.requestUrl?.encodedPath.orEmpty()
            when {
                request.method == "GET" &&
                    (path == "/api/chat-drafts/composer" || path.endsWith("/draft")) -> {
                    requests += request
                    val body = drafts[path] ?: plainDraftDocument("")
                    beforeDraftRead(path)
                    json(body.toString()).setResponseCode(draftReadStatus)
                }
                request.method == "PATCH" &&
                    (path == "/api/chat-drafts/composer" ||
                        path.startsWith("/api/chat-threads/") &&
                            !path.removePrefix("/api/chat-threads/").contains('/')) -> {
                    requests += request
                    val body = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                    beforeDraftWrite(path)
                    drafts[
                        if ((path == "/api/chat-drafts/composer" || path.endsWith("/draft"))) path
                        else "$path/draft"] = body
                    MockResponse().setResponseCode(204)
                }
                path == "/api/onboarding/status" -> {
                    requests += request
                    beforeContextReturn()
                    json(
                        """{"needsOnboarding":false,"onboardingComplete":true,"isAdmin":false,"hasOrg":true}""",
                    )
                }
                path == "/api/chat-threads" && request.method == "POST" && rejectCreate -> {
                    requests += request
                    beforeCreateReturn()
                    json("""{"error":{"code":"FORBIDDEN","message":"Chat creation rejected"}}""")
                        .setResponseCode(403)
                }
                path == "/api/chat-threads" && request.method == "POST" -> {
                    requests += request
                    val body = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                    val id = body.getValue("clientThreadId").jsonPrimitive.content
                    if (created.none { it.getValue("clientThreadId").jsonPrimitive.content == id })
                        created += body
                    beforeCreateReturn()
                    json(
                            buildJsonObject {
                                put("id", JsonPrimitive(id))
                                put("projectId", body["projectId"] ?: JsonNull)
                                put("title", JsonNull)
                                put("createdAt", JsonPrimitive(CHAT_DATE))
                                put("selectedModel", JsonNull)
                                put("serviceTier", JsonNull)
                            }
                                .toString(),
                        )
                        .setResponseCode(201)
                }
                path == "/api/chat/events" && request.method == "POST" && rejectSend -> {
                    requests += request
                    beforeSendReturn()
                    json("""{"error":{"code":"BAD_REQUEST","message":"Input rejected"}}""")
                        .setResponseCode(400)
                }
                path == "/api/chat/events" && request.method == "POST" -> {
                    requests += request
                    val wire = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                    val destination = wire["destination"]?.jsonObject
                    val newThreadId = wire["clientThreadId"].takeIf { destination != null }
                    if (newThreadId != null) {
                        beforeCreateReturn()
                        if (rejectCreate)
                            return@response json(
                                    """{"error":{"code":"FORBIDDEN","message":"Input rejected"}}""",
                                )
                                .setResponseCode(403)
                        if (created.none { it["clientThreadId"] == newThreadId }) {
                            created +=
                                JsonObject(
                                    buildMap {
                                        putAll(wire)
                                        put("projectId", destination?.get("projectId") ?: JsonNull)
                                        put("eventId", wire.getValue("chatThreadEventId"))
                                        val options = wire["runOptions"]?.jsonObject
                                        options?.get("reasoningEffort")?.let {
                                            put("reasoningEffort", it)
                                        }
                                        if (
                                            options
                                                ?.get("codexServiceTier")
                                                ?.jsonPrimitive
                                                ?.content == "fast"
                                        )
                                            put("serviceTier", JsonPrimitive("priority"))
                                    },
                                )
                        }
                    }
                    val body =
                        if (newThreadId == null) wire
                        else JsonObject(wire + ("threadId" to newThreadId))
                    val event = body.getValue("clientEventId").jsonPrimitive.content
                    val prior = inputs.putIfAbsent(event, body)
                    if (prior == null) inputOrder += event
                    if (prior != null && prior != body)
                        json("""{"error":{"code":"CONFLICT","message":"Input identity changed"}}""")
                            .setResponseCode(409)
                    else {
                        beforeSendReturn()
                        json(
                                """{"threadId":${body.getValue("threadId")},"createdAt":"$CHAT_DATE"}""",
                            )
                            .setResponseCode(201)
                            .also {
                                if (disconnectSend)
                                    it.setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                            }
                    }
                }
                path.contains("/inputs/") && path.endsWith("/status") -> {
                    requests += request
                    beforeInputStatusReturn()
                    val parts = checkNotNull(request.requestUrl).pathSegments
                    val input = inputs[parts[4]]
                    val status =
                        if (input?.get("threadId")?.jsonPrimitive?.content == parts[2])
                            inputDisposition
                        else "unavailable"
                    val coordinate =
                        if (status == "unavailable") "null"
                        else
                            "{\"eventId\":\"${parts[4]}\",\"seqId\":40,\"createdAt\":\"$CHAT_DATE\"}"
                    val replaced = status !in setOf("queued", "unavailable")
                    val replacement =
                        if (replaced)
                            "{\"eventId\":\"$HISTORY_LAST_EVENT\",\"seqId\":41,\"createdAt\":\"$CHAT_DATE\"}"
                        else "null"
                    val consumed = status in setOf("consumed", "completed", "failed", "cancelled")
                    val terminal =
                        if (status in setOf("completed", "failed", "cancelled"))
                            "{\"eventId\":\"$CHAT_EVENT\",\"seqId\":42,\"createdAt\":\"$CHAT_DATE\"}"
                        else "null"
                    json(
                        """{"threadId":"${parts[2]}","eventId":"${parts[4]}","input":$coordinate,"replacement":$replacement,"status":"$status","runId":${if (consumed) "\"$HISTORY_RUN\"" else "null"},"terminal":$terminal}""",
                    )
                }
                else ->
                    createdThreadId(path)?.let { threadId ->
                        when (path.removePrefix("/api/chat-threads/$threadId")) {
                            "/event-snapshot" ->
                                json(
                                        """{"error":{"code":"CHAT_EVENT_SNAPSHOT_NOT_FOUND","message":"Not archived"}}""",
                                    )
                                    .setResponseCode(404)
                            "/event-rows" -> rows(request)
                            "/activity-summary" -> chats.runActivity(request)
                            "/followup" -> chats.followup(request)
                            "/relations/children",
                            "/relations/communications" -> json("""{"items":[]}""")
                            "/usage" -> json("""{"runs":[]}""")
                            "/mark-read" -> json("""{"lastReadAt":"$CHAT_DATE"}""")
                            else -> json("""{"lastReadAt":null}""")
                        }
                    }
            }
        }
        chats.events = { request ->
            val since = request.requestUrl?.queryParameter("sinceSeqId")?.toLongOrNull() ?: 0
            val rows = mutableListOf<JsonObject>()
            if (since < 17) rows += Json.parseToJsonElement(chatEventWire()).jsonObject
            if (since < 23)
                rows +=
                    Json.parseToJsonElement(
                            chatEventWire(
                                id = "77777777-7777-4777-8777-777777777777",
                                seq = 23,
                                thread = CHAT_IN_PROJECT,
                                extra = ",\"projectId\":\"$CHAT_PROJECT\"",
                                title = "Project chat",
                            ),
                        )
                        .jsonObject
            val existingRows = rows.size
            val createdChats = created.toList()
            createdChats.forEachIndexed { index, body ->
                val seq = 30L + index
                if (seq > since)
                    rows +=
                        Json.parseToJsonElement(
                                chatEventWire(
                                    id = body.getValue("eventId").jsonPrimitive.content,
                                    seq = seq,
                                    thread = body.getValue("clientThreadId").jsonPrimitive.content,
                                    title = "New conversation",
                                    extra =
                                        body["projectId"]?.let { ",\"projectId\":$it" }.orEmpty(),
                                ),
                            )
                            .jsonObject
            }
            val containsCreatedChat = rows.size > existingRows
            additionalCreatedChatListEvent(createdChats, since)?.let {
                rows += Json.parseToJsonElement(it).jsonObject
            }
            beforeListReturn(containsCreatedChat)
            json("""{"events":${JsonArray(rows)},"hasMore":false}""")
        }
        if (simulateHistory) chats.historyRows = ::rows
        chats.historyCatchUp = ::catchUpResponse
    }

    private fun createdThreadId(path: String): String? =
        created
            .asSequence()
            .map { it.getValue("clientThreadId").jsonPrimitive.content }
            .firstOrNull { id ->
                path == "/api/chat-threads/$id" || path.startsWith("/api/chat-threads/$id/")
            }

    private fun isCreatedThread(thread: String): Boolean = created.any {
        it.getValue("clientThreadId").jsonPrimitive.content == thread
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
        return json("""{"events":${JsonObject(events)},"notFoundThreads":[]}""")
    }

    private fun history(thread: String, since: Long): List<JsonObject> =
        inputOrder
            .mapNotNull(inputs::get)
            .filter { it["threadId"]?.jsonPrimitive?.content == thread }
            .mapIndexed { index, body ->
                Json.parseToJsonElement(
                        historyEventWire(
                            id = body.getValue("clientEventId").jsonPrimitive.content,
                            seq = 40L + index,
                            thread = thread,
                            type = "input.prompt",
                            payload = "{\"userMessage\":${body.getValue("userMessage")}}",
                            run = null,
                        ),
                    )
                    .jsonObject
            }
            .filter { it.getValue("seqId").jsonPrimitive.content.toLong() > since }

    private fun rows(request: RecordedRequest): MockResponse {
        val url = checkNotNull(request.requestUrl)
        val thread = url.pathSegments[2]
        if (chats.hasHistoryEvents(thread)) {
            beforeHistoryReturn(thread)
            return chats.historyRowsResponse(request)
        }
        val since = checkNotNull(url.queryParameter("sinceSeqId")).toLong()
        val rows = history(thread, since)
        beforeHistoryReturn(thread)
        val cursor =
            rows.lastOrNull()?.let {
                "{\"lastEventId\":${it.getValue("id")},\"lastSeqId\":${it.getValue("seqId")}}"
            }
                ?: "{\"lastEventId\":${url.queryParameter("sinceEventId")?.let { "\"$it\"" } ?: "null"},\"lastSeqId\":$since}"
        return json("""{"rows":${JsonArray(rows)},"cursor":$cursor,"hasMore":false}""")
    }

    private fun json(body: String) =
        MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    override fun close() = chats.close()
}
