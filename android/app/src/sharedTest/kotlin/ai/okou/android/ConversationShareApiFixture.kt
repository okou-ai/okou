package ai.okou.android

import ai.okou.android.api.generated.CreateConversationShareRequest
import ai.okou.android.api.generated.UpdateConversationShareVisibilityRequest
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

internal const val SHARE_QUESTION = "Which milestones are ready for review?"
internal const val SHARE_ANSWER = "The roadmap and release checklist are ready."
internal const val SHARE_QUESTION_ID = "51385000-0000-4000-8000-000000000001"
internal const val SHARE_ANSWER_ID = "51385000-0000-4000-8000-000000000002"

internal class ConversationShareApiFixture(
    fixture: ChatListApiFixture,
    precedingPrompts: List<String> = emptyList(),
) {
    private val json = Json { ignoreUnknownKeys = true }
    val creates = CopyOnWriteArrayList<CreateConversationShareRequest>()
    val visibilityReads = CopyOnWriteArrayList<String>()
    val edits = CopyOnWriteArrayList<UpdateConversationShareVisibilityRequest>()
    @Volatile var linkAvailable = true
    @Volatile var createStatus = 201

    init {
        val prompts = precedingPrompts + SHARE_QUESTION
        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            prompts.mapIndexed { index, text ->
                val id =
                    if (index == prompts.lastIndex) SHARE_QUESTION_ID
                    else "61385000-0000-4000-8000-${(index + 1).toString().padStart(12, '0')}"
                historyEventWire(
                    id,
                    index.toLong() + 1,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":${JsonPrimitive(text)}}]}}""",
                )
            } +
                listOf(
                    historyEventWire(
                        SHARE_ANSWER_ID,
                        prompts.size.toLong() + 1,
                        payload = """{"content":${JsonPrimitive(SHARE_ANSWER)}}""",
                    ),
                    historyEventWire(
                        HISTORY_LAST_EVENT,
                        prompts.size.toLong() + 2,
                        type = "run.completed",
                        payload = "null",
                    ),
                ),
        )
        fixture.setThreadDraft(CHAT_PERSONAL, "Keep this draft")
        fixture.commandResponse = { request ->
            val path = request.requestUrl?.encodedPath
            val id = creates.lastOrNull()?.id
            when {
                request.method == "POST" &&
                    path == "/api/chat-threads/$CHAT_PERSONAL/shared-threads/visibility" -> {
                    val body =
                        json.decodeFromString<CreateConversationShareRequest>(
                            request.body.readUtf8(),
                        )
                    creates += body
                    jsonResponse("""{"id":"${body.id}"}""").setResponseCode(createStatus)
                }
                id != null && path == "/api/shared-threads/$id/visibility" && !linkAvailable ->
                    jsonResponse(
                            """{"error":{"code":"NOT_FOUND","message":"Shared conversation not found"}}""",
                        )
                        .setResponseCode(404)
                id != null && path == "/api/shared-threads/$id/visibility" -> {
                    if (request.method == "PUT") {
                        edits +=
                            json.decodeFromString<UpdateConversationShareVisibilityRequest>(
                                request.body.readUtf8(),
                            )
                    } else visibilityReads += id
                    val scope =
                        (edits.lastOrNull()?.audience?.name ?: creates.last().audience.name)
                            .lowercase()
                    jsonResponse(
                        """{"id":"$id","audience":"$scope","revision":"51385000-0000-4000-8000-000000000099","organization":{"id":"org-a","name":"Workspace A"}}""",
                    )
                }
                else -> null
            }
        }
    }
}
