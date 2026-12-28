package ai.okou.android

import ai.okou.android.designsystem.foundations.okouColors
import android.app.PendingIntent
import android.app.RemoteAction
import android.content.Intent
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.os.Looper
import android.view.ActionMode
import android.view.Window
import android.view.WindowManager.LayoutParams
import android.view.inspector.WindowInspector
import android.view.textclassifier.TextClassification
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextClassifier
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.Lifecycle
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h820dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TextSelectionDropdownTest : CoreUiActivityFixture() {
    private fun openMenu(target: SemanticsNodeInteraction, action: Int): SemanticsNodeInteraction {
        val label = compose.activity.getString(action)
        val item = hasText(label) and hasAnyAncestor(isPopup())
        target.performMouseInput { click(button = MouseButton.Secondary) }
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(item).fetchSemanticsNodes().isNotEmpty()
        }
        return compose.onNode(item).assertIsDisplayed()
    }

    private fun popupLayoutParams() =
        WindowInspector.getGlobalWindowViews()
            .mapNotNull { it.layoutParams as? LayoutParams }
            .single { it.type == LayoutParams.TYPE_APPLICATION_SUB_PANEL }

    @Test
    fun selectableTextMenuFollowsExplicitAppearanceAndSystemChanges() = compose.withKeyboardInput {
        var mode by mutableStateOf(OkouThemeMode.DARK)
        var night by mutableStateOf(Configuration.UI_MODE_NIGHT_NO)
        compose.setContent {
            val config =
                Configuration(LocalConfiguration.current).apply {
                    uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
                }
            CompositionLocalProvider(LocalConfiguration provides config) {
                OkouTheme(dark = mode.resolveDark(isSystemInDarkTheme())) {
                    SelectionContainer { Text("Preview text") }
                }
            }
        }

        fun checkMenu(dark: Boolean) {
            val selectAll =
                openMenu(compose.onNodeWithText("Preview text"), android.R.string.selectAll)
            val colors = okouColors(dark).scheme
            val pixels = compose.onNodeWithTag("workspace_popup").captureToImage().toPixelMap()
            assertEquals(colors.surfaceContainer, pixels[pixels.width / 2, 4])
            val layouts = mutableListOf<TextLayoutResult>()
            compose
                .onNodeWithText(
                    compose.activity.getString(android.R.string.selectAll),
                    useUnmergedTree = true,
                )
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                    assertTrue(it(layouts))
                }
            assertEquals(colors.onSurface, layouts.single().layoutInput.style.color)
            selectAll.performKeyInput { pressKey(Key.Escape) }
            compose.onNode(isPopup()).assertDoesNotExist()
        }

        checkMenu(dark = true)
        compose.runOnIdle {
            mode = OkouThemeMode.LIGHT
            night = Configuration.UI_MODE_NIGHT_YES
        }
        checkMenu(dark = false)
        compose.runOnIdle { mode = OkouThemeMode.SYSTEM }
        checkMenu(dark = true)
        compose.runOnIdle { night = Configuration.UI_MODE_NIGHT_NO }
        checkMenu(dark = false)
    }

    @Test
    fun rtlMenuAlignsItsRightEdgeToThePointer() = compose.withKeyboardInput {
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                OkouTheme {
                    Box(Modifier.fillMaxWidth()) {
                        SelectionContainer { Text("Preview text", Modifier.fillMaxWidth(0.5f)) }
                    }
                }
            }
        }
        val text = compose.onNodeWithText("Preview text")
        val clickX = text.fetchSemanticsNode().boundsInWindow.center.x
        openMenu(text, android.R.string.selectAll)
        val popup = popupLayoutParams()
        assertEquals(clickX, (popup.x + popup.width).toFloat(), 1f)
    }

    @Test
    fun menuClosesWhenTheSourcePagePausesAndStaysClosedOnReturn() = compose.withKeyboardInput {
        var pageState by mutableStateOf(Lifecycle.State.RESUMED)
        compose.setContent {
            OkouTheme {
                ScopedEntryLifecycleOwner(pageState) {
                    SelectionContainer { Text("Page text") }
                }
            }
        }
        val text = compose.onNodeWithText("Page text")
        openMenu(text, android.R.string.selectAll)

        compose.runOnIdle { pageState = Lifecycle.State.STARTED }
        text.assertIsDisplayed()
        compose.onNode(isPopup()).assertDoesNotExist()

        compose.runOnIdle { pageState = Lifecycle.State.RESUMED }
        compose.onNode(isPopup()).assertDoesNotExist()
        openMenu(text, android.R.string.selectAll).performKeyInput { pressKey(Key.Escape) }
    }

    private fun phoneClassifier(number: String): TextClassifier {
        val activity = compose.activity
        val call =
            RemoteAction(
                Icon.createWithResource(activity, android.R.drawable.ic_menu_call),
                "Call",
                "Call",
                PendingIntent.getActivity(
                    activity,
                    0,
                    Intent(activity, activity.javaClass),
                    PendingIntent.FLAG_IMMUTABLE,
                ),
            )
        return object : TextClassifier {
            override fun classifyText(request: TextClassification.Request): TextClassification {
                val selected = request.text.subSequence(request.startIndex, request.endIndex)
                val result = TextClassification.Builder()
                if (selected.contentEquals(number)) result.addAction(call)
                return result.build()
            }
        }
    }

    @Test
    @Config(shadows = [NoOpMagnifierShadow::class])
    fun longPressReplacesTheSmartMenuWithoutRevivingTheDropdown() = compose.withKeyboardInput {
        val number = "2025550100"
        val plain = "Plain text"
        val activity = compose.activity
        val manager = checkNotNull(activity.getSystemService(TextClassificationManager::class.java))
        val window = activity.window
        val callback = window.callback
        var toolbar: ActionMode? = null

        fun awaitCallMenu(previous: ActionMode? = null): ActionMode {
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                val mode = toolbar
                mode !== previous && mode?.menu?.findItem(android.R.id.textAssist)?.title == "Call"
            }
            return checkNotNull(toolbar)
        }

        try {
            manager.setTextClassifier(phoneClassifier(number))
            window.callback =
                object : Window.Callback by callback {
                    override fun onActionModeStarted(mode: ActionMode) {
                        callback.onActionModeStarted(mode)
                        toolbar = mode
                    }

                    override fun onActionModeFinished(mode: ActionMode) {
                        if (toolbar === mode) toolbar = null
                        callback.onActionModeFinished(mode)
                    }
                }
            compose.setOkouContent { Box { BasicTextField(rememberTextFieldState(number)) } }
            val field = compose.onNode(hasSetTextAction())
            field.performTextInputSelection(TextRange(0, number.length))
            field.performMouseInput { click(button = MouseButton.Secondary) }
            val mouseMenu = awaitCallMenu()

            // Keep the same classified range so only the new toolbar request cancels the old one.
            field.performTouchInput { longClick() }
            awaitCallMenu(mouseMenu)
            field.performTextReplacement(plain)
            field.assertTextContains(plain)
            compose.onNodeWithTag("workspace_popup").assertDoesNotExist()

            openMenu(field, android.R.string.selectAll).performClick()
            assertEquals(
                TextRange(0, plain.length),
                field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
            )
        } finally {
            window.callback = callback
            manager.setTextClassifier(null)
        }
    }

    @Test
    fun dialogMenuKeepsTheWindowAndSelectionThroughEscapeAndCutsTheSelectedText() =
        compose.withKeyboardInput {
            compose.setContent {
                OkouTheme(dark = true) {
                    OkouConfirmationDialog(
                        title = "Rename",
                        confirm = "Save",
                        onDismiss = {},
                        onConfirm = {},
                        secure = true,
                    ) {
                        OkouOutlinedTextField(rememberTextFieldState(), "Name")
                    }
                }
            }
            val field = compose.onNode(hasSetTextAction())
            field.performTextReplacement("New project")
            val range = TextRange(0, 4)
            field.performTextInputSelection(range)
            val cut = openMenu(field, android.R.string.cut)
            assertTrue(popupLayoutParams().flags and LayoutParams.FLAG_SECURE != 0)
            cut.performKeyInput {
                pressKey(Key.MoveHome)
                pressKey(Key.DirectionDown)
            }
            compose
                .onNodeWithText(compose.activity.getString(android.R.string.copy))
                .assertIsFocused()
                .performKeyInput { pressKey(Key.Escape) }
            field.assertIsFocused()
            assertEquals(
                range,
                field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
            )

            openMenu(field, android.R.string.cut).performClick()
            field.assertTextContains("project")
            compose.onNodeWithTag("workspace_popup").assertDoesNotExist()
        }
}
