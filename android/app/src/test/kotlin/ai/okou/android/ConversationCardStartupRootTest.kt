package ai.okou.android

import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.chat.browserSessionWire
import ai.okou.android.chat.mailDraft
import ai.okou.android.push.NotificationDestination
import ai.okou.android.share.IncomingShare
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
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
    internal val batchReads = AtomicInteger()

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
                        """{"mailDraftId":"$StartupMailId","mailDraft":${Json.encodeToString(mailDraft("Restored draft"))}}""",
                    )
                "/api/mail/batches/$StartupBatchId" -> {
                    batchReads.incrementAndGet()
                    null
                }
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
        val browserFailure = app.getString(R.string.conversation_browser_session_read_failed)
        compose.waitUntilExactlyOneExists(waiting, 5_000)
        compose.onNode(waiting).assertExists()
        compose.onNodeWithTag("browser-session-skeleton", useUnmergedTree = true).assertExists()
        compose.waitUntilNodeCount(hasTestTag("mail-review-skeleton"), 2, 5_000)
        browser.assertHasNoClickAction()
        compose.onNodeWithTag("conversation_unavailable_action_card").assertDoesNotExist()
        compose.onNodeWithText(browserFailure).assertDoesNotExist()
        compose.onNodeWithText(StartupMailUrl).assertDoesNotExist()
        compose.onNodeWithText(StartupBatchUrl).assertDoesNotExist()

        authorize()

        compose.waitUntilExactlyOneExists(hasText("Restored draft"), 5_000)
        compose.waitUntilExactlyOneExists(hasText("Restored browser"), 5_000)
        browser.assertHasClickAction()
        compose.onNode(waiting).assertDoesNotExist()
        compose.onNodeWithTag("conversation_unavailable_action_card").assertDoesNotExist()
        compose.onNodeWithText(browserFailure).assertDoesNotExist()
        compose.onNodeWithText(StartupMailUrl).assertDoesNotExist()
        compose.waitUntilExactlyOneExists(hasText(StartupBatchUrl), 5_000)
        assertEquals(0, app.batchReads.get())
    }

    @Test
    fun incomingShareDismissesTheActiveConnectorAuthorizationSheet() {
        openCachedChat()
        authorize()
        openConnectorAuthorization()

        compose.runOnIdle {
            app.incomingShares.submit(IncomingShare(text = "Shared to a new chat"))
        }

        val input = compose.onNodeWithTag("message_input")
        compose.waitUntilExactlyOneExists(hasText("Shared to a new chat"), 5_000)
        input.assertTextContains("Shared to a new chat")
        compose.onNodeWithTag("connector-sheet").assertDoesNotExist()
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
        val connect = hasText(app.getString(R.string.connector_connect)) and hasClickAction()
        compose.waitUntilExactlyOneExists(connect, 5_000)
        compose.onNode(connect).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("connector-sheet"), 5_000)
    }
}
