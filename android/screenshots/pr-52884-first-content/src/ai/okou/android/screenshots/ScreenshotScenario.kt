package ai.okou.android.screenshots

import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.InstructionsApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.instructions.PersonalInstructionsDraftStore
import ai.okou.android.openChatListSettings
import ai.okou.android.testAuthenticationState
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun instructionsShowTheirFirstContentAcrossWorkspacePreparation() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val authentication = app.authentication as TestAuthentication
        val originalState = authentication.state.value
        val originalRefresh = authentication.refreshAction
        val originalService = app.instructionsService
        val originalStore = app.instructionsStore
        val originalPreferences = app.snapshotApiPreferences()
        val cachedChats =
            ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val folder =
            Files.createTempDirectory(app.cacheDir.toPath(), "instructions-capture-").toFile()
        val drafts = PersonalInstructionsDraftStore(app, folder)
        val fixture = InstructionsApiFixture()
        val access = CompletableDeferred<Unit>()
        val entered = CountDownLatch(1)
        val response = CountDownLatch(1)
        var activity: ActivityScenario<MainActivity>? = null
        try {
            authentication.refreshAction = { access.await() }
            authentication.state.value = testAuthenticationState()
            app.instructionsService = fixture.service
            app.instructionsStore = drafts
            fixture.beforeRead = {
                entered.countDown()
                check(response.await(15, TimeUnit.SECONDS))
            }

            activity = ActivityScenario.launch(MainActivity::class.java)
            val device = UiDevice.getInstance(instrumentation)
            device.openChatListSettings(app)
            val row = By.pkg(app.packageName).text(app.getString(R.string.instructions_title))
            val scrollable = By.pkg(app.packageName).scrollable(true)
            if (!device.hasObject(row)) {
                val settings = checkNotNull(device.wait(Until.findObject(scrollable), 10_000))
                settings.scrollUntil(
                    Direction.DOWN,
                    object : Condition<UiObject2, Boolean> {
                        override fun apply(unused: UiObject2) = device.hasObject(row)
                    },
                )
            }
            checkNotNull(device.wait(Until.findObject(row), 10_000)).click()

            val skeleton =
                By.pkg(app.packageName).desc(app.getString(R.string.instructions_loading))
            checkNotNull(device.wait(Until.findObject(skeleton), 10_000))
            check(entered.count == 1L)
            ScreenshotCapture.capture("01-workspace-preparing.png")

            access.complete(Unit)
            check(entered.await(10, TimeUnit.SECONDS))
            device.waitForIdle()
            check(device.hasObject(skeleton))
            ScreenshotCapture.capture("02-instructions-reading.png")

            response.countDown()
            val ready = By.pkg(app.packageName).text(fixture.saved.content)
            checkNotNull(device.wait(Until.findObject(ready), 10_000))
            check(!device.hasObject(skeleton))
            ScreenshotCapture.capture("03-instructions-ready.png")
        } finally {
            access.complete(Unit)
            response.countDown()
            activity?.close()
            runBlocking { drafts.close() }
            fixture.close()
            cachedChats.restore()
            app.restoreApiPreferences(originalPreferences)
            app.instructionsService = originalService
            app.instructionsStore = originalStore
            authentication.refreshAction = originalRefresh
            authentication.state.value = originalState
            check(folder.deleteRecursively())
        }
    }
}
