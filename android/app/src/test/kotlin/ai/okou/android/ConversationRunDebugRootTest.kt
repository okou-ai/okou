package ai.okou.android

import ai.okou.android.web.*
import android.content.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import java.util.concurrent.atomic.AtomicInteger
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

class ConversationRunDebugApplication : SettingsTestApplication() {
    internal var inAppAuthWebSupported = true
    internal val capabilityChecks = AtomicInteger(0)
    override val authenticatedWebSupported: Boolean
        get() {
            capabilityChecks.incrementAndGet()
            return inAppAuthWebSupported
        }
}

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h780dp",
    application = ConversationRunDebugApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConversationRunDebugRootTest : SettingsRootFixture() {
    override val app
        get() = compose.activity.application as ConversationRunDebugApplication

    private fun awaitAndClickText(label: String, scroll: Boolean = false) {
        val target = awaitLabel(label)
        if (scroll) target.scrollAndClick() else target.performClick()
    }

    @Test
    fun confirmedChatOverflowMenuOpensAuthenticatedWebViewLazilyOnClick() {
        app.inAppAuthWebSupported = true
        openPersonalChat(hasText("Native history reply"))
        assertEquals(0, app.capabilityChecks.get())
        desc("Chat actions").clickAndExpect { waitExists(hasText("Open browser")) }
        assertEquals(0, app.capabilityChecks.get())
        // iOS keeps sharing first, then the open chat's own tools.
        listOf("Share chat", "Manage chat", "Find messages", "Chat resources", "Open browser")
            .map { text(it).bounds().top }
            .zipWithNext()
            .forEach { (above, below) -> assertTrue(above < below) }
        assertMissing("Rename", "Delete chat")

        text("Open browser").clickAndExpect { assertEquals(1, app.capabilityChecks.get()) }
        assertMissing("Open browser")
        val expectedUrl = conversationBrowserSessionUrl(CHAT_PERSONAL)
        assertAuthenticatedWebLaunched(expectedUrl, "Cloud Browser")
    }

    @Test
    fun unsupportedDeviceFallsBackToCustomTabsFromOverflowMenu() {
        app.inAppAuthWebSupported = false
        openPersonalChat(hasText("Native history reply"))
        desc("Chat actions").clickAndExpect { awaitAndClickText("Open browser") }
        assertEquals(1, app.capabilityChecks.get())
        assertCustomTabLaunched(conversationBrowserSessionUrl(CHAT_PERSONAL).toString())
    }

    @Test
    @KeyboardInput
    fun unavailableFallbackShowsConversationSnackbarAndRestoresKeyboardFocus() {
        app.inAppAuthWebSupported = false
        openPersonalChat(hasText("Native history reply"))
        val chatActions = desc("Chat actions")
        chatActions.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
        waitExists(hasText("Open browser"))
        compose.waitForIdle()
        withCheckedActivities(app) {
            text("Open browser").focus(assertSuccess = false).assertIsFocused().press(Key.Enter)

            val notice = hasText("Couldn’t open a browser.") and inTag("conversation_feedback")
            awaitMatch(notice).assertIsDisplayed()
            chatActions.assertIsFocused()
        }
    }

    private fun openPersonalChat(expected: SemanticsMatcher) {
        app.fixtureReady.signalAndAwait { awaitAndClickText("Personal chat") }
        waitExists(expected)
    }
}
