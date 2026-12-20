package ai.okou.android

import ai.okou.android.web.AuthenticatedWebActivity
import ai.okou.android.web.AuthenticatedWebLaunchRequest
import ai.okou.android.web.AuthenticatedWebSessionScope
import android.content.Intent
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

class ConversationOpenBrowserApplication : TestOkouApplication() {
    internal val transport = ChatListApiFixture()
    internal val fixtureReady = CountDownLatch(1)
    internal var inAppAuthWebSupported = true
    internal val capabilityChecks = AtomicInteger(0)

    override val authenticatedWebSupported: Boolean
        get() {
            capabilityChecks.incrementAndGet()
            return inAppAuthWebSupported
        }

    override fun onCreate() {
        transport.beforeResponse = { check(fixtureReady.await(10, TimeUnit.SECONDS)) }
        chatService = transport.service
        recoveryService = transport.service
        super.onCreate()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h780dp",
    application = ConversationOpenBrowserApplication::class,
)
class ConversationOpenBrowserRootTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val app
        get() = compose.activity.application as ConversationOpenBrowserApplication

    @After
    fun closeTransport() {
        val application = app
        application.fixtureReady.countDown()
        application.transport.use { compose.activityRule.scenario.close() }
    }

    @Test
    fun conversationBrowserSessionUrlEncodesThreadIdAsSinglePathSegment() {
        assertEquals(
            "https://app.okou.ai/browsers/thread-1".toHttpUrl(),
            conversationBrowserSessionUrl("thread-1", "https://app.okou.ai"),
        )
        assertEquals(
            "https://app.okou.ai/browsers/thread-1".toHttpUrl(),
            conversationBrowserSessionUrl("thread-1", "https://app.okou.ai/"),
        )
        val encoded = conversationBrowserSessionUrl("../other?x=1#frag", "https://app.okou.ai")
        assertEquals(listOf("browsers", "../other?x=1#frag"), encoded.pathSegments)
        assertNull(encoded.encodedQuery)
        assertNull(encoded.fragment)
    }

    @Test
    fun confirmedChatOverflowMenuOpensAuthenticatedWebViewLazilyOnClick() {
        app.inAppAuthWebSupported = true
        openPersonalChat()
        assertEquals(0, app.capabilityChecks.get())

        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.waitUntilExactlyOneExists(hasText("Open browser"), 10_000)
        assertEquals(0, app.capabilityChecks.get())

        val findBounds = compose.onNodeWithText("Find messages").getUnclippedBoundsInRoot()
        val resourcesBounds = compose.onNodeWithText("Chat resources").getUnclippedBoundsInRoot()
        val openBrowser = compose.onNodeWithText("Open browser")
        val openBrowserBounds = openBrowser.getUnclippedBoundsInRoot()
        val shareBounds = compose.onNodeWithText("Share conversation").getUnclippedBoundsInRoot()
        val renameBounds = compose.onNodeWithText("Rename chat").getUnclippedBoundsInRoot()
        assertTrue(findBounds.top < resourcesBounds.top)
        assertTrue(resourcesBounds.top < openBrowserBounds.top)
        assertTrue(openBrowserBounds.top < shareBounds.top)
        assertTrue(shareBounds.top < renameBounds.top)

        openBrowser.performClick()
        assertEquals(1, app.capabilityChecks.get())
        compose.onNodeWithText("Open browser").assertDoesNotExist()

        val launched = shadowOf(compose.activity).nextStartedActivity
        assertNotNull(launched)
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
                url = conversationBrowserSessionUrl(CHAT_PERSONAL),
                title = "Cloud Browser",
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

    @Test
    fun unsupportedDeviceFallsBackToCustomTabsFromOverflowMenu() {
        app.inAppAuthWebSupported = false
        openPersonalChat()

        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.waitUntilExactlyOneExists(hasText("Open browser"), 10_000)
        compose.onNodeWithText("Open browser").performClick()

        assertEquals(1, app.capabilityChecks.get())
        val launched = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, launched.action)
        assertTrue(launched.hasExtra(CustomTabsIntent.EXTRA_SESSION))
        assertEquals(conversationBrowserSessionUrl(CHAT_PERSONAL).toString(), launched.dataString)
    }

    @Test
    fun unavailableFallbackShowsConversationSnackbarAndRestoresKeyboardFocus() =
        compose.withKeyboardInput(recreate = true) {
            app.inAppAuthWebSupported = false
            openPersonalChat()

            val chatActions = compose.onNodeWithContentDescription("Chat actions")
            chatActions.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            chatActions.performKeyInput { pressKey(Key.Enter) }
            compose.waitUntilExactlyOneExists(hasText("Open browser"), 10_000)

            val shadowApp = shadowOf(app)
            compose.runOnIdle { shadowApp.checkActivities(true) }
            try {
                compose
                    .onNodeWithText("Open browser")
                    .performSemanticsAction(SemanticsActions.RequestFocus)
                    .assertIsFocused()
                    .performKeyInput { pressKey(Key.Enter) }

                val notice =
                    hasText("Couldn’t open a browser.") and
                        hasAnyAncestor(hasTestTag("conversation_feedback"))
                compose.waitUntilExactlyOneExists(notice, 10_000)
                compose.onNode(notice).assertIsDisplayed()
                chatActions.assertIsFocused()
            } finally {
                compose.runOnUiThread { shadowApp.checkActivities(false) }
            }
        }

    @Test
    fun newChatOmitsOpenBrowserMenuAction() {
        app.fixtureReady.countDown()
        val newChat = hasText("New chat") and hasClickAction()
        compose.waitUntilExactlyOneExists(newChat, 10_000)
        compose.onNode(newChat).performClick()
        compose.waitUntilExactlyOneExists(hasText("What would you like to work on?"), 10_000)

        compose.onNodeWithContentDescription("Chat actions").assertDoesNotExist()
        compose.onNodeWithText("Open browser").assertDoesNotExist()
    }

    private fun openPersonalChat() {
        app.fixtureReady.countDown()
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 10_000)
        compose.onNodeWithText("Personal chat").performClick()
        compose.waitUntilExactlyOneExists(hasText("Native history reply"), 10_000)
    }
}
