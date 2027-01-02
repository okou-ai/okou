package ai.okou.android

import ai.okou.android.api.*
import ai.okou.android.auth.*
import ai.okou.android.chat.*
import ai.okou.android.feature.browser.R as BrowserR
import ai.okou.android.feature.foryou.R as ForYouR
import ai.okou.android.feature.workspaceselection.R as SelectionR
import ai.okou.android.foryou.ForYouService
import androidx.compose.ui.test.*
import kotlinx.coroutines.CompletableDeferred
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

private const val StartupMailId = "aaaaaa00-0000-4000-8000-000000000001"
private const val StartupBatchId = "aaaaaa00-0000-4000-8000-000000000002"
private const val MailAction = "aaaaaa00-0000-4000-8000-000000000003"
private const val BatchAction = "aaaaaa00-0000-4000-8000-000000000004"
private const val StartupMailUrl = "/actions/$MailAction"
private const val StartupBatchUrl = "/actions/$BatchAction"

private fun startupReview(actionId: String, arguments: String) =
    """{"schemaVersion":1,"actionId":"$actionId","threadId":"$CHAT_PERSONAL",
        "request":{"actionType":"email.review","arguments":$arguments},"continued":false,
        "status":"pending","dialog":{"title":"Review emails","description":"Check the recipients",
           "reviewRequired":true,"details":[],"actions":[{"id":"review"}]}}"""
        .toJsonResponse()

open class ForYouStartupApplication : FreshWorkspaceAccessApplication() {
    internal val feed = ForYouApiFixture()
    internal val cardsRequested = CompletableDeferred<Unit>()
    internal val cardsResponse = CompletableDeferred<Unit>()

