package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.connectors.ConnectorService
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.okouColors
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
internal abstract class ApprovalCardTestFixture : ActivityComposeFixture() {
    protected val id = "a8c6b33e-1b2c-41c3-8b45-3fc523c23441"
    protected val thread = "10000000-0000-7000-8000-000000000001"
    protected val opened = mutableListOf<String>()
    protected val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)

    protected fun model(service: ApprovalService, scope: CoroutineScope) =
        ApprovalModel(service, scope, ::allowNativeApproval) { throw AssertionError(it) }

    protected var activeThread = thread
    protected val links =
        ConversationLinkActions(
            open = { link, _ -> opened.add((link as ConversationLink.Web).url.toString()) },
            restoreKey = null,
            restored = {},
        )

    protected fun view(type: String, actions: String, status: String = "pending") =
        """{"schemaVersion":1,"actionId":"$id","threadId":"$thread",
        "request":{"actionType":"$type","arguments":{}},"status":"$status",
        "continued":false,"dialog":{"title":"Verified request","description":"Check before continuing",
        "actions":$actions,"details":["Only this account"],"reviewRequired":true}}"""

    protected val copies = mutableStateOf(1)
    protected val interactive = mutableStateOf(true)
    protected lateinit var cards: ConversationActionCards
    protected lateinit var interaction: ConversationInteraction

    @Composable
    protected fun ReviewContent(actions: ConversationLinkActions, content: @Composable () -> Unit) {
        cards = checkNotNull(LocalConversationActionCards.current)
        val source = rememberConversationInteraction(thread, 0, null) { activeThread == thread }
        interaction = source
        val host = remember(source) { ApprovalReviewHost(source, SnackbarHostState()) }
        CompositionLocalProvider(
            LocalApprovalReviewHost provides host,
            LocalDestinationInteractive provides interactive.value,
        ) {
            content()
            host.active?.let { target ->
                host.Sheet(
                    target,
                    if (actions.canOpenNonMail) {
                        { link, origin -> actions.open(link, origin.key) }
                    } else null,
                )
            }
            ConversationCardOverlayHost(cards)
        }
    }

    protected fun renderCards(
        actions: ConversationLinkActions = links,
        content: @Composable () -> Unit,
        stores: (CoroutineScope) -> ConversationActionCardStores,
    ) =
        compose.renderConversationCard(
            content = { ReviewContent(actions, content) },
            invalidations = changes,
            stores = stores,
        )

    protected fun render(
        transport: ApiTransport,
        actions: ConversationLinkActions = links,
        verify: suspend () -> Unit = { error("Unexpected verification") },
    ) {
        val connectors = ConnectorService(transport, verify)
        renderCards(
            actions = actions,
            content = {
                Column {
                    repeat(copies.value) { index ->
                        ActionCardMarkdown(
                            "/actions/$id",
                            ConversationActionContext(thread),
                            messageId = "message-$index",
                            links = actions,
                        )
                    }
                    Spacer(Modifier.size(8.dp).testTag("after-request"))
                }
            },
        ) {
            ConversationActionCardStores(
                approvals = model(ApprovalService(transport, verify), it),
                permissionCatalog = { slug -> flow { emit(connectors.permissionCatalog(slug)) } },
            )
        }
        compose.waitForCardText("Verified request")
    }

    protected fun open(transport: ApiTransport, actions: ConversationLinkActions = links) {
        render(transport, actions)
        compose.onNodeWithTag("chat-action-card").performClick()
        compose.waitForCardText("Only this account")
    }

    protected val quickApproval =
        view("browser.authorize", """[{"id":"approve","durations":[]},{"id":"deny"}]""")
            .replace(""""reviewRequired":true""", """"reviewRequired":false""")

    protected val grouped =
        view("remote.access", """[{"id":"approve","durations":["1h","24h"]},{"id":"deny"}]""")
            .replace(
                """"reviewRequired":true""",
                """"reviewRequired":false,"groups":[{"type":"group","title":"Devices","description":"Run commands","previewCount":1,"items":[{"label":"Build Mac"},{"label":"Test Mac"}]}]""",
            )
}

