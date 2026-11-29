package ai.okou.android.screenshots

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.awaitChatList
import ai.okou.android.chatEventWire
import ai.okou.android.chatListRegion
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.rowEventTail
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.app.LocaleManager
import android.app.UiModeManager
import android.content.res.Configuration
import android.os.LocaleList
import android.view.KeyEvent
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
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun directMoveFocusesTheCollapsedProject() = captureMove(usePicker = false, dark = true)

    @Test
    fun pickerCancelRestoresTheOriginAndMoveFocusesTheCollapsedProject() =
        captureMove(usePicker = true, dark = false)

    @Test
    fun compactConversationShowsItsOwnMoveConfirmation() =
        captureMove(usePicker = false, dark = false, compact = true)

    @Test
    fun conversationMoveFocusesTheVisibleProjectInUnread() =
        captureMove(usePicker = false, dark = false, filterUnread = true)

    private fun captureMove(
        usePicker: Boolean,
        dark: Boolean,
        compact: Boolean = false,
        filterUnread: Boolean = false,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val uiMode = requireNotNull(app.getSystemService(UiModeManager::class.java))
        val locale = requireNotNull(app.getSystemService(LocaleManager::class.java))
        val originalNight = uiMode.nightMode
        val originalLocales = locale.applicationLocales
        val auth = app.authentication as TestAuthentication
        val originalAuth = auth.state.value
        val originalService = app.chatService
        val originalPreferences = app.initialPreferences
        val originalApiPreferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        fun displayOverride(property: String) = device.executeShellCommand("wm $property")
            .lineSequence().firstOrNull { it.startsWith("Override ") }
            ?.substringAfter(": ")?.trim() ?: "reset"
        val originalSize = displayOverride("size")
        val originalDensity = displayOverride("density")
        val originalFont = device.executeShellCommand("settings get system font_scale").trim()
        val fixture = ChatListApiFixture()
        val requests = AtomicInteger()
        val failures = mutableListOf<Throwable>()
        var activity: ActivityScenario<MainActivity>? = null
        var chatJob: Job? = null
        var permissionsAdopted = false
        val title = "门店访谈整理"
        val project = "用户研究"
        val secondProject = "产品发布"
        val hiddenChild = "客户问卷汇总"
        val reply = "我整理了访谈纪要。三位店主都提到，新员工培训需要更清晰的上手指引。"
        val widthDp = if (compact) 400 else 1000

        fun text(value: String) = By.pkg(app.packageName).text(value)
        fun await(selector: BySelector) = checkNotNull(device.wait(Until.findObject(selector), 10_000)) {
            "Missing $selector"
        }
        fun hasFocus(selector: BySelector) = device.findObjects(selector).any { label ->
            label.isFocused || label.parent?.isFocused == true
        }
        fun focusWithTab(selector: BySelector) {
            for (step in 0..24) {
                if (hasFocus(selector)) return
                check(step < 24) { "Keyboard traversal did not reach $selector" }
                check(device.pressKeyCode(KeyEvent.KEYCODE_TAB))
                device.waitForIdle(600)
            }
        }
        fun press(key: Int) = check(device.pressKeyCode(key))
        fun toolbar() = By.pkg(app.packageName).desc(app.getString(R.string.chat_actions))
        fun focusAndOpenMove() {
            focusWithTab(toolbar())
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            val label = if (usePicker) app.getString(R.string.chat_move_project)
                else app.getString(R.string.chat_move_project_named, project)
            val item = text(label)
            await(item)
            press(KeyEvent.KEYCODE_MOVE_END)
            // Delete, Archive and Mute follow the move item.
            repeat(3) { press(KeyEvent.KEYCODE_DPAD_UP) }
            check(device.wait(object : Condition<UiDevice, Boolean> {
                override fun apply(device: UiDevice) = hasFocus(item)
            }, 10_000)) { "The Move item did not receive keyboard focus" }
            press(KeyEvent.KEYCODE_DPAD_CENTER)
        }

        try {
            val initial = listOf(
                chatEventWire(title = title),
                chatEventWire(id = "99999999-9999-4999-8999-999999999999", seq = 23,
                    thread = CHAT_IN_PROJECT, title = hiddenChild, extra = ",\"projectId\":\"$CHAT_PROJECT\""),
            )
            fixture.events = { jsonResponse("""{"events":[${initial.joinToString(",")}],"hasMore":false}""") }
            val events = fixture.rowEventTail()
            fun projectWire(id: String, title: String) =
                """{"id":"$id","name":"$title","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}"""
            fixture.projects = {
                val projects = buildList {
                    add(projectWire(CHAT_PROJECT, project))
                    if (usePicker) add(projectWire("77777777-7777-4777-8777-777777777777", secondProject))
                }.joinToString(",")
                jsonResponse("""{"projects":[$projects],"latestEventId":null,"latestSeqId":0}""")
            }
            fixture.indicators = {
                if (filterUnread) {
                    jsonResponse(
                        """{"threads":{"$CHAT_IN_PROJECT":"unread"},"unreadAt":{"$CHAT_IN_PROJECT":"$CHAT_DATE"}}""",
                    )
                } else jsonResponse("""{"threads":{},"unreadAt":{}}""")
            }
            fixture.setHistoryEvents(CHAT_PERSONAL, listOf(
                historyEventWire(id = "input", seq = 17, type = "input.prompt", payload =
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"帮我整理门店访谈里的共同发现。"}]}}"""),
                historyEventWire(id = "output", seq = 23, payload = """{"content":${JsonPrimitive(reply)}}"""),
                historyEventWire(seq = 37, type = "run.completed", payload = "null",
                    createdAt = "2026-11-13T00:01:00.000Z"),
            ))
            fixture.commandResponse = { request ->
                if (request.method == "PUT" && request.requestUrl?.encodedPath == "/api/chat-threads/$CHAT_PERSONAL/project") {
                    val body = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                    check(body.getValue("projectId").jsonPrimitive.content == CHAT_PROJECT)
                    requests.incrementAndGet()
                    events += 24L to chatEventWire(
                        id = body.getValue("eventId").jsonPrimitive.content,
                        seq = 24,
                        kind = "project_updated",
                        extra = ",\"projectId\":\"$CHAT_PROJECT\"",
                    )
                    jsonResponse("""{"threadId":"$CHAT_PERSONAL","projectId":"$CHAT_PROJECT"}""")
                } else null
            }
            app.chatService = fixture.service
            app.initialPreferences = testPreferences().copy(
                locale = UserPreferencesLocale.ZH_HANS,
                colorTheme = UserPreferencesColorTheme.DEEP_LAGOON,
            )
            auth.state.value = testAuthenticationState(user = "project-move-${UUID.randomUUID()}")
            instrumentation.runOnMainSync { locale.applicationLocales = LocaleList.forLanguageTags("zh-Hans") }
            instrumentation.uiAutomation.adoptShellPermissionIdentity("android.permission.MODIFY_DAY_NIGHT_MODE")
            permissionsAdopted = true
            uiMode.nightMode = if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO
            device.executeShellCommand("wm size ${widthDp}x900")
            device.executeShellCommand("wm density 160")
            device.executeShellCommand("settings put system font_scale 1.0")
            check(device.wait(object : Condition<UiDevice, Boolean> {
                override fun apply(device: UiDevice): Boolean {
                    val config = app.resources.configuration
                    val expected = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                    return config.screenWidthDp == widthDp && config.screenHeightDp >= 480 &&
                        config.densityDpi == 160 && config.fontScale == 1f &&
                        config.uiMode and Configuration.UI_MODE_NIGHT_MASK == expected
                }
            }, 10_000)) { "The intended display configuration did not reach the app" }

            activity = ActivityScenario.launch(MainActivity::class.java)
            val list = chatListRegion(app)
            val chatRow = text(title).hasAncestor(list)
            val targetRow = text(project).hasAncestor(list)
            val listRight = device.awaitChatList(app).visibleBounds.right
            val projectAction = generateSequence(await(targetRow)) { it.parent }.first { it.isClickable }
            check(projectAction.visibleBounds.height() == 56)
            check(!device.hasObject(text(hiddenChild)))
            await(chatRow).click()
            val history = text(reply)
            val historyBounds = await(history).visibleBounds
            if (compact) check(device.wait(Until.gone(list), 10_000))
            else check(listRight < historyBounds.left)
            val unread = text(app.getString(R.string.chat_unread))
            val unreadHeading = text(app.getString(R.string.chat_unread)).hasAncestor(list)
            if (filterUnread) {
                await(By.pkg(app.packageName).desc(app.getString(R.string.chat_filter))).click()
                await(unread).click()
                await(unreadHeading)
                check(device.wait(Until.gone(chatRow), 10_000)) { "The list did not filter out the open chat" }
            }
            val projectBounds = if (compact) null else await(targetRow).visibleBounds
            instrumentation.setInTouchMode(false)
            focusAndOpenMove()

            if (usePicker) {
                val heading = text(app.getString(R.string.chat_move_project))
                await(heading)
                press(KeyEvent.KEYCODE_BACK)
                check(device.wait(Until.gone(heading), 10_000)) { "Back did not close the move picker" }
                check(device.wait(object : Condition<UiDevice, Boolean> {
                    override fun apply(device: UiDevice) = hasFocus(toolbar())
                }, 10_000)) { "Back did not restore focus to the conversation overflow" }
                await(chatRow)
                check(requests.get() == 0)
                focusAndOpenMove()
                await(heading)
                val choice = By.pkg(app.packageName).clickable(true).hasDescendant(text(project))
                val otherChoice = By.pkg(app.packageName).clickable(true).hasDescendant(text(secondProject))
                for (option in listOf(choice, otherChoice)) {
                    val bounds = await(option).visibleBounds
                    check(bounds.height() == 56 && bounds.width() == 428)
                }
                focusWithTab(text(project))
                ScreenshotCapture.capture("picker-light.png")
                press(KeyEvent.KEYCODE_DPAD_CENTER)
                check(device.wait(Until.gone(heading), 10_000)) { "The picker did not close on selection" }
            }

            check(device.wait(Until.gone(chatRow), 10_000)) { "The moved chat stayed outside the Project" }
            if (compact) {
                check(device.wait(object : Condition<UiDevice, Boolean> {
                    override fun apply(device: UiDevice) = hasFocus(toolbar())
                }, 10_000)) { "Compact move did not restore focus to the conversation overflow" }
            } else {
                check(device.wait(object : Condition<UiDevice, Boolean> {
                    override fun apply(device: UiDevice) = hasFocus(targetRow)
                }, 10_000)) { "The collapsed Project did not receive keyboard focus" }
                check(await(targetRow).visibleBounds.top == checkNotNull(projectBounds).top)
            }
            check(!device.hasObject(text(hiddenChild)))
            await(history)
            if (filterUnread) await(unreadHeading)
            val notice = await(text(app.getString(R.string.chat_project_moved_named, project)))
            if (!compact) check(notice.visibleBounds.left >= listRight)
            check(requests.get() == 1)
            ScreenshotCapture.capture(when {
                compact -> "compact-move-light.png"
                usePicker -> "picker-move-light.png"
                filterUnread -> "filtered-move-light.png"
                else -> "direct-move-dark.png"
            })
        } catch (error: Throwable) {
            failures += error
            try {
                val label = when {
                    compact -> "compact-move-failure"
                    usePicker -> "picker-move-failure"
                    filterUnread -> "filtered-move-failure"
                    else -> "direct-move-failure"
                }
                takeScreenshot().writeToTestStorage(label)
                TestStorage().openOutputFile("$label.xml").use { device.dumpWindowHierarchy(it) }
            } catch (diagnostic: Throwable) {
                error.addSuppressed(diagnostic)
            }
        } finally {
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
                { fixture.close() },
                { app.chatService = originalService },
                { auth.state.value = originalAuth },
                { app.initialPreferences = originalPreferences },
                { app.restoreApiPreferences(originalApiPreferences) },
                { cache.restore() },
                { instrumentation.runOnMainSync { locale.applicationLocales = originalLocales } },
                {
                    if (originalFont.toFloatOrNull() == null) device.executeShellCommand("settings delete system font_scale")
                    else device.executeShellCommand("settings put system font_scale $originalFont")
                },
                { device.executeShellCommand("wm size $originalSize") },
                { device.executeShellCommand("wm density $originalDensity") },
                { if (permissionsAdopted) uiMode.nightMode = originalNight },
                { if (permissionsAdopted) instrumentation.uiAutomation.dropShellPermissionIdentity() },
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
}
