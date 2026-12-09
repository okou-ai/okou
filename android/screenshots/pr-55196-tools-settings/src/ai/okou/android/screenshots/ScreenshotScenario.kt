package ai.okou.android.screenshots

import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.EmailSubscription
import ai.okou.android.api.generated.EmailSubscriptionDeliveryStatus
import ai.okou.android.api.generated.UsagePackCredits
import ai.okou.android.api.generated.UserModels
import ai.okou.android.api.generated.UserModelsModelsItem
import ai.okou.android.api.generated.UserModelsModelsItemProvider
import ai.okou.android.api.generated.UserModelsPreference
import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.awaitChatList
import ai.okou.android.openChatListSettings
import ai.okou.android.settings.BuiltInToolsService
import ai.okou.android.settings.DataToolFamily
import ai.okou.android.testAuthenticationState
import android.app.UiModeManager
import android.content.res.Configuration
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)
    private val navigation = ScreenshotNavigation(instrumentation)
    private val scroll
        get() = By.pkg(app.packageName).scrollable(true)

    private fun label(resource: Int) = By.pkg(app.packageName).text(app.getString(resource))

    @Test
    fun captureSettingsWithBuiltInTools() {
        val mode = checkNotNull(app.getSystemService(UiModeManager::class.java))
        val night = mode.nightMode
        val originalSize = wmOverride("size")
        val originalDensity = wmOverride("density")
        val font = device.executeShellCommand("settings get system font_scale").trim()
        val auth = app.authentication as TestAuthentication
        val session = auth.state.value
        val preferences = app.snapshotApiPreferences()
        val service = app.chatService
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val fixture = ChatListApiFixture()
        val failures = mutableListOf<Throwable>()
        try {
            instrumentation.uiAutomation.adoptShellPermissionIdentity(
                "android.permission.MODIFY_DAY_NIGHT_MODE",
            )
            app.chatService =
                object : WorkspaceSession by fixture.service {
                    override val builtInTools =
                        object : BuiltInToolsService {
                            override suspend fun catalog() = emptyList<DataToolFamily>()

                            override suspend fun disabledTools() = emptySet<String>()

                            override suspend fun imageModel(): String? = null

                            override suspend fun setEnabled(id: String, enabled: Boolean): Boolean =
                                error("This scenario only reads tools")

                            override suspend fun selectImageModel(id: String): String? =
                                error("This scenario only reads tools")
                        }

                    override suspend fun usagePackCredits() = UsagePackCredits(2850, 2850, 0)

                    override suspend fun emailSubscription() =
                        EmailSubscription(
                            true,
                            "member@example.test",
                            EmailSubscriptionDeliveryStatus.AVAILABLE,
                        )

                    override suspend fun userModels() =
                        UserModels(
                            UserModelsPreference(null, null, emptyMap()),
                            listOf(
                                UserModelsModelsItem(
                                    "auto",
                                    "Auto",
                                    UserModelsModelsItemProvider.BUILT_IN,
                                ),
                            ),
                        )
                }
            auth.state.value = testAuthenticationState(user = "screenshot-settings-55196")
            device.executeShellCommand("settings put system font_scale 1.0")
            mode.nightMode = UiModeManager.MODE_NIGHT_YES
            capture("settings-dark.png", Configuration.UI_MODE_NIGHT_YES)

            device.executeShellCommand("wm size 320x800")
            device.executeShellCommand("wm density 160")
            device.executeShellCommand("settings put system font_scale 2.0")
            capture("settings-320dp-200-dark.png", Configuration.UI_MODE_NIGHT_YES, narrow = true)
            mode.nightMode = UiModeManager.MODE_NIGHT_NO
            capture("settings-320dp-200-light.png", Configuration.UI_MODE_NIGHT_NO, narrow = true)

            device.executeShellCommand("wm size $originalSize")
            device.executeShellCommand("wm density $originalDensity")
            device.executeShellCommand("settings put system font_scale 1.0")
            capture("settings-light.png", Configuration.UI_MODE_NIGHT_NO, verifyBack = true)
        } catch (failure: Throwable) {
            failures += failure
        } finally {
            for (restore in
                listOf<() -> Unit>(
                    { fixture.close() },
                    { app.chatService = service },
                    { auth.state.value = session },
                    { app.restoreApiPreferences(preferences) },
                    { cache.restore() },
                    { device.executeShellCommand("wm size $originalSize") },
                    { device.executeShellCommand("wm density $originalDensity") },
                    {
                        if (font.toFloatOrNull() == null) {
                            device.executeShellCommand("settings delete system font_scale")
                        } else {
                            device.executeShellCommand("settings put system font_scale $font")
                        }
                    },
                    { mode.nightMode = night },
                    { instrumentation.uiAutomation.dropShellPermissionIdentity() },
                )) {
                runCatching(restore).onFailure { failures += it }
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun wmOverride(kind: String): String =
        device
            .executeShellCommand("wm $kind")
            .lineSequence()
            .firstOrNull { it.startsWith("Override ") }
            ?.substringAfter(": ") ?: "reset"

    private fun capture(
        image: String,
        night: Int,
        narrow: Boolean = false,
        verifyBack: Boolean = false,
    ) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            try {
                device.awaitChatList(app)
                val expectedScale = if (narrow) 2f else 1f
                check(
                    device.wait(
                        object : Condition<UiDevice, Boolean> {
                            override fun apply(device: UiDevice): Boolean {
                                var ready = false
                                scenario.onActivity { activity ->
                                    val configuration = activity.resources.configuration
                                    val state =
                                        ViewModelProvider(activity)[SessionModel::class.java]
                                            .uiState
                                            .value
                                    ready =
                                        state.ready?.settings?.builtInTools != null &&
                                            configuration.uiMode and
                                                Configuration.UI_MODE_NIGHT_MASK == night &&
                                            configuration.fontScale == expectedScale &&
                                            (!narrow || configuration.screenWidthDp == 320)
                                }
                                return ready
                            }
                        },
                        10_000,
                    ) == true,
                ) {
                    "Settings fixture or display configuration did not become ready for $image"
                }
                device.openChatListSettings(app)
                navigation.await(label(R.string.settings))
                val tools = label(R.string.settings_built_in_tools)
                val row = By.pkg(app.packageName).clickable(true).hasDescendant(By.copy(tools))
                navigation.reveal(scroll, row, requireFullAction = true)
                navigation.await(label(R.string.settings_tools))
                check(!device.hasObject(By.pkg(app.packageName).text("Cloud Browser")))
                ScreenshotCapture.capture(image)

                if (verifyBack) {
                    val focusedTools = By.copy(row).focused(true)
                    check(device.pressKeyCode(KeyEvent.KEYCODE_TAB))
                    val source = navigation.reveal(scroll, row, requireFullAction = true)
                    check(
                        source.isFocused ||
                            source.accessibilityNodeInfo.performAction(
                                AccessibilityNodeInfo.ACTION_FOCUS,
                            ),
                    ) {
                        "Built-in tools did not accept native input focus"
                    }
                    val before = navigation.await(focusedTools).visibleBounds
                    check(device.pressDPadCenter())
                    navigation.await(
                        By.pkg(app.packageName)
                            .text(app.getString(R.string.settings_tool_scope, "Workspace A")),
                    )
                    navigation.reveal(scroll, label(R.string.settings_tool_image_model))
                    check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                    navigation.await(label(R.string.settings))
                    check(before == navigation.await(focusedTools).visibleBounds) {
                        "Back did not restore Settings scroll"
                    }
                }
            } catch (failure: Throwable) {
                runCatching { takeScreenshot().writeToTestStorage("$image-failure") }
                    .onFailure(failure::addSuppressed)
                runCatching {
                        TestStorage().openOutputFile("$image-hierarchy.xml").use {
                            device.dumpWindowHierarchy(it)
                        }
                    }
                    .onFailure(failure::addSuppressed)
                throw failure
            }
        }
    }
}
