package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ComposerApiFixture
import ai.okou.android.jsonResponse
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest

internal val browserInputRequest =
    BrowserUserActionRequest(
        "vm0_browser_user_action_${"B".repeat(43)}",
        CHAT_PERSONAL,
        "Continue browser task",
    )
internal val browserInputLink =
    "/browser/actions/${browserInputRequest.token}?threadId=$CHAT_PERSONAL&callbackPrompt=Continue+browser+task"

internal const val BROWSER_SUCCESS_EVENT = "11111111-1111-4111-8111-111111111111"

internal fun browserInputResponse(succeeded: Boolean = false, password: Boolean = false): String {
    val type = if (password) "password" else "text"
    val key = if (password) "password" else "name"
    val label = if (password) "password" else "Display name"
    val state = if (succeeded) "succeeded" else "pending"
    return """
        {
          "requestToken":"${browserInputRequest.token}",
          "state":"$state",
          "completedAt":null,
          "threadId":"$CHAT_PERSONAL",
          "callbackIds":{
            "success":{
              "clientEventId":"$BROWSER_SUCCESS_EVENT",
              "chatThreadSortEventId":"22222222-2222-4222-8222-222222222222"
            },
            "cancellation":{
              "clientEventId":"33333333-3333-4333-8333-333333333333",
              "chatThreadSortEventId":"44444444-4444-4444-8444-444444444444"
            }
          },
          "kind":"input",
          "title":"Complete your profile",
          "reason":"Enter the requested details to continue.",
          "siteOrigin":"https://example.test",
          "fields":[{
            "key":"$key","label":"$label","fieldKind":"$type","required":true,
            "control":{"tagName":"INPUT","inputType":"$type"}
          }]
        }
    """
        .trimIndent()
}

internal class BrowserUserActionFixture : Closeable {
    val composer = ComposerApiFixture()
    val service
        get() = checkNotNull(composer.service.browserUserActions)

    val requests = CopyOnWriteArrayList<RecordedRequest>()
    @Volatile var response = browserInputResponse()
    @Volatile var readFailure: MockResponse? = null

    init {
        val path = "/api/browser/user-actions/${browserInputRequest.token}"
        composer.chats.interceptCommandPath(path, "GET") {
            requests += it
            readFailure ?: jsonResponse(response)
        }
        composer.chats.interceptCommandPath("$path/preflight", "POST") {
            requests += it
            jsonResponse(response)
        }
    }

    override fun close() = composer.close()
}
