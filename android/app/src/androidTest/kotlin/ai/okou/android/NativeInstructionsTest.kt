package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.instructions.*
import android.app.Instrumentation
import android.graphics.Point
import android.os.Build
import android.view.*
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.*
import android.view.inspector.WindowInspector
import androidx.annotation.RequiresApi
import androidx.core.view.*
import androidx.lifecycle.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.onElementOrNull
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
            replace(app::instructionsService, fixture.service.personalInstructions)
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
            val automation = instrumentation.uiAutomation
            fun imeVisible(windows: List<AccessibilityWindowInfo> = automation.windows) =
                windows.any {
                    it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
                }
            fun tapEditor(): UiObject2 {
                val target = editor(enabled = true)
                val bounds = target.visibleBounds
                val tap = Point(bounds.centerX(), bounds.centerY())
                target.click(tap)

                var imeWindow = false
                return checkNotNull(
                    device.waitFor {
                        val windows = automation.windows
                        imeWindow = imeVisible(windows)
                        if (!imeWindow) return@waitFor null
                        // UiDevice.findObject waits for idle and searches every window.
                        // Check only the focused sheet from this IME observation.
                        val root = windows.firstOrNull { it.isFocused }?.root
                        root?.onElementOrNull(timeoutMs = 0) {
                            isFocused &&
                                isEnabled &&
                                isEditable &&
                                isVisibleToUser &&
                                packageName == app.packageName
                        }
                    },
                ) {
                    val window =
                        if (Build.VERSION.SDK_INT >= 29) instrumentation.instructionsWindowState()
                        else ""
                    "Expected IME and focused Instructions editor after tap=$tap in $bounds, " +
                        "last IME window=$imeWindow$window"
                }
            }
            fun dismissIme() {
                device.pressBackKey()
                device.assertEventually("IME window remained visible after Back") { !imeVisible() }
            }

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

            val initialDraft = "Native **instructions** 👋"
            tapEditor().text = initialDraft
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_ENTER))
            assertTrue(editor().text.contains('\n'))
            assertEquals(0, fixture.requests.count { it.method == "PUT" })
            dismissIme()
            reveal(SettingsR.string.instructions_title)

            scenario.recreate()
            assertTrue(editor(requireFocus = true).text.contains(initialDraft))
            assertFalse("Recreation reopened the dismissed keyboard", imeVisible())

            val currentText = tapEditor().text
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
            dismissIme()
            assertEquals(0, fixture.requests.count { it.method == "PUT" })
            click(UiR.string.instructions_save)
            val expectedSaved = if (composition == null) currentText else "中文"
            device.assertEventually { fixture.saved.content == expectedSaved }
            assertEquals(1, fixture.requests.count { it.method == "PUT" })
        }
}

@RequiresApi(29)
private fun Instrumentation.instructionsWindowState(): String = onMain {
    val root =
        WindowInspector.getGlobalWindowViews().firstOrNull(View::hasWindowFocus)
            ?: return@onMain ", no focused app window"
    val editor = root.findFocus()?.onCheckIsTextEditor()
    val ime = ViewCompat.getRootWindowInsets(root)?.isVisible(WindowInsetsCompat.Type.ime())
    ", focused view is editor=$editor, IME insets visible=$ime"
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
