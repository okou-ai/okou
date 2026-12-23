package ai.okou.android.capture

import ai.okou.android.*
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.waitForStableInActiveWindow
import java.io.ByteArrayOutputStream
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun gallery() =
        runNativeCase("gallery-failure.png", "gallery-hierarchy.xml") {
            val auth = preserveAuth()
            preserveAppState(clearPreferences = true)
            val api = autoClose(ChatListApiFixture())
            api.interceptCommandPath("/api/feature-switches/enabled") {
                jsonResponse("""{"enabled":["chatMediaGallery"]}""")
            }
            val fixture = InlineImageFixture(api)
            val first = "Release overview"
            val second = "Checks by team"
            fixture.install(
                latest =
                    "![$first](/artifacts/${fixture.readyReference})\n\n![$second](/artifacts/${fixture.earlierReference})\n\nAll checks passed.",
                earlier = false,
            )
            val tall = report()
            api.interceptCommandPath("/inline-thumbnail/${fixture.earlierReference}") {
                MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(tall))
            }
            replace(app::chatService, api.service)
            auth.state.value = testAuthenticationState()
            launchMainAndTrackReadyJobs()
            val nav = CaptureNavigation(instrumentation)
            nav.await(app.pkgText("Personal chat")).click()
            fun action(label: String) =
                app.pkgSelector().clickable(true).hasDescendant(By.desc(label))
            fun button(page: Int) = nav.await(action("Media thumbnails, $page of 2"))
            fun image(label: String) =
                nav.await(action(label)) {
                    it.visibleBounds.width() > device.displayWidth / 2 &&
                        it.accessibilityNodeInfo.stateDescription == null
                }
            fun stable() {
                device.waitForStableInActiveWindow(stableTimeoutMs = 1000).screenshot?.recycle()
            }
            fun anchor() = nav.await(app.pkgText("All checks passed.")).visibleBounds.top
            image(first)
            button(1)
            stable()
            val top = anchor()
            ScreenCapture.takeScreenshot("gallery.png")
            ScreenCapture.recordVideo("paging.mp4") {
                button(1).click()
                nav.await(action(second))
                stable()
                check(anchor() == top)
                ScreenCapture.takeScreenshot("strip.png")
                nav.await(action(second)).click()
                button(2)
                image(second)
                stable()
                check(anchor() == top)
                button(2).click()
                image(second)
            }
            stable()
            check(anchor() == top)
            ScreenCapture.takeScreenshot("portrait.png")
            ScreenCapture.recordVideo("fade.mp4", animationDurationScale = 5f) {
                stable()
                button(2).click()
                nav.await(action(first))
                stable()
                check(anchor() == top)
                button(2).click()
                check(device.waitGone(action(first)))
                stable()
                check(anchor() == top)
            }
            withDisplayOverrides(size = "840x2352", density = 420, fontScale = "2.0") {
                check(
                    device.waitCondition {
                        app.resources.configuration.fontScale == 2f &&
                            app.resources.configuration.screenWidthDp <= 320
                    },
                )
                stable()
                val counter =
                    nav.await(
                        app.pkgSelector()
                            .clickable(true)
                            .hasDescendant(By.descContains("Media thumbnails")),
                    )
                if (counter.accessibilityNodeInfo.stateDescription != "Expanded") counter.click()
                nav.await(app.pkgDesc(first))
                nav.await(app.pkgDesc(second))
                stable()
                ScreenCapture.takeScreenshot("large.png")
            }
        }

    private fun report(): ByteArray {
        val image = Bitmap.createBitmap(360, 800, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawColor(Color.parseColor("#182B32"))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        fun label(value: String, y: Float, size: Float, color: String) {
            paint.color = Color.parseColor(color)
            paint.textSize = size
            canvas.drawText(value, 26f, y, paint)
        }
        label("RELEASE  /  04", 52f, 15f, "#8FDACA")
        label("Team checks", 109f, 35f, "#FFFFFF")
        label("6 of 6 passed", 147f, 22f, "#BBD5D5")
        listOf("Design", "Mobile", "Web", "Platform", "Support", "Operations").forEachIndexed {
            i,
            team ->
            val y = 220f + i * 93
            label(team, y, 24f, "#FFFFFF")
            paint.color = Color.parseColor("#82D5BC")
            canvas.drawRoundRect(26f, y + 20, 334f, y + 31, 6f, 6f, paint)
        }
        label("END OF REPORT", 772f, 15f, "#8FDACA")
        return ByteArrayOutputStream().use {
            image.compress(Bitmap.CompressFormat.PNG, 100, it)
            image.recycle()
            it.toByteArray()
        }
    }
}