internal class ApprovalAccessLossTest : ApprovalCardTestFixture() {
    private fun assertLostApproval(status: String, icon: Int) {
        compose.waitForCardText(status)
        waitGone(hasTestTag(ConversationApprovalSheetTag))
        tag("chat-action-card")
            .assertIsDisplayed()
            .assertTextEquals("Approval request", status)
            .assert(politeLiveRegion)
            .assertIsNotEnabled()
            .assertHasNoClickAction()
        text("Build Mac").assertDoesNotExist()
        text("Deny").assertDoesNotExist()
        text("Check status").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(icon, checkNotNull(cards.approvals).Card(id, thread).current.statusIcon)
        }
    }

    @Test
    fun forbiddenDecisionClosesReviewUntilAConfirmedReceiptArrives() =
        withMockApiTransport { server, transport ->
            server.enqueueJson(grouped)
            server.enqueue(errorResponse("FORBIDDEN", "Access revoked", 403))
            server.enqueueJson(view("remote.access", "[]", "expired"))
            render(transport)
            compose.openApproval("chat-action-card")
            compose.onApprovalText("Deny").performClick()
            assertLostApproval("Action unavailable", UiR.drawable.okou_ic_circle_alert)
            server.requireRequest("GET", "/api/chat/actions/$id?details=grouped")
            server.requireRequest("POST", "/api/chat/actions/$id/decision")
            assertEquals(2, server.requestCount)

            compose.runOnIdle { check(changes.tryEmit(ChatChanges(resync = true))) }
            compose.waitForCardText("Expired")
            tag("chat-action-card").assertIsEnabled().assertTextContains("Details")
            compose.openApproval("chat-action-card")
            compose.onApprovalText("Expired").assertIsDisplayed()
            text("Check status").assertDoesNotExist()
            text("Deny").assertDoesNotExist()
            assertEquals(3, server.requestCount)
        }

    @Test
    fun reviewAndDurationSurviveTemporaryFailuresButNotAMissingRequest() =
        withMockApiTransport { server, transport ->
            server.enqueueJson(grouped)
            repeat(3) { server.enqueue("{}".toJsonResponse(503).setHeader("Retry-After", 0)) }
            server.enqueue("{}".toJsonResponse(404))
            server.enqueueJson(grouped)
            render(transport)
            compose.openApproval("chat-action-card")
            desc("Access duration").performClick()
            text("Allow for 24 hours").performClick()
            compose.runOnIdle { check(changes.tryEmit(ChatChanges(resync = true))) }
            val notice = "Couldn’t check this request."
            compose.waitForCardText(notice)
            compose.onApprovalText(notice).assert(politeLiveRegion)
            compose
                .onNode(hasText(notice) and inApprovalSheet, useUnmergedTree = true)
                .assertTextColor(okouColors(dark = false).tokens.mutedForeground)
            compose.onApprovalText("Allow for 24 hours").assertIsEnabled()

            compose.runOnIdle { interactive.value = false }
            compose.runOnIdle { interactive.value = true }
            assertLostApproval("Expired", UiR.drawable.okou_ic_hourglass)
            compose.runOnIdle { check(changes.tryEmit(ChatChanges(resync = true))) }
            compose.waitForCardText("Verified request")
            tag(ConversationApprovalSheetTag).assertDoesNotExist()
            compose.openApproval("chat-action-card")
            compose.onApprovalText("Allow for 1 hour").assertIsEnabled()
            repeat(6) { server.requireRequest("GET", "/api/chat/actions/$id?details=grouped") }
            assertEquals(6, server.requestCount)

            // Losing access at submission must close the review without waiting for another GET.
            server.enqueue(errorResponse("NOT_FOUND", "Approval not found", 404))
            server.enqueueJson(grouped)
            compose.onApprovalText("Deny").performClick()
            assertLostApproval("Expired", UiR.drawable.okou_ic_hourglass)
            server.requireRequest("POST", "/api/chat/actions/$id/decision")
            assertEquals(7, server.requestCount)
        }
}

