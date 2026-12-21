package ai.okou.android.remotedevices

import ai.okou.android.OkouTheme
import android.content.ClipData
import android.os.PersistableBundle
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-mdpi")
internal class ComputerToolsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun onlySelectableCaptureLimitsAppearInThePanel() {
        var selected: CaptureLimit? = null
        compose.setContent {
            OkouTheme(false) {
                ResolutionSheet(
                    CaptureLimit.FullHd,
                    listOf(CaptureLimit.Auto, CaptureLimit.FullHd, CaptureLimit.Qhd),
                    {},
                ) {
                    selected = it
                }
            }
        }
        compose.onNodeWithText("1080p").assertIsSelected()
        compose.onNodeWithText("4K").assertDoesNotExist()
        compose.onNodeWithText("1440p").performClick()
        compose.runOnIdle { assertEquals(CaptureLimit.Qhd, selected) }
    }

    @Test
    fun statisticsUseActualStreamDimensionsAndSelectedPath() {
        compose.setContent {
            OkouTheme(true) {
                Column {
                    StatisticsRows(
                        DisplaySpec(1640, 1080, Hevc),
                        DesktopStatistics(33, 4096, 256, DesktopPath(false, 42)),
                    )
                }
            }
        }
        compose.onNodeWithText("1640 × 1080 · HEVC").assertExists()
        compose.onNodeWithText("33").assertExists()
        compose.onNodeWithText("Relay").assertExists()
        compose.onNodeWithText("42 ms").assertExists()
    }

    @Test
    fun absentDiskIsNotPresentedAsUnused() {
        compose.setContent {
            OkouTheme(false) {
                Column { ComputerUsageRows(ComputerUsage(30.0, Capacity(300, 400), null, 32, 0)) }
            }
        }
        compose.onNodeWithText("30%").assertExists()
        compose.onNodeWithText("—").assertExists()
        compose.onNodeWithText("Download").assertExists()
        compose.onNodeWithText("Upload").assertExists()
    }

    @Test
    fun rejectsSensitiveOrMultipleItemsBeforeReadingTheirContents() {
        val clip = ClipData.newPlainText(null, "test")
        assertEquals("test", clip.singleClipboardItem().text)
        clip.description.extras =
            PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        assertTrue(runCatching { clip.singleClipboardItem() }.isFailure)
        val multiple = ClipData.newPlainText(null, "first")
        multiple.addItem(ClipData.Item("second"))
        assertTrue(runCatching { multiple.singleClipboardItem() }.isFailure)
    }
}
