package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.feature.conversation.R
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class NewConversationWelcomeTest : ComposeRuleFixture {
    private val motion = TestMotionDurationScale()
    @get:Rule
    override val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))

    @Test
    fun theGreetingUsesTheFirstNameWhenTheAccountHasOne() {
        show(firstName = "Mia")
        assertOneGreeting(
            compose.activity.resources.getStringArray(R.array.conversation_taglines_named).map {
                String.format(it, "Mia")
            },
        )
    }

    @Test
    fun theGreetingDoesWithoutANameInsteadOfLeavingAGap() {
        show(firstName = " ")
        assertOneGreeting(
            compose.activity.resources.getStringArray(R.array.conversation_taglines).toList(),
        )
    }

    @Test
    fun greetingStepMillisKeepsDefaultUpToEightSegmentsAndCapsLongSentences() {
        assertEquals(OkouMotion.greetingWordStepMillis, greetingStepMillis(1))
        assertEquals(OkouMotion.greetingWordStepMillis, greetingStepMillis(6))
        assertEquals(OkouMotion.greetingWordStepMillis, greetingStepMillis(8))
        val tenStep = greetingStepMillis(10)
        assertAllTrue(tenStep < OkouMotion.greetingWordStepMillis, tenStep * 10 <= 560)
    }

    private fun show(firstName: String?) = compose.setContent {
        OkouTheme { NewConversationWelcome(firstName = firstName) }
    }

    private fun assertOneGreeting(greetings: List<String>) =
        assertEquals(
            1,
            greetings.sumOf { compose.onAllNodesWithText(it).fetchSemanticsNodes().size },
        )
}
