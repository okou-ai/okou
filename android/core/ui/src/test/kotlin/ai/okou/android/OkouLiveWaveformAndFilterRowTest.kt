package ai.okou.android

import ai.okou.android.designsystem.components.statusandfeedback.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

private val WAVEFORM_HOST_COLOR = Color(0xFF1E88E5)

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OkouLiveWaveformAndFilterRowTest : CoreUiActivityFixture() {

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
}
