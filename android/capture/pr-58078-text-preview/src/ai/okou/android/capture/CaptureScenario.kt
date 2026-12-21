package ai.okou.android.capture

import ai.okou.android.CaptureNavigation
import ai.okou.android.OkouTheme
import ai.okou.android.ScreenCapture
import ai.okou.android.artifacts.LocalFileState
import ai.okou.android.chat.LocalFilePreviewItem
import ai.okou.android.chat.LocalFilePreviewKind
import ai.okou.android.chat.LocalFileViewer
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import java.io.File
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun textPreview() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val nav = CaptureNavigation(instrumentation)
        val dir = instrumentation.targetContext.cacheDir
        fun example(name: String, body: String): LocalFilePreviewItem {
            val file = File(dir, name).apply { writeText(body) }
            return LocalFilePreviewItem(
                name, LocalFilePreviewKind.Document, name, "text/plain", file.length(),
                LocalFileState.Ready(file),
            )
        }
        val source = example("settings.jsonc", """{
  // Notification settings
  "summary": "Show a short reminder when a report is ready to read in the workspace.",
  "enabled": true,
  "interval": 15,
}""")
        val markdown = example("notes.md", "# Meeting notes\n\nDraft the **weekly report** and review the open questions.\n\n- Project milestones\n- Team updates")
        var active by mutableStateOf(source)
        var narrow by mutableStateOf(false)
        val large = Density(device.displayWidth / 320f, 2f)
        fun capture(name: String) {
            device.waitForIdle()
            instrumentation.waitForIdleSync()
            ScreenCapture.takeScreenshot(name)
        }
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    CompositionLocalProvider(LocalDensity provides if (narrow) large else LocalDensity.current) {
                        OkouTheme(dark = false) {
                            key(active.accessKey) {
                                LocalFileViewer(item = active, wide = false, onBack = {}, scopeTitle = "Attachments")
                            }
                        }
                    }
                }
            }
            nav.await(By.text("JSONC"))
            nav.await(By.desc("Wrap lines"))
            capture("source.png")
            nav.await(By.desc("Wrap lines")) { it.isEnabled && it.isClickable }.click()
            nav.await(By.desc("Wrap lines")) { it.isChecked }
            capture("wrapped.png")
            scenario.onActivity { narrow = true }
            nav.await(By.desc("Copy code"))
            capture("narrow.png")
            scenario.onActivity {
                narrow = false
                active = markdown
            }
            nav.await(By.textContains("Meeting notes"))
            nav.await(By.desc("More actions")) { it.isEnabled && it.isClickable }.click()
            nav.await(By.text("Copy content"))
            capture("copy.png")
        }
    }
}
