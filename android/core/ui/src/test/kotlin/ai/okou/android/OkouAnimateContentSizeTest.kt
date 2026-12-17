package ai.okou.android

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.TextRange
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
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OkouAnimateContentSizeTest {
    private val composeScale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor: Float
                get() = composeScale.floatValue
        }

    @get:Rule val compose = createComposeRule(ComposeUiTestConfig(motion))

    @Test
    fun okouAnimateContentSizeAnimatesAtNormalMotionAndSnapsAtZeroPlatformScale() {
        val platformScale = mutableFloatStateOf(1f)
        val expanded = mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalPlatformAnimationScale provides platformScale) {
                Box(Modifier.width(200.dp).testTag("size_box")) {
                    Box(Modifier.fillMaxWidth().okouAnimateContentSize()) {
                        Box(Modifier.fillMaxWidth().height(if (expanded.value) 120.dp else 40.dp))
                    }
                }
            }
        }
        val box = compose.onNodeWithTag("size_box")
        assertEquals(40.dp, box.getUnclippedBoundsInRoot().height)

        compose.mainClock.autoAdvance = false
        try {
            trigger { expanded.value = true }
            val heights = buildList {
                repeat(6) {
                    drawFrame()
                    add(box.getUnclippedBoundsInRoot().height)
                }
            }

            compose.mainClock.advanceTimeBy(OkouMotion.Medium1.toLong() + 64L)
            compose.waitForIdle()
            assertEquals(120.dp, box.getUnclippedBoundsInRoot().height)
            assertTrue(
                "Expected intermediate animated height between 40.dp and 120.dp, saw $heights",
                heights.any { it > 40.dp && it < 120.dp },
            )

            // Keep Compose's MotionDurationScale at 1f so only rememberReducedMotion() snaps.
            trigger {
                platformScale.floatValue = 0f
                expanded.value = false
            }
            drawFrame()
            assertEquals(40.dp, box.getUnclippedBoundsInRoot().height)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun okouAnimateContentSizeSnapsWhenDisabledEvenAtNormalMotion() {
        val platformScale = mutableFloatStateOf(1f)
        val expanded = mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalPlatformAnimationScale provides platformScale) {
                Box(Modifier.width(200.dp).testTag("disabled_box")) {
                    Box(Modifier.fillMaxWidth().okouAnimateContentSize(enabled = false)) {
                        Box(Modifier.fillMaxWidth().height(if (expanded.value) 120.dp else 40.dp))
                    }
                }
            }
        }
        val box = compose.onNodeWithTag("disabled_box")
        assertEquals(40.dp, box.getUnclippedBoundsInRoot().height)

        compose.mainClock.autoAdvance = false
        try {
            trigger { expanded.value = true }
            drawFrame()
            assertEquals(120.dp, box.getUnclippedBoundsInRoot().height)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun renameTextFieldSupportingHeightSnapsAtZeroPlatformScale() {
        val platformScale = mutableFloatStateOf(0f)
        val message = mutableStateOf<String?>(null)
        val input = TextFieldState("Initial")
        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(LocalPlatformAnimationScale provides platformScale) {
                    Box(Modifier.width(180.dp).testTag("rename_host")) {
                        RenameTextField(
                            input = input,
                            label = "Name",
                            retainedSelection = { TextRange(input.text.length) },
                            retainSelection = {},
                            readOnly = false,
                            message = message.value,
                            hasError = message.value != null,
                            supportReferences = listOf("Required"),
                        )
                    }
                }
            }
        }
        val host = compose.onNodeWithTag("rename_host")
        val initialHeight = host.getUnclippedBoundsInRoot().height

        compose.mainClock.autoAdvance = false
        try {
            trigger {
                message.value =
                    "This name is much too long and wraps across several supporting lines."
            }
            drawFrame()
            val snappedHeight = host.getUnclippedBoundsInRoot().height
            compose.mainClock.advanceTimeBy(OkouMotion.Medium1.toLong() + 64L)
            compose.waitForIdle()
            val settledHeight = host.getUnclippedBoundsInRoot().height
            assertTrue(
                "Expected wrapped supporting text to grow ($initialHeight -> $settledHeight)",
                settledHeight > initialHeight,
            )
            assertEquals(settledHeight, snappedHeight)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun workspaceFeedbackHostSnackbarHeightSnapsAtZeroPlatformScale() {
        val platformScale = mutableFloatStateOf(0f)
        val snackbar = SnackbarHostState()
        val content =
            mutableStateOf(
                ChatFeedbackContent(
                    message = "Saved",
                    actionLabel = null,
                    enabled = true,
                    showDismiss = false,
                ),
            )
        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(LocalPlatformAnimationScale provides platformScale) {
                    Box(Modifier.width(200.dp)) {
                        WorkspaceFeedbackHost(
                            state = snackbar,
                            modifier = Modifier,
                            manageTimeout = false,
                            surfaceModifier = Modifier.testTag("feedback_surface"),
                        )
                    }
                }
            }
            LaunchedEffect(snackbar) { snackbar.showSnackbar(ChatFeedbackSnackbar(content)) }
        }
        val surface = compose.onNodeWithTag("feedback_surface")
        val initialHeight = surface.getUnclippedBoundsInRoot().height

        compose.mainClock.autoAdvance = false
        try {
            trigger {
                content.value =
                    content.value.copy(
                        message =
                            "Unable to save changes right now because the workspace policy " +
                                "requires re-verification before retrying.",
                    )
            }
            drawFrame()
            val snappedHeight = surface.getUnclippedBoundsInRoot().height
            compose.mainClock.advanceTimeBy(OkouMotion.Medium1.toLong() + 64L)
            compose.waitForIdle()
            val settledHeight = surface.getUnclippedBoundsInRoot().height
            assertTrue(
                "Expected snackbar message growth ($initialHeight -> $settledHeight)",
                settledHeight > initialHeight,
            )
            assertEquals(settledHeight, snappedHeight)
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
