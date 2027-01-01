package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiTransport
import ai.okou.android.connectors.ConnectorService
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import kotlin.math.ceil
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
internal class UnifiedApprovalCardTest : ActivityComposeFixture() {
    private val id = "a8c6b33e-1b2c-41c3-8b45-3fc523c23441"
    private val thread = "10000000-0000-7000-8000-000000000001"
    private val opened = mutableListOf<String>()
    private var activeThread = thread
    private val links =
        ConversationLinkActions(
            open = { link, _ -> opened.add((link as ConversationLink.Web).url.toString()) },
            restoreKey = null,
            restored = {},
        )

    private fun view(type: String, actions: String, status: String = "pending") =
        """{"schemaVersion":1,"actionId":"$id","threadId":"$thread",
        "request":{"actionType":"$type","arguments":{}},"status":"$status",
        "continued":false,"dialog":{"title":"Verified request","description":"Check before continuing",
        "actions":$actions,"details":["Only this account"],"reviewRequired":true}}"""

    private fun render(
        transport: ApiTransport,
        actions: ConversationLinkActions = links,
        verify: suspend () -> Unit = { error("Unexpected verification") },
    ) {
        val connectors = ConnectorService(transport, verify)
        compose.renderConversationCard(
            content = {
                val source =
                    rememberConversationInteraction(thread, 0, null) { activeThread == thread }
                val host = remember(source) { ApprovalReviewHost(source, SnackbarHostState()) }
                CompositionLocalProvider(LocalApprovalReviewHost provides host) {
                    Column {
                        ActionCardMarkdown(
                            "/actions/$id",
                            ConversationActionContext(thread),
                            links = actions,
                        )
                        Spacer(Modifier.size(8.dp).testTag("after-request"))
                    }
                }
            },
        ) {
            ConversationActionCardStores(
                approvals = ApprovalModel(ApprovalService(transport, verify), it),
                permissionCatalog = { slug -> flow { emit(connectors.permissionCatalog(slug)) } },
            )
        }
        compose.waitForCardText("Verified request")
    }

    private fun open(transport: ApiTransport, actions: ConversationLinkActions = links) {
        render(transport, actions)
        compose.onNodeWithTag("chat-action-card").performClick()
        compose.waitForCardText("Only this account")
    }