    override fun onCreate() {
        forYouService =
            object : ForYouService by feed.service {
                override suspend fun cards() = run {
                    cardsRequested.signalAndAwait { cardsResponse.await() }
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

class ConversationCardStartupApplication : HeldConversationStartupApplication() {
    internal val cardApi = ChatListApiFixture()
    internal val connectorApi = ConnectorApiFixture(includeGrantExamples = true)
    override val cachedHistoryReply =
        """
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
                    browserSessionWire(name = "Restored browser").toJsonResponse()
                "/api/chat/actions/$MailAction" ->
                    startupReview(MailAction, """{"draftId":"$StartupMailId"}""")
                "/api/chat/actions/$BatchAction" ->
                    startupReview(BatchAction, """{"batchId":"$StartupBatchId"}""")
                "/api/mail/drafts/$StartupMailId" ->
                    """{"mailDraftId":"$StartupMailId","mailDraft":{"from":"sender@example.com","to":["recipient@example.com"],"cc":[],"bcc":[],"subject":"Restored draft","body":"Review this email before sending.","status":"draft","detailAvailable":true,"attachments":[{"filename":"notes.txt","contentType":"text/plain","size":16,"partId":"1"}],"provider":"gmail"}}"""
                        .toJsonResponse()
                "/api/mail/drafts/$StartupMailId/attachments/1" ->
                    MockResponse().setBody("Attachment notes")
                "/api/mail/batches/$StartupBatchId" ->
                    """{"title":"Restored batch","drafts":[{"mailDraftId":"$StartupMailId","provider":"gmail","status":"draft"}]}"""
                        .toJsonResponse()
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
            override val approvals = cardApi.service.approvals
        }
    }
}

@Config(application = ForYouStartupApplication::class)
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
        val failure = str(SelectionR.string.auth_switch_workspace_failed)
        waitExists(hasText(failure) and inTag(hostTag))
        text(failure).assertIsDisplayed()
        assertTrue(!forYouApp.authorizationResponse.isCompleted)
        return failure
    }

    @Test
    fun leavingTheCachedInboxDismissesTheSwitchFailure() {
        assertEntryAboveChat()
        val failure = showSwitchFailureBeforeAuthorization("chat_list_feedback")
        entry.clickAndExpect { waitDesc(str(ForYouR.string.for_you_loading)) }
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
        text("New Message").clickAndExpect { waitTag("message_input") }
        assertSwitchFailureDeadlineAcrossAuthorization("conversation_feedback")
    }

    private fun assertSwitchFailureDeadlineAcrossAuthorization(hostTag: String) {
        val failure = showSwitchFailureBeforeAuthorization(hostTag)
        advance(2_000)
        onIdle { forYouApp.authorizationResponse.complete(Unit) }
        compose.waitUntil(10_000) { forYouApp.listRequested.isCompleted }
        node(hasText(failure) and inTag(hostTag)).assertIsDisplayed()
        advanceAndExpect(3_500) { text(failure).assertDoesNotExist() }
    }

    @Test
    fun cachedInboxOpensTheFeedSkeletonBeforeAccessVerification() {
        assertEntryAboveChat()
        val feed = checkNotNull((sessionOpening() as OpeningWorkspace.Cached).forYou)
        entry.performClick()
        val loading = str(ForYouR.string.for_you_loading)
        awaitDescription(loading).assertIsDisplayed()
        assertTrue(
            !forYouApp.authorizationResponse.isCompleted && !forYouApp.cardsRequested.isCompleted,
        )
        onIdle { forYouApp.authorizationResponse.complete(Unit) }
        compose.waitUntil(10_000) { forYouApp.cardsRequested.isCompleted }
        desc(loading).assertIsDisplayed()
        onIdle { forYouApp.cardsResponse.complete(Unit) }
        awaitLabel(FIRST_SUGGESTION_TITLE).assertIsDisplayed()
        assertSame(feed, (sessionOpening() as OpeningWorkspace.Authorized).forYou)
        assertEquals(1, forYouApp.feed.listVisits)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun cachedEntryRemainsClickableDuringNetworkRefresh() {
        assertEntryAboveChat()
        onIdle { forYouApp.authorizationResponse.complete(Unit) }
        compose.waitUntil(10_000) { forYouApp.listRequested.isCompleted }
        assertEntryAboveChat()
        assertTrue(
            !forYouApp.listResponse.isCompleted && !forYouApp.preferencesResponse.isCompleted,
        )
        entry.clickAndExpect { compose.waitUntil(10_000) { forYouApp.cardsRequested.isCompleted } }
    }

    @Test
    fun deniedAccessRetiresTheOpenFeedBeforeItCanReadRecommendations() {
        assertEntryAboveChat()
        entry.performClick()
        val loading = str(ForYouR.string.for_you_loading)
        waitDesc(loading)
        onIdle {
            forYouApp.authorizationResponse.completeExceptionally(ApiFailure.Unauthenticated())
        }
        val removed = str(SelectionR.string.auth_access_removed)
        waitExists(hasText(removed))
        assertMissing(entry, desc(loading))
        assertTrue(!forYouApp.cardsRequested.isCompleted)
    }

    @Test
    @Config(application = ConversationCardStartupApplication::class)
    fun cachedCardsShowLoadingUntilTheWorkspaceAttachesTheirModels() {
        openCachedChat()
        val waiting = hasTestTag("conversation-action-model-skeleton")
        val browser = tag("browser-session-card")
        val browserFailure = str(BrowserR.string.conversation_browser_session_read_failed)
        compose.waitUntilNodeCount(waiting, 2, 5_000)
        browser.assertExists()
        browser.assertHasNoClickAction()
        assertMissing(tag("conversation_unavailable_action_card"), text(browserFailure))
        assertMissing(text(StartupMailUrl), text(StartupBatchUrl))
        authorizeCards()
        waitExists(hasText("Restored draft"), 5_000)
        waitExists(hasText("Restored batch"), 5_000)
        waitExists(hasText("Restored browser", substring = true), 5_000)
        browser.assertHasClickAction()
        assertMissing(node(waiting), tag("conversation_unavailable_action_card"))
        assertMissing(text(browserFailure), text(StartupMailUrl))
    }

    @Test
    @Config(application = ConversationCardStartupApplication::class)
    fun switchFailureAppearsInTheAttachmentViewerAndRetiresOnReturnToMail() {
        openCachedChat()
        authorizeCards()
        val draft = hasTestTag("mail-review-card") and hasText("Restored draft")
        awaitMatch(draft, 5_000).performClick()
        awaitLabel("notes.txt").scrollAndClick()
        waitExists(hasText("Attachment notes"))
        tapUnavailableWorkspaceNotification()
        val failure = str(SelectionR.string.auth_switch_workspace_failed)
        waitExists(hasText(failure) and inTag("artifact_action_feedback"))
        text(failure).assertIsDisplayed()
        node(hasContentDescription("Back") and inTag("artifact_image_toolbar")).performClick()
        waitGone(hasTestTag("artifact_image_toolbar"))
        assertDisplayedWithout(tag("mail-review-panel"), text(failure))
    }

    private fun assertEntryAboveChat() {
        val chatTag = "chat_$CHAT_PERSONAL"
        waitTag(chatTag)
        entry.assertDisplayedAndEnabled()
        val chat = tag(chatTag).assertIsDisplayed()
        assertTrue(entry.bounds().top < chat.bounds().top)
    }

    private fun sessionOpening() = sessionState().opening

    private fun openCachedChat() {
        awaitMatch(hasTestTag("chat_$CHAT_PERSONAL"), 5_000).performClick()
    }

    private fun authorizeCards() {
        onIdle {
            cardApp.authorizationResponse.complete(Unit)
            cardApp.organizationResponse.complete(Unit)
            cardApp.preferencesResponse.complete(Unit)
        }
        compose.waitUntil(5_000) {
            val state = sessionState()
            state.ready != null || state.opening is OpeningWorkspace.Authorized
        }
    }
}
