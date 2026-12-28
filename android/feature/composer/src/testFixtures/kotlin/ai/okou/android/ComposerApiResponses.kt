package ai.okou.android

import ai.okou.android.chat.plainDraftDocument
import java.util.concurrent.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*

/** Composer HTTP responses shared by the standalone client and the app workspace. */
open class ComposerApiResponses(val commands: MockApiCommands) {
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    val inputs = ConcurrentHashMap<String, JsonObject>()
    protected val inputOrder = CopyOnWriteArrayList<String>()
    val created = CopyOnWriteArrayList<JsonObject>()
    @Volatile var rejectCreate = false
    @Volatile var disconnectSend = false
    @Volatile var rejectSend = false
    @Volatile var beforeCreateReturn: () -> Unit = {}
    @Volatile var beforeSendReturn: () -> Unit = {}
    @Volatile var beforeContextReturn: () -> Unit = {}
    @Volatile var beforeInputStatusReturn: () -> Unit = {}
    @Volatile var inputDisposition = "queued"
    val drafts = ConcurrentHashMap<String, JsonObject>()
    @Volatile var beforeDraftRead: (String) -> Unit = {}
    @Volatile var beforeDraftWrite: (String) -> Unit = {}
    @Volatile var draftReadStatus = 200

    init {
        commands.interceptCommand { request ->
            val path = request.requestUrl?.encodedPath.orEmpty()
            when {
                request.method == "GET" &&
                    (path == "/api/chat-drafts/composer" || path.endsWith("/draft")) -> {
                    requests += request
                    val body = drafts[path] ?: plainDraftDocument("")
                    beforeDraftRead(path)
                    body.toString().toJsonResponse(draftReadStatus)
                }
                request.method == "PATCH" &&
                    (path == "/api/chat-drafts/composer" ||
                        path.startsWith("/api/chat-threads/") &&
                            !path.removePrefix("/api/chat-threads/").contains('/')) -> {
                    requests += request
                    val body = request.jsonBody()
                    beforeDraftWrite(path)
                    drafts[
                        if ((path == "/api/chat-drafts/composer" || path.endsWith("/draft"))) path
                        else "$path/draft"] = body
                    MockResponse().setResponseCode(204)
                }
                path == "/api/onboarding/status" -> {
                    requests += request
                    beforeContextReturn()
                    """{"needsOnboarding":false,"onboardingComplete":true,"isAdmin":false,"hasOrg":true}"""
                        .toJsonResponse()
                }
                path == "/api/chat-threads" && request.method == "POST" && rejectCreate -> {
                    requests += request
                    beforeCreateReturn()
                    errorResponse("FORBIDDEN", "Chat creation rejected", 403)
                }
                path == "/api/chat-threads" && request.method == "POST" -> {
                    requests += request
                    val body = request.jsonBody()
                    val id = body.str("clientThreadId")
                    if (created.none { it.str("clientThreadId") == id }) created += body
                    beforeCreateReturn()
                    (buildJsonObject {
                            put("id", JsonPrimitive(id))
                            put("projectId", body["projectId"] ?: JsonNull)
                            put("title", JsonNull)
                            put("createdAt", JsonPrimitive(CHAT_DATE))
                            put("selectedModel", JsonNull)
                            put("serviceTier", JsonNull)
                        }
                            .toString())
                        .toJsonResponse(201)
                }
                path == "/api/chat/events" && request.method == "POST" && rejectSend -> {
                    requests += request
                    beforeSendReturn()
                    errorResponse("BAD_REQUEST", "Input rejected", 400)
                }
                path == "/api/chat/events" && request.method == "POST" -> {
                    requests += request
                    val wire = request.jsonBody()
                    val destination = wire["destination"]?.jsonObject
                    val newThreadId = wire["clientThreadId"].takeIf { destination != null }
                    if (newThreadId != null) {
                        beforeCreateReturn()
                        if (rejectCreate)
                            return@interceptCommand errorResponse(
                                "FORBIDDEN",
                                "Input rejected",
                                403,
                            )
                        if (created.none { it["clientThreadId"] == newThreadId })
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
                    val body =
                        if (newThreadId == null) wire
                        else JsonObject(wire + ("threadId" to newThreadId))
                    val event = body.str("clientEventId")
                    val prior = inputs.putIfAbsent(event, body)
                    if (prior == null) inputOrder += event
                    if (prior != null && prior != body)
                        errorResponse("CONFLICT", "Input identity changed", 409)
                    else {
                        beforeSendReturn()
                        """{"threadId":${body.getValue("threadId")},"createdAt":"$CHAT_DATE"}"""
                            .toJsonResponse(201)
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
                    """{"threadId":"${parts[2]}","eventId":"${parts[4]}","input":$coordinate,"replacement":$replacement,"status":"$status","runId":${if (consumed) "\"$HISTORY_RUN\"" else "null"},"terminal":$terminal}"""
                        .toJsonResponse()
                }
                else -> null
            }
        }
    }
}
