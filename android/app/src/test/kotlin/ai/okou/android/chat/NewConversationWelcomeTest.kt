package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestMotionDurationScale
import ai.okou.android.auth.LocalWorkspaceAccount
import ai.okou.android.auth.NativeAccount
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                OkouTheme(dark = false) {
                    Box(Modifier.fillMaxWidth().background(Color.White).testTag("greeting-host")) {
                        ConversationGreeting("Welcome back, Mia.", Modifier.fillMaxWidth())
                    }
                }
            }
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
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun sharedEntranceStaggersWordsAndSettlesVisibly() {
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                OkouTheme(dark = false) {
                    Box(Modifier.fillMaxWidth().background(Color.White).testTag("greeting-host")) {
                        ConversationGreeting("Hello brave new world", Modifier.fillMaxWidth())
                    }
                }
            }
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
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun extendingTaglineMidEntranceSettlesAllWords() {
        var tagline by mutableStateOf("Welcome back.")
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                OkouTheme(dark = false) {
                    Box(Modifier.fillMaxWidth().background(Color.White).testTag("greeting-host")) {
                        ConversationGreeting(tagline, Modifier.fillMaxWidth())
                    }
                }
            }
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
        } finally {
            compose.mainClock.autoAdvance = true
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

    private fun capturePixels(tag: String): PixelMap =
        compose.onNodeWithTag(tag).captureToImage().toPixelMap()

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
