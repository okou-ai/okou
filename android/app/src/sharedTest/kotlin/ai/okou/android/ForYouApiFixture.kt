package ai.okou.android

import java.io.Closeable
import java.util.concurrent.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse

internal const val FIRST_SUGGESTION = "a1111111-1111-4111-8111-111111111111"
internal const val NEXT_SUGGESTION = "a2222222-2222-4222-8222-222222222222"
internal val FULL_SUGGESTION_PAGE =
    listOf(FIRST_SUGGESTION, NEXT_SUGGESTION) + List(3) { "a6666666-6666-4666-8666-66666666666$it" }
internal const val EXPIRING_CREDITS = "a4444444-4444-4444-8444-444444444444"
internal const val PAUSED_AUTOMATION = "a3333333-3333-4333-8333-333333333333"
internal const val FIRST_SUGGESTION_TITLE = "Turn interview feedback into next steps"
internal const val NEXT_SUGGESTION_TITLE = "Prepare next week's research"
internal const val SUGGESTION_NOTE = "Prioritize the onboarding problems"

internal class ForYouApiFixture : Closeable {
    val composer = ComposerApiFixture()
    val service = checkNotNull(composer.workspace.forYou)
    private val acknowledged = ConcurrentHashMap.newKeySet<String>()
    private val handled = ConcurrentHashMap.newKeySet<String>()
    @Volatile var ids = listOf(FIRST_SUGGESTION, NEXT_SUGGESTION, PAUSED_AUTOMATION)
    val reads = CopyOnWriteArrayList<String>()
    val dismissals = CopyOnWriteArrayList<String>()
    val feedback = CopyOnWriteArrayList<JsonObject>()
    val consumes = CopyOnWriteArrayList<JsonObject>()
    val sourceReads = CopyOnWriteArrayList<String>()
    @Volatile var beforeSummary: () -> Unit = {}
    @Volatile var beforeCards: () -> Unit = {}
    @Volatile var beforeDismiss: () -> Unit = {}
    @Volatile var beforeFeedback: () -> Unit = {}
    @Volatile var firstSuggestionTitle = FIRST_SUGGESTION_TITLE
    @Volatile var nextSuggestionTitle = NEXT_SUGGESTION_TITLE
    @Volatile var firstDirectionThread: String? = CHAT_PERSONAL
    @Volatile var revisedDirectionQuote: String? = null
    @Volatile var firstPresetThread: String? = CHAT_PERSONAL
    @Volatile var presetSource: JsonObject? = null
    @Volatile var cardsFailureStatus: Int? = null
    @Volatile var failFeedback = false
    @Volatile var failConsume = false
    @Volatile var failDismiss = false
    @Volatile var missingSource = false
    @Volatile var hiddenSource = false
    @Volatile var listVisits = 0
    @Volatile var empty = false
    @Volatile var reflection: String? = null
    @Volatile var creditReminderDays: Int? = null

    init {
        val chat = composer.chats
        val previous = chat.commandResponse
        chat.commandResponse = { request ->
            val url = checkNotNull(request.requestUrl)
            val path = url.encodedPath
            when {
                path == "/api/feed/summary" -> {
                    beforeSummary()
                    val unread = available().count { it !in acknowledged }
                    """{"unreadCount":$unread,"hasUnread":${unread > 0}}""".toJsonResponse()
                }
                path == "/api/feed/reflection" -> {
                    val response = reflection?.let { text ->
                        buildJsonObject {
                            put("content", text)
                            put("lastUpdatedAt", "2026-12-01T10:00:00Z")
                        }
                    }
                    response.toString().toJsonResponse()
                }
                path == "/api/feed/items" -> {
                    listVisits++
                    beforeCards()
                    val failure = cardsFailureStatus
                    if (failure != null) MockResponse().setResponseCode(failure)
                    else {
                        val days = creditReminderDays
                        val cards =
                            available(days).map { id ->
                                when (id) {
                                    FIRST_SUGGESTION ->
                                        suggestion(
                                            id,
                                            firstSuggestionTitle,
                                            firstDirectionThread,
                                            firstPresetThread,
                                            presetSource,
                                            revisedDirectionQuote,
                                        )
                                    in FULL_SUGGESTION_PAGE ->
                                        suggestion(id, nextSuggestionTitle, null)
                                    EXPIRING_CREDITS -> creditReminder(checkNotNull(days))
                                    else -> automation(id)
                                }
                            }
                        """{"items":[${cards.joinToString(",")}]}""".toJsonResponse()
                    }
                }
                path.startsWith("/api/feed/items/") -> {
                    val id = url.pathSegments[3]
                    when {
                        path.endsWith("/read") -> {
                            reads += id
                            acknowledged += id
                            """{"readAt":"$CHAT_DATE"}""".toJsonResponse()
                        }
                        path.endsWith("/feedback") -> {
                            beforeFeedback()
                            feedback += request.jsonBody()
                            if (failFeedback) MockResponse().setResponseCode(503)
                            else {
                                handled += id
                                """{"restored":false}""".toJsonResponse()
                            }
                        }
                        path.endsWith("/consume") -> {
                            consumes += request.jsonBody()
                            if (failConsume) MockResponse().setResponseCode(503)
                            else {
                                handled += id
                                "{}".toJsonResponse()
                            }
                        }
                        path.endsWith("/dismiss") -> {
                            dismissals += id
                            beforeDismiss()
                            if (failDismiss) MockResponse().setResponseCode(503)
                            else {
                                handled += id
                                MockResponse().setResponseCode(204)
                            }
                        }
                        else -> error("Unexpected feed path $path")
                    }
                }
                path.endsWith("/metadata") -> {
                    val id = url.pathSegments[2]
                    sourceReads += id
                    val title = if (id == CHAT_IN_PROJECT) "Project chat" else "Personal chat"
                    val resolved = if (id == CHAT_IN_PROJECT) CHAT_IN_PROJECT else CHAT_PERSONAL
                    val hidden = if (hiddenSource) ""","hidden":true""" else ""
                    if (missingSource) MockResponse().setResponseCode(404)
                    else """{"id":"$resolved","title":"$title"$hidden}""".toJsonResponse()
                }
                path == "/api/chat/events" && request.method == "POST" -> {
                    val response = previous(request)
                    if (!composer.disconnectSend && response?.status?.contains(" 201 ") == true) {
                        val message = request.jsonBody()["userMessage"]?.jsonObject
                        val context =
                            message
                                ?.get("parts")
                                ?.jsonArray
                                ?.firstOrNull()
                                ?.jsonObject
                                ?.get("text")
                                ?.jsonPrimitive
                                ?.content
                        if (context?.startsWith("Okou suggestion context v1:\n") == true) {
                            val id =
                                parseJsonObject(context.substringAfter('\n')).str("suggestionId")

                            handled += id
                        }
                    }
                    response
                }
                else -> previous(request)
            }
        }
    }

