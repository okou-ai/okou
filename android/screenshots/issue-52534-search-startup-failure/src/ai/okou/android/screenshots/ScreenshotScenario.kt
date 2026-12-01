package ai.okou.android.screenshots

import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.auth.MembershipAccess
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun terminalWorkspaceVerificationStopsSearchLoading() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val auth = app.authentication as TestAuthentication
        val previousAuth = auth.state.value
        val previousRefresh = auth.refreshAction
        val previousChats = app.chatService
        val previousPreferences = app.initialPreferences
        val storedPreferences = app.snapshotApiPreferences()
        val previousSize = device.executeShellCommand("wm size").substringAfter("Override size: ", "").trim()
        val previousDensity = device.executeShellCommand("wm density").substringAfter("Override density: ", "").trim()
        val previousFont = device.executeShellCommand("settings get system font_scale").trim()
        val previousIme = device.executeShellCommand("settings get secure show_ime_with_hard_keyboard").trim()
        val accessRequested = CompletableDeferred<Unit>()
        val allowAccess = CompletableDeferred<Unit>()

        fun await(selector: BySelector) =
            checkNotNull(device.wait(Until.findObject(selector), 12_000)) { "Missing $selector" }
        fun text(value: String) = By.pkg(app.packageName).text(value)
        fun editor() = By.pkg(app.packageName).clazz("android.widget.EditText")
        fun desc(resource: Int) = By.pkg(app.packageName).desc(app.getString(resource))
        fun awaitIme(visible: Boolean) {
            check(device.wait(object : Condition<UiDevice, Boolean> {
                override fun apply(device: UiDevice) =
                    instrumentation.uiAutomation.windows.any {
                        it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
                    } == visible
            }, 8_000)) { "Unexpected keyboard visibility" }
        }
        fun restore(scope: String, key: String, value: String) {
            if (value.toFloatOrNull() == null) device.executeShellCommand("settings delete $scope $key")
            else device.executeShellCommand("settings put $scope $key $value")
        }

        try {
            device.executeShellCommand("wm size 412x892")
            device.executeShellCommand("wm density 160")
            device.executeShellCommand("settings put system font_scale 1.0")
            device.executeShellCommand("settings put secure show_ime_with_hard_keyboard 1")
            app.initialPreferences = testPreferences().copy(theme = UserPreferencesTheme.LIGHT)
            auth.refreshAction = {
                accessRequested.complete(Unit)
                allowAccess.await()
            }
            auth.state.value =
                testAuthenticationState(user = "native-cold-search-${UUID.randomUUID()}").copy(
                    membershipAccess = listOf(MembershipAccess("org-a", "org:member", emptyList())),
                )
            ChatListApiFixture().use { fixture ->
                app.chatService = fixture.service
                ActivityScenario.launch(MainActivity::class.java).use {
                    await(desc(R.string.chat_search_workspace).enabled(true)).click()
                    await(editor().focused(true))
                    awaitIme(true)
                    val all = app.getString(R.string.chat_search_all)
                    val chats = app.getString(R.string.chat_list_title)
                    fun selected(label: String) = By.pkg(app.packageName).selected(true).hasChild(By.text(label))
                    await(selected(all))
                    await(editor().focused(true)).text = "Personal"
                    await(text("Personal").clazz("android.widget.EditText"))
                    assertTrue(device.pressBack())
                    awaitIme(false)

                    await(desc(R.string.chat_search_loading))
                    assertTrue(accessRequested.isCompleted)
                    assertFalse(device.hasObject(text("Personal chat")))
                    allowAccess.completeExceptionally(ApiFailure.Http(400, "BAD_REQUEST", null, null))
                    await(text(app.getString(R.string.auth_unavailable)))
                    await(text(app.getString(R.string.chat_list_first_load_failed)))
                    assertFalse(device.hasObject(desc(R.string.chat_search_loading)))
                    assertFalse(device.hasObject(desc(R.string.chat_loading)))
                    await(selected(all))
                    assertEquals("Personal", await(editor()).text)
                    ScreenshotCapture.capture("startup-search-failure-all.png")

                    await(By.pkg(app.packageName).clickable(true).hasChild(By.text(chats))).click()
                    await(selected(chats))
                    await(text(app.getString(R.string.chat_search_chats_failed)))
                    assertFalse(device.hasObject(desc(R.string.chat_loading)))
                    assertEquals("Personal", await(editor()).text)
                    ScreenshotCapture.capture("startup-search-failure-chats.png")
                }
            }
        } finally {
            allowAccess.complete(Unit)
            auth.refreshAction = previousRefresh
            app.chatService = previousChats
            auth.state.value = previousAuth
            app.restoreApiPreferences(storedPreferences)
            app.initialPreferences = previousPreferences
            device.executeShellCommand("wm size ${previousSize.ifEmpty { "reset" }}")
            device.executeShellCommand("wm density ${previousDensity.ifEmpty { "reset" }}")
            restore("system", "font_scale", previousFont)
            restore("secure", "show_ime_with_hard_keyboard", previousIme)
        }
    }
}
