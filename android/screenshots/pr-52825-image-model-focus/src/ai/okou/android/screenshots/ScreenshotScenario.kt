package ai.okou.android.screenshots

import ai.okou.android.ChatListApiFixture
import ai.okou.android.DefaultModelApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.awaitChatList
import ai.okou.android.awaitKeyboardFocus
import ai.okou.android.openChatListSettings
import ai.okou.android.settings.BuiltInToolsService
import ai.okou.android.settings.DataToolFamily
import ai.okou.android.settings.imageGenerationTool
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.graphics.Rect
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)

    @Test
    fun imagePickerReturnsFocusWhenARefreshDisablesTheTool() {
        val auth = app.authentication as TestAuthentication
        val previousState = auth.state.value
        val previousChat = app.chatService
        val previousRecovery = app.recoveryService
        val previousPreferences = app.initialPreferences
        val previousTools = app.builtInToolsService
        val storedPreferences = app.snapshotApiPreferences()
        val tools = ToolFixture()
        ChatListApiFixture().use { api ->
            DefaultModelApiFixture(api)
            try {
                app.chatService = api.service
                app.recoveryService = api.service
                app.builtInToolsService = tools
                app.initialPreferences = testPreferences().copy(theme = UserPreferencesTheme.LIGHT)
                auth.state.value = testAuthenticationState(user = "image-focus-${UUID.randomUUID()}")
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    device.awaitChatList(app)
                    device.openChatListSettings(app)
                    await(label(app.getString(R.string.settings_built_in_tools))).click()

                    val title = app.getString(R.string.settings_tool_image_model)
                    val generation = app.getString(R.string.settings_tool_image_generation)
                    val picker = label(title)
                    val generationSwitch = label(generation)
                    val saved = label("GPT Image 2.5 Flare")
                    instrumentation.setInTouchMode(false)
                    val bounds = awaitRowBounds(picker, enabled = true)
                    focus(title)
                    check(device.pressKeyCode(KeyEvent.KEYCODE_ENTER))
                    device.awaitKeyboardFocus(saved)
                    ScreenshotCapture.capture("model-picker.png")

                    scenario.moveToState(Lifecycle.State.STARTED)
                    tools.imageEnabled = false
                    scenario.moveToState(Lifecycle.State.RESUMED)
                    device.awaitKeyboardFocus(generationSwitch)
                    check(awaitRowBounds(picker, enabled = false) == bounds)
                    awaitSwitch(generationSwitch, checked = false)
                    await(saved)
                    check(tools.writes.get() == 0)
                    ScreenshotCapture.capture("image-generation-disabled.png")

                    check(device.pressKeyCode(KeyEvent.KEYCODE_ENTER))
                    awaitSwitch(generationSwitch, checked = true)
                    check(awaitRowBounds(picker, enabled = true) == bounds)
                    check(tools.writes.get() == 1)
                    ScreenshotCapture.capture("image-generation-reenabled.png")
                    focus(title)
                    check(device.pressKeyCode(KeyEvent.KEYCODE_ENTER))
                    device.awaitKeyboardFocus(saved)
                }
            } finally {
                auth.state.value = previousState
                app.chatService = previousChat
                app.recoveryService = previousRecovery
                app.builtInToolsService = previousTools
                app.initialPreferences = previousPreferences
                app.restoreApiPreferences(storedPreferences)
                instrumentation.resetInTouchMode()
            }
        }
    }

    private fun label(text: String) = By.pkg(app.packageName).textContains(text)

    private fun await(selector: BySelector) =
        checkNotNull(device.wait(Until.findObject(selector), 10_000)) { "Missing $selector" }

    private fun awaitRowBounds(label: BySelector, enabled: Boolean): Rect =
        awaitControl(label, "setting row enabled=$enabled") { node ->
            val isButton = node.isClickable || node.className == "android.widget.Button"
            if (isButton && node.isEnabled == enabled) node.visibleBounds.takeUnless { it.isEmpty }
            else null
        }

    private fun awaitSwitch(label: BySelector, checked: Boolean) {
        awaitControl(label, "switch checked=$checked") { node ->
            true.takeIf { node.isCheckable && node.isChecked == checked }
        }
    }

    private fun <T : Any> awaitControl(
        label: BySelector,
        description: String,
        read: (UiObject2) -> T?,
    ): T {
        val condition =
            object : Condition<UiDevice, T?> {
                override fun apply(device: UiDevice): T? =
                    try {
                        // Compose puts the label on a child of the actual Android control.
                        device.findObjects(By.copy(label)).asSequence()
                            .flatMap { labelNode -> generateSequence(labelNode) { it.parent } }
                            .firstNotNullOfOrNull(read)
                    } catch (_: StaleObjectException) {
                        null
                    }
            }
        return device.wait(condition, 10_000) ?: run {
            runCatching {
                TestStorage().openOutputFile("failure-hierarchy.xml").use {
                    device.dumpWindowHierarchy(it)
                }
            }
            error("Missing $description for $label")
        }
    }

    private fun focus(text: String) {
        fun find(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.text?.toString()?.contains(text) == true && node.isEnabled) {
                return generateSequence(node) { it.parent }.firstOrNull { it.isFocusable }
            }
            return (0 until node.childCount).firstNotNullOfOrNull { index ->
                node.getChild(index)?.let(::find)
            }
        }
        val node = checkNotNull(instrumentation.uiAutomation.rootInActiveWindow?.let(::find))
        check(node.isFocused || node.performAction(AccessibilityNodeInfo.ACTION_FOCUS))
        device.awaitKeyboardFocus(label(text))
    }

    private class ToolFixture : BuiltInToolsService {
        @Volatile var imageEnabled = true
        val writes = AtomicInteger()

        override suspend fun catalog() =
            listOf(DataToolFamily("web-extraction", mapOf("en-US" to "Web extraction")))

        override suspend fun disabledTools() =
            if (imageEnabled) emptySet() else setOf(imageGenerationTool)

        override suspend fun imageModel() = "gpt-image-2.5-flare"

        override suspend fun setEnabled(id: String, enabled: Boolean): Boolean {
            check(id == imageGenerationTool && enabled)
            writes.incrementAndGet()
            imageEnabled = enabled
            return enabled
        }

        override suspend fun selectImageModel(id: String): String? =
            error("Opening the picker must not select a model")
    }
}
