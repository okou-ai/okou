package ai.okou.android

import ai.okou.android.designsystem.components.statusandfeedback.*
import ai.okou.android.designsystem.foundations.OkouLightColors
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

private val WAVEFORM_HOST_COLOR = Color(0xFF1E88E5)
private val FILTER_ROW_BACKDROP = Color(0xFF00FF00)
private val FILTER_ROW_GROUND = Color(0xFFFF00FF)
private const val PIXEL_TOLERANCE = 0.05f

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OkouLiveWaveformAndFilterRowTest : CoreUiActivityFixture() {

    @Test
    fun liveWaveformFadesLeadingEdgeOverColoredBackgroundWithoutSurfaceOverlay() {
        compose.setOkouContent {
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
        val message =
            "Expected monotonic leading fade: faint=$faintDist mid=$midDist full=$fullDist"
        assertTrue(message, faintDist > 0.05f && faintDist < midDist && midDist < fullDist)
    }

    @Test
    fun liveWaveformUpdatesLevelsAndHandlesZeroSize() {
        var levels by mutableStateOf(emptyList<Float>())
        var zeroSize by mutableStateOf(true)
        compose.setOkouContent {
            Box(Modifier.background(WAVEFORM_HOST_COLOR).testTag("waveform-host")) {
                OkouLiveWaveform(
                    levels = levels,
                    lastSampleNanos = 0L,
                    intervalMillis = 60L,
                    modifier =
                        if (zeroSize) Modifier.requiredSize(0.dp) else Modifier.size(120.dp, 24.dp),
                    isLive = false,
                )
            }
        }
        compose.waitForIdle()

        compose.runOnIdle { zeroSize = false }
        assertColorNear(
            capturePixels("waveform-host")[207, 4],
            WAVEFORM_HOST_COLOR,
            "Idle baseline dots should leave upper waveform area unpainted",
        )

        compose.runOnIdle { levels = List(40) { 1f } }
        assertColorNear(
            capturePixels("waveform-host")[207, 4],
            OkouLightColors.tokens.foreground,
            "Updating levels must redraw active bars without invalidating size",
        )
    }

    @Test
    fun filterRowFadesOnlyTheScrollableEdgesInLtrAndRtl() {
        val options = List(10) { index -> "Option ${index + 1}" }
        var direction by mutableStateOf(LayoutDirection.Ltr)
        var selected by mutableStateOf(options.first())
        compose.setOkouContent {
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

        fun assertEdges(left: Color, right: Color) {
            val pixels = capturePixels("filter-row")
            assertColorNear(pixels[0, 2], left, "$direction $selected left edge")
            assertColorNear(pixels[pixels.width - 1, 2], right, "$direction $selected right edge")
        }

        assertEdges(FILTER_ROW_BACKDROP, FILTER_ROW_GROUND)
        compose.runOnIdle { selected = options[4] }
        assertEdges(FILTER_ROW_GROUND, FILTER_ROW_GROUND)
        compose.runOnIdle { selected = options.last() }
        assertEdges(FILTER_ROW_GROUND, FILTER_ROW_BACKDROP)
        compose.runOnIdle {
            direction = LayoutDirection.Rtl
            selected = options.first()
        }
        assertEdges(FILTER_ROW_GROUND, FILTER_ROW_BACKDROP)
        compose.runOnIdle { selected = options.last() }
        assertEdges(FILTER_ROW_BACKDROP, FILTER_ROW_GROUND)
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
            compose.advanceAndSettle(32L)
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
    fun standaloneLoadingMarkAnimatesWithoutOkouThemeAndStopsOnReducedMotion() {
        val scale = mutableFloatStateOf(1f)
        var capturedClock: OkouAnimationClock? = null
        compose.withManualClock {
            compose.setContent {
                MaterialTheme(colorScheme = lightColorScheme(background = Color.White)) {
                    capturedClock = LocalOkouAnimationClock.current
                    CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                        OkouLoadingMark(Modifier.testTag("loading-mark"))
                    }
                }
            }

            compose.drawFrames(2)
            assertNull(capturedClock)
            val early = compose.onNodeWithTag("loading-mark").captureToImage().asAndroidBitmap()
            compose.mainClock.advanceTimeBy(600L)
            compose.waitForIdle()
            val later = compose.onNodeWithTag("loading-mark").captureToImage().asAndroidBitmap()
            assertFalse("Expected standalone loading mark to animate", early.sameAs(later))

            compose.runOnUiThread { Snapshot.withMutableSnapshot { scale.floatValue = 0f } }
            compose.drawFrame()
            val stopped = compose.onNodeWithTag("loading-mark").captureToImage().asAndroidBitmap()
            compose.mainClock.advanceTimeBy(600L)
            compose.waitForIdle()
            val settled = compose.onNodeWithTag("loading-mark").captureToImage().asAndroidBitmap()
            assertTrue(
                "Expected standalone loading mark to hold still under reduced motion",
                stopped.sameAs(settled),
            )
        }
        compose.waitForIdle()
    }

    private fun capturePixels(tag: String): PixelMap =
        compose.onNodeWithTag(tag).captureToImage().toPixelMap()

    private fun colorDistance(a: Color, b: Color): Float =
        abs(a.red - b.red) + abs(a.green - b.green) + abs(a.blue - b.blue)

    private fun assertColorNear(actual: Color, expected: Color, message: String) {
        val distance = colorDistance(actual, expected)
        val diagnostic = "$message: expected $expected, got $actual (distance=$distance)"
        assertTrue(diagnostic, distance <= PIXEL_TOLERANCE * 3f)
    }
}
