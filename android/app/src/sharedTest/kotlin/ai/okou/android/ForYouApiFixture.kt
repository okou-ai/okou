package ai.okou.android

import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse

internal const val FIRST_SUGGESTION = "a1111111-1111-4111-8111-111111111111"
internal const val NEXT_SUGGESTION = "a2222222-2222-4222-8222-222222222222"
internal const val EXPIRING_CREDITS = "a4444444-4444-4444-8444-444444444444"
internal const val PAUSED_AUTOMATION = "a3333333-3333-4333-8333-333333333333"
internal const val FIRST_SUGGESTION_TITLE = "Turn interview feedback into next steps"
internal const val NEXT_SUGGESTION_TITLE = "Prepare next week's research"
internal const val SUGGESTION_NOTE = "Prioritize the onboarding problems"

internal class ForYouApiFixture : Closeable {
    val composer = ComposerApiFixture()
    val service = checkNotNull(composer.service.forYou)
    private val acknowledged = ConcurrentHashMap.newKeySet<String>()
    private val handled = ConcurrentHashMap.newKeySet<String>()
    private val ids = listOf(FIRST_SUGGESTION, NEXT_SUGGESTION, PAUSED_AUTOMATION)
    val reads = CopyOnWriteArrayList<String>()
    val dismissals = CopyOnWriteArrayList<String>()
    val feedback = CopyOnWriteArrayList<JsonObject>()
    val consumes = CopyOnWriteArrayList<JsonObject>()
    @Volatile var beforeSummary: () -> Unit = {}
    @Volatile var beforeCards: () -> Unit = {}
    @Volatile var beforeDismiss: () -> Unit = {}
    @Volatile var beforeFeedback: () -> Unit = {}
    @Volatile var firstSuggestionTitle = FIRST_SUGGESTION_TITLE
    @Volatile var nextSuggestionTitle = NEXT_SUGGESTION_TITLE
    @Volatile var firstDirectionThread: String? = CHAT_PERSONAL
    @Volatile var firstPresetThread: String? = CHAT_PERSONAL
    @Volatile var presetSource: JsonObject? = null
    @Volatile var cardsFailureStatus: Int? = null
    @Volatile var failFeedback = false
    @Volatile var failConsume = false
    @Volatile var failDismiss = false
    @Volatile var missingSource = false
    @Volatile var listVisits = 0
    @Volatile var empty = false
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
                    val creditUnread =
                        includedCreditReminderDays(url.queryParameter("creditExpiry")) != null &&
                            EXPIRING_CREDITS !in acknowledged
                    val unread =
                        available().count { it !in acknowledged } + if (creditUnread) 1 else 0
                    jsonResponse(
                        """{"unreadCount":$unread,"hasUnread":${unread > 0}}""",
                    )
                }
                path == "/api/feed/items" -> {
                    listVisits++
                    beforeCards()
                    val failure = cardsFailureStatus
                    if (failure != null) MockResponse().setResponseCode(failure)
                    else {
                        val cards =
                            available().map { id ->
                                when (id) {
                                    FIRST_SUGGESTION ->
                                        suggestion(
                                            id,
                                            firstSuggestionTitle,
                                            firstDirectionThread,
                                            firstPresetThread,
                                            presetSource,
                                        )
                                    NEXT_SUGGESTION -> suggestion(id, nextSuggestionTitle, null)
                                    else -> automation()
                                }
                            }
                        val reminder =
                            includedCreditReminderDays(url.queryParameter("creditExpiry"))
                                ?.let { days ->
                                    ""","creditExpiryReminders":[{"position":${minOf(1, cards.size)},"item":{"id":"$EXPIRING_CREDITS","type":"event","content":{"eventType":"purchased-credit-expiry","daysBeforeExpiry":$days,"remainingCredits":1250,"creditExpiresAt":"2030-01-31T13:42:00.000Z"}}}]"""
                                }
                                .orEmpty()
                        jsonResponse("""{"items":[${cards.joinToString(",")}]$reminder}""")
                    }
                }
                path.startsWith("/api/feed/items/") -> {
                    val id = url.pathSegments[3]
                    when {
                        path.endsWith("/read") -> {
                            reads += id
                            acknowledged += id
                            jsonResponse("""{"readAt":"$CHAT_DATE"}""")
                        }
                        path.endsWith("/feedback") -> {
                            beforeFeedback()
                            feedback +=
                                Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                            if (failFeedback) MockResponse().setResponseCode(503)
                            else {
                                handled += id
                                jsonResponse("""{"restored":false}""")
                            }
                        }
                        path.endsWith("/consume") -> {
                            consumes +=
                                Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                            if (failConsume) MockResponse().setResponseCode(503)
                            else {
                                handled += id
                                jsonResponse("{}")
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
                path.endsWith("/metadata") ->
                    if (missingSource) MockResponse().setResponseCode(404)
                    else jsonResponse("""{"id":"$CHAT_PERSONAL","title":"Personal chat"}""")
                path == "/api/chat/events" && request.method == "POST" -> {
                    val response = previous(request)
                    if (!composer.disconnectSend && response?.status?.contains(" 201 ") == true) {
                        val message =
                            Json.parseToJsonElement(request.body.clone().readUtf8())
                                .jsonObject["userMessage"]
                                ?.jsonObject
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
                                Json.parseToJsonElement(context.substringAfter('\n'))
                                    .jsonObject
                                    .getValue("suggestionId")
                                    .jsonPrimitive
                                    .content
                            handled += id
                        }
                    }
                    response
                }
                else -> previous(request)
            }
        }
    }

    private fun available() = if (empty) emptyList() else ids.filterNot { it in handled }

    private fun includedCreditReminderDays(optIn: String?) = creditReminderDays.takeIf {
        optIn == "1" && EXPIRING_CREDITS !in handled
    }

    override fun close() = composer.close()
}

