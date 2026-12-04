package ai.okou.android.screenshots

import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ForYouApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.auth.SessionModel
import ai.okou.android.awaitChatList
import ai.okou.android.testAuthenticationState
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test fun phone() = capture("phone.png", "440x892")
    @Test fun wideFloating() = capture("wide-floating.png", "900x470", expand = false)
    @Test fun wideInline() = capture("wide-inline.png", "900x360", expand = false)
    @Test fun twoPane() = capture("two-pane.png", "1000x620")

    private fun capture(file: String, size: String, expand: Boolean = true) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val auth = app.authentication as TestAuthentication
        val identity = auth.state.value
        val previousChats = app.chatService
        val previousFeed = app.forYouService
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val chats = ChatListApiFixture()
        val feed = ForYouApiFixture()
        val oldFont = device.executeShellCommand("settings get system font_scale").trim()
        val oldNight = device.executeShellCommand("cmd uimode night").substringAfter(':').trim()
        fun wmOverride(which: String) = device.executeShellCommand("wm $which").lineSequence()
            .firstOrNull { it.startsWith("Override ") }?.substringAfter(": ")?.trim() ?: "reset"
        val oldSize = wmOverride("size")
        val oldDensity = wmOverride("density")
        val errors = mutableListOf<Throwable>()
        var activity: ActivityScenario<MainActivity>? = null
        var job: Job? = null
        fun await(value: String) =
            checkNotNull(device.wait(Until.findObject(By.pkg(app.packageName).text(value)), 10_000)) {
                "Missing '$value' at $size"
            }
        try {
            device.executeShellCommand("settings put system font_scale 1.0")
            device.executeShellCommand("wm density 160")
            device.executeShellCommand("wm size $size")
            device.executeShellCommand("cmd uimode night yes")
            app.chatService = chats.service
            app.forYouService = feed.service
            auth.state.value = testAuthenticationState(user = "inbox-spacing-${UUID.randomUUID()}")
            val launched = ActivityScenario.launch(MainActivity::class.java)
            activity = launched
            device.awaitChatList(app)
            await(app.getString(R.string.for_you))
            if (expand) {
                await("Research").click()
                await("Project chat")
                await("Personal chat")
            } else if (file == "wide-floating.png") {
                await("Research")
                await("Personal chat")
            }
            val action = await(app.getString(R.string.composer_new))
            android.util.Log.i("InboxSpacing", "$file New chat ${action.visibleBounds}")
            ScreenshotCapture.capture(file)
        } catch (failure: Throwable) {
            errors.add(failure)
        } finally {
            for (cleanup in listOf<() -> Unit>(
                {
                    activity?.onActivity {
                        job = ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready
                            ?.chats?.viewModelScope?.coroutineContext?.get(Job)
                    }
                },
                { activity?.close() },
                { runBlocking { withTimeout(10_000) { job?.join() } } },
                { chats.close() },
                { feed.close() },
                { cache.restore() },
                { app.restoreApiPreferences(preferences) },
                { app.chatService = previousChats; app.forYouService = previousFeed },
                { auth.state.value = identity },
                { device.executeShellCommand("wm size $oldSize") },
                { device.executeShellCommand("wm density $oldDensity") },
                { device.executeShellCommand("cmd uimode night $oldNight") },
                {
                    device.executeShellCommand(if (oldFont == "null") "settings delete system font_scale"
                    else "settings put system font_scale $oldFont")
                },
            )) {
                try { cleanup() } catch (error: Throwable) { errors.add(error) }
            }
        }
        MultipleFailureException.assertEmpty(errors)
    }
}
