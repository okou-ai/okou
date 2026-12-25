package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.instructions.*
import android.app.Instrumentation
import android.os.Build
import android.view.*
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.*
import android.view.inspector.WindowInspector
import androidx.annotation.RequiresApi
import androidx.core.view.children
import androidx.lifecycle.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeInstructionsTest {
    @Test
    fun nativeEditingImeBackRecreationAndPlatformCompositionKeepTheirOwners() =
        runNativeCase("native-instructions-failure.png") {
            val directory = tempCacheDir("instructions-native-")
            val authentication = preserveAuth()
            preserveAppState()
            val fixture = autoClose(InstructionsApiFixture())
            val drafts = PersonalInstructionsDraftStore(app, directory)
            onCleanup { runBlocking { drafts.close() } }
            replace(app::instructionsService, fixture.service)
            replace(app::instructionsStore, drafts)
            authentication.state.value = testAuthenticationState()
            lateinit var model: PersonalInstructionsModel
            var editorJob: Job? = null
            onCleanup { runBlocking { withTimeout(NATIVE_WAIT_MS) { editorJob?.join() } } }

            val scenario = launchMain()
            fun reveal(id: Int) = device.revealSetting(scenario, app.pkgText(id), app.getString(id))
            fun click(id: Int) {
                reveal(id)
                checkNotNull(device.waitObject(app.pkgText(id).enabled(true))).click()
            }
            fun imeVisible() =
                instrumentation.uiAutomation.windows.any {
                    it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
                }
            fun awaitIme(visible: Boolean) = device.assertEventually { imeVisible() == visible }

            device.openChatListSettings(app)
            text(R.string.settings)
            click(SettingsR.string.instructions_title)
            scenario.onActivity {
                model =
                    checkNotNull(
                            ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready,
                        )
                        .instructions
                editorJob = model.viewModelScope.coroutineContext[Job]
            }
            device.assertEventually { !model.uiState.value.busy }

            editor().click()
            awaitIme(true)
            val initialDraft = "Native **instructions** 👋"
            editor().text = initialDraft
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_ENTER))
            assertTrue(editor().text.contains('\n'))
            assertEquals(0, fixture.requests.count { it.method == "PUT" })
            device.pressBackKey()
            awaitIme(false)
            reveal(SettingsR.string.instructions_title)

            scenario.recreate()
            assertTrue(editor(requireFocus = true).text.contains(initialDraft))
            assertFalse("Recreation reopened the dismissed keyboard", imeVisible())

            editor().click()
            val focused = editor(requireFocus = true)
            awaitIme(true)
            val currentText = focused.text
            // Use the focused Compose view's platform connection with the system keyboard open.
            val composition =
                if (Build.VERSION.SDK_INT < 29) null
                else
                    instructionsInputConnection(instrumentation).also { input ->
                        instrumentation.runOnMainSync {
                            input.beginBatchEdit()
                            try {
                                assertTrue(input.setComposingRegion(0, currentText.length))
                                assertTrue(input.setComposingText("zhongwen", 1))
                            } finally {
                                input.endBatchEdit()
                            }
                        }
                    }
            val beforeRefresh = if (composition == null) currentText else "zhongwen"
            editor(requireFocus = true, expectedText = beforeRefresh)
            val webText = "Changed on Web"
            fixture.externalEdit(webText)
            scenario.onActivity { model.refresh() }
            device.assertEventually {
                model.uiState.value.let { !it.busy && it.saved?.content == webText }
            }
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
            device.pressBackKey()
            awaitIme(false)
            assertEquals(0, fixture.requests.count { it.method == "PUT" })
            click(UiR.string.instructions_save)
            val expectedSaved = if (composition == null) currentText else "中文"
            device.assertEventually { fixture.saved.content == expectedSaved }
            assertEquals(1, fixture.requests.count { it.method == "PUT" })
        }
}

@RequiresApi(29)
private fun instructionsInputConnection(instrumentation: Instrumentation): InputConnection {
    fun View.activeEditor(): View? =
        if (onCheckIsTextEditor()) this
        else (this as? ViewGroup)?.children?.firstNotNullOfOrNull { it.activeEditor() }

    val connection = instrumentation.onMain {
        WindowInspector.getGlobalWindowViews()
            .asSequence()
            .filter(View::hasWindowFocus)
            .mapNotNull { it.activeEditor() }
            .firstNotNullOfOrNull { it.onCreateInputConnection(EditorInfo()) }
    }
    return checkNotNull(connection) { "The focused Instructions editor has no input connection" }
}
