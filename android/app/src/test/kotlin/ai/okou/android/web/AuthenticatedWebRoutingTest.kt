package ai.okou.android.web

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.BuildConfig
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivityFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouThemeMode
import ai.okou.android.SettingsApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.OrganizationRole
import ai.okou.android.jsonResponse
import android.content.Intent
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

class AuthenticatedWebRoutingApplication : TestOkouApplication() {
    internal val transport = ChatListApiFixture()
    internal val settings = SettingsApiFixture(transport)
    internal val fixtureReady = CountDownLatch(1)
    internal var inAppAuthWebSupported = true
    override val authenticatedWebSupported: Boolean
        get() = inAppAuthWebSupported

    override fun onCreate() {
        workspaceRole = OrganizationRole.ADMIN
        workspaceComputerLimit = 5L
        transport.beforeResponse = { check(fixtureReady.await(10, TimeUnit.SECONDS)) }
        transport.interceptCommandPath("/api/remote-devices/directory") {
            jsonResponse("""{"devices":[]}""")
        }
        transport.interceptCommandPath("/api/runs/queue") {
            jsonResponse(
                """{"concurrency":{"tier":"team","limit":5,"active":1,"available":4,"memberUsage":[{"userId":"user-a","displayName":"You","active":1}]},"runningTasks":[]}""",
            )
        }
        chatService = transport.service
        recoveryService = transport.service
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
internal class AuthenticatedWebRoutingTest : MainActivityFixture() {
    private val app
        get() = compose.activity.application as AuthenticatedWebRoutingApplication

    @After
    fun closeTransport() {
        val application = app
        application.fixtureReady.countDown()
        application.transport.use { compose.activityRule.scenario.close() }
    }

    private fun awaitChatList(expectedChat: String = "Personal chat") {
        app.fixtureReady.countDown()
        waitExists(hasText(expectedChat))
    }

    private fun assertAuthenticatedWebLaunched(expectedUrl: HttpUrl, expectedTitle: String) {
        val launched = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals(AuthenticatedWebActivity::class.java.name, launched.component?.className)
        val request =
            AuthenticatedWebActivity.extractLaunchRequest(
                intent = launched,
                policy = app.authenticatedWebPolicy,
                expectedLaunchToken = app.authenticatedWebLaunchToken,
                expectedApiOrigin = BuildConfig.API_ORIGIN,
            )
        assertEquals(
            AuthenticatedWebLaunchRequest(
                url = expectedUrl,
                title = expectedTitle,
                sessionScope =
                    AuthenticatedWebSessionScope(
                        apiOrigin = BuildConfig.API_ORIGIN,
                        userId = "user-a",
                        sessionId = "session-a",
                        workspaceId = "org-a",
                    ),
                themeMode = OkouThemeMode.SYSTEM,
                colorPalette = OkouColorPalette.DEFAULT,
            ),
            request,
        )
    }

    private fun assertCustomTabLaunched(expectedUrl: String) {
        val launched = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, launched.action)
        assertEquals(expectedUrl, launched.dataString)
        assertTrue(launched.hasExtra(CustomTabsIntent.EXTRA_SESSION))
    }

    @Test
    fun computersManageLimitUsesAuthenticatedWebOrCustomTabsWhenUnsupported() {
        awaitChatList()
        desc("Search").performClick()
        waitTag("search_type_Computers")
        tag("search_type_Computers").performScrollTo().performClick()
        waitTag("cloud-manage-limit")
        tag("cloud-manage-limit").performClick()
        val expectedUrl =
            BuildConfig.WEB_ORIGIN.toHttpUrl().newBuilder().addPathSegment("computers").build()
        assertAuthenticatedWebLaunched(expectedUrl, "Okou Cloud Computers")
        app.inAppAuthWebSupported = false
        tag("cloud-manage-limit").performClick()
        assertCustomTabLaunched(expectedUrl.toString())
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
        node(planCard).performScrollTo().performClick()
        val comparePlans = hasText("Compare plans on Web") and hasAnyAncestor(isDialog())
        waitExists(comparePlans)
        node(comparePlans).performClick()
        assertAuthenticatedWebLaunched(planUrl.toHttpUrl(), "Upgrade workspace")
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
        waitTag("search_type_Artifacts")
        tag("search_type_Artifacts").performScrollTo().performClick()
        waitExists(hasText(fixture.summary.title))
        text(fixture.summary.title).performClick()
        waitExists(hasText("Workspace settings"))
        text("Workspace settings").performFirstLinkClick()
        assertAuthenticatedWebLaunched(firstPartyUrl.toHttpUrl(), "")
        text("External docs").performFirstLinkClick()
        assertCustomTabLaunched(externalUrl)
    }

    @Test
    fun privateCatalogWebsiteOpensSignedPreviewUrlInCustomTabsInsteadOfAuthenticatedWeb() {
        val fixture = ArtifactApiFixture(app.transport).apply { install() }
        app.transport.interceptCommandPath("/api/host/sites/fixture/preview") {
            jsonResponse(
                """{"url":"https://pv-private-site.okou.app/","expiresAt":"2099-01-01T00:00:00.000Z","previewImageUrl":null}""",
            )
        }
        awaitChatList(fixture.sourceTitle)
        desc("Search").performClick()
        waitTag("search_type_Artifacts")
        tag("search_type_Artifacts").performScrollTo().performClick()
        waitExists(hasText(fixture.site.title))
        text(fixture.site.title).performClick()
        waitExists(hasText("Open in browser"))
        text("Open in browser").performClick()
        assertCustomTabLaunched("https://pv-private-site.okou.app/")
    }
}
