package ai.okou.android.workflows

import ai.okou.android.LocalPlatformAnimationScale
import ai.okou.android.OkouMotion
import ai.okou.android.OkouTheme
import ai.okou.android.okouFormSupportingHeight
import ai.okou.android.okouFormSupportingTextStyle
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp-mdpi",
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WorkflowSupportingMotionTest {
    private val composeScale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor: Float
                get() = composeScale.floatValue
        }

    @get:Rule val compose = createComposeRule(ComposeUiTestConfig(motion))

    private val validation =
        WorkflowValidation(
            limit = 40,
            lengthMessage = "Keep this under 40 characters.",
            requiredMessage = "Required",
            trim = true,
        )

    private val wrappedError =
        "This validation error is long enough to wrap across multiple supporting lines inside " +
            "the workflow field slot."

    @Test
    fun workflowSupportingHeightAnimatesAtNormalMotionAndSnapsAtZeroPlatformScale() {
        val platformScale = mutableFloatStateOf(1f)
        val errorMessage = mutableStateOf<String?>(null)
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(LocalPlatformAnimationScale provides platformScale) {
                    val fieldWidth = with(LocalDensity.current) { 180.dp.roundToPx() }
                    val height =
                        okouFormSupportingHeight(
                            message = errorMessage.value,
                            fieldWidth = fieldWidth,
                            references =
                                listOfNotNull(
                                    validation.lengthMessage,
                                    validation.requiredMessage,
                                ),
                            style = okouFormSupportingTextStyle(),
                        )
                    Box(Modifier.width(180.dp).height(height).testTag("workflow_support_slot"))
                }
            }
        }
        val slot = compose.onNodeWithTag("workflow_support_slot")
        val initialHeight = slot.getUnclippedBoundsInRoot().height

        compose.mainClock.autoAdvance = false
        try {
            trigger { errorMessage.value = wrappedError }
            val heights = buildList {
                repeat(6) {
                    drawFrame()
                    add(slot.getUnclippedBoundsInRoot().height)
                }
            }

            compose.mainClock.advanceTimeBy(OkouMotion.Medium1.toLong() + 64L)
            compose.waitForIdle()
            val settledHeight = slot.getUnclippedBoundsInRoot().height
            assertTrue(
                "Expected wrapped error height ($initialHeight -> $settledHeight)",
                settledHeight > initialHeight,
            )
            assertTrue(
                "Expected animated height between $initialHeight and $settledHeight, saw $heights",
                heights.any { it > initialHeight && it < settledHeight },
            )

            // Keep Compose's MotionDurationScale at 1f so only rememberReducedMotion() snaps.
            trigger {
                platformScale.floatValue = 0f
                errorMessage.value = null
            }
            drawFrame()
            assertEquals(initialHeight, slot.getUnclippedBoundsInRoot().height)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun trigger(update: () -> Unit) {
        compose.runOnIdle {
            update()
            Snapshot.sendApplyNotifications()
        }
        compose.waitForIdle()
    }

    private fun drawFrame() {
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
    }
}
