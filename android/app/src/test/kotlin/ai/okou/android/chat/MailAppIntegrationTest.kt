package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.CONNECTOR_GMAIL_ACCOUNT
import ai.okou.android.FixtureHttpsServer
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.connectors.ConnectorAuthorization
import ai.okou.android.connectors.ConnectorBrandIcon
import ai.okou.android.connectors.ConnectorResult
import ai.okou.android.releaseLatches
import ai.okou.android.withKeyboardInput
import android.os.Looper
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class MailAppIntegrationTest : MailAppPanelFixture() {
    private val mailCard = hasTestTag("mail-review-card")
    private val batchRow = hasTestTag("mail-review-batch-row")
    private val inPanel = hasAnyAncestor(hasTestTag("mail-review-panel"))
    private val connectorSheet = hasTestTag("connector-sheet")
    private val inSheet = hasAnyAncestor(connectorSheet)

    private fun node(matcher: SemanticsMatcher) = compose.onNode(matcher)

    private fun text(label: String) = compose.onNodeWithText(label)

    private fun waitNode(matcher: SemanticsMatcher, timeoutMs: Long = 10_000) =
        compose.waitUntilAtLeastOneExists(matcher, timeoutMs)

    private fun waitDisplayed(matcher: SemanticsMatcher, timeoutMs: Long = 10_000) =
        waitNode(matcher, timeoutMs).also { node(matcher).assertIsDisplayed() }

    private fun waitIdle(timeoutMs: Long = 5_000, condition: () -> Boolean) =
        compose.waitUntil(timeoutMs) { compose.runOnIdle(condition) }

    private fun assertTextNotShown(vararg labels: String) = labels.forEach {
        compose.onNodeWithText(it).assertDoesNotExist()
    }

    @Test
    fun markdownPromotesStandaloneDraftAndBatchCardsWhileKeepingInlineAndListLinksClickable() =
        withMailFixture(batchEnabled = true) {
            compose.waitUntilNodeCount(mailCard, 2, 10_000)
            waitNode(hasText("Release campaign"))
            compose.onAllNodes(mailCard).assertCountEquals(2)

            text("Read the inline draft here.").performFirstLinkClick()
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
            text("Review this email before sending.").assertIsDisplayed()
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithTag("mail-review-panel").assertDoesNotExist()

            text("In a list").performFirstLinkClick()
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
            text("Review this email before sending.").assertIsDisplayed()
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithTag("mail-review-panel").assertDoesNotExist()

            openBatch()
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
            waitNode(hasText("Quarterly follow-up"))
        }

    @Test
    fun disabledBatchFallsBackToClickableMarkdownLink() =
        withMailFixture(batchEnabled = false) { fixture ->
            waitNode(hasText("Release review"))
            waitNode(hasText("Release campaign"))
            compose.onAllNodes(mailCard).assertCountEquals(1)
            text("Release campaign").performFirstLinkClick()
            compose.onNodeWithTag("mail-review-panel").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(
                    listOf(
                        "${BuildConfig.WEB_ORIGIN.trimEnd('/')}/mail/drafts/batch?batch=$mailBatchId",
                    ),
                    fixture.externalLinks,
                )
            }
        }

    @Test
    fun unavailableStoredBatchFallsBackToClickableMarkdownLink() =
        withMailFixture(
            batchEnabled = true,
            batchFailure = ApiFailure.Http(404, null, null, null),
        ) { fixture ->
            compose.waitUntil(10_000) { fixture.model.isBatchUnavailable(mailBatchId) }
            waitNode(hasText("Release campaign"))
            compose.onAllNodes(mailCard).assertCountEquals(1)
            text("Release campaign").performFirstLinkClick()
            compose.onNodeWithTag("mail-review-panel").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(
                    listOf(
                        "${BuildConfig.WEB_ORIGIN.trimEnd('/')}/mail/drafts/batch?batch=$mailBatchId",
                    ),
                    fixture.externalLinks,
                )
            }
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun providerMarkRendersConnectorBrandIconThroughHistoryMarkdown() {
        val paths = CopyOnWriteArrayList<String>()
        FixtureHttpsServer().use { transport ->
            transport.server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        paths += request.path.orEmpty()
                        return MockResponse()
                            .setHeader("Content-Type", "image/png")
                            .setBody(Buffer().write(mailDiagramPng()))
                    }
                }
            transport.server.start()
            val iconUrl = transport.server.url("/gmail-provider-mark.png")
            withMailFixture(
                batchEnabled = false,
                providerMark = {
                    ConnectorMailProviderMark(ConnectorBrandIcon(iconUrl, false, 1f))
                },
            ) {
                waitNode(hasText("Release review"))
                compose.waitUntil(10_000) {
                    compose.runOnIdle {
                        shadowOf(Looper.getMainLooper()).idle()
                        "/gmail-provider-mark.png" in paths
                    }
                }
            }
        }
    }

    @Test
    fun reconnectTargetsTheDraftAccountEvenWhenAnotherAccountIsDefault() {
        val defaultId = "10000000-0000-4000-8000-000000000014"
        withConnectorAuthorization({
            it.addAccount("gmail", CONNECTOR_GMAIL_ACCOUNT, "Draft mailbox")
            it.addAccount("gmail", defaultId, "Default mailbox")
            it.selectDefaultAccount(defaultId)
        }) { _, authorization ->
            withMailFixture(false, reconnectDraft(), authorization) {
                compose.onNodeWithTag("mail-review-card").performClick()
                text("Reconnect").performClick()
                waitDisplayed(hasText("Draft mailbox") and inSheet)
                assertTextNotShown("Default mailbox", "Send")
            }
        }
    }

    @Test
    fun queuedDraftRequiringReconnectShowsReconnectInsteadOfQueuedDetail() =
        withConnectorAuthorization({
            it.addAccount("gmail", CONNECTOR_GMAIL_ACCOUNT, "Draft mailbox")
        }) { _, authorization ->
            withMailFixture(true, reconnectDraft(MailDraftStatus.QUEUED, false), authorization) {
                waitDisplayed(mailCard and hasText("Reconnect required"))
                openBatch()
                node(batchRow and hasText("Reconnect required")).assertIsDisplayed().performClick()
                node(hasText("Reconnect required") and inPanel).assertIsDisplayed()
                text("Reconnect").assertIsDisplayed()
                text("Check status").assertIsDisplayed()
                text("Draft details are unavailable.").performScrollTo().assertIsDisplayed()
                assertTextNotShown(
                    "Queued to send shortly. Status updates automatically once sent.",
                    "Send",
                    "Delete",
                )
            }
        }

    @Test
    fun staleReconnectDraftDoesNotOverrideQueuedBatchStatusWhileRefreshing() =
        withConnectorAuthorization({
            it.addAccount("gmail", CONNECTOR_GMAIL_ACCOUNT, "Draft mailbox")
        }) { _, authorization ->
            val release = CompletableDeferred<Unit>()
            withMailFixture(
                true,
                reconnectDraft(detail = false),
                authorization,
                onFinally = { release.complete(Unit) },
            ) { fixture ->
                openBatch()
                val row = batchRow and hasText("Reconnect required")
                waitNode(row)
                node(row).performClick()
                text("Reconnect").assertIsDisplayed()
                compose.runOnIdle {
                    fixture.firstDraftReadGate = release
                    fixture.setFirstDraft(mailDraft().copy(status = MailDraftStatus.QUEUED))
                    fixture.invalidateFirstDraft()
                }
                waitNode(hasText("Queued") and inPanel)
                text("Queued to send shortly. Status updates automatically once sent.")
                    .assertIsDisplayed()
                text("Check status").assertIsDisplayed()
                assertTextNotShown("Reconnect", "Send")
                release.complete(Unit)
                waitNode(hasText("Review this email before sending."))
                node(hasText("Queued") and inPanel).assertIsDisplayed()
                assertTextNotShown("Send")
            }
        }

    @Test
    fun mailReconnectKeepsItsReceiptAcrossStopAndReviewTeardown() =
        withConnectorAuthorization { connectors, authorization ->
            val repaired = mailDraft()
            val draft = repaired.copy(accessStatus = MailDraftAccessStatus.RECONNECT)
            val holdAccountRead = CountDownLatch(1)
            withMailFixture(false, draft, authorization, mount = false) { fixture ->
                val navigation =
                    CoroutineScope(Dispatchers.Unconfined).launch {
                        authorization.uiState.first {
                            it.action?.result == ConnectorResult.Authorized
                        }
                        fixture.model.hideReconnect(firstMailId)
                    }
                try {
                    content(fixture)
                    compose.onNodeWithTag("mail-review-card").performClick()
                    text("Reconnect").performClick()
                    compose.waitUntilExactlyOneExists(connectorSheet, 5_000)
                    waitIdle { authorization.uiState.value.canChangeAccounts }
                    compose.runOnIdle {
                        authorization.startAuthorization(null, "oauth", emptyMap())
                    }
                    waitIdle {
                        val action = authorization.uiState.value.action
                        action?.authorization is ConnectorAuthorization.Browser && !action.busy
                    }
                    compose.runOnIdle {
                        connectors.authorizeGmail()
                        connectors.accountsReplyGate = holdAccountRead
                        authorization.openBrowser { true }
                        authorization.checkAuthorization()
                    }
                    waitIdle { authorization.uiState.value.action?.reconciling == true }
                    val scenario = compose.activityRule.scenario
                    scenario.moveToState(Lifecycle.State.CREATED)
                    val mainLooper = shadowOf(Looper.getMainLooper())
                    connectors.failAccountReads = true
                    holdAccountRead.countDown()
                    compose.waitUntil(5_000) {
                        mainLooper.idle()
                        authorization.uiState.value.action?.busy == false
                    }
                    connectors.failAccountReads = false
                    mainLooper.idleFor(3, TimeUnit.SECONDS)
                    val pending = checkNotNull(authorization.uiState.value.action)
                    assertTrue(pending.reconciling)
                    assertFalse(pending.busy)
                    scenario.onActivity { assertFalse(fixture.model.closeReconnect(firstMailId)) }
                    val finalRead = CountDownLatch(1)
                    connectors.accountsReplyGate = finalRead
                    releaseLatches(finalRead) {
                        scenario.moveToState(Lifecycle.State.RESUMED)
                        node(hasText("Cancel") and inSheet).assertIsNotEnabled()
                        compose.runOnIdle {
                            fixture.setFirstDraft(repaired)
                            fixture.showReview = false
                        }
                        compose.waitUntilDoesNotExist(connectorSheet, 5_000)
                        assertEquals(false, fixture.model.reconnect.value?.presented)
                    }
                    waitIdle {
                        fixture.model.reconnect.value == null &&
                            fixture.model.state.value[firstMailId]?.draft == repaired
                    }
                    compose.runOnIdle { fixture.showReview = true }
                    waitNode(hasText("Send") and hasClickAction(), 5_000)
                    node(connectorSheet).assertDoesNotExist()
                } finally {
                    navigation.cancel()
                    holdAccountRead.countDown()
                }
            }
        }

    @Test
    fun closingReconnectSheetRestoresKeyboardFocusToReconnectButton() = compose.withKeyboardInput {
        withConnectorAuthorization({
            it.addAccount("gmail", CONNECTOR_GMAIL_ACCOUNT, "Draft mailbox")
        }) { _, authorization ->
            withMailFixture(false, reconnectDraft(), authorization, keyboard = true) {
                compose.onNodeWithTag("mail-review-card").performClick()
                val reconnectButton = node(hasText("Reconnect") and hasClickAction() and inPanel)
                reconnectButton.assertIsDisplayed().performClick()
                waitNode(hasText("Draft mailbox") and inSheet)
                node(hasText("Cancel") and inSheet).performClick()
                compose.waitUntil(5_000) {
                    compose.onAllNodes(inSheet).fetchSemanticsNodes().isEmpty()
                }
                reconnectButton.assertIsFocused()
            }
        }
    }

    @Test
    fun closingReconnectSheetAfterDraftDeletedSkipsUnattachedFocusRestore() =
        compose.withKeyboardInput {
            withConnectorAuthorization({
                it.addAccount("gmail", CONNECTOR_GMAIL_ACCOUNT, "Draft mailbox")
            }) { _, authorization ->
                withMailFixture(false, reconnectDraft(), authorization, keyboard = true) { fixture
                    ->
                    compose.onNodeWithTag("mail-review-card").performClick()
                    val reconnectButton =
                        node(hasText("Reconnect") and hasClickAction() and inPanel)
                    reconnectButton.assertIsDisplayed().performClick()
                    waitNode(hasText("Draft mailbox") and inSheet)

                    compose.runOnIdle {
                        fixture.setFirstDraft(reconnectDraft(status = MailDraftStatus.DELETED))
                        fixture.invalidateFirstDraft()
                    }
                    node(hasText("Cancel") and inSheet).performClick()
                    compose.waitUntil(5_000) {
                        compose.onAllNodes(inSheet).fetchSemanticsNodes().isEmpty()
                    }
                    waitNode(hasText("Deleted") and inPanel)
                    node(hasText("Reconnect") and hasClickAction() and inPanel).assertDoesNotExist()
                }
            }
        }
}
