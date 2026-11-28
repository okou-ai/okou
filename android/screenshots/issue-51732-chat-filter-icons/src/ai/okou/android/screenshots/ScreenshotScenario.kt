package ai.okou.android.screenshots

import ai.okou.android.BuildConfig
import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.AndroidUpdates
import ai.okou.android.api.generated.AndroidUpdatesRelease
import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.awaitChatList
import ai.okou.android.chatListRegion
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import ai.okou.android.updates.AppUpdates
import ai.okou.android.updates.UpdateRecord
import ai.okou.android.updates.UpdateService
import ai.okou.android.updates.UpdateStore
import android.app.UiModeManager
import android.content.res.Configuration
import android.os.Build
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun captureBothFilterEntriesInLightAndDark() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        val device = UiDevice.getInstance(instrumentation)
        val mode = requireNotNull(app.getSystemService(UiModeManager::class.java))
        val savedNightMode = mode.nightMode
        val savedChatService = app.chatService
        val savedUpdateOwner = app.updateOwner
        val savedAuth = auth.state.value
        val savedPreferences = app.snapshotApiPreferences()
        val savedInitialPreferences = app.initialPreferences
        val savedCache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val failures = mutableListOf<Throwable>()
        var adoptedPermission = false

        try {
            instrumentation.uiAutomation.adoptShellPermissionIdentity(
                "android.permission.MODIFY_DAY_NIGHT_MODE",
            )
            adoptedPermission = true
            ChatListApiFixture().use { fixture ->
                fixture.indicators = {
                    jsonResponse(
                        """{"threads":{"$CHAT_IN_PROJECT":"unread"},"unreadAt":{"$CHAT_IN_PROJECT":"$CHAT_DATE"}}""",
                    )
                }
                app.chatService = fixture.service
                app.initialPreferences = testPreferences()
                auth.state.value =
                    testAuthenticationState(user = "filter-icons-${UUID.randomUUID()}")

                for (dark in listOf(false, true)) {
                    mode.nightMode =
                        if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO
                    val expectedConfiguration =
                        if (dark) Configuration.UI_MODE_NIGHT_YES
                        else Configuration.UI_MODE_NIGHT_NO
                    val applied =
                        object : Condition<UiDevice, Boolean> {
                            override fun apply(device: UiDevice) =
                                (app.resources.configuration.uiMode and
                                    Configuration.UI_MODE_NIGHT_MASK) == expectedConfiguration
                        }
                    check(device.wait(applied, 10_000)) { "Night mode did not reach the app" }

                    val theme = if (dark) "dark" else "light"
                    newUpdateOwner(available = false).use { owner ->
                        app.updateOwner = owner
                        capture(
                            app,
                            device,
                            hasUpdate = false,
                            selected = if (dark) R.string.chat_unread else R.string.chat_inbox,
                            filename = "toolbar-$theme.png",
                        )
                    }
                    newUpdateOwner(available = true).use { owner ->
                        app.updateOwner = owner
                        capture(
                            app,
                            device,
                            hasUpdate = true,
                            selected = if (dark) R.string.chat_muted else R.string.chat_archived,
                            filename = "overflow-$theme.png",
                        )
                    }
                }
            }
        } catch (error: Throwable) {
            failures += error
        } finally {
            for (cleanup in
                listOf<() -> Unit>(
                    { if (adoptedPermission) mode.nightMode = savedNightMode },
                    {
                        if (adoptedPermission)
                            instrumentation.uiAutomation.dropShellPermissionIdentity()
                    },
                    { app.updateOwner = savedUpdateOwner },
                    { app.chatService = savedChatService },
                    { auth.state.value = savedAuth },
                    { app.initialPreferences = savedInitialPreferences },
                    { app.restoreApiPreferences(savedPreferences) },
                    { savedCache.restore() },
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

    private fun capture(
        app: TestOkouApplication,
        device: UiDevice,
        hasUpdate: Boolean,
        selected: Int,
        filename: String,
    ) {
        fun text(id: Int) = By.pkg(app.packageName).text(app.getString(id))
        fun button(id: Int) = By.pkg(app.packageName).desc(app.getString(id)).enabled(true)
        fun row(id: Int) = By.pkg(app.packageName).clickable(true).hasDescendant(text(id))
        fun option(id: Int) = By.pkg(app.packageName).checkable(true).hasDescendant(text(id))
        fun await(selector: BySelector) =
            checkNotNull(device.wait(Until.findObject(selector), 10_000)) { "Missing $selector" }
        fun openFilter() {
            if (hasUpdate) {
                await(button(R.string.updates_download))
                await(button(R.string.chat_more_actions)).click()
                await(row(R.string.chat_filter).enabled(true)).click()
            } else {
                await(button(R.string.chat_filter)).click()
            }
            await(row(R.string.chat_mark_all_read).enabled(true))
        }

        var chatJob: Job? = null
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                try {
                    device.awaitChatList(app)
                    openFilter()
                    if (selected != R.string.chat_inbox) {
                        await(option(selected).checked(false).clickable(true)).click()
                        await(text(selected).hasAncestor(chatListRegion(app)))
                        check(device.wait(Until.gone(option(R.string.chat_inbox)), 10_000))
                        openFilter()
                    }
                    for (id in
                        listOf(
                            R.string.chat_inbox,
                            R.string.chat_unread,
                            R.string.chat_archived,
                            R.string.chat_muted,
                        )) {
                        await(option(id).checked(id == selected).enabled(true))
                    }
                    device.waitForIdle()
                    ScreenshotCapture.capture(filename)
                } catch (error: Throwable) {
                    try {
                        takeScreenshot().writeToTestStorage("chat-filter-menu-failure")
                        TestStorage().openOutputFile("chat-filter-menu-failure.xml").use {
                            device.dumpWindowHierarchy(it)
                        }
                    } catch (diagnostic: Throwable) {
                        error.addSuppressed(diagnostic)
                    }
                    throw error
                } finally {
                    scenario.onActivity { activity ->
                        val state =
                            ViewModelProvider(activity)[SessionModel::class.java].uiState.value
                        val chats =
                            state.ready?.chats
                                ?: (state.opening as? OpeningWorkspace.Authorized)?.chats
                        chatJob = chats?.viewModelScope?.coroutineContext?.get(Job)
                    }
                }
            }
        } finally {
            runBlocking { withTimeout(10_000) { chatJob?.join() } }
        }
    }

    private fun newUpdateOwner(available: Boolean) =
        AppUpdates(
            object : UpdateService {
                override suspend fun initialize(retainedRelease: AndroidUpdatesRelease?) = Unit

                override suspend fun check() =
                    AndroidUpdates(
                        null,
                        AndroidUpdatesRelease(
                            if (available) "99.0.0" else BuildConfig.VERSION_NAME,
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
                ): File = error("The screenshot scenario does not initiate downloads")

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
