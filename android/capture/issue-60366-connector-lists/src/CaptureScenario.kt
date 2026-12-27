package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.R
import ai.okou.android.feature.connectors.R as ConnectorsR
import android.view.KeyEvent
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.*
import kotlinx.coroutines.Job
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun connectorEditor() =
        runNativeCase("failure.png", "hierarchy.xml") {
            val auth = preserveAuth()
            preserveAppState()
            val api = autoClose(ConnectorApiFixture())
            val title = "Reports API"
            val prefix = "https://reports.example.com"
            api.addCustomConnector(
                FixtureCustomConnector(
                    id = "00888000-8888-4888-8888-888888888881",
                    slug = "_reports",
                    displayName = title,
                    prefixTemplates = listOf(prefix),
                    authMode = "oauth",
                    oauthConfig =
                        FixtureCustomOAuthConfig(
                            tokenEndpointAuthMethod = "none",
                            scopes = List(100) { "reports.read.$it" },
                        ),
                ),
            )
            replace(app::connectorService, api.service)
            val chats = autoClose(ComposerApiFixture())
            replace(app::chatService, chats.workspace)
            replace(app::composerService, chats.service)
            replace(app::journalStore, createJournal("connector-capture-"))
            auth.state.value = testAuthenticationState()
            val scenario =
                launchMainAndTrackReadyJobs(
                    readyJobs = { ready ->
                        composerJobs(ready) +
                            ready.connectors?.viewModelScope?.coroutineContext?.get(Job)
                    },
                )
            val nav = CaptureNavigation(instrumentation)
            fun action(label: String) = nav.await(app.pkgText(label)).click()
            fun save(enabled: Boolean) {
                nav.await(app.pkgText("Save")) { item ->
                    generateSequence(item) { it.parent }.take(3).all { it.isEnabled } == enabled
                }
            }
            fun hideIme() {
                scenario.onActivity {
                    WindowCompat.getInsetsController(it.window, it.window.decorView)
                        .hide(WindowInsetsCompat.Type.ime())
                }
                awaitIme(scenario, false)
            }
            fun capture(name: String) {
                instrumentation.waitForIdleSync()
                ScreenCapture.takeScreenshot(name)
            }

            desc(R.string.chat_search_short).click()
            awaitIme(scenario, true)
            hideIme()
            chooseSearchType(ConnectorsR.string.connector_title)
            nav.reveal(app.pkgSelector().scrollable(true), app.pkgText(title)).click()
            nav.await(app.pkgDesc("More actions").enabled(true)).click()
            action("Edit")
            text("Edit custom connector")
            save(false)
            editor(enabled = true, expectedText = title).click()
            awaitIme(scenario, true)
            check(device.pressKeyCode(KeyEvent.KEYCODE_MOVE_END))
            repeat(3) { check(device.pressKeyCode(KeyEvent.KEYCODE_X)) }
            val edited =
                nav.await(editText(true).focused(true)) {
                        it.text.length == title.length + 3
                    }
                    .text
            save(true)
            awaitIme(scenario, true)
            capture("typing.png")
            action("Cancel")
            text("Discard unsaved changes?")
            capture("discard.png")
            action("Keep editing")
            editor(requireFocus = true, expectedText = edited)
            awaitIme(scenario, true)
            repeat(3) { check(device.pressKeyCode(KeyEvent.KEYCODE_DEL)) }
            editor(requireFocus = true, expectedText = title)
            save(false)
            awaitIme(scenario, true)
            hideIme()

            editor(expectedText = prefix).click()
            awaitIme(scenario, true)
            editor(requireFocus = true, expectedText = prefix).text = ""
            hideIme()
            editor(expectedText = title).click()
            awaitIme(scenario, true)
            hideIme()
            text("This field is required.")
            save(false)
            capture("invalid.png")
            nav.await(editText(true)) { it.text != title }.click()
            awaitIme(scenario, true)
            editor(requireFocus = true).text = prefix
            editor(requireFocus = true, expectedText = prefix)
            hideIme()
            device.assertGone(app.pkgText("This field is required."))

            fun pickMode(label: String) {
                nav.reveal(app.pkgSelector().scrollable(true), app.pkgDesc("Authentication"))
                    .click()
                action(label)
            }
            pickMode("No authentication")
            save(true)
            pickMode("Custom OAuth app")
            save(false)
            capture("restored.png")
            action("Cancel")
            nav.await(app.pkgDesc("More actions").enabled(true))
            check(api.customUpdateWrites.isEmpty())
        }
}
