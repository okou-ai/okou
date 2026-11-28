package ai.okou.android.screenshots

import ai.okou.android.BuildConfig
import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.AndroidUpdates
import ai.okou.android.api.generated.AndroidUpdatesRelease
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.awaitChatList
import ai.okou.android.chatEventWire
import ai.okou.android.chatListRegion
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import ai.okou.android.updates.AppUpdates
import ai.okou.android.updates.UpdateRecord
import ai.okou.android.updates.UpdateService
import ai.okou.android.updates.UpdateStore
import android.app.LocaleManager
import android.app.UiModeManager
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Build
import android.os.LocaleList
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun captureChatListEmptyStatesAndProjectControls() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val mode = requireNotNull(app.getSystemService(UiModeManager::class.java))
        val locale = requireNotNull(app.getSystemService(LocaleManager::class.java))
        val initialLocales = locale.applicationLocales
        val auth = app.authentication as TestAuthentication
        val initialAuth = auth.state.value
        val initialService = app.chatService
        val initialUpdate = app.updateOwner
        val initialPreferences = app.initialPreferences
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val initialNightMode = mode.nightMode
        val initialFont = device.executeShellCommand("settings get system font_scale").trim()
        fun displayOverride(property: String): String =
            device.executeShellCommand("wm $property").lineSequence()
                .firstOrNull { it.startsWith("Override ") }
                ?.substringAfter(": ")?.trim() ?: "reset"
        val initialSize = displayOverride("size")
        val initialDensity = displayOverride("density")
        val fixture = ChatListApiFixture()
        val indicatorsRequested = CountDownLatch(1)
        val releaseIndicators = CountDownLatch(1)
        val markReadRequested = CountDownLatch(1)
        val releaseMarkRead = CountDownLatch(1)
        val unread = AtomicBoolean(true)
        val updateAvailable = AtomicBoolean(false)
        val updates = updateOwner(updateAvailable)
        val failures = mutableListOf<Throwable>()
        var activity: ActivityScenario<MainActivity>? = null
        var chatJob: Job? = null
        var adoptedPermission = false
        var resized = false
        val chatTitle = "客户跟进"

        fun label(value: String) = By.pkg(app.packageName).text(value)
        fun text(id: Int) = label(app.getString(id))
        fun description(id: Int) = By.pkg(app.packageName).desc(app.getString(id))
        fun action(id: Int) = By.pkg(app.packageName).clickable(true).hasDescendant(text(id))
        fun choice(id: Int) = By.pkg(app.packageName).checkable(true).hasDescendant(text(id))
        fun await(selector: BySelector) =
            checkNotNull(device.wait(Until.findObject(selector), 10_000)) { "Missing $selector" }
        fun capture(name: String) {
            device.waitForIdle()
            ScreenshotCapture.capture(name)
        }
        fun awaitConfig(message: String, matches: (Configuration) -> Boolean) {
            check(device.wait(object : Condition<UiDevice, Boolean> {
                override fun apply(device: UiDevice) = matches(app.resources.configuration)
            }, 10_000)) { message }
        }
        fun applyNightMode(dark: Boolean) {
            mode.nightMode = if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO
            val expected = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            awaitConfig("Night mode did not reach the app") {
                it.uiMode and Configuration.UI_MODE_NIGHT_MASK == expected
            }
        }
        fun resize(size: String, fontScale: Float, widthMatches: (Int) -> Boolean) {
            resized = true
            device.executeShellCommand("wm size $size")
            device.executeShellCommand("wm density 160")
            device.executeShellCommand("settings put system font_scale $fontScale")
            awaitConfig("Display configuration did not reach the app") {
                it.fontScale == fontScale && widthMatches(it.screenWidthDp)
            }
            device.awaitChatList(app)
        }
        fun backToInbox() =
            generateSequence(await(text(R.string.chat_back_to_inbox))) { it.parent }
                .first { it.isClickable && it.isEnabled }
        fun selectFilter(id: Int) {
            await(choice(id).checked(false).clickable(true)).click()
            check(device.wait(Until.gone(choice(R.string.chat_inbox)), 10_000))
            await(text(id).hasAncestor(chatListRegion(app)))
        }
        fun openDirectFilter() {
            await(description(R.string.chat_filter).enabled(true)).click()
            await(choice(R.string.chat_inbox))
        }
        fun openOverflow() {
            await(description(R.string.chat_more_actions).enabled(true)).click()
            await(action(R.string.chat_project_create))
        }
        fun returnToInbox() {
            backToInbox().click()
            check(device.wait(Until.gone(text(R.string.chat_back_to_inbox)), 10_000))
            await(label(chatTitle).hasAncestor(chatListRegion(app)))
        }

        try {
            fixture.events = { request ->
                val rows = if (request.requestUrl?.queryParameter("sinceSeqId") == null) {
                    chatEventWire(title = chatTitle)
                } else ""
                jsonResponse("""{"events":[$rows],"hasMore":false}""")
            }
            fixture.indicators = {
                indicatorsRequested.countDown()
                check(releaseIndicators.await(45, TimeUnit.SECONDS))
                if (unread.get()) {
                    jsonResponse(
                        """{"threads":{"$CHAT_PERSONAL":"unread"},"unreadAt":{"$CHAT_PERSONAL":"$CHAT_DATE"}}""",
                    )
                } else jsonResponse("""{"threads":{},"unreadAt":{}}""")
            }
            fixture.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/api/chat-threads/$CHAT_PERSONAL/mark-read") {
                    markReadRequested.countDown()
                    check(releaseMarkRead.await(45, TimeUnit.SECONDS))
                    unread.set(false)
                    jsonResponse("""{"lastReadAt":"$CHAT_DATE"}""")
                } else null
            }
            app.chatService = fixture.service
            app.updateOwner = updates
            app.initialPreferences = testPreferences().copy(
                locale = UserPreferencesLocale.ZH_HANS,
                colorTheme = UserPreferencesColorTheme.DEEP_LAGOON,
            )
            instrumentation.runOnMainSync {
                locale.applicationLocales = LocaleList.forLanguageTags("zh-Hans")
            }
            auth.state.value = testAuthenticationState(user = "list-empty-${UUID.randomUUID()}")
            instrumentation.uiAutomation.adoptShellPermissionIdentity(
                "android.permission.MODIFY_DAY_NIGHT_MODE",
            )
            adoptedPermission = true
            applyNightMode(dark = false)
            val scenario = ActivityScenario.launch(MainActivity::class.java)
            activity = scenario
            device.awaitChatList(app)
            await(label(chatTitle))
            check(indicatorsRequested.await(10, TimeUnit.SECONDS))
            openDirectFilter()
            selectFilter(R.string.chat_unread)
            await(description(R.string.chat_loading))
            check(!device.hasObject(text(R.string.chat_empty_unread)))
            capture("unread-loading-light.png")
            returnToInbox()
            releaseIndicators.countDown()

            openDirectFilter()
            selectFilter(R.string.chat_unread)
            await(label(chatTitle))
            val populatedButton = backToInbox().visibleBounds
            openDirectFilter()
            await(choice(R.string.chat_unread).checked(true))
            await(action(R.string.chat_mark_all_read).enabled(true)).click()
            check(markReadRequested.await(10, TimeUnit.SECONDS))
            await(text(R.string.chat_empty_unread))
            check(backToInbox().visibleBounds == populatedButton)
            capture("unread-empty-light.png")
            releaseMarkRead.countDown()
            returnToInbox()

            openOverflow()
            check(!device.hasObject(action(R.string.chat_filter)))
            capture("project-menu-light.png")
            await(action(R.string.chat_project_create).enabled(true)).click()
            val nameInput = By.pkg(app.packageName).clazz("android.widget.EditText")
            await(nameInput)
            await(action(R.string.chat_rename_cancel).enabled(true)).click()
            check(device.wait(Until.gone(nameInput), 10_000))
            val projectAction = text(R.string.composer_new_project)
            await(label("Research").hasAncestor(chatListRegion(app))).click()
            val emptyProjectButton = generateSequence(await(projectAction)) { it.parent }
                .first { it.isClickable && it.isEnabled }
            check(emptyProjectButton.visibleBounds.height() >= (48 * app.resources.displayMetrics.density).roundToInt())
            capture("empty-project-light.png")
            emptyProjectButton.click()
            check(device.wait(Until.gone(chatListRegion(app)), 10_000))
            await(label("Research"))
            await(description(R.string.back)).click()
            device.awaitChatList(app)
            await(projectAction)

            applyNightMode(dark = true)
            updateAvailable.set(true)
            scenario.onActivity { updates.check() }
            await(description(R.string.updates_download).enabled(true))
            openOverflow()
            val filter = await(action(R.string.chat_filter).enabled(true))
            val project = await(action(R.string.chat_project_create).enabled(true))
            val settings = await(action(R.string.settings).enabled(true))
            check(filter.visibleBounds.top < project.visibleBounds.top && project.visibleBounds.top < settings.visibleBounds.top)
            capture("update-project-menu-dark.png")
            filter.click()
            await(choice(R.string.chat_inbox).checked(true))
            check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            await(action(R.string.chat_filter).enabled(true))
            check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            check(device.wait(Until.gone(action(R.string.chat_project_create)), 10_000))

            resize("320x800", 2f) { it <= 320 }
            openOverflow()
            await(action(R.string.chat_filter).enabled(true)).click()
            selectFilter(R.string.chat_archived)
            await(text(R.string.chat_empty_archived))
            check(backToInbox().visibleBounds.height() >= 48)
            capture("archived-empty-large-dark.png")
            returnToInbox()

            resize("1000x900", 1f) { it >= 840 }
            val row = label(chatTitle).hasAncestor(chatListRegion(app))
            await(row).click()
            val reply = await(label("Native history reply"))
            val list = device.awaitChatList(app)
            check(list.visibleBounds.right < reply.visibleBounds.left)
            capture("selected-chat-wide-dark.png")
            captureSelectedSwipe(scenario, device, row, await(row).visibleBounds)
        } catch (error: Throwable) {
            failures += error
            try {
                takeScreenshot().writeToTestStorage("chat-list-empty-failure")
                TestStorage().openOutputFile("chat-list-empty-failure.xml").use {
                    device.dumpWindowHierarchy(it)
                }
            } catch (diagnostic: Throwable) {
                error.addSuppressed(diagnostic)
            }
        } finally {
            releaseIndicators.countDown()
            releaseMarkRead.countDown()
            for (cleanup in listOf<() -> Unit>(
                {
                    activity?.onActivity { owner ->
                        val session = ViewModelProvider(owner)[SessionModel::class.java].uiState.value
                        val chats = session.ready?.chats ?: (session.opening as? OpeningWorkspace.Authorized)?.chats
                        chatJob = chats?.viewModelScope?.coroutineContext?.get(Job)
                    }
                },
                { activity?.close() },
                { runBlocking { withTimeout(10_000) { chatJob?.join() } } },
                { updates.close() },
                { fixture.close() },
                { app.chatService = initialService },
                { app.updateOwner = initialUpdate },
                { auth.state.value = initialAuth },
                { app.initialPreferences = initialPreferences },
                { app.restoreApiPreferences(preferences) },
                { cache.restore() },
                { instrumentation.runOnMainSync { locale.applicationLocales = initialLocales } },
                {
                    if (resized) {
                        if (initialFont.toFloatOrNull() == null) {
                            device.executeShellCommand("settings delete system font_scale")
                        } else device.executeShellCommand("settings put system font_scale $initialFont")
                    }
                },
                { if (resized) device.executeShellCommand("wm size $initialSize") },
                { if (resized) device.executeShellCommand("wm density $initialDensity") },
                { if (adoptedPermission) mode.nightMode = initialNightMode },
                { if (adoptedPermission) instrumentation.uiAutomation.dropShellPermissionIdentity() },
            )) {
                try {
                    cleanup()
                } catch (error: Throwable) {
                    failures += error
                }
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun captureSelectedSwipe(
        scenario: ActivityScenario<MainActivity>,
        device: UiDevice,
        row: BySelector,
        bounds: Rect,
    ) {
        val down = SystemClock.uptimeMillis()
        val x = bounds.exactCenterX()
        val y = bounds.exactCenterY()
        val travel = 104
        val pointer = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        }
        fun send(action: Int, position: Float) {
            scenario.onActivity { activity ->
                val origin = IntArray(2)
                activity.window.decorView.getLocationOnScreen(origin)
                val coords = MotionEvent.PointerCoords().apply {
                    this.x = position - origin[0]
                    this.y = y - origin[1]
                    pressure = 1f
                    size = 1f
                }
                val event = MotionEvent.obtain(
                    down, SystemClock.uptimeMillis(), action, 1, arrayOf(pointer),
                    arrayOf(coords), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
                )
                try {
                    activity.dispatchTouchEvent(event)
                } finally {
                    event.recycle()
                }
            }
        }
        send(MotionEvent.ACTION_DOWN, x)
        try {
            send(MotionEvent.ACTION_MOVE, x + travel)
            check(device.wait(object : Condition<UiDevice, Boolean> {
                override fun apply(device: UiDevice) =
                    device.findObject(row)?.visibleBounds?.let { it.left - bounds.left in 101..107 } == true
            }, 5_000)) { "The selected row did not reach the held swipe position" }
            ScreenshotCapture.capture("selected-chat-swipe-dark.png")
        } finally {
            send(MotionEvent.ACTION_CANCEL, x + travel)
        }
        check(device.wait(object : Condition<UiDevice, Boolean> {
            override fun apply(device: UiDevice) = device.findObject(row)?.visibleBounds == bounds
        }, 5_000)) { "The selected row did not return after the cancelled swipe" }
    }

    private fun updateOwner(available: AtomicBoolean) =
        AppUpdates(
            object : UpdateService {
                override suspend fun initialize(retainedRelease: AndroidUpdatesRelease?) = Unit

                override suspend fun check() =
                    AndroidUpdates(
                        null,
                        AndroidUpdatesRelease(
                            if (available.get()) "99.0.0" else BuildConfig.VERSION_NAME,
                            24,
                            10_200_000,
                            "a".repeat(64),
                            "https://static.okou.io/android-updates/releases/99.0.0/${"a".repeat(64)}.apk",
                            "",
                        ),
                    )

                override suspend fun recover(release: AndroidUpdatesRelease): File? = null

                override suspend fun download(
                    release: AndroidUpdatesRelease,
                    progress: (Long) -> Unit,
                ): File = error("This recipe never downloads an update")

                override fun close() = Unit
            },
            object : UpdateStore {
                override suspend fun load(): UpdateRecord? = null

                override suspend fun save(record: UpdateRecord) = Unit
            },
            BuildConfig.VERSION_NAME,
            Build.VERSION.SDK_INT,
        )
}
