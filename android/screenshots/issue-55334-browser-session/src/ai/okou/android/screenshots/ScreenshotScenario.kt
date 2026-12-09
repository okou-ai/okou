package ai.okou.android.screenshots

import ai.okou.android.*
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.BrowserSessionStatus
import ai.okou.android.chat.ChatChanges
import ai.okou.android.chat.browserSessionWire
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.ParcelFileDescriptor
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val previewColor = Color.rgb(55, 167, 194)

    @Test fun lightStates() = capture("browser-live-light.png", allStates = true)

    @Test fun dark() = capture("browser-live-dark.png", dark = true)

    @Test
    fun narrowLargeText() =
        capture(
            "browser-narrow-large.png",
            width = 960,
            height = 2160,
            density = 480,
            fontScale = 2f,
        )

    @Test fun compact() = capture("browser-compact.png", width = 960, height = 1380, density = 480)

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand(command),
            )
            .bufferedReader()
            .use { it.readText().trim() }

    private fun capture(
        name: String,
        dark: Boolean = false,
        allStates: Boolean = false,
        width: Int? = null,
        height: Int? = null,
        density: Int? = null,
        fontScale: Float = 1f,
    ) {
        val oldSize =
            Regex("Override size: (\\d+x\\d+)").find(shell("wm size"))?.groupValues?.get(1)
        val oldDensity =
            Regex("Override density: (\\d+)").find(shell("wm density"))?.groupValues?.get(1)
        val oldFont = shell("settings get system font_scale")
        val authentication = app.authentication as TestAuthentication
        val oldAuth = authentication.state.value
        val oldChats = app.chatService
        val oldRealtime = app.realtimeService
        val oldInitial = app.initialPreferences
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val fixture = ChatListApiFixture()
        val realtime = TestRealtimeService()
        val response = AtomicInteger(0)
        val bytes = previewImage()
        var scenario: ActivityScenario<MainActivity>? = null
        val jobs = mutableSetOf<Job>()
        val failures = mutableListOf<Throwable>()
        fun closeActivity() {
            scenario?.onActivity { activity ->
                val session = ViewModelProvider(activity)[SessionModel::class.java]
                val ready = session.uiState.value.ready
                listOfNotNull(session, ready?.chats, ready?.composer, ready?.browserSessions)
                    .forEach { model ->
                        model.viewModelScope.coroutineContext[Job]?.let(jobs::add)
                    }
            }
            scenario?.close()
            scenario = null
        }
        fun awaitOwners() = runBlocking { withTimeout(10_000) { jobs.forEach { it.join() } } }
        try {
            if (width != null && height != null) shell("wm size ${width}x$height")
            if (density != null) shell("wm density $density")
            shell("settings put system font_scale $fontScale")
            fixture.setHistoryEvents(
                CHAT_PERSONAL,
                listOf(
                    historyEventWire(
                        "browser-preview",
                        23,
                        CHAT_PERSONAL,
                        payload = """{"content":"/browsers/$CHAT_PERSONAL"}""",
                    ),
                    historyEventWire(
                        HISTORY_LAST_EVENT,
                        37,
                        CHAT_PERSONAL,
                        "run.completed",
                        "null",
                    ),
                ),
            )
            fixture.commandResponse = { request ->
                when (request.path) {
                    "/api/chat-threads/$CHAT_PERSONAL/browser" ->
                        when (response.get()) {
                            3 ->
                                jsonResponse(
                                        """{"error":{"code":"BROWSER_AUTHORIZATION_REQUIRED","message":"Enable browser"}}""",
                                    )
                                    .setResponseCode(403)
                            4 -> MockResponse().setResponseCode(400)
                            else ->
                                jsonResponse(
                                    browserSessionWire(
                                        active = response.get() != 2,
                                        screenshotUrl =
                                            if (response.get() == 0)
                                                fixture.server
                                                    .url("/browser-preview.png")
                                                    .toString()
                                            else null,
                                    ),
                                )
                        }
                    "/browser-preview.png" -> {
                        check(
                            request.getHeader("Authorization") == null &&
                                request.getHeader("Cookie") == null,
                        )
                        MockResponse()
                            .setHeader("Content-Type", "image/png")
                            .setBody(Buffer().write(bytes))
                    }
                    else -> null
                }
            }
            app.chatService = fixture.service
            app.realtimeService = realtime
            app.initialPreferences =
                testPreferences()
                    .copy(
                        theme = if (dark) UserPreferencesTheme.DARK else UserPreferencesTheme.LIGHT,
                    )
            authentication.state.value =
                testAuthenticationState(user = "browser-screenshot-${UUID.randomUUID()}")
            scenario = ActivityScenario.launch(MainActivity::class.java)
            device.awaitChatList(app)
            checkNotNull(
                    device.wait(
                        Until.findObject(By.pkg(app.packageName).text("Personal chat")),
                        10_000,
                    ),
                )
                .click()
            assertTrue(
                device.wait(
                    object : Condition<UiDevice, Boolean> {
                        override fun apply(device: UiDevice): Boolean {
                            val image = takeScreenshot()
                            return try {
                                var matching = 0
                                for (y in 0 until image.height step 4) for (x in
                                    0 until image.width step 4) {
                                    if (image.getPixel(x, y) == previewColor) matching++
                                }
                                matching > 250
                            } finally {
                                image.recycle()
                            }
                        }
                    },
                    10_000,
                ),
            )
            if (height != null && density != null && height * 160 / density < 480) {
                val history =
                    checkNotNull(
                        device.wait(
                            Until.findObject(By.pkg(app.packageName).scrollable(true)),
                            10_000,
                        ),
                    )
                history.scroll(Direction.UP, 1f)
            }
            awaitText("Research browser")
            awaitText("Live")
            ScreenshotCapture.capture(name)
            if (allStates) {
                for ((state, image) in
                    listOf(
                        1 to "browser-no-screenshot.png",
                        2 to "browser-stopped.png",
                        3 to "browser-authorization.png",
                        4 to "browser-read-failed.png",
                    )) {
                    if (state == 4) {
                        // A new native owner establishes the first-read failure scenario.
                        closeActivity()
                        awaitOwners()
                        response.set(state)
                        scenario = ActivityScenario.launch(MainActivity::class.java)
                        device.awaitChatList(app)
                        checkNotNull(
                                device.wait(
                                    Until.findObject(By.pkg(app.packageName).text("Personal chat")),
                                    10_000,
                                ),
                            )
                            .click()
                    } else {
                        response.set(state)
                        realtime.invalidate(
                            ChatChanges(browserSessionThreads = setOf(CHAT_PERSONAL)),
                        )
                    }
                    assertTrue(
                        device.wait(
                            object : Condition<UiDevice, Boolean> {
                                override fun apply(device: UiDevice): Boolean {
                                    var ready = false
                                    scenario?.onActivity { activity ->
                                        val entry =
                                            ViewModelProvider(activity)[SessionModel::class.java]
                                                .uiState
                                                .value
                                                .ready
                                                ?.browserSessions
                                                ?.state
                                                ?.value
                                                ?.get(CHAT_PERSONAL)
                                        ready =
                                            entry != null &&
                                                !entry.reading &&
                                                when (state) {
                                                    1 -> entry.summary?.screenshotUrl == null
                                                    2 ->
                                                        entry.summary?.status ==
                                                            BrowserSessionStatus.Stopped
                                                    3 ->
                                                        entry.summary?.status ==
                                                            BrowserSessionStatus
                                                                .AuthorizationRequired
                                                    else -> entry.failed
                                                }
                                    }
                                    return ready
                                }
                            },
                            10_000,
                        ),
                    )
                    if (state == 2) awaitText("Stopped")
                    if (state == 3) awaitText("Authorization required")
                    if (state == 4) awaitText("Couldn’t load browser details.")
                    instrumentation.waitForIdleSync()
                    ScreenshotCapture.capture(image)
                }
            }
        } catch (error: Throwable) {
            failures += error
            try {
                ScreenshotCapture.capture("failure-$name")
            } catch (diagnostic: Throwable) {
                error.addSuppressed(diagnostic)
            }
        } finally {
            for (cleanup in
                listOf<() -> Unit>(
                    { closeActivity() },
                    { awaitOwners() },
                    { fixture.close() },
                    {
                        app.chatService = oldChats
                        app.realtimeService = oldRealtime
                        app.initialPreferences = oldInitial
                    },
                    {
                        authentication.state.value = oldAuth
                        app.restoreApiPreferences(preferences)
                    },
                    { cache.restore() },
                    { shell("wm size ${oldSize ?: "reset"}") },
                    { shell("wm density ${oldDensity ?: "reset"}") },
                    {
                        if (oldFont == "null") shell("settings delete system font_scale")
                        else shell("settings put system font_scale $oldFont")
                    },
                )) try {
                cleanup()
            } catch (error: Throwable) {
                failures += error
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun awaitText(text: String) {
        checkNotNull(
            device.wait(Until.findObject(By.pkg(app.packageName).textContains(text)), 10_000),
        ) {
            "Missing $text"
        }
    }

    private fun previewImage(): ByteArray {
        val bitmap = Bitmap.createBitmap(640, 400, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(247, 249, 250))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = previewColor
        canvas.drawRect(0f, 0f, 640f, 64f, paint)
        paint.color = Color.WHITE
        paint.textSize = 24f
        canvas.drawText("Campaign overview", 24f, 42f, paint)
        paint.color = Color.rgb(30, 45, 50)
        paint.textSize = 22f
        canvas.drawText("Quarterly research", 24f, 110f, paint)
        paint.color = previewColor
        for ((index, value) in listOf(130f, 185f, 145f, 215f, 250f).withIndex()) {
            val left = 40f + index * 110f
            canvas.drawRect(left, 380f - value, left + 60f, 360f, paint)
        }
        return ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            bitmap.recycle()
            out.toByteArray()
        }
    }
}
