package ai.okou.android.capture

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CaptureNavigation
import ai.okou.android.ComposerApiFixture
import ai.okou.android.R
import ai.okou.android.ScreenCapture
import ai.okou.android.chat.EditableComposerDraft
import ai.okou.android.chat.VisualizationChart
import ai.okou.android.chat.VisualizationOutput
import ai.okou.android.chat.VisualizationSelection
import ai.okou.android.chat.draftDocument
import ai.okou.android.chatListRegion
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.pkgDesc
import ai.okou.android.pkgSelector
import ai.okou.android.pkgText
import ai.okou.android.runNativeCase
import ai.okou.android.testAuthenticationState
import ai.okou.android.waitCondition
import android.app.UiModeManager
import android.content.res.Configuration
import android.view.KeyEvent
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Job
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test fun phone() = capture("light-360", 360, 1f, false)

    @Test fun narrow() = capture("dark-320-150", 320, 1.5f, true)

    @Test fun largestText() = capture("light-320-200", 320, 2f, false)

    private fun capture(name: String, width: Int, scale: Float, dark: Boolean) =
        runNativeCase("$name-failure.png", "$name-failure.xml") {
            val mode = requireNotNull(app.getSystemService(UiModeManager::class.java))
            val nightMode = mode.nightMode
            val automation = instrumentation.uiAutomation
            onCleanup { automation.dropShellPermissionIdentity() }
            onCleanup { mode.nightMode = nightMode }
            automation.adoptShellPermissionIdentity("android.permission.MODIFY_DAY_NIGHT_MODE")
            mode.nightMode = if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO
            preserveAppState(clearPreferences = true)
            val fixture = autoClose(ComposerApiFixture())
            val prompt = "Compare Q4 sales · 季度趋势"
            val summary = "Report · Line chart"
            fixture.drafts["/api/chat-threads/$CHAT_PERSONAL/draft"] =
                EditableComposerDraft(
                        text = prompt,
                        visualization =
                            VisualizationSelection(
                                VisualizationOutput.Report,
                                listOf(VisualizationChart.Line),
                            ),
                    )
                    .draftDocument()
            replace(app::chatService, fixture.service)
            replace(app::composerService, fixture.service)
            replace(app::journalStore, createJournal("visualization-"))
            preserveAuth().state.value = testAuthenticationState()
            val nav = CaptureNavigation(instrumentation)
            fun snap(suffix: String) {
                instrumentation.waitForIdleSync()
                device.waitForIdle()
                ScreenCapture.takeScreenshot("$name-$suffix.png")
            }
            withDisplayOverrides(
                size = "${width * 3}x2400",
                density = 480,
                fontScale = scale.toString(),
            ) {
                check(
                    device.waitCondition {
                        val config = app.resources.configuration
                        val night =
                            config.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                                Configuration.UI_MODE_NIGHT_YES
                        displayWidth == width * 3 &&
                            config.densityDpi == 480 &&
                            config.fontScale == scale &&
                            night == dark
                    },
                )
                withTrackedMain(
                    readyJobs = {
                        listOf(
                            it.composer.viewModelScope.coroutineContext[Job],
                            it.chats.viewModelScope.coroutineContext[Job],
                        )
                    },
                ) { scenario ->
                    nav.reveal(chatListRegion(app), app.pkgText("Personal chat")).click()
                    editor(enabled = true, expectedText = prompt).click()
                    awaitIme(scenario, true)
                    val send = app.pkgDesc(UiR.string.composer_send).enabled(true)
                    nav.await(send)
                    nav.await(app.pkgText(summary))
                    snap("editor")
                    nav.await(
                            app.pkgSelector()
                                .clickable(true)
                                .enabled(true)
                                .hasDescendant(app.pkgText(summary)),
                        ) {
                            it.visibleBounds.height() >= 48 * 3
                        }
                        .click()
                    nav.await(app.pkgText(R.string.visualization_format))
                    nav.reveal(
                        app.pkgSelector().scrollable(true),
                        app.pkgText(R.string.visualization_line),
                    )
                    snap("picker")
                    check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                    awaitIme(scenario, true)
                    editor(enabled = true, requireFocus = true, expectedText = prompt)
                    check(fixture.inputs.isEmpty())
                    check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                    awaitIme(scenario, false)
                    nav.await(send).click()
                    check(device.waitCondition { fixture.inputs.size == 1 })
                    nav.await(app.pkgText(prompt))
                    nav.await(app.pkgText(summary))
                    check(
                        device.waitCondition {
                            !hasObject(app.pkgDesc(UiR.string.composer_sending))
                        },
                    )
                    snap("history")
                }
            }
        }
}
