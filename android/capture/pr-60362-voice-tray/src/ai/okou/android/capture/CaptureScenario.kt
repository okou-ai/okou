package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.feature.chatlist.R as ChatListR
import ai.okou.android.feature.composer.R
import android.Manifest
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionTracer
import androidx.compose.runtime.InternalComposeTracingApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(InternalComposeTracingApi::class)
private class VoiceTrace : CompositionTracer {
    val composer = AtomicInteger()
    val waveform = CountDownLatch(50)
    val tray = AtomicInteger()

    override fun isTraceInProgress() = true

    override fun traceEventEnd() = Unit

    override fun traceEventStart(key: Int, dirty1: Int, dirty2: Int, info: String) {
        when {
            info.contains(".ChatComposerField (") -> composer.incrementAndGet()
            info.contains(".OkouLiveWaveform (") -> waveform.countDown()
            info.contains(".ComposerVoiceTray (") -> tray.incrementAndGet()
        }
    }
}

@OptIn(InternalComposeTracingApi::class)
@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun holdToDraft() =
        runNativeCase("voice-failure.png", "voice-hierarchy.xml") {
            val authentication = preserveAuth()
            preserveAppState(clearPreferences = true)
            val fixture = autoClose(ComposerApiFixture())
            replace(app::chatService, fixture.workspace)
            replace(app::composerService, fixture.service)
            replace(app::journalStore, createJournal("voice-native-"))
            authentication.state.value = testAuthenticationState()
            instrumentation.uiAutomation.grantRuntimePermission(
                app.packageName,
                Manifest.permission.RECORD_AUDIO,
            )
            val trace = VoiceTrace()
            instrumentation.onMain { Composer.setTracer(trace) }
            onCleanup { instrumentation.onMain { Composer.setTracer(null) } }
            val scenario = launchMainAndTrackReadyJobs(readyJobs = ::composerJobs)
            text(ChatListR.string.chat_new_message).click()

            editor(enabled = true).click()
            editor(enabled = true).text = "Keep this draft"
            awaitIme(scenario, true)
            val center =
                checkNotNull(device.waitObject(app.pkgDesc(R.string.voice_record).enabled(true)))
                    .visibleCenter
            ScreenCapture.recordVideo("hold.mp4") {
                val start = SystemClock.uptimeMillis()
                fun touch(action: Int) {
                    val event =
                        MotionEvent.obtain(
                            start,
                            SystemClock.uptimeMillis(),
                            action,
                            center.x.toFloat(),
                            center.y.toFloat(),
                            0,
                        )
                    event.source = InputDevice.SOURCE_TOUCHSCREEN
                    try {
                        check(instrumentation.uiAutomation.injectInputEvent(event, true))
                    } finally {
                        event.recycle()
                    }
                }

                touch(MotionEvent.ACTION_DOWN)
                try {
                    check(trace.waveform.await(15, TimeUnit.SECONDS))
                    check(trace.tray.get() == 0)
                    Log.i(
                        "VoiceTray60362",
                        "hold waveform=50 tray=${trace.tray.get()} elapsedMs=${SystemClock.uptimeMillis()-start}",
                    )
                } finally {
                    touch(MotionEvent.ACTION_UP)
                }
                desc(R.string.voice_delete)
                device.assertGone(app.pkgText(R.string.voice_release_draft))
                editor(enabled = true, expectedText = "Keep this draft")
                check(fixture.inputs.isEmpty())
            }
        }
}