    private fun available(days: Int? = creditReminderDays) = buildList {
        if (!empty) ids.filterNotTo(this) { it in handled }
        if (days != null && EXPIRING_CREDITS !in handled) add(minOf(1, size), EXPIRING_CREDITS)
    }

    override fun close() = composer.close()
}

private fun suggestion(
    id: String,
    title: String,
    thread: String?,
    presetThread: String? = CHAT_PERSONAL,
    presetSource: JsonObject? = null,
    revisedQuote: String? = null,
): String =
    """
    {
      "id":"$id","type":"suggestion","priority":1,
      "createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","expiresAt":"2026-12-01T00:00:00.000Z",
      "state":{"status":"active","selectedOptionId":null,"feedbacks":[]},
      "customContextVersion":"${(if (revisedQuote == null) "a" else "c").repeat(64)}","consumeToken":"${"b".repeat(64)}",
      "content":{
        "title":"$title",
        "rationale":"Two interviews mentioned first-time setup. Look for recurring problems before prioritizing what to validate next.",
        "options":[
          {"id":"continue","label":"Continue in the original chat","description":"Add this suggestion to the existing draft","threadId":${presetThread?.let(::JsonPrimitive)},
           "draft":{"draftUserMessage":{"version":1,"parts":[{"type":"text","text":"Sort the interview notes into next steps."}${presetSource?.let { ",$it" }.orEmpty()}]},"draftAttachments":null}},
          {"id":"new","label":"Start a new chat and send","description":"Organize the interviews and follow-up actions","threadId":null,
           "draft":{"draftUserMessage":{"version":1,"parts":[{"type":"text","text":"Organize the interview notes."}]},"draftAttachments":null}}
        ],
        "customOption":{"id":"custom","threadId":${thread?.let(::JsonPrimitive)},"draft":{"draftUserMessage":{"version":1,"parts":[{"type":"feedback","quote":${JsonPrimitive(revisedQuote ?: "Several interviews mentioned first-time setup.")},"note":[]}]},"draftAttachments":null}}
      }
    }
    """
        .trimIndent()

private fun creditReminder(days: Int): String =
    """
    {
      "id":"$EXPIRING_CREDITS","type":"event","sourceType":"platform-event","priority":1,
      "createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","expiresAt":"2030-01-31T13:42:00.000Z",
      "state":{"status":"active"},
      "content":{"eventType":"purchased-credit-expiry","daysBeforeExpiry":$days,
      "remainingCredits":1250,"creditExpiresAt":"2030-01-31T13:42:00.000Z"}
    }
    """
        .trimIndent()

private fun automation(id: String): String =
    """
    {
      "id":"$id","type":"event","sourceType":"platform-event","priority":0,
      "createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","expiresAt":null,"state":{"status":"active"},
      "content":{"eventType":"automation-disabled","automationId":"$PAUSED_AUTOMATION",
      "workflowId":"$CHAT_PROJECT","workspaceId":"org-a","automationName":"Interview summary",
      "disabledAt":"$CHAT_DATE","consecutiveFailures":3,"recoveryScheduled":false}
    }
    """
        .trimIndent()
