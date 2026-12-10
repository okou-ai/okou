package ai.okou.android.screenshots

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ConversationShareApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.SHARE_ANSWER
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkflowApiFixture
import ai.okou.android.awaitChatList
import ai.okou.android.chatListRegion
import ai.okou.android.testAuthenticationState
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun previewShareAndDirectoryMotionOnApi35() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val nav = ScreenshotNavigation(instrumentation)
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChat = app.chatService
        val oldComposer = app.composerService
        val oldWorkflows = app.workflows
        val oldSearch = app.searchService
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val scales = listOf("animator_duration_scale", "window_animation_scale", "transition_animation_scale")
        val originalScales = scales.associateWith { device.executeShellCommand("settings get global $it").trim() }
        val originalSize = device.executeShellCommand("wm size").lineSequence()
            .firstOrNull { it.startsWith("Override size: ") }?.substringAfter(": ")
        val originalDensity = device.executeShellCommand("wm density").lineSequence()
            .firstOrNull { it.startsWith("Override density: ") }?.substringAfter(": ")
        val fixture = ChatListApiFixture()
        ConversationShareApiFixture(fixture, precedingPrompts = listOf("Review the launch plan."))
        val chatEvents = fixture.events
        val artifact = ArtifactApiFixture(fixture, includeGalleryImages = true).apply { install() }
        fixture.events = chatEvents
        val workflows = WorkflowApiFixture(chats = fixture)
        fun text(value: String): BySelector = By.pkg(app.packageName).text(value)
        fun desc(id: Int): BySelector = By.pkg(app.packageName).desc(app.getString(id))
        fun label(value: String) = nav.await(text(value))
        fun action(id: Int) = nav.await(desc(id))
        fun tap(node: UiObject2) {
            val point = node.visibleCenter
            check(device.click(point.x, point.y))
        }
        fun scale(value: String) {
            for (setting in scales) {
                device.executeShellCommand("settings put global $setting $value")
                check(device.executeShellCommand("settings get global $setting").trim() == value)
            }
        }
        val videoPath = "/data/local/tmp/okou-55553-motion.mp4"
        var recording: Int? = null
        fun stopRecording() {
            val pid = recording ?: return
            recording = null
            device.executeShellCommand("kill -INT $pid 2>/dev/null || true")
            val file = instrumentation.uiAutomation.executeShellCommand(
                "sh -c 'for i in 1 2 3 4 5; do kill -0 $pid 2>/dev/null || break; sleep 0.2; done; cat $videoPath'",
            )
            ParcelFileDescriptor.AutoCloseInputStream(file).use { input ->
                TestStorage().openOutputFile("phone-motion-1x.mp4").use { output ->
                    check(input.copyTo(output) > 0L) { "Native motion recording was empty" }
                }
            }
            device.executeShellCommand("rm -f $videoPath")
        }
        try {
            app.chatService = fixture.service
            app.composerService = fixture.service
            app.workflows = fixture.service
            app.searchService = fixture.service
            auth.state.value = testAuthenticationState(user = "native-motion-55553")
            scale("1.0")
            ActivityScenario.launch(MainActivity::class.java).use {
                device.awaitChatList(app)
                recording = device.executeShellCommand(
                    "sh -c 'screenrecord --bit-rate 3000000 --time-limit 60 $videoPath >/dev/null 2>&1 & echo \$!'",
                ).trim().toInt()
                tap(label("Personal chat"))
                label(SHARE_ANSWER)
                action(R.string.chat_actions).click()
                tap(label(app.getString(R.string.conversation_share_title)))
                label(app.getString(R.string.conversation_share_selected, 0))
                label("Select all").click()
                label(app.getString(R.string.conversation_share_selected, 3))
                ScreenshotCapture.capture("phone-share.png")
                tap(action(R.string.updates_close))
                label(SHARE_ANSWER)
                action(R.string.chat_actions)
                tap(action(R.string.back))
                device.awaitChatList(app)

                tap(action(R.string.chat_search_workspace))
                tap(label(app.getString(R.string.chat_search_artifacts)))
                action(R.string.artifact_type_filter).click()
                label(app.getString(R.string.artifact_filter_images)).click()
                tap(label(artifact.image.title))
                action(R.string.artifact_return_list)
                nav.await(By.pkg(app.packageName).desc(artifact.image.title))
                ScreenshotCapture.capture("phone-image.png")
                val y = device.displayHeight / 2
                check(device.swipe(device.displayWidth * 4 / 5, y, device.displayWidth / 5, y, 24))
                nav.await(By.pkg(app.packageName).desc("Review chart"))
                tap(action(R.string.artifact_return_list))
                label(artifact.image.title)
                tap(action(R.string.back))
                device.awaitChatList(app)

                tap(action(R.string.chat_search_workspace))
                tap(label(app.getString(R.string.chat_search_workflows)))
                tap(label(workflows.releaseTitle))
                label(workflows.instruction)
                ScreenshotCapture.capture("phone-instructions.png")
                tap(label("Automations"))
                label("Trigger rules")
                ScreenshotCapture.capture("phone-automations.png")
                stopRecording()

                scale("0.0")
                tap(label("Instructions"))
                label(workflows.instruction)
                tap(label("Automations"))
                label("Trigger rules")
                ScreenshotCapture.capture("phone-zero-scale.png")
                action(R.string.back).click()
                action(R.string.back).click()
                device.awaitChatList(app)

                scale("1.0")
                device.executeShellCommand("wm size 1720x1380")
                device.executeShellCommand("wm density 200")
                val list = nav.await(chatListRegion(app)) { it.visibleBounds.width() in 300..600 }
                val startBounds = list.visibleBounds
                label("Research").click()
                tap(label("Project chat"))
                nav.await(text("Project chat")) { it.visibleBounds.left >= startBounds.right }
                tap(nav.await(text("Personal chat")) { it.visibleBounds.right <= startBounds.right })
                nav.await(text(SHARE_ANSWER)) { it.visibleBounds.left >= startBounds.right }
                check(nav.await(chatListRegion(app)).visibleBounds == startBounds)
                ScreenshotCapture.capture("wide-peer.png")

                tap(action(R.string.chat_search_workspace))
                tap(label(app.getString(R.string.chat_search_artifacts)))
                action(R.string.artifact_type_filter).click()
                label(app.getString(R.string.artifact_filter_images)).click()
                tap(label(artifact.image.title))
                action(R.string.artifact_image_expand).click()
                action(R.string.artifact_image_collapse)
                ScreenshotCapture.capture("wide-image-expanded.png")
                action(R.string.artifact_image_collapse).click()
                action(R.string.artifact_image_expand)
            }
        } catch (error: Throwable) {
            Log.e("MotionAcceptance", "Native motion scenario failed", error)
            runCatching { ScreenshotCapture.capture("failure.png") }
            throw error
        } finally {
            runCatching { stopRecording() }
            device.executeShellCommand("wm size ${originalSize ?: "reset"}")
            device.executeShellCommand("wm density ${originalDensity ?: "reset"}")
            for ((setting, value) in originalScales) {
                if (value == "null") device.executeShellCommand("settings delete global $setting")
                else device.executeShellCommand("settings put global $setting $value")
            }
            workflows.close()
            cache.restore()
            app.restoreApiPreferences(preferences)
            app.chatService = oldChat
            app.composerService = oldComposer
            app.workflows = oldWorkflows
            app.searchService = oldSearch
            auth.state.value = oldAuth
        }
    }
}
