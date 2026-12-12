package ai.okou.android.chat

import ai.okou.android.LocalPlatformAnimationScale
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.SettledRunUsage
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversationUsageMotionTest {
    private val scale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor: Float
                get() = scale.floatValue
        }

    @get:Rule val compose = createComposeRule(ComposeUiTestConfig(motion))

    @Test
    fun onlyNewlyArrivedUsageFadesIn() {
        val run = mutableStateOf("cold")
        val result = mutableStateOf<RunUsageResult?>(null)
        val zero = RunUsageResult(0, SettledRunUsage(CanonicalInteger1, 0, "settled", emptyList()))
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                    Box(Modifier.background(Color.White)) {
                        ConversationReplyActions(
                            reply = null,
                            artifacts = null,
                            onCopyFeedback = {},
                            onShare = null,
                            shareOpened = false,
                            usageRunId = run.value,
                            usageResult = result.value,
                            onUsage = {},
                            usageOpened = false,
                        )
                    }
                }
            }
        }
        val row = compose.onNodeWithTag("conversation_reply_actions")
        fun darkestPixel() =
            row.captureToImage().toPixelMap().buffer.minOf { android.graphics.Color.red(it) }

        fun display(id: String, usage: RunUsageResult?) {
            compose.runOnIdle {
                run.value = id
                result.value = usage
            }
            // Anchor each sample to the frame that applies the result, not the state write.
            repeat(5) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                val present = compose.onAllNodesWithText("0").fetchSemanticsNodes().isNotEmpty()
                if (present == (usage != null)) return
            }
            error("The credit action did not update for $id")
        }

        compose.mainClock.advanceTimeBy(300)
        assertEquals(255, darkestPixel())
        compose.mainClock.autoAdvance = false
        try {
            display("cold", zero)
            compose.mainClock.advanceTimeBy(64)
            val entering = darkestPixel()
            compose.mainClock.advanceTimeBy(150)
            val settled = darkestPixel()
            assertTrue(
                "Expected a fade from 255 through $entering to $settled",
                entering in (settled + 1)..254,
            )

            display("pending", null)
            display("cached", zero)
            assertEquals(settled, darkestPixel())

            scale.floatValue = 0f
            display("no-motion", null)
            display("no-motion", zero)
            assertEquals(settled, darkestPixel())
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }
}
