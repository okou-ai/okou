package ai.okou.android.capture

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CaptureNavigation
import ai.okou.android.ComposerApiFixture
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.ScreenCapture
import ai.okou.android.chatListRegion
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.preferences.MemberTheme
import ai.okou.android.runNativeCase
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import ai.okou.android.waitCondition
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.KeyEvent
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.takeScreenshot
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Job
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun sentAttachments() {
        capture(360, "1.0", MemberTheme.LIGHT, "bubble.png")
        capture(320, "1.5", MemberTheme.DARK, "narrow-dark.png")
        capture(320, "2.0", MemberTheme.LIGHT, "narrow-large.png")
    }

    private fun capture(width: Int, scale: String, theme: MemberTheme, name: String) =
        runNativeCase("failed-$name", "failed-$name.xml") {
            val nav = CaptureNavigation(instrumentation)
            val full = width == 360
            val auth = preserveAuth()
            preserveAppState(clearPreferences = true)
            val fixture = autoClose(ComposerApiFixture())
            replace(app::initialPreferences, testPreferences().copy(theme = theme))
            replace(app::chatService, fixture.service)
            replace(app::composerService, fixture.service)
            replace(app::journalStore, createJournal("safe-attachments-"))
            auth.state.value = testAuthenticationState(user = "capture-$width-$scale")
            val files = fixture.chats
            val denied = AtomicBoolean(full)
            val requests = CopyOnWriteArrayList<String>()
            val bytes = sampleImage()
            val marked = "22222222-2222-4222-8222-222222222222"
            val normal = "33333333-3333-4333-8333-333333333333"
            val image =
                if (full) {
                    """{"type":"file","fileId":"$marked","filenameSnapshot":"invoice.annotated.png","contentType":"image/png"}"""
                } else {
                    """{"type":"file","fileId":"11111111-1234-4111-8111-111111111111","filenameSnapshot":"invoice.jpg","contentType":"image/jpeg","annotatedFileId":"$marked"}"""
                }
            val message =
                """
                {"userMessage":{"version":1,"parts":[
                  {"type":"text","text":"Check the total · 核对金额"},
                  $image,
                  {"type":"file","fileId":"55555555-5555-4555-8555-555555555555","filenameSnapshot":"redacted.jpg","contentType":"image/jpeg","annotations":{"marks":[{"id":"cover","shape":"redact","rect":{"x":0.1,"y":0.2,"width":0.6,"height":0.3}}]}},
                  {"type":"file","fileId":"$normal","filenameSnapshot":"账单 Dec.pdf","contentType":"application/pdf"},
                  {"type":"file","fileId":"gmail_run_44444444-4444-4444-8444-444444444444","filenameSnapshot":"账单 Dec.pdf","contentType":"application/pdf"}
                ]}}
            """
                    .trimIndent()
            files.setHistoryEvents(
                CHAT_PERSONAL,
                listOf(
                    historyEventWire("input", 17, type = "input.prompt", payload = message),
                    historyEventWire(
                        HISTORY_LAST_EVENT,
                        37,
                        type = "run.completed",
                        payload = "null",
                    ),
                ),
            )
            files.interceptCommand { request ->
                val url = checkNotNull(request.requestUrl)
                when (url.encodedPath) {
                    "/api/web/file-url" -> {
                        val target = checkNotNull(url.queryParameter("file_id"))
                        requests += target
                        if (denied.get() || target != marked) MockResponse().setResponseCode(404)
                        else {
                            val signed =
                                files.server.url("/files/invoice.png?X-Amz-Signature=sample")
                            jsonResponse(
                                """{"url":"$signed","downloadUrl":"$signed","previewImageUrl":null,"expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}""",
                            )
                        }
                    }
                    "/files/invoice.png" ->
                        MockResponse()
                            .setHeader("Content-Type", "image/png")
                            .setBody(Buffer().write(bytes))
                    else -> null
                }
            }
            withDisplayOverrides(size = "${width * 2}x1600", density = 320, fontScale = scale) {
                withTrackedMain(
                    readyJobs = { ready ->
                        listOf(ready.chats, ready.composer, ready.chatArtifacts).map {
                            it.viewModelScope.coroutineContext[Job]
                        }
                    },
                ) { scenario ->
                    nav.reveal(chatListRegion(app), By.text("Personal chat")).click()
                    nav.await(By.textContains("This run only"))
                    if (full) nav.await(By.textContains("redacted.jpg"))
                    val tile = By.descContains("invoice.annotated.png")
                    if (full) {
                        nav.await(tile) {
                            it.isClickable &&
                                it.accessibilityNodeInfo.stateDescription?.toString() ==
                                    "Couldn’t load image"
                        }
                        ScreenCapture.takeScreenshot("failed.png")
                        denied.set(false)
                        nav.await(tile) { it.isClickable && it.isEnabled }.click()
                    }
                    check(device.waitCondition { hasMarkedPixels() }) {
                        "Missing marked image for $name, requests=$requests"
                    }
                    nav.await(By.textContains("This run only"))
                    scenario.onActivity { activity ->
                        val config = activity.resources.configuration
                        check(
                            config.screenWidthDp == width && config.fontScale == scale.toFloat(),
                        ) {
                            config.toString()
                        }
                    }
                    ScreenCapture.takeScreenshot(name)
                    if (full) {
                        // A loaded image exposes its name inside the tappable tile.
                        denied.set(true)
                        nav.await(tile).click()
                        val retry = By.text("Try again")
                        nav.await(retry)
                        ScreenCapture.takeScreenshot("viewer-failed.png")
                        denied.set(false)
                        nav.await(retry).click()
                        desc(MediaR.string.artifact_image_actions)
                        check(
                            device.waitCondition {
                                hasMarkedPixels() && requests.count { it == marked } >= 4
                            },
                        )
                        ScreenCapture.takeScreenshot("viewer.png")
                        check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                        nav.await(By.textContains("This run only"))
                        check(
                            device.waitCondition {
                                hasMarkedPixels() && requests.count { it == marked } >= 5
                            },
                        ) {
                            "Missing thumbnail after viewer retry, requests=$requests"
                        }
                        ScreenCapture.takeScreenshot("return.png")
                        editor(enabled = true).click()
                        editor(enabled = true, requireFocus = true)
                        awaitIme(scenario, true)
                        nav.await(By.textContains("This run only"))
                        ScreenCapture.takeScreenshot("keyboard.png")
                    }
                    check(marked in requests && requests.all { it == marked || it == normal }) {
                        requests.toString()
                    }
                }
            }
        }

    private val accent = Color.rgb(0, 137, 126)

    private fun hasMarkedPixels(): Boolean {
        val screen = takeScreenshot()
        val bitmap = checkNotNull(screen.copy(Bitmap.Config.ARGB_8888, false))
        screen.recycle()
        return try {
            var count = 0
            for (y in 0 until bitmap.height step 6) {
                for (x in 0 until bitmap.width step 6) {
                    if (bitmap.getPixel(x, y) == accent && ++count > 25) return true
                }
            }
            false
        } finally {
            bitmap.recycle()
        }
    }

    private fun sampleImage(): ByteArray {
        val image = Bitmap.createBitmap(720, 540, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        canvas.drawColor(Color.WHITE)
        paint.color = accent
        canvas.drawRect(0f, 0f, 720f, 104f, paint)
        paint.color = Color.WHITE
        paint.textSize = 44f
        canvas.drawText("Invoice   /   2048", 42f, 68f, paint)
        paint.color = Color.rgb(25, 37, 48)
        paint.textSize = 34f
        canvas.drawText("Account", 42f, 193f, paint)
        canvas.drawRect(235f, 150f, 667f, 206f, paint)
        canvas.drawText("Design review", 42f, 301f, paint)
        canvas.drawText("$420.00", 515f, 301f, paint)
        canvas.drawLine(40f, 350f, 680f, 350f, paint)
        paint.textSize = 46f
        canvas.drawText("Total", 42f, 448f, paint)
        canvas.drawText("$420.00", 480f, 448f, paint)
        paint.color = Color.rgb(231, 82, 38)
        paint.strokeWidth = 9f
        paint.style = Paint.Style.STROKE
        canvas.drawOval(438f, 370f, 697f, 493f, paint)
        return ByteArrayOutputStream().use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            image.recycle()
            it.toByteArray()
        }
    }
}
