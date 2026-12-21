package ai.okou.android

import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.chat.ConnectorAuthorizationCardStore
import ai.okou.android.chat.ConnectorCardPhase
import ai.okou.android.chat.browserSessionWire
import ai.okou.android.feature.browser.R as BrowserR
import ai.okou.android.feature.connectors.R as ConnectorsR
import ai.okou.android.push.NotificationDestination
import ai.okou.android.share.IncomingShare
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val StartupMailId = "aaaaaa00-0000-4000-8000-000000000001"
private const val StartupBatchId = "aaaaaa00-0000-4000-8000-000000000002"
private const val StartupMailUrl = "/mail/drafts/$StartupMailId"
private const val StartupBatchUrl = "/mail/drafts/batch?batch=$StartupBatchId"

class ConversationCardStartupApplication : HeldConversationStartupApplication() {
    internal val cardApi = ChatListApiFixture()
    internal val connectorApi = ConnectorApiFixture(includeGrantExamples = true)

    override val cachedHistoryReply =
        """
        /connectors/$CONNECTOR_MANUAL_EXAMPLE/connect?threadId=$CHAT_PERSONAL

        /browsers/$CHAT_PERSONAL

        $StartupMailUrl

        $StartupBatchUrl
        """
            .trimIndent() + "\n"

