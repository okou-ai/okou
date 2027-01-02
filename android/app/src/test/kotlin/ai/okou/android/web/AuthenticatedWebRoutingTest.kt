package ai.okou.android.web

import ai.okou.android.*
import ai.okou.android.BuildConfig
import ai.okou.android.api.generated.OrganizationRole
import ai.okou.android.chat.ConversationApprovalSheetTag
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.onApprovalText
import ai.okou.android.chat.openApproval
import ai.okou.android.feature.workspaceselection.R as SelectionR
import androidx.compose.ui.test.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.Config

class AuthenticatedWebRoutingApplication : SettingsTestApplication() {
    internal var inAppAuthWebSupported = true
    override val authenticatedWebSupported: Boolean
        get() = inAppAuthWebSupported

    override fun onCreate() {
        workspaceRole = OrganizationRole.ADMIN
        workspaceComputerLimit = 5L
        transport.interceptCommandPath("/api/remote-devices/sync", "GET") {
            """{"userId":"user-a","orgId":"org-a","reset":true,"throughSeq":0,"more":false,
               "deletes":[],"upserts":[],"live":{"owned":[],"shared":[]}}"""
                .toJsonResponse()
        }
        transport.interceptCommandPath("/api/runs/queue") {
            """{"concurrency":{"tier":"team","limit":5,"active":1,"available":4,"memberUsage":[{"userId":"user-a","displayName":"You","active":1}]},"runningTasks":[]}"""
                .toJsonResponse()
        }
        remoteDeviceDirectoryService = transport.service.remoteDeviceDirectory
        super.onCreate()
    }
}

@OptIn(ExperimentalTestApi::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h780dp",
    application = AuthenticatedWebRoutingApplication::class,
)
internal class AuthenticatedWebRoutingTest : SettingsRootFixture() {
    override val app
        get() = compose.activity.application as AuthenticatedWebRoutingApplication

    private fun awaitChatList(expectedChat: String = "Personal chat") {
        app.fixtureReady.signalAndAwait { waitExists(hasText(expectedChat)) }
    }

    @Test
    fun computersManageLimitUsesAuthenticatedWebOrCustomTabsWhenUnsupported() {
        awaitChatList()
        desc("Search").performClick()
        awaitTagNode("search_type_Computers").scrollAndClick()
        awaitTagNode("cloud-manage-limit").performClick()

        val expectedUrl =
            BuildConfig.WEB_ORIGIN.toHttpUrl().newBuilder().addPathSegment("computers").build()
        assertAuthenticatedWebLaunched(expectedUrl, "Okou Cloud Computers")
        app.inAppAuthWebSupported = false
        tag("cloud-manage-limit").clickAndExpect { assertCustomTabLaunched(expectedUrl.toString()) }
    }

    @Test
    fun conversationLinksAndPlanHandoffRouteFirstPartyToAuthenticatedWebAndExternalToCustomTabs() {
        val firstPartyUrl = "${BuildConfig.WEB_ORIGIN}/settings/workspace"
        val externalUrl = "https://example.com/guide"
        val planUrl = "${BuildConfig.WEB_ORIGIN}/?settings=billing&billingView=plans"
        app.transport.historyReply =
            "[Workspace console]($firstPartyUrl)\n\n[External guide]($externalUrl)\n\n$planUrl"
        awaitChatList()
        text("Personal chat").performClick()
        val planCard =
            hasTestTag("conversation_handoff") and hasText("Compare plans on Web", substring = true)
        waitExists(planCard)
        text("Workspace console").performFirstLinkClick()
        assertAuthenticatedWebLaunched(firstPartyUrl.toHttpUrl(), "")
        text("External guide").performFirstLinkClick()
        assertCustomTabLaunched(externalUrl)
        node(planCard).scrollAndClick()
        awaitMatch(hasText("Compare plans on Web") and hasAnyAncestor(isDialog())).performClick()
        assertAuthenticatedWebLaunched(planUrl.toHttpUrl(), "Upgrade workspace")
    }

    private val approvalId = "a8c6b33e-1b2c-41c3-8b45-3fc523c23441"
    private val approvalUrl = BuildConfig.WEB_ORIGIN.trimEnd('/') + "/actions/$approvalId"

    private fun openApprovalChat() {
        app.transport.historyReply = approvalUrl
        app.transport.interceptCommandPath("/api/chat/actions/$approvalId", "GET") {
            """{"schemaVersion":1,"actionId":"$approvalId","threadId":"$CHAT_PERSONAL",
                "request":{"actionType":"gmail.trigger","arguments":{}},"status":"pending",
                "continued":false,"dialog":{"title":"Review recurring Gmail automation",
                "description":"Check this mailbox","actions":[],"details":[],"reviewRequired":true}}"""
                .toJsonResponse()
        }
        awaitChatList()
        text("Personal chat").performClick()
        waitExists(hasText("Review recurring Gmail automation"))
    }

