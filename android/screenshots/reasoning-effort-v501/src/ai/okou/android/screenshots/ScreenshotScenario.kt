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
import ai.okou.android.chatEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.openChatListSettings
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.view.accessibility.AccessibilityNodeInfo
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
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)
    private val target = "Claude Sonnet 5"
    private val modelLabel = "GPT 6.2 Sol"
    private val modelId = "gpt-6.2-sol"

    @Test
    fun settingsKeepsKeyboardFocusWhenTheModelPickerBecomesCentered() {
        withModelFixture { models ->
            device.openChatListSettings(app)
            clickEnabled(text(app.getString(R.string.settings_default_model)))
            verifyResize(
                "settings",
                app.getString(R.string.settings_default_model),
                selected = modelLabel,
            )
            check(models.writes.isEmpty()) { "Moving focus changed the saved default model" }
            adjustReasoningEffort(models)
        }
    }

    @Test
    fun chatKeepsKeyboardFocusWhenTheModelPickerBecomesCentered() {
        withModelFixture {
            await(text("Personal chat")).click()
            await(By.pkg(app.packageName).desc(app.getString(R.string.chat_options_title))).click()
            clickEnabled(text(app.getString(R.string.chat_options_model)))
            verifyResize(
                "chat",
                app.getString(R.string.chat_options_model),
                selected = app.getString(R.string.settings_auto_model),
            )
        }
    }

    @Test
    fun newChatShowsTheInheritedReasoningEffort() {
        withModelFixture { models ->
            clickEnabled(text(app.getString(R.string.composer_new)))
            await(By.pkg(app.packageName).desc(app.getString(R.string.chat_options_title))).click()
            clickEnabled(text(app.getString(R.string.chat_options_model)))
            assertChoice(modelLabel, checked = true)
            await(By.pkg(app.packageName).desc(app.getString(R.string.settings_model_effort)))
            ScreenshotCapture.capture("new-chat-model-phone.png")
            check(models.writes.isEmpty()) { "Opening the draft picker changed the default model" }
        }
    }

    @Test
    fun existingChatShowsItsSavedModelReasoningEffort() {
        withModelFixture(configureChat = { api ->
            val initialEvents = api.events
            val created = Json.parseToJsonElement(chatEventWire()).jsonObject
            val named = JsonObject(created + ("selectedModel" to JsonPrimitive(modelId)))
            api.events = { request ->
                if (request.requestUrl?.queryParameter("sinceSeqId") == null)
                    jsonResponse("""{"events":[$named],"hasMore":false}""")
                else initialEvents(request)
            }
        }) { models ->
            await(text("Personal chat")).click()
            await(By.pkg(app.packageName).desc(app.getString(R.string.chat_options_title))).click()
            clickEnabled(text(app.getString(R.string.chat_options_model)))
            assertChoice(modelLabel, checked = true)
            await(By.pkg(app.packageName).desc(app.getString(R.string.settings_model_effort)))
            ScreenshotCapture.capture("existing-chat-effort-phone.png")
            check(models.writes.isEmpty()) { "Opening the conversation picker changed the default model" }
        }
    }

    private fun verifyResize(prefix: String, title: String, selected: String) {
        try {
            assertChoice(selected, checked = true)
            assertChoice(target, checked = false)
            instrumentation.setInTouchMode(false)
            requestModelFocus(target)
            assertChoice(target, checked = false)
            assertChoice(selected, checked = true)
            ScreenshotCapture.capture("$prefix-model-phone.png")

            device.executeShellCommand("wm size 2400x1600")
            waitFor("the centered model picker") {
                val width = device.displayWidth
                width >= 2300 &&
                    device.findObjects(text(title)).any { it.visibleBounds.left > width / 5 }
            }
            device.awaitKeyboardFocus(text(target))
            assertChoice(target, checked = false)
            assertChoice(selected, checked = true)
            ScreenshotCapture.capture("$prefix-model-wide.png")
        } catch (failure: Throwable) {
            try {
                ScreenshotCapture.capture("$prefix-model-failure.png")
            } catch (diagnostic: Throwable) {
                failure.addSuppressed(diagnostic)
            }
            throw failure
        }
    }

    private fun withModelFixture(
        configureChat: (ChatListApiFixture) -> Unit = {},
        test: (DefaultModelApiFixture) -> Unit,
    ) {
        val auth = app.authentication as TestAuthentication
        val previousSession = auth.state.value
        val previousChat = app.chatService
        val previousRecovery = app.recoveryService
        val previousPreferences = app.initialPreferences
        val storedPreferences = app.snapshotApiPreferences()
        val previousSize =
            Regex("Override size: (\\d+x\\d+)").find(device.executeShellCommand("wm size"))
                ?.groupValues?.get(1) ?: "reset"
        ChatListApiFixture().use { api ->
            val model = DefaultModelApiFixture(api, gptModel = modelId, gptLabel = modelLabel)
            val highEffort = JsonObject(mapOf("effort" to JsonPrimitive("high")))
            val savedEfforts = model.preference.getValue("modelSettings").jsonObject
            model.preference = JsonObject(
                model.preference + mapOf(
                    "serviceTier" to JsonPrimitive("priority"),
                    "modelSettings" to JsonObject(savedEfforts + (modelId to highEffort)),
                ),
            )
            configureChat(api)
            try {
                app.chatService = api.service
                app.recoveryService = api.service
                app.initialPreferences = testPreferences().copy(theme = UserPreferencesTheme.LIGHT)
                auth.state.value = testAuthenticationState(user = "model-focus-${UUID.randomUUID()}")
                ActivityScenario.launch(MainActivity::class.java).use {
                    device.awaitChatList(app)
                    test(model)
                }
            } finally {
                auth.state.value = previousSession
                app.chatService = previousChat
                app.recoveryService = previousRecovery
                app.initialPreferences = previousPreferences
                try {
                    app.restoreApiPreferences(storedPreferences)
                } finally {
                    try {
                        instrumentation.resetInTouchMode()
                    } finally {
                        device.executeShellCommand("wm size $previousSize")
                    }
                }
            }
        }
    }

    private fun adjustReasoningEffort(models: DefaultModelApiFixture) {
        val slider = await(By.pkg(app.packageName).desc(app.getString(R.string.settings_model_effort)))
        val bounds = slider.visibleBounds
        check(device.click(bounds.left + bounds.width() / 8, bounds.centerY()))
        waitFor("the newly saved Medium effort") {
            models.preference.getValue("modelSettings").jsonObject[modelId]?.jsonObject
                ?.get("effort")?.jsonPrimitive?.content == "medium"
        }
        check(models.writes.size == 1) { "One tap must submit exactly one model preference" }
        check(models.writes.single()["serviceTier"] == JsonPrimitive("priority"))
    }

    private fun requestModelFocus(label: String) {
        fun findRow(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.text?.toString() == label) {
                return generateSequence(node) { it.parent }.firstOrNull {
                    it.isFocusable && it.isCheckable && it.isEnabled
                }
            }
            return (0 until node.childCount).firstNotNullOfOrNull { index ->
                node.getChild(index)?.let(::findRow)
            }
        }

        var candidate: AccessibilityNodeInfo? = null
        waitFor("the keyboard focus target for $label") {
            candidate = instrumentation.uiAutomation.rootInActiveWindow?.let(::findRow)
            candidate != null
        }
        val row = checkNotNull(candidate)
        check(row.isFocused || row.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) {
            "Could not request keyboard focus for $label"
        }
        device.awaitKeyboardFocus(text(label))
    }

    private fun assertChoice(label: String, checked: Boolean) {
        waitFor("$label checked=$checked") {
            device.findObjects(text(label)).any { node ->
                generateSequence(node) { it.parent }.any { it.isCheckable && it.isChecked == checked }
            }
        }
    }

    private fun clickEnabled(selector: BySelector) {
        var target: UiObject2? = null
        waitFor("an enabled row matching $selector") {
            target = device.findObjects(selector).firstNotNullOfOrNull { node ->
                generateSequence(node) { it.parent }.firstOrNull { it.isEnabled && it.isClickable }
            }
            target != null
        }
        checkNotNull(target).click()
    }

    private fun text(label: String) = By.pkg(app.packageName).text(label)

    private fun await(selector: BySelector): UiObject2 =
        checkNotNull(device.wait(Until.findObject(selector), 10_000)) { "Expected $selector" }

    private fun waitFor(reason: String, predicate: () -> Boolean) {
        val condition = object : Condition<UiDevice, Boolean> {
            override fun apply(value: UiDevice) =
                try {
                    predicate()
                } catch (_: StaleObjectException) {
                    // The entering or resizing panel can replace its accessibility nodes.
                    false
                }
        }
        check(device.wait(condition, 10_000) == true) { "Expected $reason" }
    }
}