    override fun onCreate() {
        connectorService = connectorApi.service
        cardApi.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/chat-threads/$CHAT_PERSONAL/browser" ->
                    jsonResponse(browserSessionWire(name = "Restored browser"))
                "/api/mail/drafts/$StartupMailId" ->
                    jsonResponse(
                        """{"mailDraftId":"$StartupMailId","mailDraft":{"from":"sender@example.com","to":["recipient@example.com"],"cc":[],"bcc":[],"subject":"Restored draft","body":"Review this email before sending.","status":"draft","detailAvailable":true,"attachments":[],"provider":"gmail"}}""",
                    )
                "/api/mail/batches/$StartupBatchId" ->
                    jsonResponse(
                        """{"title":"Restored batch","drafts":[{"mailDraftId":"$StartupMailId","provider":"gmail","status":"draft"}]}""",
                    )
                else -> null
            }
        }
        super.onCreate()
        recordEdit(
            chatEventWire(
                id = "bbbbbb00-0000-4000-8000-000000000001",
                seq = 18,
                thread = CHAT_IN_PROJECT,
                title = "Notification destination",
            ),
        )
    }

    override fun createWorkspaceSession(
        identity: WorkspaceIdentity,
        tokens: WorkspaceTokenProvider,
    ): WorkspaceSession {
        val session = super.createWorkspaceSession(identity, tokens)
        return object : WorkspaceSession by session {
            override val browserSessions = cardApi.service.browserSessions
            override val mailDrafts = cardApi.service.mailDrafts
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = ConversationCardStartupApplication::class,
)
internal class ConversationCardStartupRootTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app
        get() = compose.activity.application as ConversationCardStartupApplication

    @After
    fun close() {
        val application = app
        try {
            compose.activityRule.scenario.close()
        } finally {
            application.authorizationResponse.complete(Unit)
            application.organizationResponse.complete(Unit)
            application.preferencesResponse.complete(Unit)
            application.listResponse.complete(Unit)
            application.projectResponse.complete(Unit)
            application.historyResponse.complete(Unit)
            application.cardApi.close()
            application.connectorApi.close()
            runBlocking { application.chatCache.close() }
        }
    }

    @Test
    fun cachedCardsShowLoadingUntilTheWorkspaceAttachesTheirModels() {
        openCachedChat()
        val waiting = hasTestTag("conversation-action-model-skeleton")
        val browser = compose.onNodeWithTag("browser-session-card")
        val browserTrailing =
            compose.onNode(
                hasTestTag("resource-card-trailing-icon") and
                    hasAnyAncestor(hasTestTag("browser-session-card")),
                useUnmergedTree = true,
            )
        val browserFailure = app.getString(BrowserR.string.conversation_browser_session_read_failed)
        compose.waitUntilExactlyOneExists(waiting, 5_000)
        compose.onNode(waiting).assertExists()
        compose.onNodeWithTag("browser-session-skeleton", useUnmergedTree = true).assertExists()
        compose.waitUntilNodeCount(hasTestTag("mail-review-skeleton"), 2, 5_000)
        browser.assertHasNoClickAction()
        browserTrailing.assertDoesNotExist()
        compose.onNodeWithTag("conversation_unavailable_action_card").assertDoesNotExist()
        compose.onNodeWithText(browserFailure).assertDoesNotExist()
        compose.onNodeWithText(StartupMailUrl).assertDoesNotExist()
        compose.onNodeWithText(StartupBatchUrl).assertDoesNotExist()

        authorize()

        compose.waitUntilExactlyOneExists(hasText("Restored draft"), 5_000)
        compose.waitUntilExactlyOneExists(hasText("Restored batch"), 5_000)
        compose.waitUntilExactlyOneExists(hasText("Restored browser"), 5_000)
        browser.assertHasClickAction()
        browserTrailing.assertExists()
        compose.onNode(waiting).assertDoesNotExist()
        compose.onNodeWithTag("conversation_unavailable_action_card").assertDoesNotExist()
        compose.onNodeWithText(browserFailure).assertDoesNotExist()
        compose.onNodeWithText(StartupMailUrl).assertDoesNotExist()
    }

    @Test
    fun incomingShareHidesTheActiveConnectorReceiptAndLetsItFinish() {
        openCachedChat()
        authorize()
        openConnectorAuthorization()

        val accountRead = CountDownLatch(1)
        app.connectorApi.manualAccountReplyGate = accountRead
        try {
            val inputField =
                hasTestTag("connector-input") and
                    hasContentDescription("Workspace") and
                    hasSetTextAction()
            compose.waitUntilExactlyOneExists(inputField, 5_000)
            compose.onNode(inputField).performTextReplacement("Example workspace")
            val submit =
                hasText(app.getString(ConnectorsR.string.connector_connect)) and
                    hasClickAction() and
                    hasAnyAncestor(hasTestTag("connector-sheet"))
            compose.onNode(submit).performClick()
            compose.waitUntil(5_000) { app.connectorApi.manualAccountReadStarted.count == 0L }

            compose.runOnIdle {
                app.incomingShares.submit(IncomingShare(text = "Shared to a new chat"))
            }

            val input = compose.onNodeWithTag("message_input")
            compose.waitUntilExactlyOneExists(hasText("Shared to a new chat"), 5_000)
            input.assertTextContains("Shared to a new chat")
            compose.onNodeWithTag("connector-sheet").assertDoesNotExist()
            val connector = checkNotNull(compose.runOnIdle { connectorAuthorizations() })
            assertEquals(false, connector.authorizing.value?.presented)
            accountRead.countDown()
            compose.waitUntil(5_000) {
                compose.runOnIdle {
                    connector.authorizing.value == null &&
                        connector.entries.value.values.single().phase == ConnectorCardPhase.Applied
                }
            }
            assertEquals(1, app.connectorApi.manualRequests.get())
        } finally {
            accountRead.countDown()
        }
    }

    @Test
    fun notificationDismissesTheActiveConnectorAuthorizationSheet() {
        openCachedChat()
        authorize()
        openConnectorAuthorization()

        compose.runOnIdle {
            app.notificationTaps.submit(
                NotificationDestination(
                    userId = "user-a",
                    workspaceId = "org-a",
                    threadId = CHAT_IN_PROJECT,
                    runId = HISTORY_RUN,
                    notificationId = "test-notification",
                ),
            )
            app.listResponse.complete(Unit)
        }

        compose.waitUntilExactlyOneExists(hasText("Notification destination"), 5_000)
        compose.onNodeWithText("Notification destination").assertIsDisplayed()
        compose.onNodeWithTag("connector-sheet").assertDoesNotExist()
    }

    @Test
    fun notificationForTheOpenChatDismissesMailReviewAndLeavesItsCardUsable() {
        openCachedChat()
        authorize()
        val draft = hasTestTag("mail-review-card") and hasText("Restored draft")
        compose.waitUntilExactlyOneExists(draft, 5_000)
        compose.onNode(draft).performClick()
        compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()

        compose.runOnIdle {
            app.notificationTaps.submit(
                NotificationDestination(
                    userId = "user-a",
                    workspaceId = "org-a",
                    threadId = CHAT_PERSONAL,
                    runId = HISTORY_RUN,
                    notificationId = "same-chat-notification",
                ),
            )
            app.listResponse.complete(Unit)
        }

        compose.waitUntilDoesNotExist(hasTestTag("mail-review-panel"), 5_000)
        compose.waitUntil(5_000) { app.notificationTaps.pending.value == null }
        compose.onNode(draft).assertIsDisplayed().performClick()
        compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
    }

    private fun connectorAuthorizations(): ConnectorAuthorizationCardStore? {
        val state = ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value
        return state.ready?.actionCards?.connectors?.authorization
            ?: (state.opening as? OpeningWorkspace.Authorized)
                ?.actionCards
                ?.connectors
                ?.authorization
    }

    private fun openCachedChat() {
        val row = hasTestTag("chat_$CHAT_PERSONAL")
        compose.waitUntilExactlyOneExists(row, 5_000)
        compose.onNode(row).performClick()
    }

    private fun authorize() {
        compose.runOnIdle {
            app.authorizationResponse.complete(Unit)
            app.organizationResponse.complete(Unit)
            app.preferencesResponse.complete(Unit)
        }
        compose.waitUntil(5_000) {
            compose.runOnIdle {
                val state =
                    ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value
                state.ready != null || state.opening is OpeningWorkspace.Authorized
            }
        }
    }

    private fun openConnectorAuthorization() {
        val connect =
            hasText(app.getString(ConnectorsR.string.connector_connect)) and hasClickAction()
        compose.waitUntilExactlyOneExists(connect, 5_000)
        compose.onNode(connect).performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("connector-sheet"), 5_000)
    }
}
