package ai.okou.android

import android.graphics.Insets
import android.view.WindowInsets
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.waitUntilExactlyOneExists
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = ForYouRootApplication::class, sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ForYouComposerLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val app
        get() = compose.activity.application as ForYouRootApplication

    @After fun close() = app.close(compose)

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h800dp")
    fun directionMatchesChatFramesOnAPhone() {
        assertMatchingFrames()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h800dp")
    fun directionMatchesCappedChatFramesInTwoPanes() {
        assertMatchingFrames(twoPanes = true)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h470dp")
    fun directionMatchesChatFramesInACompactWindowWithIme() {
        assertMatchingFrames(imeHeight = 300.dp)
    }

    private fun assertMatchingFrames(twoPanes: Boolean = false, imeHeight: Dp = 0.dp) {
        app.releaseSummary.countDown()
        val chat = hasTestTag("chat_$CHAT_PERSONAL")
        compose.waitUntilExactlyOneExists(chat, 10_000)
        val card = compose.onNodeWithTag("chat_input_card")
        val back = compose.onNodeWithContentDescription(app.getString(R.string.back))

        fun frame() = card.assertIsDisplayed().getUnclippedBoundsInRoot()

        fun returnToInbox() {
            if (imeHeight > 0.dp) applyIme(0.dp)
            if (!twoPanes) back.performClick()
        }

        compose.onNode(chat).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("chat_input_card"), 10_000)
        if (imeHeight > 0.dp) applyIme(imeHeight)
        val existingChat = frame()
        returnToInbox()

        compose.onNodeWithText(app.getString(R.string.composer_new)).performClick()
        if (imeHeight > 0.dp) applyIme(imeHeight)
        val newChat = frame()
        returnToInbox()

        compose.waitUntilExactlyOneExists(hasTestTag("for_you_entry"), 10_000)
        compose.onNodeWithTag("for_you_entry").performClick()
        val writeDirection = hasText(app.getString(R.string.for_you_write))
        compose.waitUntilExactlyOneExists(writeDirection, 10_000)
        compose.onNode(writeDirection).performScrollTo().performClick()
        val directionLabel =
            app.getString(
                R.string.composer_project_destination,
                app.getString(R.string.for_you_note),
                "Personal chat",
            )
        compose.waitUntilExactlyOneExists(hasContentDescription(directionLabel), 10_000)
        if (imeHeight > 0.dp) applyIme(imeHeight)
        val forYou = frame()
        assertEquals(existingChat.left, newChat.left)
        assertEquals(existingChat.right, newChat.right)
        assertEquals(newChat.left, forYou.left)
        assertEquals(newChat.right, forYou.right)

        val chip =
            compose
                .onNodeWithTag("composer_destination")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        val close =
            compose
                .onNodeWithContentDescription(app.getString(R.string.for_you_hide_editor))
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertEquals(forYou.left, chip.left)
        assertEquals(forYou.right, close.right)
        assertTrue(chip.right <= close.left)
    }

    private fun applyIme(height: Dp) {
        val pixels = with(compose.density) { height.roundToPx() }
        val ime = WindowInsets.Type.ime()
        compose.runOnIdle {
            val decor = compose.activity.window.decorView
            val insets =
                WindowInsets.Builder(decor.rootWindowInsets ?: WindowInsets.CONSUMED)
                    .setInsets(ime, Insets.of(0, 0, 0, pixels))
                    .setVisible(ime, pixels > 0)
                    .build()
            decor.dispatchApplyWindowInsets(insets)
        }
    }
}
