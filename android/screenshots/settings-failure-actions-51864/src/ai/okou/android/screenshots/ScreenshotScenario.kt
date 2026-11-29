package ai.okou.android.screenshots

import ai.okou.android.ChatListApiFixture
import ai.okou.android.DefaultModelApiFixture
import ai.okou.android.InstructionsApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.SettingsApiFixture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.auth.NativeAccount
import ai.okou.android.awaitChatList
import ai.okou.android.instructions.PersonalInstructionsDraftStore
import ai.okou.android.openChatListSettings
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)

    @Test
    fun localInstructionsSaveFailureUsesOriginalSave() {
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "settings-failure-").toFile()
        val obstruction = root.resolve("drafts").apply { writeText("Blocked test store") }
        val store = PersonalInstructionsDraftStore(app, obstruction)
        try {
            InstructionsApiFixture().use { instructions ->
                settings(user = instructions.identity.userId, prepare = {
                    app.instructionsService = instructions.service
                    app.instructionsStore = store
                }) {
                    reveal(text(R.string.instructions_title)).click()
                    val editor = By.pkg(app.packageName).clazz("android.widget.EditText")
                    val edit = "Keep this edit while local storage is unavailable."
                    await(editor).text = edit
                    val save = text(R.string.instructions_save).enabled(true)
                    await(save).click()
                    await(text(R.string.instructions_save_rejected))
                    await(save)
                    check(!device.hasObject(text(R.string.retry)))
                    check(instructions.saved.content != edit)
                    capture("01-instructions-local-save-failure.png")

                    await(editor).text = instructions.saved.content
                    await(text(R.string.instructions_draft_clear_failed))
                    val disabledSave = object : Condition<UiDevice, Boolean> {
                        override fun apply(view: UiDevice) =
                            view.findObjects(text(R.string.instructions_save)).any { label ->
                                val button = generateSequence(label) { it.parent }
                                    .firstOrNull { it.className == "android.widget.Button" }
                                button?.isEnabled == false
                            }
                    }
                    check(device.wait(disabledSave, 12_000)) { "Save must be disabled without edits" }
                    check(!device.hasObject(text(R.string.retry)))
                    capture("04-instructions-draft-clear-failure.png")

                    await(editor).text = edit
                    await(save)
                    check(obstruction.delete())
                    await(save).click()
                    check(device.wait(object : Condition<UiDevice, Boolean> {
                        override fun apply(device: UiDevice) = instructions.saved.content == edit
                    }, 10_000))
                }
            }
        } finally {
            runBlocking { store.close() }
            root.deleteRecursively()
        }
    }

    @Test
    fun workspacePreparationFailureLeavesSettingsNavigable() {
        val finish = CompletableDeferred<Unit>()
        settings(prepare = {
            app.beforePreferenceRead = {
                finish.await()
                throw ApiFailure.Http(400, "BAD_REQUEST", null, null)
            }
        }) {
            finish.complete(Unit)
            reveal(text(R.string.auth_unavailable))
            check(!device.hasObject(text(R.string.retry)))
            capture("02-workspace-preparation-failure.png")
            device.pressBack()
            device.awaitChatList(app)
        }
    }

    @Test
    fun ambiguousAccountSwitchKeepsThePreviouslyConfirmedAccount() {
        lateinit var accounts: SettingsApiFixture
        settings(prepare = { api ->
            accounts = SettingsApiFixture(api)
            accounts.activateBeforeError = true
            accounts.activationStatus = 500
        }) {
            reveal(text(R.string.settings_model_accounts)).click()
            val active = text(R.string.settings_account_current)
            val primary = By.pkg(app.packageName).clickable(true)
                .hasDescendant(By.text("personal@example.com"))
                .hasDescendant(active)
            await(primary)
            val alternate = By.pkg(app.packageName).clickable(true).enabled(true)
                .hasDescendant(By.text("work@example.com"))
            reveal(alternate).click()
            await(text(R.string.settings_account_switch_failed))
            await(primary)
            check(accounts.accountReads.get() == 1 && accounts.activations.size == 1)
            capture("03-account-switch-failure.png")
        }
    }

    private fun settings(
        user: String = "settings-failure-${UUID.randomUUID()}",
        prepare: (ChatListApiFixture) -> Unit,
        use: () -> Unit,
    ) {
        val auth = app.authentication as TestAuthentication
        val session = auth.state.value
        val account = auth.account.value
        val chat = app.chatService
        val recovery = app.recoveryService
        val instructions = app.instructionsService
        val store = app.instructionsStore
        val preferences = app.initialPreferences
        val stored = app.snapshotApiPreferences()
        val beforeRead = app.beforePreferenceRead
        ChatListApiFixture().use { api ->
            DefaultModelApiFixture(api)
            try {
                app.chatService = api.service
                app.recoveryService = api.service
                app.initialPreferences = testPreferences().copy(theme = UserPreferencesTheme.LIGHT)
                prepare(api)
                auth.account.value = NativeAccount(user, "account@example.com")
                auth.state.value = testAuthenticationState(user = user)
                ActivityScenario.launch(MainActivity::class.java).use {
                    try {
                        device.awaitChatList(app)
                        device.openChatListSettings(app)
                        use()
                    } catch (error: Throwable) {
                        runCatching { takeScreenshot().writeToTestStorage("settings-failure-diagnostic.png") }
                        throw error
                    }
                }
            } finally {
                auth.state.value = session
                auth.account.value = account
                app.chatService = chat
                app.recoveryService = recovery
                app.instructionsService = instructions
                app.instructionsStore = store
                app.initialPreferences = preferences
                app.restoreApiPreferences(stored)
                app.beforePreferenceRead = beforeRead
            }
        }
    }

    private fun text(resource: Int) = By.pkg(app.packageName).text(app.getString(resource))

    private fun await(selector: BySelector): UiObject2 =
        checkNotNull(device.wait(Until.findObject(selector), 12_000)) { "Expected $selector" }

    private fun reveal(target: BySelector): UiObject2 {
        if (!device.hasObject(target)) {
            val scroll = await(By.pkg(app.packageName).scrollable(true))
            val visible = object : Condition<UiObject2, Boolean> {
                override fun apply(view: UiObject2) = device.hasObject(target)
            }
            if (scroll.scrollUntil(Direction.DOWN, visible) != true)
                scroll.scrollUntil(Direction.UP, visible)
        }
        return await(target)
    }

    private fun capture(name: String) {
        device.waitForIdle()
        ScreenshotCapture.capture(name)
    }
}
