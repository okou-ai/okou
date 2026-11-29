package ai.okou.android.screenshots

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.TestRealtimeService
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.awaitChatList
import ai.okou.android.chat.ChatChanges
import ai.okou.android.historyEventWire
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.graphics.Rect
import android.graphics.drawable.AnimatedVectorDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.core.view.children
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)
    private val okou = By.text("Okou")
    private val failure = By.text("The model response timed out")
    private val stopped = By.text("Stopped")
    private val completions =
        app.resources.getStringArray(R.array.conversation_completion_phrases).map { By.textContains(it) }

    @Test
    fun replyAvatarFollowsTheOwningTurnInHistoryAndDuringRunTransitions() =
        withFixture { fixture, realtime ->
            val rows = mutableListOf<String>()
            fun append(
                run: String,
                type: String,
                payload: String = "null",
                failureReason: String? = null,
            ) {
                rows += event(rows.size + 1L, run, type, payload, failureReason)
                fixture.setHistoryEvents(CHAT_PERSONAL, rows)
                realtime.invalidate(ChatChanges(messageThreads = setOf(CHAT_PERSONAL)))
            }
            fun prompt(run: String, text: String) {
                append(
                    run, "input.prompt",
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":${JsonPrimitive(text)}}]}}""",
                )
            }
            fun reply(run: String, text: String) {
                append(run, "output.message", """{"content":${JsonPrimitive(text)}}""")
            }
            fun fail(run: String) = append(
                run, "run.failed", failureReason = "provider_request_timeout",
            )

            val first = UUID.randomUUID().toString()
            prompt(first, "Check today's release readiness.")
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                device.awaitChatList(app)
                item(By.text("Personal chat")).click()
                fun awaitRunning(run: String) {
                    await("a visible animated reply avatar for $run") {
                        realtime.target.value?.runId == run && animatedAvatar(activity) != null
                    }
                }
                fun start(text: String): String {
                    val run = UUID.randomUUID().toString()
                    prompt(run, text)
                    item(By.text(text))
                    awaitRunning(run)
                    return run
                }
                fun awaitSettled(selector: BySelector, after: BySelector, expected: String) {
                    await(expected) {
                        val owner = newest(after)?.visibleBounds
                        val status = newest(selector)?.visibleBounds
                        owner != null && status != null && status.top > owner.bottom &&
                            realtime.target.value == null && animatedAvatar(activity) == null
                    }
                }
                fun latestFrame(): IntArray = pixels(avatarBounds(checkNotNull(newest(okou))))
                fun checkOriginalPlacement() {
                    val animated = checkNotNull(animatedAvatar(activity))
                    val name = checkNotNull(newest(okou)).visibleBounds
                    check(animated.width() == 32 && animated.height() == 32)
                    check(name.left - animated.right == 8)
                    check(kotlin.math.abs(name.centerY() - animated.centerY()) <= 1)
                }

                awaitRunning(first)
                checkOriginalPlacement()
                val firstSample = pixels(checkNotNull(animatedAvatar(activity)))
                await("the original animated vector advances across frames") {
                    animatedAvatar(activity)?.let { !pixels(it).contentEquals(firstSample) } == true
                }
                ScreenshotCapture.capture("01-running-before-reply.png")

                fail(first)
                awaitSettled(failure, By.text("Check today's release readiness."), "failure before a reply")
                val failedFrame = latestFrame()
                ScreenshotCapture.capture("02-failed-before-reply.png")

                val secondPrompt = "Check the pending localization review."
                val second = start(secondPrompt)
                append(second, "control.interrupt")
                awaitSettled(stopped, By.text(secondPrompt), "stop before a reply")
                val stoppedFrame = latestFrame()
                check(!stoppedFrame.contentEquals(failedFrame))
                ScreenshotCapture.capture("03-stopped-before-reply.png")

                val third = start("Summarize what has passed so far.")
                val partial = "Build and device checks passed. The release notes are still pending."
                reply(third, partial)
                item(By.text(partial))
                awaitRunning(third)
                checkOriginalPlacement()
                ScreenshotCapture.capture("04-running-with-reply.png")

                val runningName = checkNotNull(newest(okou)).visibleBounds
                val runningBody = item(By.text(partial)).visibleBounds
                setMotion("0")
                await("the active avatar becomes static with reduced motion") {
                    animatedAvatar(activity) == null
                }
                check(checkNotNull(newest(okou)).visibleBounds == runningName)
                check(item(By.text(partial)).visibleBounds == runningBody)
                val idleFrame = latestFrame()
                check(!idleFrame.contentEquals(failedFrame) && !idleFrame.contentEquals(stoppedFrame))
                ScreenshotCapture.capture("05-reduced-motion.png")

                fail(third)
                awaitSettled(failure, By.text(partial), "failure after retained reply")
                await("the failure face above the retained reply") {
                    matchesFace(latestFrame(), failedFrame, idleFrame, stoppedFrame)
                }
                ScreenshotCapture.capture("06-failed-with-reply.png")
                setMotion("1")

                val fourth = start("List the next review actions.")
                val retained = "Review the release notes and confirm the screenshots."
                reply(fourth, retained)
                item(By.text(retained))
                awaitRunning(fourth)
                append(fourth, "run.cancelled")
                awaitSettled(stopped, By.text(retained), "stop after retained reply")
                await("the surprised face above the retained reply") {
                    matchesFace(latestFrame(), stoppedFrame, idleFrame, failedFrame)
                }
                ScreenshotCapture.capture("07-stopped-with-reply.png")

                val fifth = start("Give me the final handoff.")
                val finalText = "The release checklist is ready for review."
                reply(fifth, finalText)
                item(By.text(finalText))
                awaitRunning(fifth)
                append(fifth, "run.completed")
                await("normal completion keeps its reply and quiet avatar") {
                    device.hasObject(By.text(finalText)) && completions.any { device.hasObject(it) } &&
                        realtime.target.value == null && animatedAvatar(activity) == null
                }
                await("the ordinary face above the completed reply") {
                    matchesFace(latestFrame(), idleFrame, failedFrame, stoppedFrame)
                }
                ScreenshotCapture.capture("08-completed.png")
            }
        }

    @Test
    fun historicalTurnsKeepTheExpressionsStoredForTheirOwnOutcomes() =
        withFixture { fixture, realtime ->
            val first = UUID.randomUUID().toString()
            val second = UUID.randomUUID().toString()
            val third = UUID.randomUUID().toString()
            fun input(seq: Long, run: String, text: String) = event(
                seq, run, "input.prompt",
                """{"userMessage":{"version":1,"parts":[{"type":"text","text":${JsonPrimitive(text)}}]}}""",
            )
            fun reply(seq: Long, run: String, text: String) =
                event(seq, run, "output.message", """{"content":${JsonPrimitive(text)}}""")
            fixture.setHistoryEvents(
                CHAT_PERSONAL,
                listOf(
                    input(1, first, "Check the links."),
                    event(2, first, "run.failed", failureReason = "provider_request_timeout"),
                    input(3, second, "List what passed."),
                    reply(4, second, "The mobile checks passed."),
                    event(5, second, "run.cancelled"),
                    input(6, third, "Summarize the release."),
                    reply(7, third, "Ready for review."),
                    event(8, third, "run.completed"),
                ),
            )
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                device.awaitChatList(app)
                item(By.text("Personal chat")).click()
                item(By.text("Ready for review."))
                await("terminal replies are visible together in persisted history") {
                    device.hasObject(stopped) && device.hasObject(failure) &&
                        device.hasObject(By.text("The mobile checks passed.")) &&
                        device.findObjects(okou).size == 3 &&
                        realtime.target.value == null && animatedAvatar(activity) == null
                }
                val historyStop = checkNotNull(newest(stopped)).visibleBounds
                val historyFail = checkNotNull(newest(failure)).visibleBounds
                val historicalStop = pixels(avatarBounds(nameAbove(historyStop)))
                val historicalFail = pixels(avatarBounds(nameAbove(historyFail)))
                val ordinary = pixels(avatarBounds(checkNotNull(newest(okou))))
                check(faceDistance(historicalStop, historicalFail) > 0)
                check(faceDistance(ordinary, historicalFail) > 0)
                check(faceDistance(ordinary, historicalStop) > 0)
                ScreenshotCapture.capture("09-history.png")
            }
        }

    private fun event(
        seq: Long,
        run: String,
        type: String,
        payload: String = "null",
        failureReason: String? = null,
    ): String {
        val time = Instant.now().minusSeconds(if (type == "input.prompt") 24 else 0)
        val event = historyEventWire(
            "dddddddd-dddd-4ddd-8ddd-${seq.toString().padStart(12, '0')}",
            seq,
            type = type,
            payload = payload,
            run = run,
            createdAt = time.toString(),
        )
        if (failureReason == null) return event
        val wire = Json.parseToJsonElement(event).jsonObject
        return JsonObject(wire + ("failureReason" to JsonPrimitive(failureReason))).toString()
    }

    private fun nameAbove(anchor: Rect): UiObject2 =
        checkNotNull(device.findObjects(okou).filter { it.visibleBounds.bottom < anchor.top }
            .maxByOrNull { it.visibleBounds.bottom })

    private fun newest(selector: BySelector): UiObject2? =
        device.findObjects(selector).maxByOrNull { it.visibleBounds.bottom }

    private fun avatarBounds(name: UiObject2): Rect {
        val bounds = name.visibleBounds
        return Rect(bounds.left - 40, bounds.centerY() - 16, bounds.left - 8, bounds.centerY() + 16)
    }

    private fun animatedAvatar(activity: ActivityScenario<MainActivity>): Rect? {
        var bounds: Rect? = null
        activity.onActivity {
            val view = findAnimatedAvatar(it.window.decorView) ?: return@onActivity
            if (!(view.drawable as AnimatedVectorDrawable).isRunning) return@onActivity
            val xy = IntArray(2)
            view.getLocationOnScreen(xy)
            bounds = Rect(xy[0], xy[1], xy[0] + view.width, xy[1] + view.height)
        }
        return bounds
    }

    private fun findAnimatedAvatar(view: View): ImageView? {
        if (view is ImageView && view.drawable is AnimatedVectorDrawable) return view
        return (view as? ViewGroup)?.children?.firstNotNullOfOrNull(::findAnimatedAvatar)
    }

    private fun pixels(bounds: Rect): IntArray {
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            return IntArray(32 * 32).also {
                bitmap.getPixels(it, 0, 32, bounds.left, bounds.top, 32, 32)
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun matchesFace(
        actual: IntArray, expected: IntArray, vararg alternatives: IntArray,
    ): Boolean {
        // The accessibility bounds are integer-rounded. Compare the face across a one-pixel
        // translation and require a clear separation from either of the other expressions.
        val distance = faceDistance(expected, actual)
        return distance * 2 < alternatives.minOf { faceDistance(expected, it) }
    }

    private fun faceDistance(reference: IntArray, sample: IntArray): Int =
        (-1..1).minOf { dy ->
            (-1..1).minOf { dx ->
                var distance = 0
                for (y in 14..26) for (x in 4..27) {
                    val a = reference[y * 32 + x]
                    val b = sample[(y + dy) * 32 + x + dx]
                    for (shift in listOf(16, 8, 0)) {
                        distance += kotlin.math.abs((a shr shift and 255) - (b shr shift and 255))
                    }
                }
                distance
            }
        }

    private fun item(selector: BySelector): UiObject2 =
        checkNotNull(device.wait(Until.findObject(selector), 12_000)) { "No node for $selector" }

    private fun await(expected: String, condition: () -> Boolean) {
        val ready = object : Condition<UiDevice, Boolean> {
            override fun apply(device: UiDevice) = try {
                condition()
            } catch (_: StaleObjectException) {
                false
            }
        }
        if (device.wait(ready, 12_000)) return
        val hierarchy = ByteArrayOutputStream()
        device.dumpWindowHierarchy(hierarchy)
        ScreenshotCapture.capture("diagnostic-reply-avatar.png")
        error("Timed out waiting for $expected. ${hierarchy.toString(Charsets.UTF_8.name())}")
    }

    private fun restoreSetting(namespace: String, key: String, value: String) {
        if (value == "null") device.executeShellCommand("settings delete $namespace $key")
        else device.executeShellCommand("settings put $namespace $key $value")
    }

    private fun setMotion(value: String) = restoreSetting("global", "animator_duration_scale", value)

    private fun displayOverride(kind: String) =
        device.executeShellCommand("wm $kind").lineSequence()
            .firstOrNull { it.startsWith("Override") }?.substringAfter(": ")?.trim() ?: "reset"

    private fun withFixture(test: (ChatListApiFixture, TestRealtimeService) -> Unit) {
        val size = displayOverride("size")
        val density = displayOverride("density")
        val scale = device.executeShellCommand("settings get global animator_duration_scale").trim()
        val font = device.executeShellCommand("settings get system font_scale").trim()
        val auth = app.authentication as TestAuthentication
        val identity = auth.state.value
        val previousChat = app.chatService
        val previousComposer = app.composerService
        val previousControls = app.controlService
        val previousRealtime = app.realtimeService
        val initialPreferences = app.initialPreferences
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        ChatListApiFixture().use { fixture ->
            val realtime = TestRealtimeService()
            app.chatService = fixture.service
            app.composerService = fixture.service
            app.controlService = fixture.service
            app.realtimeService = realtime
            app.initialPreferences = testPreferences().copy(theme = UserPreferencesTheme.LIGHT)
            auth.state.value = testAuthenticationState(user = "reply-avatar-${UUID.randomUUID()}")
            try {
                device.executeShellCommand("wm size 412x892")
                device.executeShellCommand("wm density 160")
                restoreSetting("system", "font_scale", "1.0")
                setMotion("1")
                test(fixture, realtime)
            } finally {
                val restorations = listOf(
                    runCatching { auth.state.value = identity },
                    runCatching { cache.restore() },
                    runCatching {
                        app.chatService = previousChat
                        app.composerService = previousComposer
                        app.controlService = previousControls
                        app.realtimeService = previousRealtime
                        app.initialPreferences = initialPreferences
                        app.restoreApiPreferences(preferences)
                    },
                    runCatching { device.executeShellCommand("wm size $size") },
                    runCatching { device.executeShellCommand("wm density $density") },
                    runCatching { restoreSetting("system", "font_scale", font) },
                    runCatching { setMotion(scale) },
                )
                restorations.forEach { it.getOrThrow() }
            }
        }
    }
}
