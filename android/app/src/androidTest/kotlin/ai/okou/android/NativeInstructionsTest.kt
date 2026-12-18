package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.instructions.InstructionsPhase
import ai.okou.android.instructions.PersonalInstructionsDraftStore
import ai.okou.android.instructions.PersonalInstructionsModel
import android.app.Instrumentation
import android.content.Context
import android.os.Build
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inspector.WindowInspector
import androidx.annotation.RequiresApi
import androidx.core.view.children
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeInstructionsTest {
    @Test
    fun nativeEditingImeBackRecreationSaveAndBackgroundRefreshKeepTheirOwners() =
        runNativeCase("native-instructions-failure.png") {
            val directory =
                Files.createTempDirectory(app.cacheDir.toPath(), "instructions-native-").toFile()
            onCleanup { check(directory.deleteRecursively()) }
            val authentication = preserveAuth()
            val originalService = app.instructionsService
            val originalStore = app.instructionsStore
            onCleanup {
                app.instructionsService = originalService
                app.instructionsStore = originalStore
            }
            preserveAppState()
            val fixture = InstructionsApiFixture()
            onCleanup { fixture.close() }
            val drafts = PersonalInstructionsDraftStore(app, directory)
            onCleanup { runBlocking { drafts.close() } }
            val held = CountDownLatch(1)
            val entered = CountDownLatch(1)
            val refreshHeld = CountDownLatch(1)
            val refreshEntered = CountDownLatch(1)
            fixture.beforeRead = {
                entered.countDown()
                held.await()
            }
            app.instructionsService = fixture.service
            app.instructionsStore = drafts
            authentication.state.value = testAuthenticationState()
            var scenario: ActivityScenario<MainActivity>? = null
            lateinit var model: PersonalInstructionsModel
            var editorJob: Job? = null
            onCleanup { runBlocking { withTimeout(10_000) { editorJob?.join() } } }
            onCleanup { scenario?.close() }
            onCleanup {
                held.countDown()
                refreshHeld.countDown()
            }

            scenario = ActivityScenario.launch(MainActivity::class.java)
            fun text(value: String) = checkNotNull(device.waitObject(app.pkgText(value)))
            fun reveal(value: String) {
                val target = app.pkgText(value)
                val scrollable = app.pkgSelector().scrollable(true)
                assertTrue(
                    "Instructions control or scrollable content is visible: $value",
                    device.waitCondition { hasObject(target) || hasObject(scrollable) },
                )
                if (!device.hasObject(target)) {
                    // Compose exposes virtual descendants in the current window.
                    val visible = Condition<UiObject2, Boolean> { _ -> device.hasObject(target) }
                    if (device.findObject(scrollable)?.scrollUntil(Direction.UP, visible) != true) {
                        device.findObject(scrollable)?.scrollUntil(Direction.DOWN, visible)
                    }
                }
                text(value)
            }
            fun click(id: Int) {
                val label = app.getString(id)
                reveal(label)
                checkNotNull(device.waitObject(app.pkgText(label).enabled(true))).click()
            }
            fun editor(requireFocus: Boolean = false, expectedText: String? = null) =
                checkNotNull(
                    device.waitObject(
                        app.pkgSelector().clazz("android.widget.EditText").apply {
                            if (requireFocus) focused(true)
                            if (expectedText != null) this.text(expectedText)
                        },
                    ),
                ) {
                    "Instructions editor did not match focus=$requireFocus and text=$expectedText"
                }
            fun imeVisible() =
                instrumentation.uiAutomation.windows.any {
                    it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
                }
            fun awaitIme(visible: Boolean) {
                assertTrue(device.waitCondition { imeVisible() == visible })
            }
            device.awaitChatList(app)
            device.openChatListSettings(app)
            reveal(app.getString(SettingsR.string.appearance))
            click(SettingsR.string.instructions_title)
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            scenario.onActivity {
                model =
                    checkNotNull(
                            ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready,
                        )
                        .instructions
                editorJob = model.viewModelScope.coroutineContext[Job]
                assertEquals(InstructionsPhase.Loading, model.uiState.value.phase)
            }
            // The host Compose test covers pending Instructions feedback. Release the actual HTTP
            // response after native first-display proof, before gestures can exhaust its deadline.
            held.countDown()
            editor().click()
            awaitIme(true)
            editor().text = "Native **instructions** 👋"
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_ENTER))
            assertTrue(editor().text.contains('\n'))
            assertEquals(0, fixture.requests.count { it.method == "PUT" })
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            awaitIme(false)
            reveal(app.getString(SettingsR.string.instructions_title))
            device.waitForIdle()
            scenario.recreate()
            assertTrue(editor(requireFocus = true).text.contains("Native **instructions** 👋"))
            device.waitForIdle()
            assertFalse("Recreation reopened the dismissed keyboard", imeVisible())
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            reveal(app.getString(SettingsR.string.instructions_unsaved))
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            assertTrue(editor(requireFocus = true).text.contains("Native **instructions** 👋"))

            editor().click()
            awaitIme(true)
            scenario.recreate()
            assertTrue(editor(requireFocus = true).text.contains("Native **instructions** 👋"))
            awaitIme(true)
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            awaitIme(false)
            click(UiR.string.instructions_save)
            assertTrue(
                device.waitCondition {
                    fixture.saved.content.contains("Native **instructions** 👋")
                },
            )
            assertTrue(fixture.saved.content.contains("Native **instructions** 👋"))
            reveal(app.getString(SettingsR.string.appearance))
            fixture.beforeRead = {
                refreshEntered.countDown()
                refreshHeld.await()
            }
            click(SettingsR.string.instructions_title)
            assertTrue(refreshEntered.await(10, TimeUnit.SECONDS))
            assertTrue(editor().text.contains("Native **instructions** 👋"))
            val localDraft = "Keep this local draft"
            editor().text = localDraft
            refreshHeld.countDown()
            assertTrue(device.waitCondition { !model.uiState.value.busy })
            editor().click()
            editor(requireFocus = true)
            awaitIme(true)
            // Use the focused Compose view's platform connection with the system keyboard open.
            val composition =
                if (Build.VERSION.SDK_INT < 29) null
                else
                    instructionsInputConnection(instrumentation).also { input ->
                        instrumentation.runOnMainSync {
                            input.beginBatchEdit()
                            try {
                                assertTrue(input.setComposingRegion(0, localDraft.length))
                                assertTrue(input.setComposingText("zhongwen", 1))
                            } finally {
                                input.endBatchEdit()
                            }
                        }
                    }
            val beforeRefresh = if (composition == null) localDraft else "zhongwen"
            editor(requireFocus = true, expectedText = beforeRefresh)
            val webText = "Changed on Web"
            fixture.externalEdit(webText)
            scenario.onActivity { model.refresh() }
            assertTrue(
                device.waitCondition {
                    model.uiState.value.let { !it.busy && it.saved?.content == webText }
                },
            )
            assertEquals(beforeRefresh, editor(requireFocus = true).text)
            if (composition != null) {
                instrumentation.runOnMainSync {
                    assertTrue(
                        "Markdown styling and the readback preserve the platform connection",
                        composition.setComposingText("中文", 1),
                    )
                    assertTrue(composition.finishComposingText())
                }
                editor(requireFocus = true, expectedText = "中文")
            }
            assertTrue(imeVisible())
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            awaitIme(false)
            assertEquals(1, fixture.requests.count { it.method == "PUT" })
            assertTrue(text(app.getString(UiR.string.instructions_save)).isEnabled)
            click(UiR.string.settings_cancel)
            reveal(app.getString(SettingsR.string.instructions_unsaved))
            device.confirmInstructionsDiscard(app)
            reveal(app.getString(SettingsR.string.appearance))
            click(SettingsR.string.instructions_title)
            assertEquals(webText, editor(expectedText = webText).text)
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            reveal(app.getString(SettingsR.string.appearance))
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            device.awaitChatList(app)
        }
}

