package ai.okou.android.screenshots

import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.auth.SessionModel
import ai.okou.android.awaitChatList
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import android.app.UiModeManager
import android.content.res.Configuration
import android.graphics.Color
import android.view.ViewTreeObserver
import android.webkit.WebView
import androidx.core.view.allViews
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test fun light() = capture(false)

    @Test fun dark() = capture(true)

    private fun capture(dark: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        val previousAuth = auth.state.value
        val previous = app.chatService
        val prefs = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val mode = checkNotNull(app.getSystemService(UiModeManager::class.java))
        val nightMode = mode.nightMode
        val fixture = ChatListApiFixture()
        val failures = mutableListOf<Throwable>()
        var scenario: ActivityScenario<MainActivity>? = null
        var job: Job? = null
        var observer: ViewTreeObserver.OnPreDrawListener? = null
        val seen = mutableSetOf<Int>()
        var peak = 0
        var drawn = 0
        val name = if (dark) "dark" else "light"
        fun await(predicate: () -> Boolean) {
            check(
                device.wait(
                    object : Condition<UiDevice, Boolean> {
                        override fun apply(value: UiDevice) = predicate()
                    },
                    15_000,
                ) == true,
            )
        }
        try {
            instrumentation.uiAutomation.adoptShellPermissionIdentity(
                "android.permission.MODIFY_DAY_NIGHT_MODE",
            )
            mode.nightMode = if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO
            await {
                (app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    (if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
            }
            fixture.commandResponse = { req ->
                if (req.requestUrl?.encodedPath == "/api/feature-switches/enabled")
                    jsonResponse("""{"enabled":["markdownHtmlPreview"]}""")
                else null
            }
            fixture.historyReply =
                (1..12).joinToString("\n\n") { n ->
                    val height = 145 + n % 3 * 45
                    val color = if (n <= 8) "#273678" else "#145764"
                    "**Preview $n**\n\n```html-preview\n" +
                        """<div style="border-radius:32px;background:$color;color:white;padding:24px;height:${height}px"><b>Quarterly volume · $n</b><br><svg viewBox="0 0 300 64"><path d="M0 42 L66 22 L150 41 L220 14 L300 8" stroke="#74e1c4" stroke-width="4" fill="none"/></svg></div>""" +
                        "\n```"
                }
            app.chatService = fixture.service
            auth.state.value = testAuthenticationState(user = "html-${UUID.randomUUID()}")
            scenario = ActivityScenario.launch(MainActivity::class.java)
            device.awaitChatList(app)
            val nav = ScreenshotNavigation(instrumentation)
            scenario.onActivity { host ->
                val root = host.window.decorView
                val listener = ViewTreeObserver.OnPreDrawListener {
                    var count = 0
                    for (view in root.allViews) if (view is WebView) {
                        seen.add(System.identityHashCode(view))
                        count++
                    }
                    peak = maxOf(peak, count)
                    drawn++
                    val frame = drawn
                    val start = android.os.SystemClock.elapsedRealtime()
                    android.util.Log.i("HtmlTiming", "pre $frame $start $count")
                    root.viewTreeObserver.registerFrameCommitCallback {
                        android.util.Log.i(
                            "HtmlTiming",
                            "commit $frame $start " + android.os.SystemClock.elapsedRealtime(),
                        )
                    }
                    true
                }
                observer = listener
                root.viewTreeObserver.addOnPreDrawListener(listener)
            }
            nav.await(By.pkg(app.packageName).text("Personal chat")).click()
            fun captureCards(file: String, older: Boolean = false) {
                var samples = 0
                var white = 0
                await {
                    val screen = takeScreenshot()
                    try {
                        samples++
                        if (
                            (1..9).all { i ->
                                (1..9).all { j ->
                                    screen.getPixel(
                                        screen.width * i / 10,
                                        screen.height * j / 10,
                                    ) == Color.WHITE
                                }
                            }
                        )
                            white++
                        (0 until screen.height step 8).count { y ->
                            val pixel = screen.getPixel(screen.width / 2, y)
                            if (older)
                                Color.red(pixel) in 36..42 &&
                                    Color.green(pixel) in 51..57 &&
                                    Color.blue(pixel) in 117..123
                            else
                                Color.red(pixel) in 17..23 &&
                                    Color.green(pixel) in 84..90 &&
                                    Color.blue(pixel) in 97..103
                        } > 35
                    } finally {
                        screen.recycle()
                    }
                }
                var counts = ""
                scenario.onActivity { host ->
                    val views = host.window.decorView.allViews.filterIsInstance<WebView>().toList()
                    counts =
                        "$file attached=${views.size} peak=$peak seen=${seen.size} draws=$drawn sampled=$samples white=$white heights=${views.map { it.height }}"
                    check(views.size in 1..9 && peak < 12)
                }
                TestStorage().openOutputFile("$file-counts.txt").use {
                    it.write(counts.toByteArray())
                }
                ScreenshotCapture.capture(file)
            }
            captureCards("$name.png")
            if (!dark) {
                fun transcript() =
                    nav.await(By.pkg(app.packageName).scrollable(true)) {
                        it.visibleBounds.height() > device.displayHeight / 3
                    }
                for (round in 1..2) {
                    transcript().fling(Direction.UP, 10000)
                    captureCards("scrolled$round.png", older = true)
                    // The default bottom center start intersects the floating jump action.
                    val returning = transcript()
                    val bounds = returning.visibleBounds
                    returning.setGestureMargins(
                        bounds.width() / 10,
                        bounds.height() / 10,
                        bounds.width() / 3,
                        bounds.height() / 4,
                    )
                    returning.fling(Direction.DOWN, 14000)
                    captureCards("returned$round.png")
                }
            }
        } catch (error: Throwable) {
            failures += error
            try {
                ScreenshotCapture.capture("failure-$name.png")
                TestStorage().openOutputFile("failure-$name.xml").use {
                    device.dumpWindowHierarchy(it)
                }
            } catch (diagnostic: Throwable) {
                error.addSuppressed(diagnostic)
            }
        } finally {
            for (cleanup in
                listOf<() -> Unit>(
                    {
                        scenario?.onActivity { activity ->
                            observer?.let {
                                activity.window.decorView.viewTreeObserver.removeOnPreDrawListener(
                                    it,
                                )
                            }
                            job =
                                ViewModelProvider(activity)[SessionModel::class.java]
                                    .uiState
                                    .value
                                    .ready
                                    ?.chats
                                    ?.viewModelScope
                                    ?.coroutineContext
                                    ?.get(Job)
                        }
                    },
                    { scenario?.close() },
                    { runBlocking { withTimeout(10_000) { job?.join() } } },
                    { fixture.close() },
                    { cache.restore() },
                    { app.restoreApiPreferences(prefs) },
                    { app.chatService = previous },
                    { auth.state.value = previousAuth },
                    { mode.nightMode = nightMode },
                    { instrumentation.uiAutomation.dropShellPermissionIdentity() },
                )) try {
                cleanup()
            } catch (error: Throwable) {
                failures += error
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}
