package ai.okou.android

import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.auth.*
import ai.okou.android.chat.plainDraftDocument
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.Assert.assertEquals

internal fun parseJsonObject(raw: String) = Json.parseToJsonElement(raw).jsonObject

internal fun FixtureHttpsServer.openSession(
    authorizationScope: String = "",
): Pair<WorkspaceIdentity, CanonicalWorkspaceSession> =
    try {
        server.start()
        val apiOrigin = server.url("/").toString()
        val identity =
            WorkspaceIdentity(apiOrigin, "user-a", "session-a", "org-a", authorizationScope)
        val service =
            CanonicalWorkspaceSession(
                identity,
                WorkspaceTokenProvider { "fixture-token" },
                ::testImageContext,
                appVersion = TEST_APP_VERSION,
            )
        identity to service
    } catch (error: Throwable) {
        try {
            close()
        } catch (cleanup: Throwable) {
            error.addSuppressed(cleanup)
        }
        throw error
    }

internal fun ChatListApiFixture.rowEventTail(
    beforeReadback: (Long) -> Unit = {},
): MutableList<Pair<Long, String>> {
    val initialEvents = events
    val tail = CopyOnWriteArrayList<Pair<Long, String>>()
    events = { request ->
        val since = request.requestUrl?.queryParameter("sinceSeqId")?.toLong()
        if (since == null) initialEvents(request)
        else {
            if (tail.isNotEmpty()) beforeReadback(since)
            val observed = tail.filter { it.first > since }.joinToString(",") { it.second }
            """{"events":[$observed],"hasMore":false}""".toJsonResponse()
        }
    }
    return tail
}

internal fun RecordedRequest.rowEvent(
    seq: Long,
    thread: String,
    kind: String,
    extra: String = "",
): String {
    val id = checkNotNull(requestUrl?.queryParameter("eventId"))
    assertEquals(id, UUID.fromString(id).toString())
    assertEquals("Bearer fixture-token", getHeader("Authorization"))
    assertEquals(0L, bodySize)
    return chatEventWire(id = id, seq = seq, thread = thread, kind = kind, extra = extra)
}

/** Only the external HTTP boundary is substituted; native owners/codec/cache/transport are real. */
class ChatListApiFixture : MockApiCommands(), Closeable {
    private val transport = FixtureHttpsServer()
    val server = transport.server
    @Volatile var beforeResponse: () -> Unit = {}

    @Volatile var beforeHistoryResponse: (RecordedRequest) -> Unit = {}
    @Volatile var historyThreadIds = setOf(CHAT_PERSONAL, CHAT_IN_PROJECT)
    @Volatile internal var isAdditionalHistoryThread: (String) -> Boolean = { false }
    @Volatile
    var searchMessages: (RecordedRequest) -> MockResponse = {
        """{"results":[]}""".toJsonResponse()
    }
    @Volatile var searchWorkflows: () -> MockResponse = { "[]".toJsonResponse() }

    @Volatile var historyReply = "**Native history** reply"

    private val historyByThread = ConcurrentHashMap<String, List<JsonObject>>()

    internal fun setChatHistory(vararg events: String, thread: String = CHAT_PERSONAL) =
        setHistoryEvents(thread, events.asList())

    internal fun setHistoryEvents(thread: String, rows: List<String>) {
        historyByThread[thread] = rows.map { parseJsonObject(it) }
    }

    internal fun hasHistoryEvents(thread: String): Boolean = historyByThread.containsKey(thread)

    internal fun historyEventsAfter(thread: String, sequence: Long): JsonArray =
        historyAfter(historyEvents(thread), sequence)

    private fun isHistoryThread(thread: String): Boolean =
        thread in historyThreadIds || isAdditionalHistoryThread(thread)

    private fun historyEvents(thread: String): List<JsonObject> =
        historyByThread[thread]
            ?: listOf(
                    promptEventWire("input", 17, "Hello history", thread = thread),
                    replyEventWire("output", 23, historyReply, thread = thread),
                    historyEventWire(HISTORY_LAST_EVENT, 37, thread, "run.completed", "null"),
                )
                .map { parseJsonObject(it) }

    private fun historyAfter(rows: List<JsonObject>, sequence: Long) =
        JsonArray(rows.filter { it.getValue("seqId").jsonPrimitive.long > sequence })

