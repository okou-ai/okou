package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.connectors.*
import ai.okou.android.settings.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.SemanticsMatcher as Matcher
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.*
import androidx.lifecycle.*
import androidx.lifecycle.viewmodel.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

private const val COLOR_TOLERANCE = 1.5f / 255f

@Config(qualifiers = "en-rUS-w412dp-h840dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class FormAndChoiceControlsTest : ActivityComposeFixture() {
    @Test
    fun formActionsKeepFullTouchTargets() {
        compose.setOkouContent {
            OkouFormActions("Cancel", "Save", cancel = {}, confirm = {}, confirmEnabled = true)
        }
        text("Cancel").assertTouchHeightIsEqualTo(48.dp)
        text("Save").assertTouchHeightIsEqualTo(48.dp)
    }

    @Test
    @KeyboardInput
    fun connectorRenameSheetFocusesInitiallyAndRetainsEditableInputAndPendingSaveFocus() {
        val calendarTarget = ConnectorTarget.Builtin("google-calendar")
        val editor = ConnectorRenameEditor(calendarTarget, "acc-1", "Work calendar")
        val action = mutableStateOf<ConnectorAction?>(null)
        compose.setOkouContent {
            ConnectorRenameSheet(
                editor,
                confirmedLabel = "Work calendar",
                canModify = true,
                action = action.value,
                save = {},
                cancel = {},
                readFeedback = SnackbarHostState(),
            )
        }
        val input = tag("connector-input")
        input.assertIsFocused().assertSelection(TextRange("Work calendar".length))
        input.performTextReplacement("Team calendar")
        compose.runOnIdle {
            action.value =
                ConnectorAction(ConnectorAccountTarget(calendarTarget, "acc-1"), busy = true)
        }
        input.performTextReplacement("Team calendar draft")
        input.assertTextContains("Team calendar draft")
        text("Saving…").assertIsNotEnabled().focus(assertSuccess = false).assertIsFocused()
    }

    @Test
    fun pendingConfirmationKeepsItsFocusAndSizeAndBlocksRepeatActivation() =
        withTouchMode(false) {
            val colors = defaultLightPalette()
            val pending = mutableStateOf(false)
            var calls = 0
            compose.setOkouContent {
                OkouConfirmationDialog(
                    title = "Disconnect account?",
                    confirm = "Disconnect",
                    onDismiss = {},
                    onConfirm = {
                        calls++
                        pending.value = true
                    },
                    dismissEnabled = !pending.value,
                    destructive = true,
                    pendingConfirmLabel = "Disconnecting…",
                    confirmPending = pending.value,
                ) {
                    Text("This account is used by a workflow.")
                }
            }
            val confirm = text("Disconnect").focus(assertSuccess = false).assertIsFocused()
            val original = confirm.bounds()
            val enabledAppearance = confirm.bitmap()
            // A pointer press starts the platform press ripple, whose fade runs on wall-clock time
            // in
            // Robolectric, outside the test clock, so it would leak into the bitmaps compared
            // below.
            // The semantics click activates without one; the pointer click is covered at the end.
            confirm.performSemanticsAction(SemanticsActions.OnClick)
            val progress = text("Disconnecting…").assertIsFocused().assertIsNotEnabled()
            assertEquals(original, progress.bounds())
            val pendingImage = progress.captureToImage()
            pendingImage.toPixelMap().assertHasColor(colors.onBackground, "focus ring")
            val pendingAppearance = pendingImage.asAndroidBitmap()
            progress.performMouseInput { moveTo(center) }
            val diagnostic = "Pending confirmation should keep focus appearance on hover"
            assertTrue(diagnostic, pendingAppearance.sameAs(progress.bitmap()))
            progress.performMouseInput { press() }
            advance(150)
            val message = "Pending confirmation should keep focus appearance during press"
            assertTrue(message, pendingAppearance.sameAs(progress.bitmap()))
            progress.performMouseInput {
                release()
                moveTo(Offset(-4f, center.y))
            }
            progress.performSemanticsAction(SemanticsActions.OnClick)
            compose.runOnIdle {
                assertEquals(1, calls)
                pending.value = false
            }
            confirm.assertIsEnabled().assertIsFocused()
            assertTrue(enabledAppearance.sameAs(confirm.bitmap()))
            confirm.performMouseInput { moveTo(center) }
            assertFalse(enabledAppearance.sameAs(confirm.bitmap()))
            confirm.performClick()
            compose.runOnIdle { assertEquals(2, calls) }
            text("Disconnecting…").assertIsFocused().assertIsNotEnabled()
        }

    private fun defaultLightPalette() = resolvePalette(OkouColorPalette.DEFAULT, dark = false)

    private fun SemanticsNodeInteraction.bitmap() = captureToImage().asAndroidBitmap()

    private fun SemanticsNodeInteraction.assertSelection(range: TextRange) =
        assert(Matcher.expectValue(SemanticsProperties.TextSelectionRange, range))

    private fun PixelMap.assertHasColor(target: Color, label: String = "node") =
        assertTrue("Expected $target in $label", containsColor(target, COLOR_TOLERANCE))
}