    private fun openApprovalReview(): SemanticsNodeInteraction {
        compose.openApproval("chat-action-card")
        return compose.onApprovalText("Review")
    }

    @Test
    fun unavailableBrowserKeepsApprovalOpenWithOneConversationErrorAndAllowsRetry() {
        app.inAppAuthWebSupported = false
        openApprovalChat()
        val review = openApprovalReview()
        val error = conversationFeedback("Couldn’t open a browser.")
        withCheckedActivities(app) {
            review.performClick()
            awaitMatch(error).assertIsDisplayed().assert(hasAnyAncestor(isPopup()))
            review.assertIsEnabled()
            advanceAndSettle(FEEDBACK_TIMEOUT_MILLIS)
            node(error).assertDoesNotExist()
        }
        app.inAppAuthWebSupported = true
        review.performClick()
        assertAuthenticatedWebLaunched(approvalUrl.toHttpUrl(), "")
        node(error).assertDoesNotExist()
    }

    @Test
    fun workspaceSwitchFailureAppearsOverReviewAndKeepsItsDeadlineAfterClose() {
        openApprovalChat()
        val review = openApprovalReview()
        val failure = conversationFeedback(str(SelectionR.string.auth_switch_workspace_failed))
        tapUnavailableWorkspaceNotification()
        awaitMatch(failure).assertIsDisplayed().assert(hasAnyAncestor(isPopup()))
        review.assertIsEnabled()
        advance(2_000)
        desc("Close").performClick()
        waitGone(hasTestTag(ConversationApprovalSheetTag))
        node(failure).assertIsDisplayed().assert(!hasAnyAncestor(isPopup()))
        advanceAndSettle(3_500)
        node(failure).assertDoesNotExist()
    }

    @Test
    fun cachedHistoryRefreshFailureStaysQuietAcrossApprovalReview() {
        openApprovalChat()
        app.transport.historyRows = { httpStatusResponse(400) }
        val history = compose.runOnIdle {
            checkNotNull(compose.activity.sessionModel().uiState.value.ready).history
        }
        compose.runOnIdle { history.invalidate() }
        waitIdle { history.uiState.value.phase == HistoryPhase.Failed }
        val retry = conversationFeedback("Retry")
        node(retry).assertDoesNotExist()
        openApprovalReview().assertIsEnabled()
        node(retry).assertDoesNotExist()
        desc("Close").performClick()
        waitGone(hasTestTag(ConversationApprovalSheetTag))
        text("Review recurring Gmail automation").assertIsDisplayed()
        node(retry).assertDoesNotExist()
    }

    @Test
    fun parameterizedFirstPartyLinkKeepsItsQueryInCustomTabs() {
        val url = "${BuildConfig.WEB_ORIGIN}/settings/workspace?label=A%2BB&tag=one&tag=two"
        app.transport.historyReply = "[Review in browser]($url)"
        app.inAppAuthWebSupported = false
        awaitChatList()
        text("Personal chat").performClick()
        awaitLabel("Review in browser").performFirstLinkClick()
        assertCustomTabLaunched(url)
    }

    @Test
    fun markdownDocumentLinksRouteFirstPartyToAuthenticatedWebAndExternalToCustomTabs() {
        val firstPartyUrl = "${BuildConfig.WEB_ORIGIN}/settings/workspace"
        val externalUrl = "https://example.com/docs"
        val fixture = ArtifactApiFixture(app.transport).apply { install() }
        app.transport.interceptCommandPath("/artifact-bytes/summary") {
            MockResponse()
                .setBody("[Workspace settings]($firstPartyUrl)\n\n[External docs]($externalUrl)")
        }
        awaitChatList(fixture.sourceTitle)
        desc("Search").performClick()
        awaitTagNode("search_type_Artifacts").scrollAndClick()
        awaitLabel(fixture.summary.title).performClick()
        awaitLabel("Workspace settings").performFirstLinkClick()
        assertAuthenticatedWebLaunched(firstPartyUrl.toHttpUrl(), "")
        text("External docs").performFirstLinkClick()
        assertCustomTabLaunched(externalUrl)
    }

    @Test
    fun privateCatalogWebsiteOpensSignedPreviewUrlInCustomTabsInsteadOfAuthenticatedWeb() {
        val fixture = ArtifactApiFixture(app.transport).apply { install() }
        app.transport.interceptCommandPath("/api/host/sites/fixture/preview") {
            """{"url":"https://pv-private-site.okou.app/","expiresAt":"2099-01-01T00:00:00.000Z","previewImageUrl":null}"""
                .toJsonResponse()
        }
        awaitChatList(fixture.sourceTitle)
        desc("Search").performClick()
        awaitTagNode("search_type_Artifacts").scrollAndClick()
        awaitLabel(fixture.site.title).performClick()
        awaitMatch(hasContentDescription("Open in browser")).performClick()
        assertCustomTabLaunched("https://pv-private-site.okou.app/")
    }
}