    @Volatile
    var historyCatchUp: (RecordedRequest) -> MockResponse = { request ->
        val events =
            Json.parseToJsonElement(request.body.clone().readUtf8()).jsonArray.associate { tuple ->
                val items = tuple.jsonArray
                val id = items[0].jsonPrimitive.content
                id to historyEventsAfter(id, items[1].jsonPrimitive.long)
            }
        val body =
            mapOf("events" to JsonObject(events), "notFoundThreads" to JsonArray(emptyList()))
        JsonObject(body).toString().toJsonResponse()
    }
    val readRequests = java.util.concurrent.atomic.AtomicInteger()
    @Volatile
    var historyMarkRead: () -> MockResponse = { """{"lastReadAt":"$CHAT_DATE"}""".toJsonResponse() }
    @Volatile var historyDetail: () -> MockResponse = { """{"lastReadAt":null}""".toJsonResponse() }
    @Volatile
    var followup: (RecordedRequest) -> MockResponse = { request ->
        val body = request.jsonBody()
        """{"userEventId":${body.getValue("userEventId")},"followup":null,"status":"unavailable"}"""
            .toJsonResponse()
    }
    @Volatile
    var historySnapshot: () -> MockResponse = {
        errorResponse("CHAT_EVENT_SNAPSHOT_NOT_FOUND", "Not archived", 404)
    }
    @Volatile var historyArchive: () -> MockResponse = { MockResponse().setBody("") }

    internal fun historyRowsResponse(request: RecordedRequest): MockResponse {
        val url = checkNotNull(request.requestUrl)
        val history = historyEvents(url.pathSegments[2])
        val rows = historyAfter(history, url.queryParameter("sinceSeqId")?.toLong() ?: 0)
        val last = history.lastOrNull()
        val lastEventId = last?.getValue("id") ?: JsonNull
        val lastSequence = last?.getValue("seqId") ?: JsonPrimitive(0)
        return """{"rows":$rows,"cursor":{"lastEventId":$lastEventId,"lastSeqId":$lastSequence},"hasMore":false}"""
            .toJsonResponse()
    }

    @Volatile var historyRows: (RecordedRequest) -> MockResponse = ::historyRowsResponse
    @Volatile
    var snapshot: () -> MockResponse = {
        """{"chatThreads":[],"latestEventId":null,"latestSeqId":null}""".toJsonResponse()
    }
    @Volatile
    var events: (RecordedRequest) -> MockResponse = { request ->
        if (request.requestUrl?.queryParameter("sinceSeqId") != null)
            """{"events":[],"hasMore":false}""".toJsonResponse()
        else
            """{"events":[${chatEventWire()},${chatEventWire(id = "77777777-7777-4777-8777-777777777777", seq = 23, thread = CHAT_IN_PROJECT, extra = ",\"projectId\":\"$CHAT_PROJECT\"", title = "Project chat")}],"hasMore":false}"""
                .toJsonResponse()
    }
    @Volatile
    var indicators: () -> MockResponse = {
        """{"threads":{"$CHAT_PERSONAL":"active","$CHAT_IN_PROJECT":"unread"},"unreadAt":{"$CHAT_IN_PROJECT":"$CHAT_DATE"}}"""
            .toJsonResponse()
    }
    @Volatile
    var projects: () -> MockResponse = {
        """{"projects":[{"id":"$CHAT_PROJECT","name":"Research","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}],"latestEventId":null,"latestSeqId":0}"""
            .toJsonResponse()
    }
    @Volatile var archive: () -> MockResponse = { """{"chatThreads":[]}""".toJsonResponse() }
    @Volatile
    var projectEvents: (RecordedRequest) -> MockResponse = {
        """{"events":[],"hasMore":false}""".toJsonResponse()
    }
    val identity: WorkspaceIdentity
    val service: CanonicalWorkspaceSession

    private val composerDrafts = ConcurrentHashMap<String, JsonObject>()

    fun setThreadDraft(threadId: String, text: String) {
        composerDrafts["chat-threads:$threadId"] = plainDraftDocument(text)
    }

