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
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(InternalComposeTracingApi::class)
private class VoiceTrace : CompositionTracer {
    val composer = AtomicInteger()
    val waveform = AtomicInteger()
    val tray = AtomicInteger()

    override fun isTraceInProgress() = true

    override fun traceEventEnd() = Unit

    override fun traceEventStart(key: Int, dirty1: Int, dirty2: Int, info: String) {
        when {
            info.contains(".ChatComposerField (") -> composer.incrementAndGet()
            info.contains(".OkouLiveWaveform (") -> waveform.incrementAndGet()
            info.contains(".ComposerVoiceTray (") -> tray.incrementAndGet()
        }
    }
}

@OptIn(InternalComposeTracingApi::class)
@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun tapAndHold() =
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
            val mic = app.pkgDesc(R.string.voice_record).enabled(true)
            fun ready() = checkNotNull(device.waitObject(mic)) { "Microphone unavailable" }
            fun tap(name: String) {
                val first = trace.waveform.get()
                ready().click()
                desc(R.string.voice_discard)
                desc(R.string.voice_send_recording)
                desc(R.string.voice_transcribe)
                awaitIme(scenario, true)
                device.assertEventually("No live waveform, composer=${trace.composer.get()}") {
                    trace.waveform.get() - first >= 10
                }
                val parent = trace.composer.get()
                val bar = trace.tray.get()
                val start = trace.waveform.get()
                device.assertEventually("No recording progress") {
                    trace.waveform.get() - start >= 30
                }
                Log.i(
                    "VoiceTray60362",
                    "$name outer=${trace.composer.get()-parent} tray=${trace.tray.get()-bar} waveform=${trace.waveform.get()-start} allOuter=${trace.composer.get()} ime=${scenario.isImeVisible()}",
                )
                check(scenario.isImeVisible())
                ScreenCapture.takeScreenshot("$name.png")
                desc(R.string.voice_discard).click()
                device.assertGone(app.pkgDesc(R.string.voice_discard))
                ready()
                awaitIme(scenario, true)
            }
            editor(enabled = true).click()
            awaitIme(scenario, true)
            ready()
            ScreenCapture.recordVideo("tap.mp4") {
                tap("empty")
                editor(enabled = true).text = "Keep this draft"
                editor(enabled = true, expectedText = "Keep this draft")
                tap("text")
                editor(enabled = true, expectedText = "Keep this draft")
            }
            device.withAnimatorScale(0f) { tap("reduced") }
            editor(enabled = true, expectedText = "Keep this draft")
            val center = ready().visibleCenter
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
            val first = trace.waveform.get()
            touch(MotionEvent.ACTION_DOWN)
            try {
                text(R.string.voice_release_draft)
                device.assertEventually("No hold waveform") { trace.waveform.get() - first >= 16 }
                check(!device.hasObject(app.pkgDesc(R.string.voice_discard)))
                ScreenCapture.takeScreenshot("hold.png")
            } finally {
                touch(MotionEvent.ACTION_UP)
            }
            device.assertGone(app.pkgText(R.string.voice_release_draft))
        }
}