    private val quickApproval =
        view("browser.authorize", """[{"id":"approve","durations":[]},{"id":"deny"}]""")
            .replace(""""reviewRequired":true""", """"reviewRequired":false""")

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun inlineApprovalAndReceiptLeaveTheNextMessageInPlace() =
        withMockApiTransport { server, transport ->
            server.enqueueJson(quickApproval, view("browser.authorize", "[]", "approved"))
            render(transport)
            val next = compose.onNodeWithTag("after-request")
            val before = next.getUnclippedBoundsInRoot().top
            compose.onNodeWithText("Allow").performClick()
            compose.waitForCardText("Approved")
            assertEquals(before, next.getUnclippedBoundsInRoot().top)
            assertEquals(2, server.requestCount)
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun duplicateInlineCardsShowTheSameReceiptAfterCompetingTaps() =
        withMockApiTransport { server, transport ->
            server.enqueueJson(quickApproval, view("browser.authorize", "[]", "approved"))
            compose.renderConversationCard(
                content = {
                    repeat(2) { index ->
                        ActionCardMarkdown(
                            "/actions/$id",
                            ConversationActionContext(thread),
                            messageId = "message-$index",
                        )
                    }
                },
            ) { scope ->
                ConversationActionCardStores(
                    approvals =
                        ApprovalModel(
                            ApprovalService(transport) { error("Unexpected verification") },
                            scope,
                        ),
                )
            }
            compose.waitUntilNodeCount(hasText("Allow"), 2, 10_000)
            val buttons = compose.onAllNodesWithText("Allow")
            clickBeforeNextFrame(buttons[0], buttons[1])
            compose.waitUntilNodeCount(hasText("Approved"), 2, 10_000)
            compose.onNodeWithText("Allow").assertDoesNotExist()
            server.requireRequest("GET", "/api/chat/actions/$id?details=grouped")
            server.requireRequest("POST", "/api/chat/actions/$id/decision")
            assertEquals(2, server.requestCount)
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun truncatedScopeRequiresReviewBeforeApproval() = withMockApiTransport { server, transport ->
        val scope = "Check before continuing".repeat(12)
        server.enqueueJson(quickApproval.replace("Check before continuing", scope))
        val list = LazyListState()
        compose.renderConversationCard(
            content = {
                LazyColumn(Modifier.height(240.dp), state = list) {
                    item { ActionCardMarkdown("/actions/$id", ConversationActionContext(thread)) }
                    items(20) { Spacer(Modifier.height(80.dp)) }
                }
            },
        ) {
            ConversationActionCardStores(
                approvals =
                    ApprovalModel(
                        ApprovalService(transport) { error("Unexpected verification") },
                        it,
                    ),
            )
        }
        compose.waitForCardText("Verified request")
        val summary = compose.onNodeWithText(scope, useUnmergedTree = true).textLayoutResult()
        assertTrue(summary.isLineEllipsized(0))
        compose.onNodeWithText("Allow").assertDoesNotExist()
        compose.onNodeWithTag("chat-action-card").performClick()
        compose.waitForCardText("Only this account")
        compose.runOnIdle { list.requestScrollToItem(20) }
        compose.runOnIdle { assertTrue(list.firstVisibleItemIndex > 0) }
        val fullScope = compose.onApprovalText(scope).textLayoutResult()
        assertFalse(fullScope.hasVisualOverflow)
        compose.onApprovalText("Allow").assertIsDisplayed().assertIsEnabled()
        assertEquals(1, server.requestCount)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp-440dpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun onePixelOfTruncationRequiresReviewAtFractionalDensity() =
        withMockApiTransport { server, transport ->
            val scope = "Check the account before use"
            server.enqueueJson(quickApproval.replace("Check before continuing", scope))
            val width = mutableStateOf(320.dp)
            val action = ExternalConversationActionBlock.Approval("/actions/$id", id, thread)
            val service = ApprovalService(transport) { error("Unexpected verification") }
            compose.renderConversationCard(
                content = {
                    ApprovalCard(
                        action,
                        checkNotNull(LocalConversationActionCards.current?.approvals),
                        Modifier.width(width.value),
                        null,
                        "card",
                    ) {}
                },
            ) {
                ConversationActionCardStores(approvals = ApprovalModel(service, it))
            }
            compose.waitForCardText("Allow")
            val summary = compose.onNodeWithText(scope, useUnmergedTree = true)
            val full = summary.textLayoutResult()
            assertFalse(full.isLineEllipsized(0))

            // Use the rendered line and its actual constraints, independent of the card's fit
            // check.
            val lineWidth = ceil(full.getLineRight(0)).toInt()
            with(full.layoutInput.density) {
                val unused = full.layoutInput.constraints.maxWidth - lineWidth
                width.value = (width.value.roundToPx() - unused - 1).toDp()
            }

            assertTrue(summary.textLayoutResult().isLineEllipsized(0))
            compose.onNodeWithText("Allow").assertDoesNotExist()
            compose.onNodeWithTag("chat-action-card").performClick()
            compose.onApprovalText("Allow").assertIsEnabled()
            assertEquals(1, server.requestCount)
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
                content = {
                    val workspace = service.value
                    key(workspace) {
                        val scope = rememberCoroutineScope()
                        val model = remember { ApprovalModel(workspace, scope) }
                        ApprovalCard(action, model, Modifier, null, "card") {}
                    }
                },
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
    fun reopeningAReviewRejectsThePreviousDenial() = withMockApiTransport { server, transport ->
        server.enqueueJson(grouped, view("remote.access", "[]", "approved"))
        render(transport) {}
        compose.openApproval("chat-action-card")
        val oldDeny = compose.onApprovalText("Deny").clickAction()
        desc("Close").performClick()
        waitGone(hasTestTag(ConversationApprovalSheetTag))
        compose.openApproval("chat-action-card")
        compose.runOnIdle { assertTrue(oldDeny()) }
        compose.onApprovalText("Allow for 1 hour").performClick()
        compose.waitForCardText("Approved")
        server.requireRequest("GET", "/api/chat/actions/$id?details=grouped")
        assertEquals(
            "approve",
            server
                .requireRequest("POST", "/api/chat/actions/$id/decision")
                .jsonBody()
                .str("choice"),
        )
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
    fun permissionDescriptionsUseTheVerifiedServiceOnOpen(): Unit =
        withMockApiTransport { server, transport ->
            server.enqueueJson(
                view("connector.permission", "[]", "approved")
                    .replace(
                        """"arguments":{}""",
                        """"arguments":{"items":[{"connectorSlug":"slack","permission":"files:read"},{"connectorSlug":"slack","permission":"other:read"}]}""",
                    )
                    .replace(
                        """"reviewRequired":true""",
                        """"reviewRequired":true,"groups":[{"type":"group","icon":"connector","title":"slack","previewCount":4,"items":[{"label":"files:read"},{"label":"other:read"}]}]""",
                    ),
            )
            server.enqueueJson(
                """{"permissions":{"connectorSlug":"slack","label":"Slack",
                "icon":{"url":"https://example.com/slack.svg","invertInDarkMode":false},
                "permissionCount":1,"categories":null,
                "permissions":[{"name":"files:read","description":"Read shared files."}],
                "defaultPolicy":{"permissionDefault":"ask","unknownPolicy":"ask"}}}""",
            )
            render(transport)
            server.requireRequest("GET", "/api/chat/actions/$id?details=grouped")
            assertEquals(1, server.requestCount)
            compose.onNodeWithTag("chat-action-card").performClick()
            compose.waitForCardText("Read shared files.")
            compose.onNodeWithText("files:read").assertExists()
            compose.onNodeWithText("other:read").assertExists()
            server.requireRequest("GET", "/api/connector-catalog/slack/permissions")
        }

    @Test
    fun continuationPreservesTheDenial() = withMockApiTransport { server, transport ->
        server.enqueueJson(
            view("mcp.elicitation", "[]", "denied")
                .replace(""""continued":false""", """"continued":true"""),
        )
        render(transport)
        compose.waitForCardText("Denied · Task queued")
        compose.onNodeWithTag("chat-action-card").performClick()
        compose.waitForCardText("Denied")
        compose.onNodeWithText("Task queued").assertExists()
        assertEquals(1, server.requestCount)
    }

    @Test
    fun reviewingGmailOpensOnlyTheTrustedActionWithoutSubmitting() =
        withMockApiTransport { server, transport ->
            server.enqueueJson(view("gmail.trigger", "[]"))
            open(transport)
            server.requireRequest("GET", "/api/chat/actions/$id?details=grouped")
            assertTrue(opened.isEmpty())
            compose.onApprovalText("Review").assertIsEnabled().performClick()
            text("Only this account").assertIsDisplayed()
            desc("Close").performClick()
            waitGone(hasTestTag(ConversationApprovalSheetTag))
            compose.runOnIdle {
                assertEquals(listOf(BuildConfig.WEB_ORIGIN.trimEnd('/') + "/actions/$id"), opened)
            }
            assertEquals(1, server.requestCount)
        }

    @Test
    fun reviewIsDisabledWithoutAWebDestination() = withMockApiTransport { server, transport ->
        server.enqueueJson(view("gmail.trigger", "[]"))
        open(transport, links.copy(canOpenNonMail = false))
        compose.onApprovalText("Review").assertIsNotEnabled()
        desc("Close").performClick()
        waitGone(hasTestTag(ConversationApprovalSheetTag))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun aRetiredReviewCannotOpenInAnotherChatOrAfterDismissal() =
        withMockApiTransport { server, transport ->
            server.enqueueJson(view("gmail.trigger", "[]"))
            open(transport)
            val review = compose.onApprovalText("Review").clickAction()
            compose.runOnIdle {
                activeThread = "another-chat"
                assertTrue(review())
                activeThread = thread
            }
            clickBeforeNextFrame(desc("Close"), compose.onApprovalText("Review"))
            waitGone(hasTestTag(ConversationApprovalSheetTag))
            assertTrue(opened.isEmpty())
            compose.openApproval("chat-action-card")
            compose.onApprovalText("Review").performClick()
            assertEquals(listOf(BuildConfig.WEB_ORIGIN.trimEnd('/') + "/actions/$id"), opened)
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
