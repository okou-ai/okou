package ai.okou.android.screenshots

import ai.okou.android.ChatListApiFixture
import ai.okou.android.DefaultModelApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.SettingsApiFixture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.UserModels
import ai.okou.android.api.generated.UserModelsModelsItemAvailability
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.awaitChatList
import ai.okou.android.chat.AssistantRecoveryService
import ai.okou.android.openChatListSettings
import ai.okou.android.settings.BuiltInToolsService
import ai.okou.android.settings.DataToolFamily
import ai.okou.android.settings.imageGenerationTool
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.app.UiModeManager
import android.content.res.Configuration
import android.view.KeyEvent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)
    private val nav = ScreenshotNavigation(instrumentation)
    private val scroll
        get() = By.pkg(app.packageName).scrollable(true)

    @Test
    fun captureSettingsRows() {
        val auth = app.authentication as TestAuthentication
        val previousSession = auth.state.value
        val previousChat = app.chatService
        val previousRecovery = app.recoveryService
        val previousPreferences = app.initialPreferences
        val storedPreferences = app.snapshotApiPreferences()
        val uiMode = requireNotNull(app.getSystemService(UiModeManager::class.java))
        val previousNightMode = uiMode.nightMode
        val previousSize = overrideValue("wm size", "Override size:")
        val previousDensity = overrideValue("wm density", "Override density:")
        val previousScale = device.executeShellCommand("settings get system font_scale").trim()
        instrumentation.uiAutomation.adoptShellPermissionIdentity(
            "android.permission.MODIFY_DAY_NIGHT_MODE",
        )
        try {
            app.initialPreferences = testPreferences().copy(theme = UserPreferencesTheme.SYSTEM)
            device.executeShellCommand("settings put system font_scale 1.0")
            for (compact in listOf(false, true)) {
                if (compact) {
                    device.executeShellCommand("wm size 320x1000")
                    device.executeShellCommand("wm density 160")
                    device.executeShellCommand("settings put system font_scale 2.0")
                }
                for (dark in listOf(false, true)) {
                    uiMode.nightMode =
                        if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO
                    val theme = if (dark) "dark" else "light"
                    val preset = if (compact) "narrow-$theme" else theme
                    ChatListApiFixture().use { api ->
                        DefaultModelApiFixture(api)
                        SettingsApiFixture(api)
                        val catalogReady = CompletableDeferred<Unit>()
                        val catalogAvailable = AtomicBoolean(false)
                        app.chatService =
                            object : WorkspaceSession by api.service {
                                override val builtInTools = ScreenshotTools()
                            }
                        app.recoveryService =
                            object : AssistantRecoveryService by api.service {
                                override suspend fun userModels(): UserModels {
                                    catalogReady.await()
                                    if (!catalogAvailable.get())
                                        throw ApiFailure.Http(400, null, null, null)
                                    val catalog = api.service.userModels()
                                    return catalog.copy(
                                        models =
                                            catalog.models.map {
                                                if (it.id == "claude-test")
                                                    it.copy(
                                                        availability =
                                                            UserModelsModelsItemAvailability
                                                                .PLAN_RESTRICTED,
                                                    )
                                                else it
                                            },
                                    )
                                }
                            }
                        val login = "settings-rows-${UUID.randomUUID()}"
                        auth.state.value = testAuthenticationState(user = login, session = login)
                        try {
                            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                                try {
                                    device.awaitChatList(app)
                                    device.openChatListSettings(app)
                                    val defaultModel =
                                        app.getString(R.string.settings_default_model)
                                    awaitRow(defaultModel, By.enabled(false))
                                    scenario.onActivity {
                                        val config = it.resources.configuration
                                        val expectedNight =
                                            if (dark) Configuration.UI_MODE_NIGHT_YES
                                            else Configuration.UI_MODE_NIGHT_NO
                                        check(
                                            config.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                                                expectedNight,
                                        )
                                        check(config.fontScale == if (compact) 2f else 1f)
                                        if (compact) check(config.screenWidthDp == 320)
                                    }
                                    capture("default-loading", preset)
                                    catalogReady.complete(Unit)
                                    val failure =
                                        app.getString(R.string.chat_list_first_load_failed)
                                    nav.await(By.pkg(app.packageName).enabled(false)) {
                                        it.hasLabel(defaultModel) && it.hasLabel(failure)
                                    }
                                    capture("default-unavailable", preset)
                                    catalogAvailable.set(true)
                                    captureImageModel(preset)
                                    captureRadioChoices(preset)
                                    captureAccountCard(preset)
                                    captureNotifications(preset)
                                } catch (failure: Throwable) {
                                    runCatching {
                                            ScreenshotCapture.capture("diagnostic-$preset.png")
                                        }
                                        .onFailure(failure::addSuppressed)
                                    runCatching {
                                            TestStorage()
                                                .openOutputFile("diagnostic-$preset.xml")
                                                .use {
                                                    device.dumpWindowHierarchy(it)
                                                }
                                        }
                                        .onFailure(failure::addSuppressed)
                                    throw failure
                                }
                            }
                        } finally {
                            catalogReady.cancel()
                            auth.state.value = previousSession
                        }
                    }
                }
            }
        } finally {
            auth.state.value = previousSession
            app.chatService = previousChat
            app.recoveryService = previousRecovery
            app.initialPreferences = previousPreferences
            app.restoreApiPreferences(storedPreferences)
            uiMode.nightMode = previousNightMode
            instrumentation.uiAutomation.dropShellPermissionIdentity()
            device.executeShellCommand("wm size $previousSize")
            device.executeShellCommand("wm density $previousDensity")
            if (previousScale.toFloatOrNull() == null) {
                device.executeShellCommand("settings delete system font_scale")
            } else {
                device.executeShellCommand("settings put system font_scale $previousScale")
            }
        }
    }

    private fun captureImageModel(preset: String) {
        revealAction(app.getString(R.string.settings_built_in_tools)).click()
        val image = app.getString(R.string.settings_tool_image_model)
        val generation = app.getString(R.string.settings_tool_image_generation)
        nav.reveal(scroll, label(image))
        nav.await(By.pkg(app.packageName).enabled(false)) {
            it.hasLabel(image) && it.hasLabel("GPT Image 2")
        }
        awaitRow(generation, By.checkable(true).checked(false).enabled(true))
        capture("image-model-off", preset)

        revealAction(generation, checkable = true).click()
        awaitRow(generation, By.checkable(true).checked(true).enabled(true))
        revealAction(image).click()
        awaitRow("GPT Image 2", By.checkable(true).checked(true).enabled(true))
        capture("check-choice", preset)
        device.pressKeyCode(KeyEvent.KEYCODE_BACK)
        awaitRow(generation, By.checkable(true).checked(true).enabled(true))
        backToOverview()
    }

    private fun captureRadioChoices(preset: String) {
        val defaultModel = app.getString(R.string.settings_default_model)
        if (!device.hasObject(label(defaultModel))) {
            nav.await(scroll).scroll(Direction.UP, 1f)
        }
        revealAction(defaultModel).click()
        awaitRow(
            app.getString(R.string.settings_auto_model),
            By.checkable(true).checked(true).enabled(true),
        )
        awaitRow(
            app.getString(R.string.settings_model_plan_restricted),
            By.checkable(true).enabled(false),
        )
        capture("radio-choice", preset)
        backToOverview()
    }

    private fun captureAccountCard(preset: String) {
        revealAction(app.getString(R.string.settings_model_accounts)).click()
        awaitRow("personal@example.com", By.checkable(true).checked(true))
        awaitRow("work@example.com", By.checkable(true).checked(false))
        capture("model-account", preset)
        backToOverview()
    }

    private fun captureNotifications(preset: String) {
        nav.scrollToEnd(scroll)
        val unavailable = app.getString(R.string.settings_notifications_unavailable)
        val explanation = app.getString(R.string.settings_notifications_unavailable_detail)
        val title = app.getString(R.string.settings_notifications)
        nav.await(By.pkg(app.packageName).enabled(false)) {
            it.hasLabel(title) && it.hasLabel(unavailable) && it.hasLabel(explanation)
        }
        capture("notifications", preset)
    }

    private fun backToOverview() {
        device.pressKeyCode(KeyEvent.KEYCODE_BACK)
        nav.await(By.pkg(app.packageName).text(app.getString(R.string.settings)))
    }

    private fun capture(state: String, preset: String) {
        device.waitForIdle()
        ScreenshotCapture.capture("$state-$preset.png")
    }

    private fun overrideValue(command: String, prefix: String) =
        device.executeShellCommand(command).substringAfter(prefix, "reset").trim()

    private fun revealAction(text: String, checkable: Boolean = false): UiObject2 {
        nav.reveal(scroll, label(text))
        val row = By.pkg(app.packageName).clickable(true).enabled(true).checkable(checkable)
        val merged = By.copy(row).textContains(text)
        val selector = if (device.hasObject(merged)) merged else row.hasDescendant(label(text))
        return nav.reveal(scroll, selector, requireFullAction = true)
    }

    private fun awaitRow(text: String, state: BySelector) =
        nav.await(state.pkg(app.packageName)) { it.hasLabel(text) }

    private fun UiObject2.hasLabel(text: String): Boolean =
        this.text.orEmpty().contains(text) || hasObject(label(text))

    private fun label(text: String) = By.pkg(app.packageName).textContains(text)

    private class ScreenshotTools : BuiltInToolsService {
        private val imageEnabled = AtomicBoolean(false)

        override suspend fun catalog() = emptyList<DataToolFamily>()

        override suspend fun disabledTools() =
            if (imageEnabled.get()) emptySet() else setOf(imageGenerationTool)

        override suspend fun setEnabled(id: String, enabled: Boolean): Boolean {
            check(id == imageGenerationTool)
            imageEnabled.set(enabled)
            return enabled
        }

        override suspend fun imageModel() = "gpt-image-2"

        override suspend fun selectImageModel(id: String) = id
    }
}
