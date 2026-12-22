package ai.okou.android.capture

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CaptureNavigation
import ai.okou.android.ChatListApiFixture
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.ScreenCapture
import ai.okou.android.historyEventWire
import ai.okou.android.pkgSelector
import ai.okou.android.pkgText
import ai.okou.android.runNativeCase
import ai.okou.android.testAuthenticationState
import ai.okou.android.waitCondition
import ai.okou.android.waitGone
import android.app.UiModeManager
import android.content.res.Configuration
import android.text.Spanned
import android.text.style.ClickableSpan
import android.view.KeyEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun readFootnotes() =
        runNativeCase("footnote-failure", "footnote-hierarchy.xml") {
            preserveAppState(clearPreferences = true)
            val auth = preserveAuth()
            val fixture = ChatListApiFixture()
            onCleanup { fixture.close() }
            val previous = app.chatService
            val composer = app.composerService
            onCleanup {
                app.chatService = previous
                app.composerService = composer
            }
            val reply =
                """
                **Take the train** at 08:40[^time].

                The bus leaves at 09:10[^time] and costs less[^fare].

                [^fare]: A single bus ticket is $4.
                [^time]: Both times are **local**. Arrive 10 minutes early for boarding.
                """
                    .trimIndent()
            fixture.setHistoryEvents(
                CHAT_PERSONAL,
                listOf(
                    historyEventWire(
                        "input",
                        17,
                        type = "input.prompt",
                        payload =
                            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Which route gets me there earlier?"}]}}""",
                    ),
                    historyEventWire(
                        "output",
                        23,
                        payload = """{"content":${JsonPrimitive(reply)}}""",
                    ),
                    historyEventWire(
                        HISTORY_LAST_EVENT,
                        37,
                        type = "run.completed",
                        payload = "null",
                    ),
                ),
            )
            app.chatService = fixture.service
            app.composerService = fixture.service
            auth.state.value = testAuthenticationState()
            val night = checkNotNull(app.getSystemService(UiModeManager::class.java))
            val oldNight = night.nightMode
            val size =
                device
                    .executeShellCommand("wm size")
                    .substringAfter("Override size: ", "reset")
                    .trim()
            val density =
                device
                    .executeShellCommand("wm density")
                    .substringAfter("Override density: ", "reset")
                    .trim()
            val scale = device.executeShellCommand("settings get system font_scale").trim()
            instrumentation.uiAutomation.adoptShellPermissionIdentity(
                "android.permission.MODIFY_DAY_NIGHT_MODE",
            )
            onCleanup { instrumentation.uiAutomation.dropShellPermissionIdentity() }
            onCleanup { night.nightMode = oldNight }
            onCleanup {
                device.executeShellCommand(
                    if (scale.toFloatOrNull() == null) "settings delete system font_scale"
                    else "settings put system font_scale $scale",
                )
                device.executeShellCommand("wm size $size")
                device.executeShellCommand("wm density $density")
            }
            night.nightMode = UiModeManager.MODE_NIGHT_NO
            val nav = CaptureNavigation(instrumentation)
            val activity = launchMain()
            val chat = nav.await(app.pkgText("Personal chat"))
            chat.click()
            val first = app.pkgSelector().textContains("08:40[1]")
            val back = app.pkgSelector().textContains("Back to reference 2")
            nav.await(back)
            val original = nav.await(first)
            val origin = original.visibleBounds
            device.waitForIdle()
            ScreenCapture.takeScreenshot("reply.png")
            val label = original.accessibilityNodeInfo.text as Spanned
            val link = label.getSpans(0, label.length, ClickableSpan::class.java).single()
            activity.onActivity { link.onClick(it.window.decorView) }
            val title = app.pkgText("Footnote 1")
            nav.await(title)
            nav.await(app.pkgSelector().textContains("Both times are local"))
            device.waitForIdle()
            ScreenCapture.takeScreenshot("note.png")
            check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            check(device.waitGone(title))
            nav.await(first) { it.visibleBounds == origin }
            device.waitForIdle()
            ScreenCapture.takeScreenshot("resumed.png")
            device.executeShellCommand("wm size 960x2400")
            device.executeShellCommand("wm density 480")
            device.executeShellCommand("settings put system font_scale 2.0")
            night.nightMode = UiModeManager.MODE_NIGHT_YES
            check(
                device.waitCondition {
                    val config = app.resources.configuration
                    config.screenWidthDp <= 320 &&
                        config.fontScale >= 2f &&
                        config.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                            Configuration.UI_MODE_NIGHT_YES
                },
            )
            nav.await(back)
            device.waitForIdle()
            ScreenCapture.takeScreenshot("large-dark.png")
        }
}
