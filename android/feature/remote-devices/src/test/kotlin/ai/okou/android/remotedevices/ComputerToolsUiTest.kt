package ai.okou.android.remotedevices

import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.resolvePalette
import ai.okou.android.state.ComputersDirectoryScope
import android.content.ClipData
import android.os.PersistableBundle
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import kotlin.time.Instant
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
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
    fun catalogPromotesLocalGrantsAheadOfPersonalHistoryAndNumericNames() {
        fun computer(number: Int, access: String? = null) =
            RemoteDeviceItem(
                id = "dev-$number",
                displayName = "dev-$number",
                accessAllowed = false,
                lastAccessedAt = access?.let { Instant.parse(it) },
            )
        val devices =
            listOf(
                computer(11),
                computer(2),
                computer(3, "2026-12-22T12:00:00.000Z"),
                computer(4, "2026-12-23T12:00:00.000Z"),
                computer(5, "2026-12-24T12:00:00.000Z").copy(sharedWithMe = true),
            )
        val initial = RemoteDeviceDirectoryUiState(devices = devices)
        fun sections(state: RemoteDeviceDirectoryUiState) =
            checkNotNull(computersCatalogSections(state, ComputersDirectoryScope.All, ""))
        assertEquals(
            listOf("dev-4", "dev-3", "dev-2", "dev-11"),
            sections(initial).mine.map { it.id },
        )
        val after = sections(initial.accessed("dev-2"))
        assertEquals(listOf("dev-2", "dev-4", "dev-3", "dev-11"), after.mine.map { it.id })
        assertEquals(listOf("dev-5"), after.shared.map { it.id })
    }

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
    fun monitorCanRetryAfterTheNativeLibraryIsUnavailable() {
        var attempts = 0
        compose.setContent {
            OkouTheme(false) {
                ComputerUsageSheet(onDismiss = {}) { publish ->
                    if (++attempts == 1) {
                        // The host JVM has no Android shared library.
                        NodeTransport.install(compose.activity)
                    }
                    publish(ComputerUsage(42.0, null, null, null, null))
                }
            }
        }
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        compose
            .onNodeWithText("This computer can’t open this type of session.")
            .assertTextColor(colors.onSurfaceVariant)
        compose.onNodeWithText("Try again").performClick()
        compose.onNodeWithText("42%").assertExists()
    }

    @Test
    fun monitorReleasesItsReaderOnPauseAndCloseAndStartsFreshOnResume() {
        val visible = mutableStateOf(true)
        val readers = mutableListOf<Job>()
        compose.setContent {
            OkouTheme(false) {
                if (visible.value)
                    ComputerUsageSheet(onDismiss = { visible.value = false }) { publish ->
                        readers += currentCoroutineContext().job
                        publish(ComputerUsage(readers.size.toDouble(), null, null, null, null))
                        awaitCancellation()
                    }
            }
        }
        compose.onNodeWithText("1%").assertExists()
        compose.runOnIdle { assertTrue(readers.single().isActive) }
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.runOnUiThread { assertTrue(readers.single().isCancelled) }
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.onNodeWithText("2%").assertExists()
        compose.runOnIdle { assertTrue(readers[1].isActive) }
        compose.onNodeWithText("Close").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithText("2%").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(2, readers.size)
            assertTrue(readers.all { it.isCancelled })
        }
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
    fun anExplicitFileCopyRoundTripsUsingAContentUriAndItsOriginalDisplayName() = runTest {
        val phone = AndroidClipboardTransfer(compose.activity.window.decorView) { true }
        val content = "hello".encodeToByteArray()
        val name = "report.txt"
        phone.receive(ClipboardOffer.File(7, content.size, name), WireFixture(content))
        val wire = WireFixture()
        phone.send(wire)
        val label = name.encodeToByteArray()
        assertArrayEquals(
            byteArrayOf(5, 0, 0, 0, (content.size + 1 + label.size).toByte(), label.size.toByte()) +
                label +
                content,
            wire.sent,
        )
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

    @Test
    fun setupIllustrationsKeepLayoutDimensionsAcrossDensityScaling() {
        compose.setContent {
            OkouTheme(false) {
                Column(Modifier.width(300.dp)) {
                    ComputerSetupPicture(linux = false, modifier = Modifier.testTag("mac-setup"))
                    ComputerSetupPicture(linux = true, modifier = Modifier.testTag("linux-setup"))
                }
            }
        }
        compose
            .onNodeWithTag("mac-setup")
            .assertWidthIsEqualTo(208.dp)
            .assertHeightIsEqualTo(127.dp)
        compose
            .onNodeWithTag("linux-setup")
            .assertWidthIsEqualTo(138.dp)
            .assertHeightIsEqualTo(100.dp)
    }

    private fun SemanticsNodeInteraction.assertTextColor(expected: Color) {
        val layouts = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        val layout = layouts.single().layoutInput
        assertEquals(layout.text.text, expected, layout.style.color)
    }
}
