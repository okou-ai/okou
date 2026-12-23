package ai.okou.android

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.chat.ChatListSource
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ConnectorAuthorizationCardStore
import ai.okou.android.chat.ConnectorCardPhase
import ai.okou.android.chat.browserSessionWire
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.browser.R as BrowserR
import ai.okou.android.feature.connectors.R as ConnectorsR
import ai.okou.android.foryou.ForYouService
import ai.okou.android.push.NotificationDestination
import ai.okou.android.share.IncomingShare
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CompletableDeferred
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val StartupMailId = "aaaaaa00-0000-4000-8000-000000000001"
private const val StartupBatchId = "aaaaaa00-0000-4000-8000-000000000002"
private const val StartupMailUrl = "/mail/drafts/$StartupMailId"
private const val StartupBatchUrl = "/mail/drafts/batch?batch=$StartupBatchId"

open class ForYouStartupApplication : FreshWorkspaceAccessApplication() {
    internal val feed = ForYouApiFixture()
    internal val cardsRequested = CompletableDeferred<Unit>()
    internal val cardsResponse = CompletableDeferred<Unit>()

    override fun onCreate() {
        forYouService =
            object : ForYouService by feed.service {
                override suspend fun cards() = run {
                    cardsRequested.complete(Unit)
                    cardsResponse.await()
                    feed.service.cards()
                }
            }
        super.onCreate()
    }
}

open class EmptyForYouStartupApplication : ForYouStartupApplication() {
    override val seedChats = false

    override fun onCreate() {
        projectResponse = CompletableDeferred()
        super.onCreate()
    }
}

class NetworkForYouStartupApplication : EmptyForYouStartupApplication() {
    override fun onCreate() {
        recordEdit(chatEventWire())
        super.onCreate()
    }
}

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
                        """{"mailDraftId":"$StartupMailId","mailDraft":{"from":"sender@example.com","to":["recipient@example.com"],"cc":[],"bcc":[],"subject":"Restored draft","body":"Review this email before sending.","status":"draft","detailAvailable":true,"attachments":[{"filename":"notes.txt","contentType":"text/plain","size":16,"partId":"1"}],"provider":"gmail"}}""",
                    )
                "/api/mail/drafts/$StartupMailId/attachments/1" ->
                    MockResponse().setBody("Attachment notes")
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
    application = ForYouStartupApplication::class,
)
internal class ForYouStartupRootTest : PendingWorkspaceStartupFixture() {
    private val forYouApp
        get() = app as ForYouStartupApplication

    private val cardApp
        get() = app as ConversationCardStartupApplication

    private val entry
        get() = tag("for_you_entry")

    override fun extraCleanup(application: PendingWorkspaceApplication): List<() -> Unit> =
        when (application) {
            is ForYouStartupApplication -> listOf { application.feed.close() }
            is ConversationCardStartupApplication ->
                listOf({ application.cardApi.close() }, { application.connectorApi.close() })
            else -> emptyList()
        }

    private fun showSwitchFailureBeforeAuthorization(hostTag: String): String {
        tapUnavailableWorkspaceNotification()
        val failure = str(R.string.auth_switch_workspace_failed)
        waitExists(hasText(failure) and hasAnyAncestor(hasTestTag(hostTag)))
        text(failure).assertIsDisplayed()
        assertTrue(!forYouApp.authorizationResponse.isCompleted)
        return failure
    }

    @Test
    fun leavingTheCachedInboxDismissesTheSwitchFailure() {
        assertEntryAboveChat()
        val failure = showSwitchFailureBeforeAuthorization("chat_list_feedback")
        entry.performClick()
        waitDesc(str(R.string.for_you_loading))
        text(failure).assertDoesNotExist()
    }

    @Test
    fun authorizingTheCachedInboxKeepsTheSwitchFailureDeadline() {
        assertEntryAboveChat()
        assertSwitchFailureDeadlineAcrossAuthorization("chat_list_feedback")
    }