internal class InlineApprovalCardTest : ApprovalCardTestFixture() {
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
            renderCards(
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
                        model(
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
        renderCards(
            content = {
                LazyColumn(Modifier.height(240.dp), state = list) {
                    item { ActionCardMarkdown("/actions/$id", ConversationActionContext(thread)) }
                    items(20) { Spacer(Modifier.height(80.dp)) }
                }
            },
        ) {
            ConversationActionCardStores(
                approvals =
                    model(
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
            renderCards(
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
                ConversationActionCardStores(approvals = model(service, it))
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
}

internal class UnifiedApprovalCardTest : ApprovalCardTestFixture() {
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-w320dp-h640dp", fontScale = 2f)
    fun loadingKeepsItsHeightAndLargeReviewActionsRemainReachable() {
        val loading = SuspendGate()
        withMockApiTransport(
            tokens =
                WorkspaceTokenProvider {
                    loading.hold()
                    "token"
                },
        ) { server, transport ->
            server.enqueueJson(grouped)
            renderCards(
                content = {
                    ActionCardMarkdown("/actions/$id", ConversationActionContext(thread))
                    Spacer(Modifier.size(8.dp).testTag("after-request"))
                },
            ) { scope ->
                ConversationActionCardStores(
                    approvals = model(ApprovalService(transport) {}, scope),
                )
            }
            val next = compose.onNodeWithTag("after-request")
            val top =
                try {
                    compose.waitForCardText("Loading request…")
                    tag("chat-action-card").assertIsNotEnabled().assertHasNoClickAction()
                    next.getUnclippedBoundsInRoot().top
                } finally {
                    loading.release.complete(Unit)
                }
            compose.waitForCardText("Verified request")
            assertEquals(top, next.getUnclippedBoundsInRoot().top)
            compose.openApproval("chat-action-card")
            compose.onApprovalText("Deny").assertIsDisplayed().assertIsEnabled()
            compose.onApprovalText("Allow for 1 hour").assertIsDisplayed().assertIsEnabled()
            desc("Access duration").assertIsDisplayed().assertIsEnabled()
            node(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
                .performSemanticsAction(SemanticsActions.Dismiss)
            waitGone(hasTestTag(ConversationApprovalSheetTag))
            tag("chat-action-card").assertIsNotFocused()
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    @KeyboardInput
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun onlyTheOpeningControlOfTheSecondCopyGetsKeyboardFocus() =
        withMockApiTransport { server, transport ->
            server.enqueueJson(quickApproval)
            copies.value = 2
            render(transport)
            val summaries = compose.onAllNodesWithTag("chat-action-card")
            val details = compose.onAllNodesWithText("Details")
            val allow = compose.onAllNodesWithText("Allow")
            clickBeforeNextFrame(details[1], summaries[0], allow[0])
            compose.onAllNodesWithTag(ConversationApprovalSheetTag).assertCountEquals(1)
            compose.runOnIdle {
                assertFalse(interaction.canAct())
                assertFalse(
                    cards.showMailReview(
                        ConversationCardOverlay.MailReview(MailReviewLink.Single("draft")),
                    ),
                )
                assertFalse(cards.overlays.show(ConversationCardOverlay.MailAuthorization))
            }
            pressDialogBack()
            waitGone(hasTestTag(ConversationApprovalSheetTag))
            details[1].assertIsFocused()
            details[0].assertIsNotFocused()
            clickBeforeNextFrame(summaries[1])
            desc("Close").performSemanticsAction(SemanticsActions.OnClick)
            waitGone(hasTestTag(ConversationApprovalSheetTag))
            summaries[1].assertIsFocused()
            clickBeforeNextFrame(details[1])
            compose.runOnIdle { copies.value = 1 }
            compose.onApprovalText("Only this account").assertExists()
            desc("Close").performSemanticsAction(SemanticsActions.OnClick)
            waitGone(hasTestTag(ConversationApprovalSheetTag))
            details[0].assertIsNotFocused()
            assertEquals(1, server.requestCount)
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun mailAndOtherConversationPanelsBlockOpeningAndInlineDecisions() =
        withMockApiTransport { server, transport ->
            server.enqueueJson(quickApproval)
            render(transport)
            val mail = ConversationCardOverlay.MailReview(MailReviewLink.Single("draft"))
            val open = tag("chat-action-card").clickAction()
            val approve = text("Allow").clickAction()
            compose.runOnIdle {
                assertTrue(cards.showMailReview(mail))
                assertTrue(open())
                assertTrue(approve())
            }
            compose.runOnIdle {
                assertTrue(cards.closeMailReview(mail))
                interaction.usageRunId = "run"
            }
            clickBeforeNextFrame(text("Details"), text("Allow"))
            compose.runOnIdle { interaction.usageRunId = null }
            compose.openApproval("chat-action-card")
            compose.onApprovalText("Allow").assertIsEnabled()
            assertEquals(1, server.requestCount)
        }

    @Test
    fun removingEveryRowKeepsReviewAndOneInFlightDecision() =
        withMockApiTransport { server, transport ->
            val verification = SuspendGate()
            server.enqueueJson(grouped, view("remote.access", "[]", "approved"))
            render(transport) { verification.hold() }
            compose.openApproval("chat-action-card")
            compose.runOnIdle { copies.value = 0 }
            tag("chat-action-card").assertDoesNotExist()
            compose.onApprovalText("Build Mac").assertExists()
            completeOnExit(verification.release) {
                compose.onApprovalText("Allow for 1 hour").performClick()
                compose.runOnIdle {
                    assertTrue(verification.started.isCompleted)
                    copies.value = 1
                }
                tag("chat-action-card").assertIsNotEnabled()
                pressDialogBack()
                compose.onApprovalText("Deny").assertIsNotEnabled()
                desc("Close").assertIsNotEnabled()
                assertEquals(1, server.requestCount)
            }
            compose.waitForCardText("Approved")
            waitGone(hasTestTag(ConversationApprovalSheetTag))
            server.requireRequest("GET", "/api/chat/actions/$id?details=grouped")
            server.requireRequest("POST", "/api/chat/actions/$id/decision")
            assertEquals(2, server.requestCount)
        }

    @Test
    fun switchingChatsRetiresTheReviewEvenWhileItsRowRemainsMounted() =
        withMockApiTransport { server, transport ->
            server.enqueueJson(grouped)
            render(transport)
            compose.runOnIdle { cards.onConversationChanged(thread) }
            compose.openApproval("chat-action-card")
            desc("Access duration").performClick()
            text("Allow for 24 hours").performClick()
            val deny = compose.onApprovalText("Deny").clickAction()
            compose.runOnIdle {
                cards.onConversationChanged("another-chat")
                assertTrue(deny())
            }
            waitGone(hasTestTag(ConversationApprovalSheetTag))
            compose.runOnIdle { cards.onConversationChanged(thread) }
            compose.openApproval("chat-action-card")
            compose.onApprovalText("Allow for 1 hour").assertIsEnabled()
            assertEquals(1, server.requestCount)
        }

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
    fun failedVerificationKeepsTheReviewedDurationAndDenialAvailable() =
        withMockApiTransport { server, transport ->
            server.enqueueJson(grouped, view("remote.access", "[]", "denied"))
            render(transport) { error("Identity check failed") }
            compose.openApproval("chat-action-card")
            desc("Access duration").performClick()
            text("Allow for 24 hours").performClick()
            compose.onApprovalText("Allow for 24 hours").performClick()
            val notice = "Couldn’t verify your identity. Try again."
            compose.waitForCardText(notice)
            compose.onApprovalText(notice).assert(politeLiveRegion)
            compose.onApprovalText("Allow for 24 hours").assertIsEnabled()
            text("Check status").assertDoesNotExist()
            assertEquals(1, server.requestCount)
            compose.onApprovalText("Deny").assertIsEnabled().performClick()
            compose.waitForCardText("Denied")
            waitGone(hasTestTag(ConversationApprovalSheetTag))
            server.requireRequest("GET", "/api/chat/actions/$id?details=grouped")
            server.requireRequest("POST", "/api/chat/actions/$id/decision")
            assertEquals(2, server.requestCount)
        }

    @Test
    fun unsentDenialShowsTheSendErrorAndAllowsRetry() {
        val offline = AtomicBoolean()
        val tokens = WorkspaceTokenProvider {
            if (offline.get()) throw ApiFailure.Network(IOException())
            "token"
        }
        withMockApiTransport(tokens) { server, transport ->
            server.enqueueJson(grouped, view("remote.access", "[]", "denied"))
            render(transport)
            compose.openApproval("chat-action-card")
            offline.set(true)
            compose.onApprovalText("Deny").performClick()
            val notice = "Couldn’t send your decision. Try again."
            compose.waitForCardText(notice)
            compose.onApprovalText(notice).assert(politeLiveRegion)
            text("Couldn’t verify your identity. Try again.").assertDoesNotExist()
            text("Check status").assertDoesNotExist()
            compose.onApprovalText("Allow for 1 hour").assertIsEnabled()
            assertEquals(1, server.requestCount)
            offline.set(false)
            compose.onApprovalText("Deny").assertIsEnabled().performClick()
            compose.waitForCardText("Denied")
            server.requireRequest("GET", "/api/chat/actions/$id?details=grouped")
            server.requireRequest("POST", "/api/chat/actions/$id/decision")
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun replacingTheWorkspaceServiceCancelsVerificationAndClosesTheOldReview() =
        withMockApiTransport { server, transport ->
            server.enqueueJson(grouped, view("remote.access", "[]", "completed"))
            var verifying = false
            val service =
                ApprovalService(transport) {
                    verifying = true
                    try {
                        awaitCancellation()
                    } finally {
                        verifying = false
                    }
                }
            compose.withViewModelStore { owners ->
                fun workspace(service: ApprovalService) =
                    owners.own(
                        "cards",
                        ConversationActionCards.forTesting { scope ->
                            ConversationActionCardStores(approvals = model(service, scope))
                        },
                    )
                val current = mutableStateOf(compose.runOnUiThread { workspace(service) })
                compose.setOkouContent {
                    key(current.value) {
                        CompositionLocalProvider(*conversationActionCardLocals(current.value)) {
                            ReviewContent(links) {
                                ActionCardMarkdown(
                                    "/actions/$id",
                                    ConversationActionContext(thread),
                                )
                            }
                        }
                    }
                }
                compose.openApproval("chat-action-card")
                compose.onApprovalText("Allow for 1 hour").performClick()
                compose.runOnIdle {
                    assertTrue(verifying)
                    current.value =
                        workspace(ApprovalService(transport) { error("Unexpected verification") })
                }
                compose.waitForCardText("Completed")
                compose.runOnIdle { assertFalse(verifying) }
                compose.onNodeWithText("Only this account").assertDoesNotExist()
                repeat(2) { server.requireRequest("GET", "/api/chat/actions/$id?details=grouped") }
                assertEquals(2, server.requestCount)
            }
        }

    @Test
    fun reopeningAReviewRejectsThePreviousDenial() = withMockApiTransport { server, transport ->
        server.enqueueJson(grouped, view("remote.access", "[]", "approved"))
        render(transport) {}
        compose.openApproval("chat-action-card")
        // Deliver the old tap after reopening but before Compose detaches its button.
        clickBeforeNextFrame(
            desc("Close"),
            tag("chat-action-card"),
            compose.onApprovalText("Deny"),
        )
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
    fun resolutionClosesThePendingReviewWithTheVerifiedReceipt() =
        withMockApiTransport { server, transport ->
            server.enqueueJson(grouped, view("remote.access", "[]", "denied"))
            render(transport)
            compose.openApproval("chat-action-card")
            compose.onApprovalText("Deny").assertIsEnabled()
            compose.runOnIdle { check(changes.tryEmit(ChatChanges(resolvedActionIds = setOf(id)))) }
            compose.waitForCardText("Denied")
            waitGone(hasTestTag(ConversationApprovalSheetTag))
            text("Deny").assertDoesNotExist()
            repeat(2) { server.requireRequest("GET", "/api/chat/actions/$id?details=grouped") }
            assertEquals(2, server.requestCount)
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
