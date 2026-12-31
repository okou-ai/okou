package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.designsystem.foundations.*
import ai.okou.android.state.rememberSavedBoolean
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class UiFocusAndTintConformanceTest : ComposeRuleFixture {
    @get:Rule
    override val compose =
        createAndroidComposeRule<ComponentActivity>(
            ComposeUiTestConfig(inputMode = InputMode.Keyboard),
        )

    @Test
    fun switchingToTouchSkipsFocusOnTheNewUpdateActionAndTheReturningRow() {
        var mode by mutableStateOf(InputMode.Keyboard)
        var open by mutableStateOf(false)
        var checking by mutableStateOf(true)
        val input = testInputModeManager({ mode })
        val retry = { checking = true }
        compose.setOkouContent {
            CompositionLocalProvider(LocalInputModeManager provides input) {
                Column {
                    UpdateSettingsRow("1.0.0", null, false, open) { open = true }
                    if (open) {
                        val label = if (checking) "Checking…" else "Retry check"
                        UpdateControl(Modifier, label, onClick = if (checking) null else retry)
                    }
                }
            }
        }

        val row = text("App updates")
        row.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
        text("Checking…").focus(assertSuccess = false).assertIsFocused()
        compose.runOnIdle {
            mode = InputMode.Touch
            checking = false
        }
        text("Retry check").assertIsDisplayed().assertIsNotFocused()
        compose.runOnIdle { open = false }
        row.assertIsNotFocused()
        compose.runOnIdle { mode = InputMode.Keyboard }
        row.assertIsNotFocused()

        // Touch open followed by Keyboard return restores focus to the App updates row.
        compose.runOnIdle { mode = InputMode.Touch }
        row.assertIsNotFocused().performClick()
        text("Retry check").assertIsDisplayed()
        compose.runOnIdle { mode = InputMode.Keyboard }
        compose.runOnIdle { open = false }
        row.assertIsFocused()
    }

    @Test
    fun updateRowUsesTheInputModeWhenItsWindowRegainsFocus() {
        var mode by mutableStateOf(InputMode.Keyboard)
        var windowFocused by mutableStateOf(true)
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            OkouTheme(dark = false) {
                FocusReturnTestContent(mode) {
                    val window = LocalWindowInfo.current
                    CompositionLocalProvider(
                        LocalWindowInfo provides
                            object : WindowInfo by window {
                                override val isWindowFocused: Boolean
                                    get() = windowFocused
                            },
                    ) {
                        var open by rememberSavedBoolean()
                        LazyColumn {
                            item { UpdateSettingsRow("1.0.0", null, false, open) { open = true } }
                        }
                        if (open) UpdateControl(Modifier, "Close", onClick = { open = false })
                    }
                }
            }
        }

        val row = text("App updates")
        row.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
        compose.runOnIdle { windowFocused = false }
        text("Close").performClick()
        row.assertIsNotFocused()
        compose.runOnIdle {
            mode = InputMode.Touch
            windowFocused = true
        }
        row.assertIsNotFocused()

        row.performClick()
        text("Close").assertIsDisplayed()
        compose.runOnIdle { windowFocused = false }
        restoration.emulateSavedInstanceStateRestore()
        text("Close").performClick()
        compose.runOnIdle { mode = InputMode.Keyboard }
        row.assertIsNotFocused()
        compose.runOnIdle { windowFocused = true }
        row.assertIsFocused()
    }

    @Test
    fun updateRowRestoresKeyboardFocusAfterLeavingTheViewportDuringResize() {
        var open by mutableStateOf(false)
        var short by mutableStateOf(false)
        compose.setOkouContent {
            Column {
                LazyColumn(Modifier.height(if (short) 120.dp else 600.dp)) {
                    items(4) { Spacer(Modifier.height(100.dp)) }
                    item { UpdateSettingsRow("1.0.0", null, false, open) { open = true } }
                }
                if (open) UpdateControl(Modifier, "Close", onClick = { open = false })
            }
        }
        val row = text("App updates")
        row.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
        // The panel takes focus before the list shrinks, or Compose keeps the focused row in view.
        val close = text("Close").focus(assertSuccess = false).assertIsFocused()
        compose.runOnIdle { short = true }
        compose.onNode(hasScrollToIndexAction()).assertHeightIsEqualTo(120.dp)
        row.assertIsNotFocused().assertIsNotDisplayed()
        compose.runOnIdle { short = false }
        row.assertIsDisplayed().assertIsNotFocused()
        close.assertIsFocused().press(Key.Enter)
        row.assertIsFocused()
    }

    @Test
    fun chatDraftAttachmentCountDrawsKeyboardFocusOutline() {
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        compose.setOkouContent {
            Box(Modifier.width(240.dp).background(colors.surface).testTag("draft_summary")) {
                val draftChatAttachments =
                    listOf(DraftChatAttachment("k1", "report.pdf", "application/pdf", 128L))
                ChatDraftAttachmentCount(attachments = draftChatAttachments, open = {})
            }
        }
        val host = tag("draft_summary").assertIsDisplayed()
        val summary = desc("Attachment count 1").assertIsDisplayed()
        val before = host.pixels().countColor(colors.onSurface)
        summary.focus(assertSuccess = false).assertIsFocused()
        assertTrue(host.pixels().countColor(colors.onSurface) > before)
    }
}
