package ai.okou.android

import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R as SettingsR
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiSelector
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class NativeChatListTest {
    @Test
    fun emptyProjectKeepsItsOwnActionAndFilteredEmptyReturnsToInbox() =
        runNativeCase("android-list-empty-failure") {
            val auth = preserveAuth()
            val previousService = app.chatService
            onCleanup { app.chatService = previousService }
            preserveAppState()
            val fixture = ChatListApiFixture()
            onCleanup { fixture.close() }
            fixture.events = { jsonResponse("""{"events":[],"hasMore":false}""") }
            fixture.indicators = { jsonResponse("""{"threads":{},"unreadAt":{}}""") }
            app.chatService = fixture.service
            auth.state.value = testAuthenticationState(user = "empty-list-${UUID.randomUUID()}")

            launchMainAndTrackReadyJobs()
            val projectName = "Research"
            val projectAction = app.getString(R.string.composer_new_project)
            val projectUnavailable = app.pkgText(R.string.chat_project_empty)
            text(projectName).click()
            text(projectAction)
            assertTrue(device.waitGone(projectUnavailable))
            assertFalse(device.hasObject(app.pkgText(R.string.chat_empty)))
            takeScreenshot().writeToTestStorage("android-list-empty-project")
            text(projectAction).click()
            assertTrue(device.waitGone(chatListRegion(app)))
            text(projectName)
            desc(UiR.string.okou_back).click()
            device.awaitChatList(app)

            for ((filter, title) in
                listOf(
                    R.string.chat_unread to R.string.chat_empty_unread,
                    R.string.chat_archived to R.string.chat_empty_archived,
                    R.string.chat_muted to R.string.chat_empty_muted,
                )) {
                desc(R.string.chat_filter).click()
                text(filter).click()
                text(title)
                assertFalse(device.hasObject(app.pkgText(projectName)))
                if (filter == R.string.chat_archived) {
                    takeScreenshot().writeToTestStorage("android-list-empty-archived")
                }
                text(R.string.chat_back_to_inbox).click()
                text(projectAction)
            }
        }

    @Test
    fun cachedHomePaintsBeforeInputWhileRefreshIsPending() =
        withCachedHome("paint") {
            fixture.beforeResponse = { release.await() }
            launch()
            // A hit-testable Compose row can still be missing from the hardware-rendered frame.
            val bounds = text("Research").visibleBounds
            val frame = checkNotNull(takeScreenshot().copy(Bitmap.Config.ARGB_8888, false))
            val pixels = IntArray(bounds.width() * bounds.height())
            frame.getPixels(
                pixels,
                0,
                bounds.width(),
                bounds.left,
                bounds.top,
                bounds.width(),
                bounds.height(),
            )
            val lightest = pixels.maxOf(Color::luminance)
            val darkest = pixels.minOf(Color::luminance)
            assertTrue("Cached project title did not paint after launch", lightest - darkest > 0.2f)
        }

    @Test
    fun cachedUnreadFilterOpensBeforeIndicatorsAndRemainsUsableAfterFailure() =
        withCachedHome("unread") {
            val requested = CountDownLatch(1)
            val fail = AtomicBoolean(true)
            fixture.indicators = {
                requested.countDown()
                release.await()
                if (fail.get()) MockResponse().setResponseCode(503)
                else jsonResponse("""{"threads":{},"unreadAt":{}}""")
            }
            val launchedAt = SystemClock.elapsedRealtime()
            launch()
            desc(R.string.chat_filter).click()
            val unread = app.getString(R.string.chat_unread)
            text(unread).click()
            assertTrue(
                device.waitCondition {
                    hasObject(app.pkgText(unread).hasAncestor(chatListRegion(app)))
                },
            )
            // An unread Project remains visible with its chat rows folded.
            text("Research")
            Log.i(
                "OkouNativeUnread",
                "launch-to-usable-unread=${SystemClock.elapsedRealtime() - launchedAt}ms chats=2 projects=1",
            )
            assertTrue(requested.await(10, TimeUnit.SECONDS))
            assertTrue(!device.hasObject(app.pkgText("Personal chat")))

            val syncing = app.pkgDesc(R.string.chat_syncing)
            assertFalse(device.hasObject(syncing))
            release.countDown()
            assertTrue(device.waitCondition { hasObject(syncing) })
            text("Research")
            assertFalse(device.hasObject(app.pkgText(UiR.string.okou_retry)))
            fail.set(false)
            text(R.string.chat_empty_unread)
            assertTrue(device.waitGone(syncing))
        }

    private class CachedHome(
        val scope: NativeCaseScope,
        val fixture: ChatListApiFixture,
        val release: CountDownLatch,
        val launch: () -> Unit,
    ) {
        val app
            get() = scope.app

        val device
            get() = scope.device

        fun text(value: String) = scope.text(value)

        fun text(id: Int) = scope.text(id)

        fun desc(id: Int) = scope.desc(id)
    }

    private fun withCachedHome(name: String, verify: CachedHome.() -> Unit) =
        runNativeCase("native-cached-$name-failure.png") {
            val previous = app.chatService
            onCleanup { app.chatService = previous }
            preserveAppState()
            val fixture = ChatListApiFixture()
            onCleanup { fixture.close() }
            val release = CountDownLatch(1)
            val directory = app.noBackupFilesDir.resolve("chat-list")
            fun unreadFiles() =
                directory
                    .listFiles { file -> file.name.endsWith("-unread.json") }
                    .orEmpty()
                    .associate { it.name to it.readText() }
            val originalUnread = unreadFiles()
            app.chatService = fixture.service

            // Warm cache in an initial launch and drain its viewModelScope before running verify().
            val warmupJobs = LinkedHashSet<Job>()
            var warmupClosed = false
            fun captureWarmup(scenario: ActivityScenario<MainActivity>) {
                scenario.onActivity { activity ->
                    val state = ViewModelProvider(activity)[SessionModel::class.java].uiState.value
                    state.ready?.chats?.viewModelScope?.coroutineContext?.get(Job)?.let {
                        warmupJobs += it
                    }
                    when (val opening = state.opening) {
                        is OpeningWorkspace.Authorized ->
                            opening.chats.viewModelScope.coroutineContext[Job]?.let {
                                warmupJobs += it
                            }
                        is OpeningWorkspace.Cached ->
                            opening.chats.viewModelScope.coroutineContext[Job]?.let {
                                warmupJobs += it
                            }
                        else -> Unit
                    }
                }
            }
            onCleanup {
                if (!warmupClosed) {
                    runBlocking { withTimeout(NATIVE_WAIT_MS) { warmupJobs.forEach { it.join() } } }
                }
            }
            val warmup = ActivityScenario.launch(MainActivity::class.java)
            onCleanup { if (!warmupClosed) warmup.close() }
            onCleanup {
                if (!warmupClosed) {
                    try {
                        captureWarmup(warmup)
                    } catch (_: Throwable) {}
                }
            }
            device.awaitChatList(app)
            captureWarmup(warmup)
            text("Research")
            assertTrue(device.waitCondition { unreadFiles() != originalUnread })
            captureWarmup(warmup)
            warmupClosed = true
            val warmupFailures = mutableListOf<Throwable>()
            try {
                warmup.close()
            } catch (t: Throwable) {
                warmupFailures += t
            }
            try {
                runBlocking { withTimeout(NATIVE_WAIT_MS) { warmupJobs.forEach { it.join() } } }
            } catch (t: Throwable) {
                warmupFailures += t
            }
            MultipleFailureException.assertEmpty(warmupFailures)

            CachedHome(this, fixture, release) {
                    launchMainAndTrackReadyJobs(releaseBeforeClose = release::countDown)
                }
                .verify()
        }

    @Test
    fun pendingTransportAllowsSettingsAndLoadedProjectsSurviveActivityRecreation() =
        runNativeCase("native-chat-list-failure.png") {
            onCleanup { instrumentation.resetInTouchMode() }
            val auth = preserveAuth()
            val previous = app.chatService
            val previousWorkflows = app.workflows
            val previousConnectors = app.connectorService
            val previousSearch = app.searchService
            onCleanup {
                app.chatService = previous
                app.workflows = previousWorkflows
                app.connectorService = previousConnectors
                app.searchService = previousSearch
            }
            preserveAppState()
            val fixture = ChatListApiFixture()
            onCleanup { fixture.close() }
            val searchRequests = ConcurrentLinkedQueue<String>()
            val rowEvents = fixture.rowEventTail()
            fixture.commandResponse = { request ->
                val path = request.requestUrl?.encodedPath
                if (
                    path == "/api/chat/search" ||
                        path == "/api/artifacts/catalog" ||
                        path == "/api/workflows" ||
                        path?.startsWith("/api/connectors/") == true ||
                        path?.startsWith("/api/custom-connectors") == true
                ) {
                    searchRequests.add(checkNotNull(path))
                }
                when (path) {
                    "/api/chat-threads/$CHAT_PERSONAL/archive" -> {
                        rowEvents.add(24L to request.rowEvent(24, CHAT_PERSONAL, "archived"))
                        MockResponse().setResponseCode(204)
                    }
                    "/api/chat-threads/$CHAT_PERSONAL/unarchive" -> {
                        rowEvents.add(25L to request.rowEvent(25, CHAT_PERSONAL, "unarchived"))
                        MockResponse().setResponseCode(204)
                    }
                    else -> null
                }
            }
            val gate = CountDownLatch(1)
            fixture.beforeResponse = { gate.await() }
            app.chatService = fixture.service
            app.workflows = fixture.service.workflowService
            app.connectorService = fixture.service.connectors
            app.searchService = fixture.service
            auth.state.value = testAuthenticationState(user = "project-list-${UUID.randomUUID()}")
            val firstHistory = CountDownLatch(1)
            val firstSnapshotResponse = fixture.historySnapshot
            val firstRowsResponse = fixture.historyRows
            val firstCatchUpResponse = fixture.historyCatchUp
            fixture.historySnapshot = {
                firstHistory.await()
                firstSnapshotResponse()
            }
            fixture.historyRows = { request ->
                firstHistory.await()
                firstRowsResponse(request)
            }
            fixture.historyCatchUp = { request ->
                firstHistory.await()
                firstCatchUpResponse(request)
            }

            val scenario =
                launchMainAndTrackReadyJobs(
                    releaseBeforeClose = {
                        gate.countDown()
                        firstHistory.countDown()
                    },
                )
            fun click(selector: UiSelector) {
                // Resolve at action time. The SDK return acknowledges accessibility events;
                // verify Compose's actual application outcomes below instead.
                device.findObject(selector.packageName(app.packageName)).click()
            }
            fun clickText(value: String) = click(UiSelector().text(value))
            fun revealText(value: String, region: BySelector = chatListRegion(app)) {
                val target = app.pkgText(value).hasAncestor(region)
                val scrollable = By.copy(region).scrollable(true)
                var direction = Direction.UP
                var reachedEnd = false
                assertTrue(
                    "Missing $value",
                    device.waitCondition {
                        if (hasObject(target)) return@waitCondition true
                        if (reachedEnd) return@waitCondition false
                        val container = findObject(scrollable) ?: return@waitCondition false
                        try {
                            // A gesture can replace the list's accessibility node.
                            if (!container.scroll(direction, 0.8f)) {
                                if (direction == Direction.UP) direction = Direction.DOWN
                                else reachedEnd = true
                            }
                        } catch (_: StaleObjectException) {
                            // Observe the current window again within the same wait.
                        }
                        hasObject(target)
                    },
                )
            }
            assertNotNull(device.waitObject(By.desc(app.getString(R.string.chat_loading))))
            takeScreenshot().writeToTestStorage("android-list-loading")
            device.openChatListSettings(app)
            text(R.string.settings)
            revealText(app.getString(SettingsR.string.appearance), app.pkgSelector())
            gate.countDown()
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            device.awaitChatList(app)
            revealText("Research")
            takeScreenshot().writeToTestStorage("android-list-home")
            click(UiSelector().description(app.getString(R.string.chat_search_workspace)))
            awaitIme(scenario, visible = true) {
                "Expected workspace search IME visibility to be true"
            }
            val directoryEntries =
                listOf(
                        R.string.chat_search_directory_workflows,
                        R.string.chat_search_directory_connectors,
                        R.string.chat_search_directory_artifacts,
                    )
                    .map { id ->
                        checkNotNull(
                            device.waitObject(app.pkgSelector().textContains(app.getString(id))),
                        )
                    }
            val recents = text(R.string.chat_search_recent)
            assertTrue(
                directoryEntries.all { it.visibleBounds.bottom <= recents.visibleBounds.top },
            )
            assertTrue(
                "Blank workspace search made catalog requests: $searchRequests",
                searchRequests.isEmpty(),
            )
            takeScreenshot().writeToTestStorage("android-list-search")
            checkNotNull(
                    generateSequence(directoryEntries.last()) { it.parent }
                        .firstOrNull { it.isClickable },
                )
                .click()
            awaitIme(scenario, visible = false) {
                "Expected workspace search IME visibility to be false"
            }
            assertTrue(device.waitCondition { "/api/artifacts/catalog" in searchRequests })
            click(UiSelector().description(app.getString(UiR.string.okou_back)))
            device.awaitChatList(app)
            revealText("Research")
            assertTrue(device.waitGone(By.text("Project chat")))
            text("Research").longClick()
            val renameAction = text(R.string.chat_rename_confirm)
            takeScreenshot().writeToTestStorage("android-project-row-menu")
            renameAction.click()
            text(UiR.string.instructions_save)
            takeScreenshot().writeToTestStorage("android-project-rename-dialog")
            clickText(app.getString(UiR.string.settings_cancel))
            clickText("Research")
            revealText("Project chat")
            takeScreenshot().writeToTestStorage("android-project-expanded")
            scenario.recreate()
            revealText("Project chat")
            clickText("Project chat")
            assertNotNull(device.waitObject(By.desc(app.getString(R.string.history_loading))))
            takeScreenshot().writeToTestStorage("android-conversation-loading")
            firstHistory.countDown()
            text("Native history reply")
            text("Research")
            click(UiSelector().description(app.getString(R.string.chat_actions)))
            val find = app.getString(R.string.conversation_find)
            text(find)
            val manageChat = app.getString(R.string.chat_manage)
            val renameChat = app.getString(R.string.chat_rename)
            text(manageChat)
            assertFalse(device.hasObject(By.text(renameChat)))
            takeScreenshot().writeToTestStorage("android-conversation-menu")
            clickText(manageChat)
            text(renameChat)
            text(R.string.chat_delete)
            takeScreenshot().writeToTestStorage("android-conversation-manage-chat")
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            text(find)
            assertFalse(device.hasObject(By.text(app.getString(R.string.settings))))
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            assertTrue(device.waitGone(app.pkgText(find)))
            click(UiSelector().description(app.getString(UiR.string.okou_back)))
            device.awaitChatList(app)
            device.openChatListSettings(app)
            text(SettingsR.string.appearance)
            scenario.recreate()
            text(SettingsR.string.appearance)
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            device.awaitChatList(app)
            revealText("Research")
            clickText("Research")
            assertTrue(device.waitGone(By.text("Project chat")))
            clickText("Research")
            revealText("Project chat")
            clickText("Project chat")
            text("Native history reply")
            click(UiSelector().description(app.getString(UiR.string.okou_back)))
            assertTrue(device.waitGone(By.textContains("Native history")))
            text("Project chat")
            clickText("Project chat")
            text("Native history reply")

            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            revealText("Personal chat")
            clickText("Personal chat")
            text("Hello history")
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            assertTrue(device.waitGone(By.text("Hello history")))
            revealText("Personal chat")
            text("Personal chat").longClick()
            text(manageChat)
            text(R.string.chat_archive)
            assertFalse(device.hasObject(By.text(renameChat)))
            takeScreenshot().writeToTestStorage("android-chat-row-menu")
            clickText(manageChat)
            text(renameChat)
            text(R.string.chat_status)
            takeScreenshot().writeToTestStorage("android-chat-row-manage-chat")
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            text(manageChat)
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            assertTrue(device.waitGone(By.text(manageChat)))
            revealText("Project chat")
            val historyRows = fixture.historyRows
            val releaseHistory = CountDownLatch(1)
            fixture.historyRows = { request ->
                if (request.requestUrl?.pathSegments?.getOrNull(2) == CHAT_IN_PROJECT)
                    releaseHistory.await()
                historyRows(request)
            }
            try {
                val tappedAt = SystemClock.elapsedRealtime()
                clickText("Project chat")
                text("Hello history")
                Log.i(
                    "OkouNativeHistory",
                    "warm revisit tap-to-first-message=${SystemClock.elapsedRealtime() - tappedAt}ms",
                )
            } finally {
                releaseHistory.countDown()
                fixture.historyRows = historyRows
            }

            // Resize the actual emulator display around the open destination.
            val size = device.executeShellCommand("wm size")
            val density = device.executeShellCommand("wm density")
            check(size.contains("Physical size:") && density.contains("Physical density:"))
            val originalSize = Regex("Override size: (\\d+x\\d+)").find(size)?.groupValues?.get(1)
            val originalDensity =
                Regex("Override density: (\\d+)").find(density)?.groupValues?.get(1)
            try {
                device.executeShellCommand("wm size 1000x1000")
                device.executeShellCommand("wm density 160")
                val listTitle = device.awaitChatList(app)
                val conversation = text("Native history reply")
                assertTrue(listTitle.visibleBounds.right < conversation.visibleBounds.left)
                assertTrue(device.waitGone(app.pkgDesc(UiR.string.okou_back)))
                takeScreenshot().writeToTestStorage("android-list-home-two-pane")
                val filter = app.getString(R.string.chat_filter)
                val archived = app.getString(R.string.chat_archived)
                val inbox = app.pkgText(R.string.chat_inbox)
                val newProject = app.pkgText(R.string.chat_project_create)
                click(UiSelector().description(filter))
                text(R.string.chat_inbox)
                instrumentation.setInTouchMode(false)
                // The popup can close without the accessibility event that pressBack() awaits.
                assertTrue("Could not inject Back", device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                assertTrue("Chat filter popup stayed open after Back", device.waitGone(inbox))
                device.awaitKeyboardFocus(app.pkgDesc(filter))
                assertTrue(device.pressDPadCenter())
                text(R.string.chat_inbox)
                assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_MOVE_END))
                device.awaitKeyboardFocus(newProject)
                repeat(2) { assertTrue(device.pressDPadUp()) }
                device.awaitKeyboardFocus(app.pkgText(archived))
                assertTrue(device.pressDPadCenter())
                text(R.string.chat_empty_archived)
                device.awaitKeyboardFocus(app.pkgDesc(filter))
                assertTrue(
                    device.waitCondition {
                        hasObject(app.pkgText(archived).hasAncestor(chatListRegion(app)))
                    },
                )
                text("Native history reply")
                assertTrue(device.pressDPadCenter())
                text(R.string.chat_inbox)
                assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_MOVE_END))
                device.awaitKeyboardFocus(newProject)
                repeat(4) { assertTrue(device.pressDPadUp()) }
                device.awaitKeyboardFocus(inbox)
                assertTrue(device.pressDPadCenter())
                revealText("Project chat")
                device.openChatListSettings(app)
                text(SettingsR.string.appearance)
                assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                device.awaitChatList(app)
                text("Native history reply")
            } finally {
                device.executeShellCommand("wm size ${originalSize ?: "reset"}")
                device.executeShellCommand("wm density ${originalDensity ?: "reset"}")
            }
            assertTrue(device.waitGone(chatListRegion(app)))
            text("Native history reply")
            click(UiSelector().description(app.getString(UiR.string.okou_back)))
            revealText("Project chat")
            revealText("Research")
            clickText("Research")
            assertTrue(device.waitGone(By.text("Project chat")))

            revealText("Personal chat")
            // Held-drag geometry is covered by Compose tests. Android can resample injected
            // touch coordinates before delivering them to the app.
            val personalChat = app.pkgText("Personal chat")
            val start = text("Personal chat").visibleCenter
            val swipeDistance = (96 * app.resources.displayMetrics.density).toInt()
            assertTrue(device.swipe(start.x, start.y, start.x - swipeDistance, start.y, 16))
            val message = app.pkgText(R.string.chat_undo_archived)
            val undo = app.pkgText(R.string.chat_undo)
            val dismiss = app.pkgDesc(UiR.string.chat_feedback_dismiss)
            fun awaitUndoLayout(stacked: Boolean) {
                assertTrue(
                    "Expected the Undo action group to be ${if (stacked) "stacked" else "inline"}",
                    device.waitCondition {
                        val body = findObject(message)?.visibleBounds ?: return@waitCondition false
                        val button = findObject(undo)?.visibleBounds ?: return@waitCondition false
                        val close = findObject(dismiss)?.visibleBounds ?: return@waitCondition false
                        val sameActions =
                            kotlin.math.abs(button.centerY() - close.centerY()) <= 1 &&
                                button.right <= close.left
                        sameActions &&
                            if (stacked) body.bottom <= button.top
                            else body.centerY() in button.top until button.bottom
                    },
                )
            }
            awaitUndoLayout(stacked = false)
            assertTrue("Archived chat stayed in Inbox", device.waitGone(personalChat))
            takeScreenshot().writeToTestStorage("android-chat-list-undo")
            val fontScale = device.executeShellCommand("settings get system font_scale").trim()
            try {
                device.executeShellCommand("wm size 320x800")
                device.executeShellCommand("wm density 160")
                device.executeShellCommand("settings put system font_scale 2.0")
                device.awaitChatList(app)
                awaitUndoLayout(stacked = true)
                scenario.onActivity { activity ->
                    assertTrue(activity.resources.configuration.fontScale >= 2f)
                    assertTrue(activity.resources.configuration.screenWidthDp <= 320)
                }
                takeScreenshot().writeToTestStorage("android-chat-list-undo-large-text")
                checkNotNull(device.findObject(undo)).click()
                assertTrue(device.waitGone(undo))
                revealText("Personal chat")
                assertTrue(rowEvents.size == 2)
                assertNotNull(
                    device.findObject(By.desc(app.getString(R.string.chat_search_workspace))),
                )
                takeScreenshot().writeToTestStorage("android-list-home-large-text")
            } finally {
                if (fontScale.toFloatOrNull() == null)
                    device.executeShellCommand("settings delete system font_scale")
                else device.executeShellCommand("settings put system font_scale $fontScale")
                device.executeShellCommand("wm size ${originalSize ?: "reset"}")
                device.executeShellCommand("wm density ${originalDensity ?: "reset"}")
            }
        }
}
