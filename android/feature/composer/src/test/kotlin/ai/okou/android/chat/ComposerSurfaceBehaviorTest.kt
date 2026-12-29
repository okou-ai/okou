package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.chat.OkouComposerSurfaceDefaults as SurfaceDefaults
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.composer.R
import android.graphics.Insets
import android.view.WindowInsets
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.Config

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    shadows = [NoOpMagnifierShadow::class],
)
internal class ComposerSurfaceBehaviorTest : ActivityFileFixture() {

    private val card
        get() = tag("chat_input_card")

    private val editor
        get() = tag("message_input")

    private fun cardHeight(): Dp = card.bounds().height

    private fun keyboard(height: Int) {
        val ime = WindowInsets.Type.ime()
        onIdle {
            val _ =
                compose.activity.window.decorView.dispatchApplyWindowInsets(
                    WindowInsets.Builder()
                        .setInsets(ime, Insets.of(0, 0, 0, height))
                        .setVisible(ime, height > 0)
                        .build(),
                )
        }
    }

    private fun withField(
        conversationHost: ComposerConversationHost? = null,
        test: (ChatComposerModel, ComposerTarget) -> Unit,
    ) = withDraftComposer { model ->
        val target = ComposerTarget()
        compose.runOnUiThread { model.open(target) }
        compose.setSystemThemedContent {
            ChatComposerField(model, target, conversationHost = conversationHost)
        }
        test(model, target)
    }

    @Test
    fun theSurfaceStaysOpenWithADraftWhenTheKeyboardLeaves() = withField { _, _ ->
        editor.performClick()
        editor.performTextInput("Keep me open")
        keyboard(300)
        compose.waitForIdle()
        keyboard(0)
        compose.waitForIdle()
        assertTrue(cardHeight() >= 116.dp)
    }

    @Test
    fun foldingOrTypingRemovesTheInlineSuggestionAction() {
        val host = FakeComposerConversationHost(followup = "Next steps")
        withField(host) { _, _ ->
            val accept = desc(compose.activity.getString(R.string.composer_accept_followup))
            editor.performClick()
            accept.assertIsDisplayed()
            keyboard(300)
            compose.waitForIdle()
            keyboard(0)
            compose.waitForIdle()
            accept.assertDoesNotExist()
            editor.performClick()
            accept.assertIsDisplayed()
            editor.performTextInput("My own reply")
            accept.assertDoesNotExist()
            editor.assertTextEquals("My own reply")
        }
    }

    @Test
    fun acceptingTheSuggestionFillsTheDraftWithoutSendingIt() {
        val prompt =
            "Draft a release update with the date, owners, and a detailed checklist for each " +
                "of the remaining milestones before we ship the next version."
        val host = FakeComposerConversationHost(followup = prompt)
        withField(host) { model, target ->
            val accept = compose.activity.getString(R.string.composer_accept_followup)
            compose.onNodeWithContentDescription(accept).assertDoesNotExist()
            desc(compose.activity.getString(UiR.string.composer_send)).assertIsNotEnabled()
            editor.performClick().assertIsFocused().assertTextEquals("")
            compose.onNodeWithContentDescription(accept).assertIsDisplayed().performTouchInput {
                click()
            }
            editor.assertTextContains(prompt)
            compose.onNodeWithContentDescription(accept).assertDoesNotExist()
            desc(compose.activity.getString(UiR.string.composer_send)).assertIsDisplayed()
            onIdle {
                val entry = model.uiState.value.entry(target)
                assertEquals(prompt, entry.text)
                assertEquals(null, entry.pending)
            }
        }
    }

    @Test
    fun composerSurfaceReusesCachedShapesAcrossExpansionFrames() {
        val compact = SurfaceDefaults.shape(0f)
        val open = SurfaceDefaults.shape(1f)
        assertEquals(RoundedCornerShape(SurfaceDefaults.CompactRadius), compact)
        assertEquals(RoundedCornerShape(SurfaceDefaults.OpenRadius), open)
        assertSame(compact, SurfaceDefaults.shape(-0.5f))
        assertSame(open, SurfaceDefaults.shape(1.5f))
        assertSame(SurfaceDefaults.shape(0.5f), SurfaceDefaults.shape(0.501f))
    }
}
