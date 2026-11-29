package ai.okou.android.screenshots

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.auth.SessionModel
import ai.okou.android.awaitKeyboardFocus
import ai.okou.android.chatListRegion
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.app.LocaleManager
import android.graphics.Rect
import android.os.LocaleList
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.mockwebserver.MockResponse
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun wideUnreadRefresh() = captureWide("wide", 1f)

    @Test
    fun largeUnreadRefresh() = captureWide("large", 2f)

    @Test
    fun shortWindowFirstRead() = withList("430x450", 2f) { app, device, fixture ->
        val releaseRead = CountDownLatch(1)
        val fail = AtomicBoolean(true)
        fixture.indicators = {
            if (fail.get()) {
                check(releaseRead.await(30, TimeUnit.SECONDS)) { "First request was not released" }
                MockResponse().setResponseCode(400)
            } else emptyIndicators()
        }
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            try {
                device.await(device.text(app, "Personal chat"))
                device.openUnread(app)
                val loading = By.pkg(app.packageName).desc(app.getString(R.string.chat_loading))
                val back = device.text(app, app.getString(R.string.chat_back_to_inbox))
                val newChat = device.text(app, app.getString(R.string.composer_new))
                device.await(loading)
                device.focus(back)
                val before = device.await(back).visibleBounds
                val action = device.await(newChat).visibleBounds
                check(action.bottom <= before.top) { "Expected a short-window inline action" }
                ScreenshotCapture.capture("short-loading.png")

                releaseRead.countDown()
                device.await(device.text(app, app.getString(R.string.chat_list_first_load_failed)))
                device.awaitKeyboardFocus(back)
                ScreenshotCapture.capture("short-failure.png")
                device.checkBounds(back, before)
                device.checkBounds(newChat, action)

                fail.set(false)
                refresh(activity)
                val empty = device.await(device.text(app, app.getString(R.string.chat_empty_unread)))
                device.awaitKeyboardFocus(back)
                ScreenshotCapture.capture("short-empty.png")
                device.checkBounds(back, before)
                device.checkBounds(newChat, action)
                check(empty.visibleBounds.left < 70) { "Expected the start-aligned text fallback" }
                record("short", "Back to Inbox: $before\nInline action: $action\nText-only empty: ${empty.visibleBounds}\n")
            } finally {
                releaseRead.countDown()
            }
        }
    }

    private fun captureWide(prefix: String, fontScale: Float) =
        withList("1000x900", fontScale) { app, device, fixture ->
            val unread = AtomicBoolean(true)
            fixture.indicators = {
                if (unread.get()) {
                    jsonResponse(
                        """{"threads":{"$CHAT_PERSONAL":"unread"},"unreadAt":{"$CHAT_PERSONAL":"$CHAT_DATE"}}""",
                    )
                } else emptyIndicators()
            }
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                val personal = device.text(app, "Personal chat")
                device.await(personal)
                device.await(device.text(app, "Research")).click()
                device.await(device.text(app, "Project chat")).click()
                val conversation = device.text(app, "Native history reply")
                device.await(conversation)
                device.openUnread(app)
                device.await(personal)
                val back = device.text(app, app.getString(R.string.chat_back_to_inbox))
                device.focus(back)
                val before = device.await(back).visibleBounds
                val action = device.await(device.text(app, app.getString(R.string.composer_new))).visibleBounds
                ScreenshotCapture.capture("$prefix-populated.png")

                unread.set(false)
                refresh(activity)
                val status = device.await(device.text(app, app.getString(R.string.chat_empty_unread)))
                    .visibleBounds
                device.awaitKeyboardFocus(back)
                device.await(conversation)
                ScreenshotCapture.capture("$prefix-empty.png")
                device.checkBounds(back, before)
                device.checkBounds(device.text(app, app.getString(R.string.composer_new)), action)
                check(kotlin.math.abs(status.centerX() - 160) <= 2) { "Empty text was not centered: $status" }

                unread.set(true)
                refresh(activity)
                device.await(personal)
                device.awaitKeyboardFocus(back)
                ScreenshotCapture.capture("$prefix-restored.png")
                device.checkBounds(back, before)
                record(prefix, "Back to Inbox: $before\nFloating action: $action\nCentered empty: $status\n")

                check(device.pressDPadCenter())
                check(device.wait(Until.gone(back), 10_000)) { "Inbox did not replace the filtered list" }
                device.awaitKeyboardFocus(chatListRegion(app))
                device.await(conversation)
            }
        }

    private fun withList(
        size: String,
        fontScale: Float,
        block: (TestOkouApplication, UiDevice, ChatListApiFixture) -> Unit,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val auth = app.authentication as TestAuthentication
        val priorAuth = auth.state.value
        val priorService = app.chatService
        val priorPreferences = app.snapshotApiPreferences()
        val priorInitialPreferences = app.initialPreferences
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val localeManager = checkNotNull(app.getSystemService(LocaleManager::class.java))
        val priorLocales = localeManager.applicationLocales
        fun override(property: String) = device.executeShellCommand("wm $property")
            .lineSequence().firstOrNull { it.startsWith("Override ") }
            ?.substringAfter(": ")?.trim() ?: "reset"
        val priorSize = override("size")
        val priorDensity = override("density")
        val priorFont = device.executeShellCommand("settings get system font_scale").trim()
        val failures = mutableListOf<Throwable>()
        try {
            device.executeShellCommand("wm size $size")
            device.executeShellCommand("wm density 160")
            device.executeShellCommand("settings put system font_scale $fontScale")
            app.initialPreferences = testPreferences().copy(
                theme = if (fontScale > 1f) UserPreferencesTheme.DARK else UserPreferencesTheme.LIGHT,
                locale = UserPreferencesLocale.ZH_HANS,
            )
            instrumentation.runOnMainSync {
                localeManager.applicationLocales = LocaleList.forLanguageTags("zh-Hans")
            }
            auth.state.value = testAuthenticationState(user = "stable-list-${UUID.randomUUID()}")
            ChatListApiFixture().use { fixture ->
                app.chatService = fixture.service
                block(app, device, fixture)
                check(app.resources.configuration.fontScale == fontScale)
            }
        } catch (failure: Throwable) {
            failures += failure
        } finally {
            for (cleanup in listOf<() -> Unit>(
                { instrumentation.resetInTouchMode() },
                { app.chatService = priorService },
                { auth.state.value = priorAuth },
                { app.restoreApiPreferences(priorPreferences) },
                { app.initialPreferences = priorInitialPreferences },
                { instrumentation.runOnMainSync { localeManager.applicationLocales = priorLocales } },
                { device.executeShellCommand("wm size $priorSize") },
                { device.executeShellCommand("wm density $priorDensity") },
                {
                    device.executeShellCommand(
                        if (priorFont == "null") "settings delete system font_scale"
                        else "settings put system font_scale $priorFont",
                    )
                },
                { cache.restore() },
            )) {
                try {
                    cleanup()
                } catch (failure: Throwable) {
                    failures += failure
                }
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun UiDevice.openUnread(app: TestOkouApplication) {
        await(By.pkg(app.packageName).desc(app.getString(R.string.chat_filter))).click()
        await(text(app, app.getString(R.string.chat_unread))).click()
    }

    private fun UiDevice.text(app: TestOkouApplication, value: String) =
        By.pkg(app.packageName).text(value)

    private fun UiDevice.await(selector: BySelector) =
        checkNotNull(wait(Until.findObject(selector), 15_000)) { "Missing $selector" }

    private fun UiDevice.checkBounds(selector: BySelector, expected: Rect) {
        val actual = await(selector).visibleBounds
        check(actual == expected) { "$selector moved from $expected to $actual" }
    }

    private fun UiDevice.focus(selector: BySelector) {
        val label = checkNotNull(await(selector).text)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        fun findLabel(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.isVisibleToUser && node.text?.toString() == label) return node
            for (index in 0 until node.childCount) {
                val match = node.getChild(index)?.let(::findLabel)
                if (match != null) return match
            }
            return null
        }
        // Compose virtual nodes can be traversed even when text search is unavailable.
        val target = checkNotNull(wait(object : Condition<UiDevice, AccessibilityNodeInfo?> {
            override fun apply(device: UiDevice): AccessibilityNodeInfo? {
                val root = instrumentation.uiAutomation.rootInActiveWindow ?: return null
                val labelNode = findLabel(root) ?: return null
                return generateSequence(labelNode) { it.parent }.firstOrNull {
                    it.isFocusable && it.isClickable
                }
            }
        }, 5_000)) { "Could not locate the focus target for $label" }
        if (!target.isFocused) {
            check(target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) {
                "Could not focus $label"
            }
        }
        awaitKeyboardFocus(selector)
    }

    private fun refresh(activity: ActivityScenario<MainActivity>) {
        activity.onActivity { owner ->
            checkNotNull(ViewModelProvider(owner)[SessionModel::class.java].uiState.value.ready)
                .chats.refresh()
        }
    }

    private fun emptyIndicators() = jsonResponse("""{"threads":{},"unreadAt":{}}""")

    private fun record(prefix: String, text: String) {
        TestStorage().openOutputFile("$prefix-geometry.txt").use { it.write(text.toByteArray()) }
    }
}
