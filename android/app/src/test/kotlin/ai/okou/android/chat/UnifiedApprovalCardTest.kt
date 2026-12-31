package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiTransport
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
internal class UnifiedApprovalCardTest : ActivityComposeFixture() {
    private val id = "a8c6b33e-1b2c-41c3-8b45-3fc523c23441"
    private val thread = "10000000-0000-7000-8000-000000000001"
    private val opened = mutableListOf<String>()

    private fun view(type: String, actions: String, status: String = "pending") =
        """{"schemaVersion":1,"actionId":"$id","threadId":"$thread",
        "request":{"actionType":"$type","arguments":{}},"status":"$status",
        "continued":false,"dialog":{"title":"Verified request","description":"Check before continuing",
        "actions":$actions,"details":["Only this account"],"reviewRequired":true}}"""

    private fun open(transport: ApiTransport) {
        val handler =
            object : UriHandler {
                override fun openUri(uri: String) {
                    opened.add(uri)
                }
            }
        compose.renderConversationCard(
            content = {
                CompositionLocalProvider(LocalUriHandler provides handler) {
                    ActionCardMarkdown("/actions/$id", ConversationActionContext(thread))
                }
            },
        ) {
            ConversationActionCardStores(
                approvals = ApprovalService(transport) { error("Unexpected verification") },
            )
        }
        compose.waitForCardText("Verified request")
        compose.onNodeWithTag("chat-action-card").performClick()
        compose.waitForCardText("Only this account")
    }

    @Test
    fun reviewingGmailOpensOnlyTheTrustedActionWithoutSubmitting() =
        withMockApiTransport { server, transport ->
            server.enqueueJson(view("gmail.trigger", "[]"))
            open(transport)
            server.requireRequest("GET", "/api/chat/actions/$id")
            assertTrue(opened.isEmpty())
            compose.onNodeWithText("Review").performClick()
            compose.runOnIdle {
                assertEquals(listOf(BuildConfig.WEB_ORIGIN.trimEnd('/') + "/actions/$id"), opened)
            }
            assertEquals(1, server.requestCount)
        }

    @Test
    fun resetWaitsForExplicitDecisionAndShowsTheReceipt() =
        withMockApiTransport { server, transport ->
            server.enqueueJson(view("subscription.reset", """[{"id":"approve"},{"id":"deny"}]"""))
            open(transport)
            server.requireRequest("GET", "/api/chat/actions/$id")
            assertEquals(1, server.requestCount)
            server.enqueueJson(view("subscription.reset", "[]", "completed"))
            compose.onNodeWithText("Allow").performClick()
            compose.waitForCardText("Completed")
            server.requireRequest("POST", "/api/chat/actions/$id/decision")
            assertEquals(2, server.requestCount)
            compose.onNodeWithText("Allow").assertDoesNotExist()
            assertTrue(opened.isEmpty())
        }
}
