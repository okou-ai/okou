package ai.okou.android

import ai.okou.android.designsystem.components.statusandfeedback.OkouLiveWaveform
import ai.okou.android.designsystem.components.statusandfeedback.OkouLoadingMark
import ai.okou.android.designsystem.foundations.OkouLightColors
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import kotlin.math.abs
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private val WAVEFORM_HOST_COLOR = Color(0xFF1E88E5)
private val FILTER_ROW_BACKDROP = Color(0xFF00FF00)
private val FILTER_ROW_GROUND = Color(0xFFFF00FF)
private const val PIXEL_TOLERANCE = 0.05f

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OkouLiveWaveformAndFilterRowTest : CoreUiActivityFixture() {

    @Test
    fun liveWaveformFadesLeadingEdgeOverColoredBackgroundWithoutSurfaceOverlay() {
        compose.setContent {
            OkouTheme(dark = false) {
                Box(Modifier.background(WAVEFORM_HOST_COLOR).testTag("waveform-host")) {
                    OkouLiveWaveform(
                        levels = List(40) { 1f },
                        lastSampleNanos = 0L,
                        intervalMillis = 60L,
                        modifier = Modifier.size(120.dp, 24.dp),
                        isLive = false,
                    )
                }
            }
        }

        // At xhdpi (1dp = 2px): width = 240px, height = 48px, bar = 6px, step = 10px, fade = 48px.
        // With isLive = false (progress = 1f), x = 224 - slot * 10:
        // slot 22 spans 4..10 (center 7), slot 20 spans 24..30 (center 27), slot 2 spans 204..210.
        val pixels = capturePixels("waveform-host")
        val y = pixels.height / 2
        val foreground = OkouLightColors.tokens.foreground
        val edge = pixels[0, y]
        val faintBar = pixels[7, y]
        val midFadeBar = pixels[27, y]
        val fullBar = pixels[207, y]

        assertColorNear(edge, WAVEFORM_HOST_COLOR, "Leading edge must remain transparent to host")
        assertColorNear(fullBar, foreground, "Bar past 24dp fade must draw solid foreground")
        val faintDist = colorDistance(faintBar, WAVEFORM_HOST_COLOR)
        val midDist = colorDistance(midFadeBar, WAVEFORM_HOST_COLOR)
        val fullDist = colorDistance(fullBar, WAVEFORM_HOST_COLOR)
        assertTrue(
            "Expected monotonic leading fade: faint=$faintDist mid=$midDist full=$fullDist",
            faintDist > 0.05f && faintDist < midDist && midDist < fullDist,
        )
    }

    @Test
    fun liveWaveformUpdatesLevelsAndHandlesZeroSize() {
        var levels by mutableStateOf(emptyList<Float>())
        var zeroSize by mutableStateOf(true)
        compose.setContent {
            OkouTheme(dark = false) {
                Box(Modifier.background(WAVEFORM_HOST_COLOR).testTag("waveform-host")) {
                    OkouLiveWaveform(
                        levels = levels,
                        lastSampleNanos = 0L,
                        intervalMillis = 60L,
                        modifier =
                            if (zeroSize) Modifier.requiredSize(0.dp)
                            else Modifier.size(120.dp, 24.dp),
                        isLive = false,
                    )
                }
            }
        }
        compose.waitForIdle()

        compose.runOnIdle { zeroSize = false }
        val idlePixels = capturePixels("waveform-host")
        assertColorNear(
            idlePixels[207, 4],
            WAVEFORM_HOST_COLOR,
            "Idle baseline dots should leave upper waveform area unpainted",
        )

        compose.runOnIdle { levels = List(40) { 1f } }
        val activePixels = capturePixels("waveform-host")
        assertColorNear(
            activePixels[207, 4],
            OkouLightColors.tokens.foreground,
            "Updating levels must redraw active bars without invalidating size",
        )
    }

    @Test
    fun filterRowCachesEdgeFadesAcrossScrollPositionsInLtrAndRtl() {
        val options = List(10) { index -> "Option ${index + 1}" }
        var direction by mutableStateOf(LayoutDirection.Ltr)
        var selected by mutableStateOf(options.first())
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(LocalLayoutDirection provides direction) {
                    WorkspaceFilterRow(
                        options = options,
                        selected = selected,
                        role = Role.Tab,
                        label = { it },
                        modifier =
                            Modifier.width(160.dp)
                                .background(FILTER_ROW_BACKDROP)
                                .testTag("filter-row"),
                        contentPadding = PaddingValues(vertical = 4.dp),
                        ground = FILTER_ROW_GROUND,
                        onSelect = { selected = it },
                    )
                }
            }
        }

        // LTR start: no leading fade, trailing fade active.
        val ltrStart = capturePixels("filter-row")
        assertColorNear(ltrStart[0, 2], FILTER_ROW_BACKDROP, "LTR start left edge unmasked")
        assertColorNear(
            ltrStart[ltrStart.width - 1, 2],
            FILTER_ROW_GROUND,
            "LTR start right edge faded",
        )

        // LTR middle: both edges faded.
        compose.runOnIdle { selected = options[4] }
        val ltrMiddle = capturePixels("filter-row")
        assertColorNear(ltrMiddle[0, 2], FILTER_ROW_GROUND, "LTR middle left edge faded")
        assertColorNear(
            ltrMiddle[ltrMiddle.width - 1, 2],
            FILTER_ROW_GROUND,
            "LTR middle right edge faded",
        )

        // LTR end: leading fade active, trailing edge unmasked.
        compose.runOnIdle { selected = options.last() }
        val ltrEnd = capturePixels("filter-row")
        assertColorNear(ltrEnd[0, 2], FILTER_ROW_GROUND, "LTR end left edge faded")
        assertColorNear(
            ltrEnd[ltrEnd.width - 1, 2],
            FILTER_ROW_BACKDROP,
            "LTR end right edge unmasked",
        )

        // RTL start: physical left edge overflows (faded), physical right edge at start (unmasked).
        compose.runOnIdle {
            direction = LayoutDirection.Rtl
            selected = options.first()
        }
        val rtlStart = capturePixels("filter-row")
        assertColorNear(rtlStart[0, 2], FILTER_ROW_GROUND, "RTL start left edge faded")
        assertColorNear(
            rtlStart[rtlStart.width - 1, 2],
            FILTER_ROW_BACKDROP,
            "RTL start right edge unmasked",
        )

        // RTL end: physical left edge unmasked, physical right edge faded.
        compose.runOnIdle { selected = options.last() }
        val rtlEnd = capturePixels("filter-row")
        assertColorNear(rtlEnd[0, 2], FILTER_ROW_BACKDROP, "RTL end left edge unmasked")
        assertColorNear(rtlEnd[rtlEnd.width - 1, 2], FILTER_ROW_GROUND, "RTL end right edge faded")
    }

    @Test
    fun filterRowHandlesZeroWidthLayoutWithoutThrowing() {
        compose.setContent {
            OkouTheme(dark = false) {
                WorkspaceFilterRow(
                    options = listOf("One", "Two"),
                    selected = "One",
                    role = Role.Tab,
                    label = { it },
                    modifier = Modifier.requiredWidth(0.dp),
                    onSelect = {},
                )
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun liveWaveformStopsFrameLoopBelowStartedAndResumesAtStarted() {
        var lifecycle by mutableStateOf(Lifecycle.State.CREATED)
        var lastSampleNanos by mutableLongStateOf(0L)
        compose.setContent {
            OkouTheme(dark = false) {
                ScopedEntryLifecycleOwner(maxState = lifecycle) {
                    Box(Modifier.background(WAVEFORM_HOST_COLOR).testTag("waveform-host")) {
                        OkouLiveWaveform(
                            levels = List(24) { if (it % 2 == 0) 1f else 0.15f },
                            lastSampleNanos = lastSampleNanos,
                            intervalMillis = 60L,
                            modifier = Modifier.size(120.dp, 24.dp),
                            isLive = true,
                        )
                    }
                }
            }
        }

        // Settling idle under autoAdvance proves CREATED does not run the frame loop.
        compose.waitForIdle()

        compose.withManualClock {
            compose.runOnIdle {
                Snapshot.withMutableSnapshot {
                    lastSampleNanos = compose.mainClock.currentTime * 1_000_000L
                    lifecycle = Lifecycle.State.STARTED
                }
            }
            compose.drawFrames(2)
            val early = compose.onNodeWithTag("waveform-host").captureToImage().asAndroidBitmap()
            compose.mainClock.advanceTimeBy(32L)
            compose.waitForIdle()
            val later = compose.onNodeWithTag("waveform-host").captureToImage().asAndroidBitmap()
            assertFalse("Expected live waveform to animate while STARTED", early.sameAs(later))

            compose.runOnIdle {
                Snapshot.withMutableSnapshot { lifecycle = Lifecycle.State.CREATED }
            }
            compose.drawFrame()
        }
        compose.waitForIdle()
    }

    @Test
    fun loadingMarkStopsInfiniteTransitionBelowStartedAndAnimatesAtStarted() {
        var lifecycle by mutableStateOf(Lifecycle.State.CREATED)
        compose.setContent {
            OkouTheme(dark = false) {
                ScopedEntryLifecycleOwner(maxState = lifecycle) {
                    OkouLoadingMark(Modifier.testTag("loading-mark"))
                }
            }
        }

        // Settling idle under autoAdvance proves CREATED does not run rememberInfiniteTransition.
        compose.waitForIdle()

        compose.withManualClock {
            compose.runOnIdle {
                Snapshot.withMutableSnapshot { lifecycle = Lifecycle.State.STARTED }
            }
            compose.drawFrames(2)
            val early = compose.onNodeWithTag("loading-mark").captureToImage().asAndroidBitmap()
            compose.mainClock.advanceTimeBy(600L)
            compose.waitForIdle()
            val later = compose.onNodeWithTag("loading-mark").captureToImage().asAndroidBitmap()
            assertFalse("Expected loading mark to animate while STARTED", early.sameAs(later))

            compose.runOnIdle {
                Snapshot.withMutableSnapshot { lifecycle = Lifecycle.State.CREATED }
            }
            compose.drawFrame()
        }
        compose.waitForIdle()
    }

    private fun capturePixels(tag: String): PixelMap =
        compose.onNodeWithTag(tag).captureToImage().toPixelMap()

    private fun colorDistance(a: Color, b: Color): Float =
        abs(a.red - b.red) + abs(a.green - b.green) + abs(a.blue - b.blue)

    private fun assertColorNear(actual: Color, expected: Color, message: String) {
        val distance = colorDistance(actual, expected)
        assertTrue(
            "$message: expected $expected, got $actual (distance=$distance)",
            distance <= PIXEL_TOLERANCE * 3f,
        )
    }
}
