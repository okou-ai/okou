package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.R
import ai.okou.android.chat.OkouComposerSurfaceDefaults as SurfaceDefaults
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.runWithManualClock
import android.graphics.Insets
import android.os.Looper
import android.view.WindowInsets
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.*
import kotlinx.coroutines.awaitCancellation
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = TestOkouApplication::class,
    shadows = [NoOpMagnifierShadow::class],
)
class ComposerSurfaceBehaviorTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private val card
        get() = compose.onNodeWithTag("chat_input_card")

    private val editor
        get() = compose.onNodeWithTag("message_input")

    private fun cardHeight(): Dp = card.bounds().height

    private fun keyboard(height: Int) {
        val ime = WindowInsets.Type.ime()
        compose.runOnIdle {
            val _ =
                compose.activity.window.decorView.dispatchApplyWindowInsets(
                    WindowInsets.Builder()
                        .setInsets(ime, Insets.of(0, 0, 0, height))
                        .setVisible(ime, height > 0)
                        .build(),
                )
        }
    }

    private fun withField(
        conversationHost: ComposerConversationHost? = null,
        test: (ChatComposerModel, ComposerTarget) -> Unit,
    ) =
        withDraftComposer(compose.activity, temporary.root) { model ->
            val target = ComposerTarget()
            compose.runOnUiThread { model.open(target) }
            compose.setSystemThemedContent {
                ChatComposerField(model, target, conversationHost = conversationHost)
            }
            test(model, target)
        }

    @Test
    fun theSurfaceOpensOnOneProgressAndFoldsWhenTheKeyboardLeavesAnEmptyDraft() =
        withField { _, _ ->
            assertEquals(48.dp, cardHeight())
            compose.runWithManualClock {
                editor.performClick()
                repeat(5) {
                    compose.mainClock.advanceTimeByFrame()
                    compose.waitForIdle()
                }
                val midway = cardHeight()
                compose.mainClock.advanceTimeBy(400)
                val open = cardHeight()
                assertTrue("$midway should be between 48 dp and $open", midway in 48.dp..open)
                assertTrue("The open surface is $open", open >= 116.dp)
            }
            keyboard(300)
            compose.waitForIdle()
            assertTrue(cardHeight() >= 116.dp)
            keyboard(0)
            compose.waitForIdle()
            assertEquals(48.dp, cardHeight())
        }

    @Test
    fun theSurfaceStaysOpenWithADraftWhenTheKeyboardLeaves() = withField { _, _ ->
        editor.performClick()
        editor.performTextInput("Keep me open")
        keyboard(300)
        compose.waitForIdle()
        keyboard(0)
        compose.waitForIdle()
        assertTrue(cardHeight() >= 116.dp)
    }

    @Test
    fun dismissingKeyboardAfterLongPressingMessageKeepsSelectionAndFoldsEmptyComposer() =
        withDraftComposer(compose.activity, temporary.root) { model ->
            val target = ComposerTarget()
            compose.runOnUiThread { model.open(target) }
            val selectionState = SelectionState()
            var toolbarVisible = false
            val toolbarProvider =
                object : TextContextMenuProvider {
                    override suspend fun showTextContextMenu(
                        dataProvider: TextContextMenuDataProvider,
                    ) {
                        toolbarVisible = true
                        try {
                            awaitCancellation()
                        } finally {
                            toolbarVisible = false
                        }
                    }
                }
            compose.setSystemThemedContent {
                CompositionLocalProvider(
                    LocalTextContextMenuToolbarProvider provides toolbarProvider,
                ) {
                    Column {
                        SelectionContainer(state = selectionState) { Text("Selectable chat reply") }
                        ChatComposerField(model, target)
                    }
                }
            }
            editor.performClick()
            keyboard(300)
            compose.waitForIdle()
            assertTrue(cardHeight() >= 116.dp)
            compose.onNodeWithText("Selectable chat reply").performTouchInput { longClick() }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                toolbarVisible
            }
            compose.runOnIdle { assertTrue(selectionState.selectedTexts.any { it.isNotEmpty() }) }
            keyboard(0)
            compose.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            compose.runOnIdle {
                assertTrue(selectionState.selectedTexts.any { it.isNotEmpty() })
                assertTrue(toolbarVisible)
            }
            assertEquals(48.dp, cardHeight())
        }

    @Test
    fun dismissingKeyboardWhileAnotherFieldHasFocusLeavesExternalFocusIntact() =
        withDraftComposer(compose.activity, temporary.root) { model ->
            val target = ComposerTarget()
            compose.runOnUiThread { model.open(target) }
            compose.setSystemThemedContent {
                Column {
                    BasicTextField(rememberTextFieldState(), Modifier.testTag("external_input"))
                    ChatComposerField(model, target)
                }
            }
            val external = compose.onNodeWithTag("external_input")
            external.performClick()
            compose.waitForIdle()
            external.assertIsFocused()
            keyboard(300)
            compose.waitForIdle()
            keyboard(0)
            compose.waitForIdle()
            external.assertIsFocused()
            assertEquals(48.dp, cardHeight())
        }

    @Test
    fun acceptingTheSuggestionFillsTheDraftWithoutSendingIt() {
        val prompt = "Draft the release date"
        val host = FakeComposerConversationHost(followup = prompt)
        withField(host) { model, target ->
            val accept = compose.activity.getString(R.string.composer_accept_followup)
            compose.onNodeWithContentDescription(accept).assertDisplayedAndClick()
            editor.assertTextContains(prompt)
            compose.onNodeWithContentDescription(accept).assertDoesNotExist()
            compose
                .onNodeWithContentDescription(compose.activity.getString(UiR.string.composer_send))
                .assertIsDisplayed()
            compose.runOnIdle {
                val entry = model.uiState.value.entry(target)
                assertEquals(prompt, entry.text)
                assertEquals(null, entry.pending)
            }
        }
    }

    @Test
    fun attachmentsFoldIntoTheirCountUnderTheDestinationWhenTheKeyboardLeavesLittleRoom() {
        val failed =
            DraftChatAttachment(
                "c2ce9b6b-aacd-47ac-b905-dcba972ddce2",
                "notes.txt",
                "text/plain",
                failure = AttachmentFailure.SourceUnavailable,
            )
        val draft =
            EditableComposerDraft(dirty = true, text = "One line", attachments = listOf(failed))
        val compact = mutableStateOf(false)
        withDraftComposer(compose.activity, temporary.root, draft) { model ->
            val target = ComposerTarget()
            compose.runOnUiThread { model.open(target) }
            val destinationPicker = FakeComposerDestinationPicker()
            compose.setSystemThemedContent {
                ChatComposerField(
                    model,
                    target,
                    compactForIme = compact.value,
                    destinationPicker = destinationPicker,
                )
            }
            compose.onNodeWithTag("chat-draft-attachment").assertIsDisplayed()
            compose.runOnIdle { compact.value = true }
            compose.onNodeWithTag("chat-draft-attachment").assertDoesNotExist()
            compose
                .onNodeWithContentDescription(
                    compose.activity.getString(R.string.chat_attachment_count, 1),
                )
                .assertIsDisplayed()
            val chip = compose.onNodeWithTag("composer_destination").bounds()
            assertEquals(6f, (card.bounds().top - chip.bottom).value, 1f)
        }
    }

    @Test
    fun composerSurfaceReusesCachedShapesAcrossExpansionFrames() {
        val compact = SurfaceDefaults.shape(0f)
        val open = SurfaceDefaults.shape(1f)
        assertEquals(RoundedCornerShape(SurfaceDefaults.CompactRadius), compact)
        assertEquals(RoundedCornerShape(SurfaceDefaults.OpenRadius), open)
        assertSame(compact, SurfaceDefaults.shape(-0.5f))
        assertSame(open, SurfaceDefaults.shape(1.5f))
        assertSame(SurfaceDefaults.shape(0.5f), SurfaceDefaults.shape(0.501f))
    }

    @Test
    fun surfaceLayoutSkipsContentRemeasureDuringOpenAndFoldAnimation() {
        val expansion = mutableFloatStateOf(0f)
        val open = mutableStateOf(false)
        var contentMeasures = 0
        compose.setSystemThemedContent {
            OkouComposerSurfaceLayout(
                expansion = { expansion.floatValue },
                open = open.value,
                modifier = Modifier.fillMaxWidth().testTag("surface_layout"),
                compactContentHeight = 48.dp,
                openContentHeight = 60.dp,
                leading = { Box(Modifier.size(48.dp)) },
                trailing = { Box(Modifier.size(96.dp, 48.dp)) },
            ) {
                Box(
                    Modifier.fillMaxWidth().layout { measurable, constraints ->
                        contentMeasures++
                        val placeable = measurable.measure(constraints)
                        layout(placeable.width, placeable.height) {
                            placeable.placeRelative(0, 0)
                        }
                    },
                )
            }
        }
        val surface = compose.onNodeWithTag("surface_layout")
        fun surfaceHeight(): Dp = surface.bounds().height

        assertEquals(48.dp, surfaceHeight())
        compose.runOnIdle {
            open.value = true
            expansion.floatValue = 0.1f
        }
        compose.waitForIdle()
        val measuresAfterOpenStart = contentMeasures
        var previousHeight = surfaceHeight()
        for (step in listOf(0.25f, 0.5f, 0.75f, 0.9f)) {
            compose.runOnIdle { expansion.floatValue = step }
            compose.waitForIdle()
            val height = surfaceHeight()
            assertTrue("Expected $height > $previousHeight at $step", height > previousHeight)
            previousHeight = height
        }
        assertEquals(measuresAfterOpenStart, contentMeasures)

        compose.runOnIdle { expansion.floatValue = 1f }
        compose.waitForIdle()
        val openHeight = surfaceHeight()
        val diagnostic = "Expected open height $openHeight > $previousHeight"
        assertTrue(diagnostic, openHeight > previousHeight)

        compose.runOnIdle {
            open.value = false
            expansion.floatValue = 0.9f
        }
        compose.waitForIdle()
        val measuresAfterFoldStart = contentMeasures
        previousHeight = surfaceHeight()
        for (step in listOf(0.75f, 0.5f, 0.25f, 0f)) {
            compose.runOnIdle { expansion.floatValue = step }
            compose.waitForIdle()
            val height = surfaceHeight()
            assertTrue("Expected $height < $previousHeight at $step", height < previousHeight)
            previousHeight = height
        }
        assertEquals(measuresAfterFoldStart, contentMeasures)
        assertEquals(48.dp, surfaceHeight())
    }
}
