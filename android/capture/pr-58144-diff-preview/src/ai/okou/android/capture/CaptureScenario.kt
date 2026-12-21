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
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import java.io.File
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun diffPreview() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val nav = CaptureNavigation(instrumentation)
        val dir = instrumentation.targetContext.cacheDir
        fun example(name: String, body: String): LocalFilePreviewItem {
            val file = File(dir, name).apply { writeText(body) }
            return LocalFilePreviewItem(
                name,
                LocalFilePreviewKind.Document,
                name,
                "text/plain",
                file.length(),
                LocalFileState.Ready(file),
            )
        }
        val source =
            example(
                "retry-policy.patch",
                """diff --git a/src/Retry.kt b/src/Retry.kt
--- a/src/Retry.kt
+++ b/src/Retry.kt
@@ -6,4 +6,5 @@ class RetryPolicy
     val enabled = true
-    val retries = 2
-    val delayMs = 500
+    val retries = 4
+    val delayMs = 800
+    val maxDelayMs = 8000
     val jitter = true
@@ -21,3 +22,4 @@ fun shouldRetry
     if (!enabled) return false
-    return code >= 500
+    return code == 429 ||
+        code in 500..599
 }
diff --git a/src/Sync.kt b/src/Sync.kt
--- a/src/Sync.kt
+++ b/src/Sync.kt
@@ -8,2 +8,2 @@ fun sync()
-    return call(2)
+    return call(policy.retries)
 }
diff --git a/docs/notes.md b/docs/notes.md
--- a/docs/notes.md
+++ b/docs/notes.md
@@ -1,2 +1,3 @@ Retry
 # Retry
-Default: 2
+Default: 4
+Maximum waiting time: 8000 milliseconds for a single request.
""",
            )
        var narrow by mutableStateOf(false)
        val large = Density(device.displayWidth / 320f, 2f)
        fun capture(name: String) {
            device.waitForIdle()
            instrumentation.waitForIdleSync()
            ScreenCapture.takeScreenshot(name)
        }
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.enableEdgeToEdge()
                activity.setContent {
                    CompositionLocalProvider(
                        LocalDensity provides if (narrow) large else LocalDensity.current,
                    ) {
                        OkouTheme(dark = narrow) {
                            Surface {
                                androidx.compose.foundation.layout.Box(
                                    Modifier.safeDrawingPadding(),
                                ) {
                                    key(narrow) {
                                        LocalFileViewer(
                                            item = source,
                                            wide = false,
                                            onBack = {},
                                            scopeTitle = "Attachments",
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            try {
                val jump = By.descContains("Jump to change")
                nav.await(jump)
                nav.await(By.textContains("val retries = 4"))
                capture("reading.png")
                nav.await(By.desc("Wrap lines")).click()
                nav.await(jump).click()
                nav.await(By.text("Jump to change"))
                capture("directory.png")
                nav.await(By.text("@@ -1,2 +1,3 @@ Retry")).click()
                nav.await(By.desc("Previous change"))
                capture("jump.png")
                scenario.onActivity { narrow = true }
                nav.await(By.desc("Wrap lines")).click()
                nav.await(jump)
                capture("large.png")
                nav.await(jump).click()
                nav.await(By.text("Jump to change"))
                capture("large-directory.png")
            } catch (failure: Throwable) {
                runCatching { ScreenCapture.takeScreenshot("failure.png") }
                runCatching {
                    TestStorage().openOutputFile("hierarchy.xml").use {
                        device.dumpWindowHierarchy(it)
                    }
                }
                throw failure
            }
        }
    }
}
