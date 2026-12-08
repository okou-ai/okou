package ai.okou.android.screenshots

import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ConversationShareApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.testAuthenticationState
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun shareConversation() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        val previousAuth = auth.state.value
        val previousChats = app.chatService
        val previousComposer = app.composerService
        val previousPreferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        ChatListApiFixture().use { fixture ->
            val sharing = ConversationShareApiFixture(fixture)
            try {
                app.chatService = fixture.service
                app.composerService = fixture.service
                auth.state.value = testAuthenticationState()
                ActivityScenario.launch(MainActivity::class.java).use {
                    val nav = ScreenshotNavigation(instrumentation)
                    fun text(label: String) = By.pkg(app.packageName).text(label)
                    fun tap(label: String) {
                        nav.await(text(label)) { it.isEnabled }.click()
                    }
                    try {
                        tap("Personal chat")
                        nav.await(By.pkg(app.packageName).textContains("release checklist"))
                        nav.await(By.pkg(app.packageName).desc("Chat actions")).click()
                        nav.await(text("Share conversation")) { it.isEnabled }
                        ScreenshotCapture.capture("entry.png")
                        tap("Share conversation")
                        nav.await(text("Selected: 0"))
                        tap("Select all")
                        nav.await(text("Selected: 2"))
                        ScreenshotCapture.capture("selection.png")

                        tap("Preview")
                        nav.await(text("Only you can open this link."))
                        ScreenshotCapture.capture("review.png")

                        tap("Workspace members")
                        tap("Create link")
                        nav.await(text("Link created"))
                        nav.await(text("Current access · Workspace members"))
                        check(sharing.visibilityReads.isEmpty())
                        ScreenshotCapture.capture("link.png")
                        tap("Done")
                        nav.await(By.pkg(app.packageName).textContains("Keep this draft"))
                    } catch (failure: Throwable) {
                        runCatching { ScreenshotCapture.capture("failure.png") }
                            .onFailure(failure::addSuppressed)
                        runCatching {
                                val device = UiDevice.getInstance(instrumentation)
                                TestStorage()
                                    .openOutputFile("failure.xml")
                                    .use(device::dumpWindowHierarchy)
                            }
                            .onFailure(failure::addSuppressed)
                        throw failure
                    }
                }
            } finally {
                auth.state.value = previousAuth
                app.chatService = previousChats
                app.composerService = previousComposer
                app.restoreApiPreferences(previousPreferences)
                cache.restore()
            }
        }
    }
}