private fun suggestion(
    id: String,
    title: String,
    thread: String?,
    presetThread: String? = CHAT_PERSONAL,
    presetSource: JsonObject? = null,
): String =
    """
    {
      "id":"$id","type":"suggestion","priority":1,
      "createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","expiresAt":"2026-12-01T00:00:00.000Z",
      "state":{"status":"active","selectedOptionId":null,"feedbacks":[]},
      "customContextVersion":"${"a".repeat(64)}","consumeToken":"${"b".repeat(64)}",
      "content":{
        "title":"$title",
        "rationale":"Two interviews mentioned first-time setup. Look for recurring problems before prioritizing what to validate next.",
        "options":[
          {"id":"continue","label":"Continue in the original chat","description":"Add this suggestion to the existing draft","threadId":${presetThread?.let(::JsonPrimitive)},
           "draft":{"draftUserMessage":{"version":1,"parts":[{"type":"text","text":"Sort the interview notes into next steps."}${presetSource?.let { ",$it" }.orEmpty()}]},"draftAttachments":null}},
          {"id":"new","label":"Start a new chat and send","description":"Organize the interviews and follow-up actions","threadId":null,
           "draft":{"draftUserMessage":{"version":1,"parts":[{"type":"text","text":"Organize the interview notes."}]},"draftAttachments":null}}
        ],
        "customOption":{"id":"custom","threadId":${thread?.let(::JsonPrimitive)},"draft":{"draftUserMessage":{"version":1,"parts":[{"type":"feedback","quote":"Several interviews mentioned first-time setup.","note":[]}]},"draftAttachments":null}}
      }
    }
    """
        .trimIndent()

private fun automation(): String =
    """
    {
      "id":"$PAUSED_AUTOMATION","type":"event","sourceType":"platform-event","priority":0,
      "createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","expiresAt":null,"state":{"status":"active"},
      "content":{"eventType":"automation-disabled","automationId":"$PAUSED_AUTOMATION",
      "workflowId":"$CHAT_PROJECT","workspaceId":"org-a","automationName":"Interview summary",
      "disabledAt":"$CHAT_DATE","consecutiveFailures":3,"recoveryScheduled":false}
    }
    """
        .trimIndent()
