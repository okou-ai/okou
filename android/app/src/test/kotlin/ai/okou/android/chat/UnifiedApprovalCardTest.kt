package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiTransport
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import kotlinx.coroutines.awaitCancellation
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

    private fun render(
        transport: ApiTransport,
        verify: suspend () -> Unit = { error("Unexpected verification") },
    ) {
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
                approvals = ApprovalService(transport, verify),
            )
        }
        compose.waitForCardText("Verified request")
    }

    private fun open(transport: ApiTransport) {
        render(transport)
        compose.onNodeWithTag("chat-action-card").performClick()
        compose.waitForCardText("Only this account")
    }

    private val grouped =
        view("remote.access", """[{"id":"approve","durations":["1h","24h"]},{"id":"deny"}]""")
            .replace(
                """"reviewRequired":true""",
                """"reviewRequired":false,"groups":[{"type":"group","title":"Devices","description":"Run commands","previewCount":1,"items":[{"label":"Build Mac"},{"label":"Test Mac"}]}]""",
            )

    @Test
    fun groupedDeviceApprovalChecksIdentityAfterReview() =
        withMockApiTransport { server, transport ->
            server.enqueueJson(grouped, view("remote.access", "[]", "approved"))
            var verified = 0
            render(transport) { verified++ }
            server.requireRequest("GET", "/api/chat/actions/$id?details=grouped")
            compose.onNodeWithText("Only this account").assertDoesNotExist()
            compose.onNodeWithContentDescription("Access duration").assertDoesNotExist()
            compose.onNodeWithTag("chat-action-card").performClick()
            compose.waitForCardText("Build Mac")
            compose.onNodeWithContentDescription("Access duration").performClick()
            compose.onNodeWithText("Allow for 24 hours").performClick()
            compose.runOnIdle { assertEquals(1, server.requestCount) }
            compose.onNodeWithText("Allow for 24 hours").performClick()
            compose.waitForCardText("Approved")
            assertEquals(1, verified)
            val body =
                server.requireRequest("POST", "/api/chat/actions/$id/decision").body.readUtf8()
            assertTrue(body.contains(""""duration":"24h""""))
            assertTrue(body.contains(""""reviewedPolicy":"1h,24h""""))
        }

    @Test
    fun replacingTheWorkspaceServiceCancelsVerificationAndClosesTheOldReview() =
        withMockApiTransport { server, transport ->
            server.enqueueJson(grouped, view("remote.access", "[]", "completed"))
            var verifying = false
            val service =
                mutableStateOf(
                    ApprovalService(transport) {
                        verifying = true
                        try {
                            awaitCancellation()
                        } finally {
                            verifying = false
                        }
                    },
                )
            val action = ExternalConversationActionBlock.Approval("/actions/$id", id, thread)
            compose.renderConversationCard(
                content = { ApprovalCard(action, service.value, Modifier, null, "card") {} },
            ) {
                ConversationActionCardStores()
            }
            compose.waitForCardText("Verified request")
            compose.onNodeWithTag("chat-action-card").performClick()
            compose.waitForCardText("Allow for 1 hour")
            compose.onNodeWithText("Allow for 1 hour").performClick()
            compose.runOnIdle {
                assertTrue(verifying)
                service.value = ApprovalService(transport) { error("Unexpected verification") }
            }
            compose.waitForCardText("Completed")
            compose.runOnIdle { assertFalse(verifying) }
            compose.onNodeWithText("Only this account").assertDoesNotExist()
            repeat(2) { server.requireRequest("GET", "/api/chat/actions/$id?details=grouped") }
            assertEquals(2, server.requestCount)
        }

    @Test
    fun detailsPreviewAndExpandWithoutApproving() = withMockApiTransport { server, transport ->
        server.enqueueJson(grouped)
        render(transport)
        compose.onNodeWithTag("chat-action-card").performClick()
        compose.waitForCardText("Build Mac")
        compose.onNodeWithText("Test Mac").assertDoesNotExist()
        compose.onNodeWithText("Show more").performClick()
        compose.onNodeWithText("Test Mac").assertExists()
        compose.onNodeWithText("Devices").performClick()
        compose.onNodeWithText("Run commands").assertExists()
        compose.onNodeWithText("Build Mac").assertDoesNotExist()
        assertEquals(1, server.requestCount)
    }

    @Test
    fun continuationPreservesTheDenial() = withMockApiTransport { server, transport ->
        server.enqueueJson(
            view("mcp.elicitation", "[]", "denied")
                .replace(""""continued":false""", """"continued":true"""),
        )
        render(transport)
        compose.waitForCardText("Denied · Task queued")
        assertEquals(1, server.requestCount)
    }

    @Test
    fun reviewingGmailOpensOnlyTheTrustedActionWithoutSubmitting() =
        withMockApiTransport { server, transport ->
            server.enqueueJson(view("gmail.trigger", "[]"))
            open(transport)
            server.requireRequest("GET", "/api/chat/actions/$id?details=grouped")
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
            server.requireRequest("GET", "/api/chat/actions/$id?details=grouped")
            assertEquals(1, server.requestCount)
            server.enqueueJson(view("subscription.reset", "[]", "completed"))
            compose.onNodeWithText("Use 1 reset credit").performClick()
            compose.waitForCardText("Completed")
            server.requireRequest("POST", "/api/chat/actions/$id/decision")
            assertEquals(2, server.requestCount)
            compose.onNodeWithText("Use 1 reset credit").assertDoesNotExist()
            assertTrue(opened.isEmpty())
        }
}
