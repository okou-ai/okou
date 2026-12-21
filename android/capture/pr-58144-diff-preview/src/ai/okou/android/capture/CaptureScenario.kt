package ai.okou.android.capture

import ai.okou.android.CaptureNavigation
import ai.okou.android.OkouTheme
import ai.okou.android.ScreenCapture
import ai.okou.android.artifacts.LocalFileState
import ai.okou.android.chat.LocalFilePreviewItem
import ai.okou.android.chat.LocalFilePreviewKind
import ai.okou.android.chat.LocalFileViewer
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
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
        fun capture(name: String) {
            device.waitForIdle()
            instrumentation.waitForIdleSync()
            ScreenCapture.takeScreenshot(name)
        }
        val jump = By.descContains("Jump to change")
        fun viewer(dark: Boolean, wide: Boolean, steps: () -> Unit) {
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    if (dark) {
                        val style = SystemBarStyle.dark(Color.TRANSPARENT)
                        activity.enableEdgeToEdge(
                            statusBarStyle = style,
                            navigationBarStyle = style,
                        )
                    } else {
                        activity.enableEdgeToEdge()
                    }
                    activity.setContent {
                        OkouTheme(dark = dark) {
                            Surface {
                                androidx.compose.foundation.layout.Box(
                                    Modifier.safeDrawingPadding(),
                                ) {
                                    LocalFileViewer(
                                        item = source,
                                        wide = wide,
                                        onBack = {},
                                        scopeTitle = "Attachments",
                                    )
                                }
                            }
                        }
                    }
                }
                try {
                    nav.await(jump)
                    nav.await(By.textContains("val retries = 4"))
                    steps()
                } catch (failure: Throwable) {
                    ScreenCapture.takeScreenshot("failure.png")
                    TestStorage().openOutputFile("hierarchy.xml").use {
                        device.dumpWindowHierarchy(it)
                    }
                    throw failure
                }
            }
        }
        viewer(dark = false, wide = false) {
            capture("reading.png")
            nav.await(By.desc("Wrap lines")).click()
            nav.await(jump).click()
            nav.await(By.text("Jump to change"))
            capture("directory.png")
            nav.reveal(By.scrollable(true), By.text("@@ -1,2 +1,3 @@ Retry")).click()
            nav.await(By.desc("Previous change")) { it.isEnabled }
            capture("jump.png")
        }
        val originalSize =
            device.executeShellCommand("wm size").substringAfter("Override size: ", "").trim()
        val fontScale =
            device.executeShellCommand("settings get system font_scale").trim().toFloatOrNull()
                ?: 1f
        val density = instrumentation.targetContext.resources.displayMetrics.density
        fun resize(width: Int, height: Int, scale: Float) {
            val size = "${(width * density).toInt()}x${(height * density).toInt()}"
            val _ = device.executeShellCommand("wm size $size")
            val _ = device.executeShellCommand("settings put system font_scale $scale")
            device.waitForIdle()
            instrumentation.waitForIdleSync()
        }
        try {
            resize(320, 800, 2f)
            viewer(dark = true, wide = false) {
                nav.await(By.desc("Wrap lines")).click()
                nav.await(By.desc("Next change")).click()
                nav.await(By.desc("Previous change")) { it.isEnabled }
                capture("large.png")
                nav.await(jump).click()
                nav.await(By.text("Jump to change"))
                capture("large-directory.png")
            }
            resize(880, 660, 1f)
            viewer(dark = false, wide = true) {
                capture("wide.png")
                nav.await(jump).click()
                nav.await(By.text("Jump to change"))
                capture("wide-directory.png")
            }
        } finally {
            val _ = device.executeShellCommand("settings put system font_scale $fontScale")
            val _ = device.executeShellCommand("wm size ${originalSize.ifBlank { "reset" }}")
        }
    }
}
