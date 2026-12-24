package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.R
import ai.okou.android.auth.LocalWorkspaceAccount
import ai.okou.android.auth.NativeAccount
import ai.okou.android.runWithManualClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class NewConversationWelcomeTest {
    private val motion = TestMotionDurationScale()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))

    @Test
    fun theGreetingUsesTheFirstNameWhenTheAccountHasOne() {
        show(NativeAccount("user", "mia@example.test", "Mia Chen", firstName = "Mia"))
        assertOneGreeting(
            compose.activity.resources.getStringArray(R.array.conversation_taglines_named).map {
                String.format(it, "Mia")
            },
        )
    }

    @Test
    fun theGreetingDoesWithoutANameInsteadOfLeavingAGap() {
        show(NativeAccount("user", "mia@example.test", firstName = " "))
        assertOneGreeting(
            compose.activity.resources.getStringArray(R.array.conversation_taglines).toList(),
        )
    }

    @Test
    fun reducedMotionShowsGreetingAtRestImmediately() {
        motion.scaleFactor = 0f
        compose.runWithManualClock {
            showGreeting { "Welcome back, Mia." }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()

            assertEquals(
                1,
                compose.onAllNodesWithText("Welcome back, Mia.").fetchSemanticsNodes().size,
            )
            assertTrue(
                "Expected visible greeting pixels immediately under reduced motion",
                nonWhitePixelCount(capturePixels("greeting-host")) > 200,
            )
        }
    }

    @Test
    fun sharedEntranceStaggersWordsAndSettlesVisibly() {
        compose.runWithManualClock {
            showGreeting { "Hello brave new world" }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            val start = capturePixels("greeting-host")

            compose.mainClock.advanceTimeBy(180L)
            compose.waitForIdle()
            val mid = capturePixels("greeting-host")

            compose.mainClock.advanceTimeBy(1_200L)
            compose.waitForIdle()
            val settled = capturePixels("greeting-host")

            assertFalse(
                "Expected visible entrance progress during greeting stagger",
                start.buffer.contentEquals(mid.buffer),
            )
            assertFalse(
                "Expected greeting to continue settling after mid-entrance frame",
                mid.buffer.contentEquals(settled.buffer),
            )
            assertTrue(
                "Expected settled greeting to render avatar and words",
                nonWhitePixelCount(settled) > nonWhitePixelCount(start) + 200,
            )
            assertEquals(
                1,
                compose.onAllNodesWithText("Hello brave new world").fetchSemanticsNodes().size,
            )
        }
    }

    @Test
    fun extendingTaglineMidEntranceSettlesAllWords() {
        var tagline by mutableStateOf("Welcome back.")
        compose.runWithManualClock {
            showGreeting { tagline }
            compose.mainClock.advanceTimeBy(200L)
            compose.waitForIdle()

            compose.runOnIdle { tagline = "What are we working on, Mia?" }
            compose.mainClock.advanceTimeBy(1_100L)
            compose.waitForIdle()

            assertEquals(
                1,
                compose
                    .onAllNodesWithText("What are we working on, Mia?")
                    .fetchSemanticsNodes()
                    .size,
            )
            assertTrue(
                "Expected extended tagline to finish settling cleanly",
                nonWhitePixelCount(capturePixels("greeting-host")) > 200,
            )
        }
    }

    private fun showGreeting(text: () -> String) = compose.setOkouContent {
        Box(Modifier.fillMaxWidth().background(Color.White).testTag("greeting-host")) {
            ConversationGreeting(text(), Modifier.fillMaxWidth())
        }
    }

    private fun show(account: NativeAccount) = compose.setContent {
        CompositionLocalProvider(LocalWorkspaceAccount provides account) {
            OkouTheme { NewConversationWelcome() }
        }
    }

    private fun assertOneGreeting(greetings: List<String>) =
        assertEquals(
            1,
            greetings.sumOf { compose.onAllNodesWithText(it).fetchSemanticsNodes().size },
        )

    private fun capturePixels(tag: String): PixelMap = compose.onNodeWithTag(tag).pixels()

    private fun nonWhitePixelCount(pixels: PixelMap): Int {
        var count = 0
        for (y in 0 until pixels.height) {
            for (x in 0 until pixels.width) {
                val p = pixels[x, y]
                if (p.red < 0.95f || p.green < 0.95f || p.blue < 0.95f) count++
            }
        }
        return count
    }
}
