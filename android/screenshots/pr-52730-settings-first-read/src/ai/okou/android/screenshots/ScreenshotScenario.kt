package ai.okou.android.screenshots

import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.MembershipAccess
import ai.okou.android.awaitKeyboardFocus
import ai.okou.android.openChatListSettings
import ai.okou.android.testAuthenticationState
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)

    @Test
    fun settingsSubpagesShowFirstReadFailuresAfterWorkspacePreparationStops() {
        val auth = app.authentication as TestAuthentication
        val previousState = auth.state.value
        val previousRefresh = auth.refreshAction
        val login = "settings-failure-${UUID.randomUUID()}"
        try {
            auth.refreshAction = { throw ApiFailure.Http(400, "BAD_REQUEST", null, null) }
            auth.state.value =
                testAuthenticationState(user = login, session = login)
                    .copy(membershipAccess = listOf(MembershipAccess("org-a", "org:member", null)))
            ActivityScenario.launch(MainActivity::class.java).use {
                val workspaceError = app.getString(R.string.auth_unavailable)
                val readError = app.getString(R.string.chat_list_first_load_failed)
                await(workspaceError)
                device.openChatListSettings(app)
                await(app.getString(R.string.settings))
                instrumentation.setInTouchMode(false)

                val cases =
                    listOf(
                        R.string.settings_credit_balance to "credit-balance.png",
                        R.string.settings_model_accounts to "model-accounts.png",
                        R.string.settings_built_in_tools to "built-in-tools.png",
                        R.string.settings_proactive_services to "proactive-services.png",
                    )
                for ((destination, screenshot) in cases) {
                    val title = app.getString(destination)
                    if (destination == R.string.settings_proactive_services) {
                        // Advance from the restored Built-in tools row and let native focus scroll.
                        for (row in listOf(R.string.instructions_title, destination)) {
                            check(device.pressKeyCode(KeyEvent.KEYCODE_DPAD_DOWN))
                            device.awaitKeyboardFocus(label(app.getString(row)))
                        }
                    } else {
                        focus(title)
                    }
                    val origin = await(title).visibleBounds
                    check(device.pressKeyCode(KeyEvent.KEYCODE_ENTER))
                    await(title)
                    await(readError)
                    check(device.findObjects(label(readError)).size == 1)
                    check(!device.hasObject(label(workspaceError)))
                    check(!device.hasObject(label(app.getString(R.string.retry))))
                    ScreenshotCapture.capture(screenshot)

                    focus(app.getString(R.string.back), description = true)
                    check(device.pressKeyCode(KeyEvent.KEYCODE_ENTER))
                    await(app.getString(R.string.settings))
                    device.awaitKeyboardFocus(label(title))
                    check(await(title).visibleBounds == origin)
                    check(!device.hasObject(label(readError)))
                }
                ScreenshotCapture.capture("settings-return.png")
            }
        } finally {
            auth.refreshAction = previousRefresh
            auth.state.value = previousState
            instrumentation.resetInTouchMode()
        }
    }

    private fun label(text: String) = By.pkg(app.packageName).text(text)

    private fun await(text: String) =
        checkNotNull(device.wait(Until.findObject(label(text)), 10_000)) { "Missing $text" }

    private fun focus(text: String, description: Boolean = false) {
        fun find(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            val name = if (description) node.contentDescription else node.text
            if (name?.toString() == text) {
                return generateSequence(node) { it.parent }.firstOrNull { it.isFocusable }
            }
            return (0 until node.childCount).firstNotNullOfOrNull { index ->
                node.getChild(index)?.let(::find)
            }
        }
        val node = checkNotNull(instrumentation.uiAutomation.rootInActiveWindow?.let(::find)) {
            "Missing focus target for $text"
        }
        check(node.isFocused || node.performAction(AccessibilityNodeInfo.ACTION_FOCUS))
        val target = if (description) By.pkg(app.packageName).desc(text) else label(text)
        device.awaitKeyboardFocus(target)
        device.waitForIdle()
    }
}