@RequiresApi(29)
private fun instructionsInputConnection(instrumentation: Instrumentation): InputConnection {
    fun View.activeEditor(): View? =
        if (onCheckIsTextEditor()) this
        else (this as? ViewGroup)?.children?.firstNotNullOfOrNull { it.activeEditor() }

    var connection: InputConnection? = null
    instrumentation.runOnMainSync {
        connection =
            WindowInspector.getGlobalWindowViews()
                .asSequence()
                .filter(View::hasWindowFocus)
                .mapNotNull { it.activeEditor() }
                .firstNotNullOfOrNull { it.onCreateInputConnection(EditorInfo()) }
    }
    return checkNotNull(connection) { "The focused Instructions editor has no input connection" }
}

internal fun UiDevice.confirmInstructionsDiscard(context: Context) {
    val label = context.pkgText(SettingsR.string.instructions_discard)
    val button =
        checkNotNull(
            waitFor {
                findObjects(label).firstNotNullOfOrNull { node ->
                    // The heading also uses this label. Compose may expose button text
                    // as a child of the actionable node.
                    generateSequence(node) { it.parent }
                        .firstOrNull {
                            it.isEnabled && it.isClickable
                        }
                }
            },
        ) {
            "Discard confirmation button was not reachable"
        }
    button.click()
}