    init {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    beforeResponse()
                    commandResponse(request)?.let {
                        return it
                    }
                    val segments = request.requestUrl?.pathSegments.orEmpty()
                    if (
                        segments.size in 3..4 &&
                            segments[0] == "api" &&
                            (segments[1] == "chat-threads" ||
                                segments == listOf("api", "chat-drafts", "composer"))
                    ) {
                        val draftPath =
                            segments[1] == "chat-drafts" ||
                                segments.size == 4 && segments[3] == "draft"
                        val key = "${segments[1]}:${segments[2]}"
                        if (request.method == "GET" && draftPath)
                            return ((composerDrafts[key] ?: plainDraftDocument("")).toString())
                                .toJsonResponse()
                        if (
                            request.method == "PATCH" &&
                                (segments[1] == "chat-drafts" ||
                                    segments[1] == "chat-threads" && segments.size == 3)
                        ) {
                            composerDrafts[key] = request.jsonBody()
                            return MockResponse().setResponseCode(204)
                        }
                    }
                    if (
                        segments.size >= 3 &&
                            segments[0] == "api" &&
                            segments[1] == "chat-threads" &&
                            isHistoryThread(segments[2])
                    ) {
                        beforeHistoryResponse(request)
                        return when (segments.getOrNull(3)) {
                            "event-snapshot" -> historySnapshot()
                            "event-rows" -> historyRows(request)
                            "activity-summary" -> {
                                val body = request.jsonBody()
                                """{"runId":${body.getValue("runId")},"status":"unavailable","messages":[]}"""
                                    .toJsonResponse()
                            }
                            "followup" -> followup(request)
                            "usage" -> """{"runs":[]}""".toJsonResponse()
                            "relations" ->
                                if (segments.getOrNull(4) in setOf("children", "communications")) {
                                    """{"items":[]}""".toJsonResponse()
                                } else MockResponse().setResponseCode(404)
                            "mark-read" -> {
                                readRequests.incrementAndGet()
                                historyMarkRead()
                            }
                            null -> historyDetail()
                            else -> MockResponse().setResponseCode(404)
                        }
                    }
                    return when (request.requestUrl?.encodedPath) {
                        "/api/sync/frontier" -> syncFrontier(request)
                        "/api/chat/search" -> searchMessages(request)
                        "/api/workflows" -> searchWorkflows()
                        "/api/artifacts/sync" ->
                            """{"userId":"user-a","orgId":"org-a","reset":true,"throughSeq":0,"more":false,"deletes":[],"upserts":[],"favorites":{"reset":true,"more":false,"throughSeq":0,"upserts":[],"deletes":[]}}"""
                                .toJsonResponse()
                        "/api/chat/events/catch-up" -> historyCatchUp(request)
                        "/api/chat-threads/snapshot" -> snapshot()
                        "/api/chat-threads/events" -> events(request)
                        "/api/onboarding/status" ->
                            """{"needsOnboarding":false,"onboardingComplete":true,"isAdmin":false,"hasOrg":true}"""
                                .toJsonResponse()
                        "/api/feature-switches/enabled" -> """{"enabled":[]}""".toJsonResponse()
                        "/api/indicators" -> indicators()
                        "/api/projects/snapshot" -> projects()
                        "/api/projects/events" -> projectEvents(request)
                        "/archive" -> archive()
                        "/history-archive" -> historyArchive()
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
        val (openedIdentity, openedService) = transport.openSession("member")
        identity = openedIdentity
        service = openedService
    }

    private fun syncFrontier(request: RecordedRequest): MockResponse {
        val url = request.requestUrl
        fun stream(name: String): String {
            val raw = url?.queryParameter(name)?.toLongOrNull()
            return if (raw != null) """{"action":"delta","headSeq":${raw + 1}}"""
            else """{"action":"snapshot","headSeq":0,"url":null,"hasTail":true}"""
        }
        return """{"userId":"user-a","orgId":"org-a","chatThreads":${stream("chatThreads")},"projects":${stream("projects")},"artifacts":${stream("artifacts")},"artifactFavorites":${stream("artifactFavorites")},"connectorAccounts":${stream("connectorAccounts")},"connectorPermissions":${stream("connectorPermissions")},"devices":${stream("devices")}}"""
            .toJsonResponse()
    }

    override fun close(): Unit = transport.use { service.close() }
}
