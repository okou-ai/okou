package ai.okou.android.capture

import ai.okou.android.CaptureNavigation
import ai.okou.android.OkouTheme
import ai.okou.android.ScreenCapture
import ai.okou.android.artifacts.ImageViewerGroup
import ai.okou.android.artifacts.ImageViewerPage
import ai.okou.android.artifacts.ImageViewerToolbar
import ai.okou.android.artifacts.LocalFileState
import ai.okou.android.artifacts.MediaImageSource
import ai.okou.android.artifacts.PinnedDiskFile
import ai.okou.android.chat.LocalFilePreviewItem
import ai.okou.android.chat.LocalFilePreviewKind
import ai.okou.android.chat.LocalFileViewer
import ai.okou.android.core.ui.R as UiR
import android.app.LocaleManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.media.ExifInterface
import android.os.LocaleList
import android.util.Base64
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Surface
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun imageDetails() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val nav = CaptureNavigation(instrumentation)
        val dir = instrumentation.targetContext.cacheDir

        fun example(file: File, type: String) =
            LocalFilePreviewItem(
                file.name,
                LocalFilePreviewKind.Image,
                file.name,
                type,
                file.length(),
                LocalFileState.Ready(file),
            )
        val file = File(dir, "Blue-hour.jpg")
        val bitmap = Bitmap.createBitmap(1600, 1000, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader =
            LinearGradient(
                0f,
                0f,
                0f,
                1000f,
                intArrayOf(
                    0xff496f9b.toInt(),
                    0xffe8cabe.toInt(),
                    0xfff0d6b2.toInt(),
                    0xff598ea8.toInt(),
                ),
                floatArrayOf(0f, 0.48f, 0.6f, 1f),
                Shader.TileMode.CLAMP,
            )
        canvas.drawPaint(paint)
        paint.shader = null
        paint.color = 0xffffedd0.toInt()
        canvas.drawCircle(1000f, 355f, 90f, paint)
        paint.color = 0xff678498.toInt()
        canvas.drawOval(-300f, 390f, 870f, 618f, paint)
        canvas.drawOval(700f, 480f, 2000f, 605f, paint)
        paint.color = 0xff365064.toInt()
        canvas.drawOval(-720f, 440f, 570f, 688f, paint)
        canvas.drawOval(1170f, 400f, 2200f, 690f, paint)
        paint.color = 0xff193749.toInt()
        canvas.drawOval(-500f, 780f, 920f, 1300f, paint)
        canvas.drawOval(630f, 898f, 2400f, 1300f, paint)
        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
        ExifInterface(file.path).apply {
            setAttribute("Make", "Example")
            setAttribute("Model", "Example Z5")
            setAttribute("LensModel", "Prime 50 mm")
            setAttribute("DateTimeOriginal", "2026:10:18 17:42:00")
            setAttribute("OffsetTimeOriginal", "+08:00")
            setAttribute("FNumber", "2.8")
            setAttribute("ExposureTime", "0.004")
            setAttribute("ISOSpeedRatings", "200")
            setAttribute("FocalLength", "50/1")
            setAttribute("ExposureBiasValue", "-1/3")
            setAttribute("WhiteBalance", "0")
            setAttribute("Flash", "0")
            setAttribute("GPSLatitude", "35/1,12/1,0/1")
            setAttribute("GPSLatitudeRef", "N")
            setAttribute("GPSLongitude", "120/1,30/1,0/1")
            setAttribute("GPSLongitudeRef", "W")
            setAttribute("GPSAltitude", "108/1")
            setAttribute("GPSAltitudeRef", "0")
            setAttribute("Software", "Studio")
            setAttribute("Artist", "Alex")
            setAttribute("Copyright", "Example Studio")
            saveAttributes()
        }
        val photo = example(file, "image/jpeg")
        val gif =
            example(
                File(dir, "Breathe.gif").apply {
                    writeBytes(
                        Base64.decode(
                            "R0lGODlhAQABAIAAAJy71sDZ5CH+/1hYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWP9YWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFj/WFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYjFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYACH/C05FVFNDQVBFMi4wAwEAAAAh+QQACgAAACwAAAAAAQABAAACAkQBACH5BAAKAAAALAAAAAABAAEAAAICTAEAOw==",
                            Base64.DEFAULT,
                        ),
                    )
                },
                "image/gif",
            )
        val plain =
            example(
                File(dir, "Blue-hour.png").apply {
                    outputStream().use {
                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                },
                "image/png",
            )
        val broken =
            example(
                File(dir, "Damaged.png").apply { writeText("Invalid raster") },
                "image/png",
            )
        fun capture(name: String) {
            device.waitForIdle()
            instrumentation.waitForIdleSync()
            ScreenCapture.takeScreenshot(name)
        }
        fun viewer(
            source: LocalFilePreviewItem,
            dark: Boolean,
            wide: Boolean,
            chinese: Boolean = false,
            steps: () -> Unit,
        ) {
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
                    if (source == broken) nav.await(By.textContains("Couldn’t load image"))
                    else nav.await(By.desc(source.filename))
                    nav.await(By.desc(Pattern.compile("Image actions|图片操作"))).click()
                    nav.await(By.text(Pattern.compile("Image details|图片详情")))
                    if (source == photo && !wide && !dark && !chinese) capture("menu.png")
                    nav.await(By.text(Pattern.compile("Image details|图片详情"))).click()
                    if (source == broken) {
                        nav.await(By.textContains("Original image details are unavailable."))
                    } else {
                        nav.await(By.text(Pattern.compile("(?s).*(Original resolution|原始分辨率).*")))
                    }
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
        viewer(photo, dark = false, wide = false) {
            capture("photo.png")
            nav.reveal(By.scrollable(true), By.textContains("Latitude"))
            capture("capture.png")
            nav.scrollToEnd(By.scrollable(true))
            nav.await(By.textContains("Copyright"))
            capture("location.png")
            check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            nav.await(By.desc("Image actions"))
        }
        val pinned = file.copyTo(File(dir, "pinned-original"), overwrite = true)
        val media =
            mutableStateOf(
                MediaImageSource(hasCatalog = true, localFileState = LocalFileState.Ready(file)),
            )
        val applied = CountDownLatch(1)
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.enableEdgeToEdge()
                activity.setContent {
                    OkouTheme(dark = false) {
                        Surface(Modifier.safeDrawingPadding()) {
                            ImageViewerGroup(
                                pager = rememberPagerState { 1 },
                                wide = false,
                                activeUnavailable = false,
                                toolbar = { _, _ ->
                                    ImageViewerToolbar(
                                        backLabel = UiR.string.okou_back,
                                        onBack = {},
                                        wide = false,
                                        expanded = false,
                                        onExpand = null,
                                        saveEnabled = false,
                                        onSave = null,
                                        onShare = null,
                                        onSource = null,
                                        scopeTitle = "Message attachments",
                                    )
                                },
                            ) { _, zoom, viewerState, _, modifier, scale ->
                                val current = media.value
                                ImageViewerPage(
                                    current,
                                    file.name,
                                    zoom,
                                    viewerState,
                                    modifier,
                                    scale,
                                )
                                if (current.sourceFile != null) SideEffect { applied.countDown() }
                            }
                        }
                    }
                }
            }
            nav.await(By.desc(file.name))
            nav.await(By.desc("Image actions")).click()
            nav.await(By.text("Image details")).click()
            nav.await(By.textContains("Original resolution"))
            nav.scrollToEnd(By.scrollable(true))
            val copyright = By.textContains("Copyright")
            val before = nav.await(copyright).visibleBounds
            capture("staged.png")
            scenario.onActivity {
                media.value =
                    media.value.copy(
                        originalName = file.name,
                        sourceFile = PinnedDiskFile(pinned, "upload", { null }, {}),
                    )
            }
            check(applied.await(10, TimeUnit.SECONDS)) { "Pinned original did not reach the page" }
            device.waitForIdle()
            val after = nav.await(copyright).visibleBounds
            check(before == after) { "Copyright row moved from $before to $after" }
            capture("pinned.png")
        }
        val invalid = file.copyTo(File(dir, "Partial.jpg"), overwrite = true)
        ExifInterface(invalid.path).apply {
            setAttribute("GPSLatitude", "31/1,99/1,0/1")
            saveAttributes()
        }
        viewer(example(invalid, "image/jpeg"), dark = false, wide = false) {
            nav.scrollToEnd(By.scrollable(true))
            nav.await(By.textContains("Copyright"))
            nav.await(By.textContains("108 m"))
            check(!device.hasObject(By.textContains("Latitude")))
            check(!device.hasObject(By.textContains("Longitude")))
            capture("partial.png")
        }
        viewer(broken, dark = false, wide = false) {
            nav.await(By.textContains("14 B"))
            check(!device.hasObject(By.textContains("Original resolution")))
            capture("damaged.png")
        }
        viewer(gif, dark = false, wide = false) {
            nav.await(By.textContains("Infinite"))
            nav.await(By.textContains("997 B"))
            capture("animated.png")
        }
        val localeManager =
            checkNotNull(instrumentation.targetContext.getSystemService(LocaleManager::class.java))
        val originalLocales = localeManager.applicationLocales
        try {
            localeManager.applicationLocales = LocaleList.forLanguageTags("zh-Hans-CN")
            device.waitForIdle()
            instrumentation.waitForIdleSync()
            viewer(photo, dark = false, wide = false, chinese = true) {
                capture("photo-zh.png")
                nav.scrollToEnd(By.scrollable(true))
                nav.await(By.text(Pattern.compile("(?s).*(Copyright|版权).*")))
                capture("location-zh.png")
            }
        } finally {
            localeManager.applicationLocales = originalLocales
            device.waitForIdle()
            instrumentation.waitForIdleSync()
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
            viewer(photo, dark = true, wide = false) {
                capture("large.png")
            }
            resize(880, 660, 1f)
            viewer(plain, dark = false, wide = true) {
                capture("wide.png")
            }
        } finally {
            val _ = device.executeShellCommand("settings put system font_scale $fontScale")
            val _ = device.executeShellCommand("wm size ${originalSize.ifBlank { "reset" }}")
        }
    }
}