    @Test
    fun authorizingTheCachedConversationKeepsTheSwitchFailureDeadline() {
        openCachedChat()
        waitTag("conversation")
        assertSwitchFailureDeadlineAcrossAuthorization("conversation_feedback")
    }

    @Test
    fun authorizingTheDraftKeepsTheSwitchFailureDeadline() {
        assertEntryAboveChat()
        node(hasText("New chat") and hasClickAction()).performClick()
        waitTag("message_input")
        assertSwitchFailureDeadlineAcrossAuthorization("conversation_feedback")
    }

    private fun assertSwitchFailureDeadlineAcrossAuthorization(hostTag: String) {
        val failure = showSwitchFailureBeforeAuthorization(hostTag)
        advance(2_000)
        compose.runOnIdle { forYouApp.authorizationResponse.complete(Unit) }
        compose.waitUntil(10_000) { forYouApp.listRequested.isCompleted }
        node(hasText(failure) and hasAnyAncestor(hasTestTag(hostTag))).assertIsDisplayed()
        advance(3_500)
        text(failure).assertDoesNotExist()
    }

    @Test
    fun cachedInboxOpensTheFeedSkeletonBeforeAccessVerification() {
        assertEntryAboveChat()
        entry.performClick()
        val loading = str(R.string.for_you_loading)
        waitDesc(loading)
        desc(loading).assertIsDisplayed()
        assertTrue(
            !forYouApp.authorizationResponse.isCompleted && !forYouApp.cardsRequested.isCompleted,
        )

        compose.runOnIdle { forYouApp.authorizationResponse.complete(Unit) }
        compose.waitUntil(10_000) { forYouApp.cardsRequested.isCompleted }
        desc(loading).assertIsDisplayed()
        compose.runOnIdle { forYouApp.cardsResponse.complete(Unit) }
        waitExists(hasText(FIRST_SUGGESTION_TITLE))
        text(FIRST_SUGGESTION_TITLE).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h400dp")
    fun firstReadFailureRecoversByReopeningFromInbox() {
        forYouApp.feed.cardsFailureStatus = 400
        openFeedWithAccess()
        val heading = str(R.string.for_you_read_failed)
        waitExists(hasText(heading))
        val headingNode = text(heading).assertIsDisplayed()
        val artwork = tag("content-read-failure-illustration").assertIsDisplayed()
        val topBar = text(str(R.string.for_you)).assertIsDisplayed()
        val rootBounds = compose.onRoot().bounds()
        val artBounds = artwork.bounds()
        val headingBounds = headingNode.bounds()
        val topBarBounds = topBar.bounds()
        assertTrue(artBounds.top >= topBarBounds.bottom)
        assertTrue(headingBounds.bottom <= rootBounds.bottom)
        assertTrue(
            "Viewport layout places failure artwork with a 2:3 vertical split",
            artBounds.top - topBarBounds.bottom < rootBounds.bottom - headingBounds.bottom,
        )
        text(str(UiR.string.okou_retry)).assertDoesNotExist()

        desc(str(UiR.string.okou_back)).performClick()
        entry.assertIsDisplayed().assertIsEnabled()
        forYouApp.feed.cardsFailureStatus = null
        entry.performClick()

        waitExists(hasText(FIRST_SUGGESTION_TITLE))
        text(FIRST_SUGGESTION_TITLE).assertIsDisplayed()
        text(heading).assertDoesNotExist()
    }

    @Test
    fun failedRefreshOnReentryKeepsTheSelectedCard() {
        openFeedWithAccess()
        waitExists(hasText(FIRST_SUGGESTION_TITLE))
        desc(str(R.string.for_you_next)).performClick()
        waitExists(hasText(NEXT_SUGGESTION_TITLE))
        desc(str(UiR.string.okou_back)).performClick()
        entry.assertIsDisplayed().assertIsEnabled()
        forYouApp.feed.cardsFailureStatus = 400
        entry.performClick()

        val message = str(R.string.for_you_read_failed)
        waitExists(hasText(message))
        text(message).assertIsDisplayed()
        text(NEXT_SUGGESTION_TITLE).assertIsDisplayed()
    }

    @Test
    fun busyCardActionShowsOverlayProgressIndicator() {
        openFeedWithAccess()
        waitExists(hasText(FIRST_SUGGESTION_TITLE))
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        forYouApp.feed.beforeFeedback = {
            started.countDown()
            release.await()
        }
        val progress = desc(str(R.string.for_you_action_processing))
        progress.assertDoesNotExist()
        releaseLatches(release) {
            text(str(R.string.for_you_later)).performScrollTo().performClick()
            compose.waitUntil(10_000) { started.count == 0L }
            waitDesc(str(R.string.for_you_action_processing))
            progress.assertIsDisplayed()
        }
        waitExists(hasText(NEXT_SUGGESTION_TITLE))
        advance(300L)
        progress.assertDoesNotExist()
    }

    private fun openFeedWithAccess() {
        waitTag("for_you_entry")
        entry.performClick()
        compose.runOnIdle {
            forYouApp.authorizationResponse.complete(Unit)
            forYouApp.cardsResponse.complete(Unit)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun cachedEntryRemainsClickableDuringNetworkRefresh() {
        assertEntryAboveChat()
        compose.runOnIdle { forYouApp.authorizationResponse.complete(Unit) }
        compose.waitUntil(10_000) { forYouApp.listRequested.isCompleted }
        assertEntryAboveChat()
        assertTrue(
            !forYouApp.listResponse.isCompleted && !forYouApp.preferencesResponse.isCompleted,
        )
        entry.performClick()
        compose.waitUntil(10_000) { forYouApp.cardsRequested.isCompleted }
    }

    @Test
    fun deniedAccessRetiresTheOpenFeedBeforeItCanReadRecommendations() {
        assertEntryAboveChat()
        entry.performClick()
        val loading = str(R.string.for_you_loading)
        waitDesc(loading)
        compose.runOnIdle {
            forYouApp.authorizationResponse.completeExceptionally(ApiFailure.Unauthenticated())
        }
        val removed = str(R.string.auth_access_removed)
        waitExists(hasText(removed))
        entry.assertDoesNotExist()
        desc(loading).assertDoesNotExist()
        assertTrue(!forYouApp.cardsRequested.isCompleted)
    }

    @Test
    @Config(application = NetworkForYouStartupApplication::class)
    fun firstNetworkRowsRevealTheEntryAtTheTopOfTheLoadingInbox() {
        awaitInitialListSkeleton()
        compose.runOnIdle { forYouApp.listResponse.complete(Unit) }
        assertEntryAboveChat()
        assertTrue(
            !forYouApp.preferencesResponse.isCompleted && !forYouApp.cardsRequested.isCompleted,
        )
    }

    @Test
    @Config(application = EmptyForYouStartupApplication::class)
    fun emptyInboxKeepsTheEntryHiddenUntilProjectsConfirmEmptiness() {
        awaitInitialListSkeleton()
        compose.runOnIdle { forYouApp.listResponse.complete(Unit) }
        compose.waitUntil(10_000) {
            (sessionOpening() as? OpeningWorkspace.Authorized)?.chats?.uiState?.value?.source ==
                ChatListSource.Network
        }
        val empty = str(R.string.chat_empty)
        entry.assertDoesNotExist()
        text(empty).assertDoesNotExist()
        compose.runOnIdle { forYouApp.projectResponse.complete(Unit) }
        waitExists(hasText(empty))
        entry.assertIsDisplayed().assertIsEnabled()
        text(empty).assertIsDisplayed()
    }

    @Test
    @Config(application = ConversationCardStartupApplication::class)
    fun cachedCardsShowLoadingUntilTheWorkspaceAttachesTheirModels() {
        openCachedChat()
        val waiting = hasTestTag("conversation-action-model-skeleton")
        val browser = tag("browser-session-card")
        val browserTrailing =
            node(
                hasTestTag("resource-card-trailing-icon") and
                    hasAnyAncestor(hasTestTag("browser-session-card")),
                useUnmergedTree = true,
            )
        val browserFailure = str(BrowserR.string.conversation_browser_session_read_failed)
        waitExists(waiting, 5_000)
        node(waiting).assertExists()
        tag("browser-session-skeleton", useUnmergedTree = true).assertExists()
        compose.waitUntilNodeCount(hasTestTag("mail-review-skeleton"), 2, 5_000)
        browser.assertHasNoClickAction()
        browserTrailing.assertDoesNotExist()
        tag("conversation_unavailable_action_card").assertDoesNotExist()
        text(browserFailure).assertDoesNotExist()
        text(StartupMailUrl).assertDoesNotExist()
        text(StartupBatchUrl).assertDoesNotExist()

        authorizeCards()

        waitExists(hasText("Restored draft"), 5_000)
        waitExists(hasText("Restored batch"), 5_000)
        waitExists(hasText("Restored browser"), 5_000)
        browser.assertHasClickAction()
        browserTrailing.assertExists()
        node(waiting).assertDoesNotExist()
        tag("conversation_unavailable_action_card").assertDoesNotExist()
        text(browserFailure).assertDoesNotExist()
        text(StartupMailUrl).assertDoesNotExist()
    }

    @Test
    @Config(application = ConversationCardStartupApplication::class)
    fun incomingShareHidesTheActiveConnectorReceiptAndLetsItFinish() {
        openCachedChat()
        authorizeCards()
        openConnectorAuthorization()

        val accountRead = CountDownLatch(1)
        cardApp.connectorApi.manualAccountReplyGate = accountRead
        releaseLatches(accountRead) {
            val inputField =
                hasTestTag("connector-input") and
                    hasContentDescription("Workspace") and
                    hasSetTextAction()
            waitExists(inputField, 5_000)
            node(inputField).performTextReplacement("Example workspace")
            val submit =
                hasText(str(ConnectorsR.string.connector_connect)) and
                    hasClickAction() and
                    hasAnyAncestor(hasTestTag("connector-sheet"))
            node(submit).performClick()
            compose.waitUntil(5_000) { cardApp.connectorApi.manualAccountReadStarted.count == 0L }

            compose.runOnIdle {
                cardApp.incomingShares.submit(IncomingShare(text = "Shared to a new chat"))
            }

            val input = tag("message_input")
            waitExists(hasText("Shared to a new chat"), 5_000)
            input.assertTextContains("Shared to a new chat")
            tag("connector-sheet").assertDoesNotExist()
            val connector = checkNotNull(connectorAuthorizations())
            assertEquals(false, connector.authorizing.value?.presented)
            accountRead.countDown()
            waitIdle(5_000) {
                connector.authorizing.value == null &&
                    connector.entries.value.values.single().phase == ConnectorCardPhase.Applied
            }
            assertEquals(1, cardApp.connectorApi.manualRequests.get())
        }
    }

    @Test
    @Config(application = ConversationCardStartupApplication::class)
    fun notificationDismissesTheActiveConnectorAuthorizationSheet() {
        openCachedChat()
        authorizeCards()
        openConnectorAuthorization()

        compose.runOnIdle {
            cardApp.notificationTaps.submit(
                NotificationDestination(
                    userId = "user-a",
                    workspaceId = "org-a",
                    threadId = CHAT_IN_PROJECT,
                    runId = HISTORY_RUN,
                    notificationId = "test-notification",
                ),
            )
            cardApp.listResponse.complete(Unit)
        }

        waitExists(hasText("Notification destination"), 5_000)
        text("Notification destination").assertIsDisplayed()
        tag("connector-sheet").assertDoesNotExist()
    }

    @Test
    @Config(application = ConversationCardStartupApplication::class)
    fun switchFailureAppearsInTheAttachmentViewerAndRetiresOnReturnToMail() {
        openCachedChat()
        authorizeCards()
        val draft = hasTestTag("mail-review-card") and hasText("Restored draft")
        waitExists(draft, 5_000)
        node(draft).performClick()
        waitExists(hasText("notes.txt"))
        text("notes.txt").performScrollTo().performClick()
        waitExists(hasText("Attachment notes"))

        tapUnavailableWorkspaceNotification()
        val failure = str(R.string.auth_switch_workspace_failed)
        waitExists(hasText(failure) and hasAnyAncestor(hasTestTag("artifact_action_feedback")))
        text(failure).assertIsDisplayed()
        node(hasContentDescription("Back") and hasAnyAncestor(hasTestTag("artifact_image_toolbar")))
            .performClick()
        waitGone(hasTestTag("artifact_image_toolbar"))
        tag("mail-review-panel").assertIsDisplayed()
        text(failure).assertDoesNotExist()
    }

    @Test
    @Config(application = ConversationCardStartupApplication::class)
    fun notificationForTheOpenChatDismissesMailReviewAndLeavesItsCardUsable() {
        openCachedChat()
        authorizeCards()
        val draft = hasTestTag("mail-review-card") and hasText("Restored draft")
        waitExists(draft, 5_000)
        node(draft).performClick()
        tag("mail-review-panel").assertIsDisplayed()

        tapUnavailableWorkspaceNotification()
        val failure = str(R.string.auth_switch_workspace_failed)
        waitExists(hasText(failure) and hasAnyAncestor(hasTestTag("mail-review-panel")))
        text(failure).assertIsDisplayed()
        tag("conversation_feedback").assertDoesNotExist()

        compose.runOnIdle {
            cardApp.notificationTaps.submit(
                NotificationDestination(
                    userId = "user-a",
                    workspaceId = "org-a",
                    threadId = CHAT_PERSONAL,
                    runId = HISTORY_RUN,
                    notificationId = "same-chat-notification",
                ),
            )
            cardApp.listResponse.complete(Unit)
        }

        waitGone(hasTestTag("mail-review-panel"), 5_000)
        compose.waitUntil(5_000) { cardApp.notificationTaps.pending.value == null }
        text(failure).assertDoesNotExist()
        node(draft).assertIsDisplayed().performClick()
        tag("mail-review-panel").assertIsDisplayed()
    }

    private fun awaitInitialListSkeleton() {
        compose.runOnIdle { forYouApp.authorizationResponse.complete(Unit) }
        compose.waitUntil(10_000) {
            (sessionOpening() as? OpeningWorkspace.Authorized)?.chats?.uiState?.value?.listPhase ==
                ChatReadPhase.Loading
        }
        val loading = str(R.string.chat_loading)
        waitDesc(loading)
        entry.assertDoesNotExist()
    }

    private fun assertEntryAboveChat() {
        val chatTag = "chat_$CHAT_PERSONAL"
        waitTag(chatTag)
        entry.assertIsDisplayed().assertIsEnabled()
        val chat = tag(chatTag).assertIsDisplayed()
        assertTrue(entry.bounds().top < chat.bounds().top)
    }

    private fun sessionOpening() = sessionState().opening

    private fun connectorAuthorizations(): ConnectorAuthorizationCardStore? {
        val state = sessionState()
        return state.ready?.actionCards?.connectors?.authorization
            ?: (state.opening as? OpeningWorkspace.Authorized)
                ?.actionCards
                ?.connectors
                ?.authorization
    }

    private fun openCachedChat() {
        val row = hasTestTag("chat_$CHAT_PERSONAL")
        waitExists(row, 5_000)
        node(row).performClick()
    }

    private fun authorizeCards() {
        compose.runOnIdle {
            cardApp.authorizationResponse.complete(Unit)
            cardApp.organizationResponse.complete(Unit)
            cardApp.preferencesResponse.complete(Unit)
        }
        compose.waitUntil(5_000) {
            val state = sessionState()
            state.ready != null || state.opening is OpeningWorkspace.Authorized
        }
    }

    private fun openConnectorAuthorization() {
        val connect = hasText(str(ConnectorsR.string.connector_connect)) and hasClickAction()
        waitExists(connect, 5_000)
        node(connect).performScrollTo().performClick()
        waitTag("connector-sheet", 5_000)
    }
}
