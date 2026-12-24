package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.api.generated.SessionOutputDelta
import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.artifacts.artifactProblem
import ai.okou.android.chat.ChatArtifactActions
import ai.okou.android.chat.ConversationLinkActions
import ai.okou.android.chat.HistoryMarkdown
import ai.okou.android.chat.RunOutputSignal
import ai.okou.android.core.media.R as MediaR
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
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
            withDisplayOverrides(size = "720x1600", density = 320) {
                val auth = preserveAuth()
                preserveAppState(clearPreferences = true)
                val api = autoClose(ChatListApiFixture())
                api.interceptCommandPath("/api/feature-switches/enabled") {
                    jsonResponse("""{"enabled":["chatMediaGallery"]}""")
                }
                val fixture = InlineImageFixture(api)
                val first = "Release overview"
                val second = "Team checks"
                val prompt =
                    promptEventWire(
                        "dddddddd-dddd-4ddd-8ddd-dddddddddddd",
                        1,
                        "Show me the release reports.",
                    )
                val id = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
                val overview = "![$first](/artifacts/${fixture.readyReference})"
                val more =
                    "\n\n[$second](/artifacts/${fixture.earlierReference}#detail)\n\nAll checks passed."
                fixture.install(earlier = false)
                api.setHistoryEvents(CHAT_PERSONAL, listOf(prompt))
                val tall = report()
                api.interceptCommandPath("/inline-thumbnail/${fixture.earlierReference}") {
                    MockResponse()
                        .setHeader("Content-Type", "image/png")
                        .setBody(Buffer().write(tall))
                }
                api.interceptCommandPath("/inline-original/${fixture.earlierReference}") {
                    MockResponse()
                        .setHeader("Content-Type", "image/png")
                        .setBody(Buffer().write(tall))
                }
                val realtime = TestRealtimeService()
                replace(app::chatService, api.service)
                replace(app::controlService, api.service)
                replace(app::realtimeService, realtime)
                auth.state.value = testAuthenticationState()
                val nav = CaptureNavigation(instrumentation)
                fun action(label: String) =
                    app.pkgSelector().clickable(true).hasDescendant(By.desc(label))
                fun image(label: String) =
                    nav.await(action(label)) {
                        it.visibleBounds.width() > device.displayWidth / 2 &&
                            it.accessibilityNodeInfo.stateDescription == null
                    }
                fun button(label: String) =
                    nav.await(action(label)) {
                        it.visibleBounds.width() < device.displayWidth / 3 && it.isEnabled
                    }
                fun stable() {
                    device.waitForStableInActiveWindow(stableTimeoutMs = 1000).screenshot?.recycle()
                }
                fun append(index: Long, text: String) {
                    realtime.output(
                        RunOutputSignal.Delta(
                            SessionOutputDelta(
                                CHAT_PERSONAL,
                                HISTORY_RUN,
                                id,
                                "gallery",
                                CHAT_DATE,
                                index,
                                text,
                            ),
                        ),
                    )
                }
                fun anchor() = nav.await(app.pkgText("All checks passed.")).visibleBounds.top
                if (device.windowAnimatorScale() > 0f) {
                    // Isolate the production reply renderer from unrelated chat animations.
                    val single = overview + "\n\nAll checks passed."
                    val body = mutableStateOf(single)
                    val margin = mutableStateOf(24.dp)
                    device.withAnimatorScale(0f) {
                        launchMainAndTrackReadyJobs().onActivity { activity ->
                            val images =
                                InlineArtifactImages(
                                    api.service.artifacts,
                                    activity.lifecycleScope,
                                ) {
                                    artifactProblem(it)
                                }
                            val actions =
                                ChatArtifactActions(
                                    open = { _, _ -> },
                                    restoreKey = null,
                                    restored = {},
                                    images = images,
                                    threadId = CHAT_PERSONAL,
                                    mediaGalleryEnabled = true,
                                )
                            val links = ConversationLinkActions({ _, _ -> }, null, {})
                            activity.setContent {
                                OkouTheme {
                                    Column(
                                        Modifier.fillMaxSize()
                                            .background(MaterialTheme.colorScheme.background)
                                            .systemBarsPadding()
                                            .padding(horizontal = margin.value, vertical = 36.dp),
                                    ) {
                                        HistoryMarkdown(
                                            source = body.value,
                                            style = MaterialTheme.typography.bodyLarge,
                                            artifacts = actions,
                                            messageId = id,
                                            artifactTurnKey = id,
                                            links = links,
                                        )
                                    }
                                }
                            }
                        }
                        image(first)
                        stable()
                    }
                    val before = anchor()
                    ScreenCapture.recordVideo("append.mp4", animationDurationScale = 4f) {
                        instrumentation.runOnMainSync { body.value = overview + more }
                        button(second)
                        stable()
                        check(anchor() == before + 128)
                    }
                    ScreenCapture.recordVideo("paging.mp4") {
                        button(second).click()
                        image(second)
                        stable()
                        check(anchor() == before + 128)
                        check(image(second).visibleBounds.bottom < button(first).visibleBounds.top)
                    }
                    ScreenCapture.recordVideo("dismiss.mp4", animationDurationScale = 4f) {
                        instrumentation.runOnMainSync { body.value = single }
                        image(first)
                        stable()
                        check(device.waitCondition { anchor() == before })
                        check(!device.hasObject(action(second)))
                    }
                    val middle =
                        (1..3).joinToString(" ") { number ->
                            val name = "chart0000$number.png"
                            val imageUrl = api.server.url("/inline-thumbnail/$name")
                            api.interceptCommandPath("/api/artifact-references/$name") {
                                jsonResponse(
                                    """{"url":"$imageUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$imageUrl","filename":"$name","contentType":"image/png","downloadAllowed":false,"target":{"kind":"file","id":"10000000-1000-4000-8000-00000000000$number"},"previewImageUrl":"$imageUrl"}""",
                                )
                            }
                            "![Chart $number](/artifacts/$name)"
                        }
                    instrumentation.runOnMainSync { body.value = "$overview $middle$more" }
                    button(second).click()
                    image(second)
                    stable()
                    check(button(second).isChecked)
                    check(image(second).visibleBounds.width() == 624)
                    ScreenCapture.takeScreenshot("wide.png")
                    instrumentation.runOnMainSync { margin.value = 60.dp }
                    nav.await(action(second)) {
                        it.visibleBounds.width() == 480 &&
                            it.accessibilityNodeInfo.stateDescription == null
                    }
                    stable()
                    ScreenCapture.takeScreenshot("narrow.png")
                    return@withDisplayOverrides
                }
                device.withAnimatorScale(0f) {
                    launchMainAndTrackReadyJobs()
                    nav.await(app.pkgText("Personal chat")).click()
                    nav.await(app.pkgSelector().textContains("Show me the release reports."))
                    check(device.waitCondition { realtime.target.value?.runId == HISTORY_RUN })
                    append(0, overview + "\n")
                    image(first)
                    stable()
                    ScreenCapture.takeScreenshot("single.png")
                }
                append(1, more)
                button(second)
                anchor()
                stable()
                api.setHistoryEvents(
                    CHAT_PERSONAL,
                    listOf(
                        prompt,
                        replyEventWire(id, 2, overview + "\n" + more),
                        completedEventWire(seq = 3),
                    ),
                )
                realtime.invalidate()
                check(device.waitCondition { realtime.target.value == null })
                image(first)
                button(second)
                stable()
                val top = anchor()
                ScreenCapture.takeScreenshot("gallery.png")
                button(second).click()
                image(second)
                stable()
                check(anchor() == top)
                check(image(second).visibleBounds.bottom < button(first).visibleBounds.top)
                ScreenCapture.takeScreenshot("portrait.png")
                image(second).click()
                nav.await(app.pkgDesc(MediaR.string.artifact_image_actions))
                stable()
                check(!device.hasObject(app.pkgText("2 / 2")))
                ScreenCapture.takeScreenshot("viewer.png")
                check(device.pressBack())
                image(second)
                stable()
                check(button(second).isChecked)
                ScreenCapture.takeScreenshot("returned.png")
                withDisplayOverrides(size = "640x1792", fontScale = "2.0") {
                    check(
                        device.waitCondition {
                            app.resources.configuration.fontScale == 2f &&
                                app.resources.configuration.screenWidthDp <= 320
                        },
                    )
                    stable()
                    if (!button(second).isChecked) button(second).click()
                    image(second)
                    stable()
                    check(image(second).visibleBounds.bottom < button(first).visibleBounds.top)
                    ScreenCapture.takeScreenshot("large.png")
                }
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
