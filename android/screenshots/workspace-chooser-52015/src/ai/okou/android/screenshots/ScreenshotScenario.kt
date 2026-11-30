package ai.okou.android.screenshots

import ai.okou.android.ChatListApiFixture
import ai.okou.android.DefaultModelApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.auth.WorkspaceMembership
import ai.okou.android.awaitChatList
import ai.okou.android.openChatListSettings
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)

    @Test
    fun capturesPhoneWorkspaceSwitch() {
        captureSwitch(wide = false)
    }

    @Test
    fun capturesWideWorkspaceFailureWithLargeText() {
        val size =
            device.executeShellCommand("wm size")
                .lineSequence().firstOrNull { it.startsWith("Override size:") }
                ?.substringAfter(':')?.trim() ?: "reset"
        val fontScale = device.executeShellCommand("settings get system font_scale").trim()
        try {
            device.executeShellCommand("wm size 2400x1600")
            device.executeShellCommand("settings put system font_scale 1.4")
            captureSwitch(wide = true)
        } finally {
            try {
                val restoreScale =
                    if (fontScale.toFloatOrNull() == null) "settings delete system font_scale"
                    else "settings put system font_scale $fontScale"
                device.executeShellCommand(restoreScale)
            } finally {
                device.executeShellCommand("wm size $size")
            }
        }
    }

    private fun captureSwitch(wide: Boolean) {
        val auth = app.authentication as TestAuthentication
        val priorSession = auth.state.value
        val priorMemberships = auth.available
        val select = auth.selectAction
        val priorChat = app.chatService
        val priorRecovery = app.recoveryService
        val priorPreferences = app.initialPreferences
        val priorStoredPreferences = app.snapshotApiPreferences()
        val reject = CompletableDeferred<Unit>()
        val current = "My Space"
        val target = "Customer Support and International Operations"
        val finalChoice = "Workspace 23"
        ChatListApiFixture().use { api ->
            DefaultModelApiFixture(api)
            try {
                auth.available =
                    (0..7).map { WorkspaceMembership("before-$it", "Workspace $it", "org:member") } +
                        listOf(
                            WorkspaceMembership("org-a", current, "org:member"),
                            WorkspaceMembership("org-b", target, "org:member"),
                        ) +
                        (8..23).map {
                            WorkspaceMembership("after-$it", "Workspace $it", "org:member")
                        }
                auth.selectAction = { _, _ ->
                    reject.await()
                    error("Fixture rejected workspace activation")
                }
                app.chatService = api.service
                app.recoveryService = api.service
                val theme = if (wide) UserPreferencesTheme.DARK else UserPreferencesTheme.LIGHT
                app.initialPreferences = testPreferences().copy(theme = theme)
                auth.state.value = testAuthenticationState(user = "switch-capture-${UUID.randomUUID()}")
                ActivityScenario.launch(MainActivity::class.java).use {
                    device.awaitChatList(app)
                    val heading = app.getString(R.string.auth_switch_workspace)
                    await(By.pkg(app.packageName).desc("$heading, $current").enabled(true))
                    device.openChatListSettings(app)
                    clickRow(text(current))
                    val title = await(text(heading))
                    check((title.visibleBounds.left > device.displayWidth / 5) == wide) {
                        "Expected the ${if (wide) "centered" else "bottom-sheet"} workspace panel"
                    }
                    val targetRow = await(text(target))
                    if (!wide) ScreenshotCapture.capture("phone-chooser.png")
                    clickRow(targetRow)
                    await(By.pkg(app.packageName).descContains(app.getString(R.string.auth_switch_workspace_pending)))
                    check(auth.state.value.session?.workspaceId == "org-a")
                    if (!wide) ScreenshotCapture.capture("phone-switching.png")

                    reject.complete(Unit)
                    val failure = await(text(app.getString(R.string.auth_switch_workspace_failed)))
                    check(!failure.visibleBounds.isEmpty && !device.hasObject(text(finalChoice))) {
                        "The failure must be visible while later workspace options are offscreen"
                    }
                    check(auth.state.value.session?.workspaceId == "org-a")
                    ScreenshotCapture.capture(if (wide) "wide-switch-failed.png" else "phone-switch-failed.png")

                    auth.selectAction = select
                    clickRow(text(target))
                    await(By.pkg(app.packageName).desc("$heading, $target").enabled(true))
                    device.awaitChatList(app)
                    check(auth.state.value.session?.workspaceId == "org-b")
                }
            } finally {
                reject.complete(Unit)
                auth.selectAction = select
                auth.available = priorMemberships
                auth.state.value = priorSession
                app.chatService = priorChat
                app.recoveryService = priorRecovery
                app.initialPreferences = priorPreferences
                app.restoreApiPreferences(priorStoredPreferences)
            }
        }
    }

    private fun text(label: String) = By.pkg(app.packageName).text(label)

    private fun await(selector: BySelector): UiObject2 =
        checkNotNull(device.wait(Until.findObject(selector), 10_000)) { "Expected $selector" }

    private fun clickRow(selector: BySelector) = clickRow(await(selector))

    private fun clickRow(node: UiObject2) {
        generateSequence(node) { it.parent }.first { it.isClickable }.click()
    }
}
