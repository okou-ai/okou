package ai.okou.android

import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp-mdpi",
    application = TestOkouApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OkouCircularProgressIndicatorTest {
    private val composeScale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor: Float
                get() = composeScale.floatValue
        }

    @get:Rule val compose = createComposeRule(ComposeUiTestConfig(motion))

    @Test
    fun livePlatformAndComposeScaleKeepThePrimaryArcStableAcrossWindows() {
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val setting = Settings.Global.ANIMATOR_DURATION_SCALE
        val saved = Settings.Global.getString(resolver, setting)
        val open = mutableStateOf(false)
        val colors = lightColorScheme(primary = Color.Red, surface = Color.White)
        val inActivity = compose.onNodeWithTag("activity_progress")
        val inDialog = compose.onNodeWithTag("dialog_progress")
        try {
            Settings.Global.putFloat(resolver, setting, 0f)
            compose.setContent {
                MaterialTheme(colorScheme = colors) {
                    Surface {
                        Column {
                            OkouCircularProgressIndicator(Modifier.testTag("activity_progress"))
                            if (open.value) {
                                Dialog(onDismissRequest = {}) {
                                    Surface(Modifier.size(80.dp)) {
                                        Box(contentAlignment = Alignment.Center) {
                                            val reducedMotion = rememberReducedMotion()
                                            OkouCircularProgressIndicator(
                                                Modifier.testTag("dialog_progress").semantics {
                                                    stateDescription =
                                                        if (reducedMotion) "Static" else "Animated"
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            val still = inActivity.captureToImage()
            val pixels = still.toPixelMap()
            val mid = pixels.width / 2
            assertEquals(colors.primary, pixels[pixels.width - 2, mid])
            assertEquals(colors.surface, pixels[5, 5])
            inActivity.assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.ProgressBarRangeInfo,
                    ProgressBarRangeInfo.Indeterminate,
                ),
            )

            compose.runOnIdle { open.value = true }
            inDialog
                .assertIsDisplayed()
                .assert(
                    SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Static"),
                )

            compose.runOnIdle {
                open.value = false
                composeScale.floatValue = 0f
            }
            Settings.Global.putFloat(resolver, setting, 1f)
            compose.runOnIdle { shadowOf(Looper.getMainLooper()).idle() }
            assertTrue(
                still.asAndroidBitmap().sameAs(inActivity.captureToImage().asAndroidBitmap()),
            )

            compose.mainClock.autoAdvance = false
            compose.runOnIdle { composeScale.floatValue = 1f }
            compose.mainClock.advanceTimeBy(352)
            val first = inActivity.captureToImage().asAndroidBitmap()
            compose.mainClock.advanceTimeBy(200)
            assertFalse(first.sameAs(inActivity.captureToImage().asAndroidBitmap()))
        } finally {
            Settings.Global.putString(resolver, setting, saved)
            compose.mainClock.autoAdvance = true
        }
    }
}
