package ai.okou.android.screenshots

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.ComposerApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.awaitChatList
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import java.util.UUID
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)
    private val navigation = ScreenshotNavigation(instrumentation)

    @Test
    fun captureProjectDestinations() {
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChats = app.chatService
        val oldComposer = app.composerService
        val preferences = app.snapshotApiPreferences()
        ComposerApiFixture().use { fixture ->
            fixture.chats.projects = {
                jsonResponse(
                    """{"projects":[
                       {"id":"$CHAT_PROJECT","name":"Research","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"},
                       {"id":"44444444-4444-4444-8444-555555555555","name":"Delivery","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}
                       ],"latestEventId":null,"latestSeqId":0}""",
                )
            }
            try {
                app.chatService = fixture.service
                app.composerService = fixture.service
                val user = "project-destinations-${UUID.randomUUID()}"
                auth.state.value = testAuthenticationState(user = user, session = user)
                ActivityScenario.launch(MainActivity::class.java).use {
                    device.awaitChatList(app)
                    navigation.await(By.pkg(app.packageName).text("Research"))
                    val newChat = app.getString(R.string.composer_new)
                    navigation.await(By.pkg(app.packageName).text(newChat)).click()
                    val outside = app.getString(R.string.chat_project_outside)
                    val sendTo = app.getString(R.string.composer_send_to)
                    navigation
                        .await(By.pkg(app.packageName).desc("$sendTo $outside").enabled(true))
                        .click()
                    capturePicker("send-to.png")

                    device.pressBack()
                    navigation
                        .await(By.pkg(app.packageName).desc(app.getString(R.string.back)))
                        .click()
                    device.awaitChatList(app)
                    navigation.await(By.pkg(app.packageName).text("Research")).click()
                    navigation.await(By.pkg(app.packageName).text("Project chat")).click()
                    navigation
                        .await(
                            By.pkg(app.packageName).desc(app.getString(R.string.chat_actions)),
                        )
                        .click()
                    text(R.string.chat_move_project).click()
                    capturePicker("move-chat.png")

                    text(R.string.chat_project_create).click()
                    val editor =
                        navigation.await(
                            By.pkg(app.packageName).clazz("android.widget.EditText").enabled(true),
                        )
                    editor.text = "Field notes"
                    navigation.await(
                        By.pkg(app.packageName)
                            .text(app.getString(R.string.chat_project_create_and_move))
                            .enabled(true),
                    )
                    device.waitForIdle()
                    ScreenshotCapture.capture("create-and-move.png")
                }
            } finally {
                app.chatService = oldChats
                app.composerService = oldComposer
                app.restoreApiPreferences(preferences)
                auth.state.value = oldAuth
            }
        }
    }

    private fun text(id: Int) = navigation.await(By.pkg(app.packageName).text(app.getString(id)))

    private fun capturePicker(file: String) {
        val outside = text(R.string.chat_project_outside)
        val create = text(R.string.chat_project_create)
        val existing = navigation.await(By.pkg(app.packageName).text("Delivery"))
        check(outside.visibleBounds.top < create.visibleBounds.top)
        check(create.visibleBounds.top < existing.visibleBounds.top)
        device.waitForIdle()
        ScreenshotCapture.capture(file)
    }
}
