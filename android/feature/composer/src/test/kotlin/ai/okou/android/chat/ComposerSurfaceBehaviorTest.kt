package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.chat.OkouComposerSurfaceDefaults as SurfaceDefaults
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.composer.R
import ai.okou.android.runWithManualClock
import android.graphics.Insets
import android.os.Looper
import android.view.WindowInsets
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
import androidx.compose.ui.unit.*
import kotlinx.coroutines.awaitCancellation
import org.junit.*
import org.junit.Assert.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    shadows = [NoOpMagnifierShadow::class],
)
internal class ComposerSurfaceBehaviorTest : ActivityFileFixture() {

    private val card
        get() = tag("chat_input_card")

    private val editor
        get() = tag("message_input")

    private fun cardHeight(): Dp = card.bounds().height

    private fun keyboard(height: Int) {
        val ime = WindowInsets.Type.ime()
        onIdle {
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
    ) = withDraftComposer { model ->
        val target = ComposerTarget()
        compose.runOnUiThread { model.open(target) }
        compose.setSystemThemedContent {
            ChatComposerField(model, target, conversationHost = conversationHost)
        }
        test(model, target)
    }

    private fun mountWithMotion(model: ChatComposerModel, target: ComposerTarget): SendMotion {
        val motion = SendMotion()
        compose.runOnUiThread { model.open(target) }
        // Restore the draft before mounting so a quoted draft never places a plain field first.
        waitMainIdle { model.uiState.value.journal != null }
        compose.setSystemThemedContent {
            CompositionLocalProvider(LocalSendMotion provides motion) {
                ChatComposerField(model, target)
            }
            SendFlightOverlay(motion)
        }
        return motion
    }

    @Test
    fun editingAndSendingAgainDuringTheFoldContinueFromTheVisibleHeight() =
        withDraftComposer { model ->
            val motion = mountWithMotion(model, ComposerTarget(CHAT_PERSONAL))
            val closed = cardHeight()
            editor.performClick().performTextInput("First")
            keyboard(300)
            compose.waitForIdle()
            val open = cardHeight()
            assertTrue(open > closed)

            compose.runWithManualClock {
                desc(compose.activity.getString(UiR.string.composer_send)).performClick()
                keyboard(0)
                repeat(3) { nextFrameAndSettle() }
                // The cleared editor holds its height while waiting for the transcript.
                assertEquals(open, cardHeight())
                onIdle { assertTrue(motion.claim("first")) }
                assertTrue(motion.holdsBubble("first"))
                compose.mainClock.advanceTimeUntil(500) { motion.fraction in 0.25f..0.65f }
                val folding = cardHeight()
                assertTrue(folding > closed && folding < open)

                editor.focus()
                nextFrameAndSettle()
                val turn = cardHeight()
                assertTrue(turn > closed && turn <= folding)
                editor.performTextInput("Next")
                advanceAndSettle(64)
                val reopening = cardHeight()
                assertNotNull(motion.flight)
                assertTrue(reopening > turn && reopening < open)

                // A send without traveling text takes over before the first message lands.
                onIdle { motion.takeOff(plainText = false, opensConversation = false) }
                nextFrameAndSettle()
                assertEquals(reopening, cardHeight())
                advanceAndSettle(500)
                assertNull(motion.flight)
                assertEquals(open, cardHeight())
                editor.assertTextContains("Next")
            }
        }

    @Test
    fun clearingAMultilineDraftWaitsForTheSendToFoldTheCard() = withDraftComposer { model ->
        val motion = mountWithMotion(model, ComposerTarget(CHAT_PERSONAL))
        val closed = cardHeight()
        editor.performClick().performTextInput("One")
        val singleLine = cardHeight()
        editor.performTextInput("\nTwo\nThree\nFour\nFive\nSix")
        val open = cardHeight()
        assertTrue(open > singleLine)
        compose.runWithManualClock {
            desc(compose.activity.getString(UiR.string.composer_send)).performClick()
            repeat(3) { nextFrameAndSettle() }
            editor.assertTextEquals("")
            assertEquals(open, cardHeight())
            compose.mainClock.advanceTimeUntil(500) { motion.fraction in 0.25f..0.65f }
            val folding = cardHeight()
            assertTrue(folding > closed && folding < open)
            advanceAndSettle(400)
            assertEquals(closed, cardHeight())
        }
    }

    @Test
    fun editingDuringTheSendWaitKeepsThePlacedHeightWhenTheNewDraftGrows() =
        withDraftComposer { model ->
            val motion = mountWithMotion(model, ComposerTarget(CHAT_PERSONAL))
            editor.performClick().performTextInput("One")
            val single = cardHeight()
            editor.performTextInput("\nTwo\nThree\nFour\nFive\nSix")
            val tall = cardHeight()
            assertTrue(tall > single)

            compose.runWithManualClock {
                desc(compose.activity.getString(UiR.string.composer_send)).performClick()
                repeat(3) { nextFrameAndSettle() }
                editor.assertTextEquals("")
                editor.focus()
                nextFrameAndSettle()
                assertEquals(0f, motion.fraction, 0f)
                assertEquals(tall, cardHeight())

                // The editor is fully expanded, but the new draft needs less vertical space.
                advanceAndSettle(96)
                val midway = cardHeight()
                assertTrue(midway > single && midway < tall)
                editor.performTextInput("A\nB\nC\nD\nE\nF")
                nextFrameAndSettle()
                val resized = cardHeight()
                val span = tall - single
                assertTrue(resized > midway - span / 4 && resized < midway + span / 4)
                advanceAndSettle(300)
                assertNull(motion.flight)
                assertEquals(tall, cardHeight())
            }
        }

    @Test
    fun aNewMultilineDraftFitsTheCapsuleWhileThePreviousMessageIsInFlight() =
        withDraftComposer { model ->
            val motion = mountWithMotion(model, ComposerTarget(CHAT_PERSONAL))
            val closed = cardHeight()
            editor.performClick().performTextInput("First")
            keyboard(with(compose.density) { 500.dp.roundToPx() })
            compose.waitForIdle()
            assertEquals(closed, cardHeight())

            compose.runWithManualClock {
                desc(compose.activity.getString(UiR.string.composer_send)).performClick()
                repeat(3) { nextFrameAndSettle() }
                editor.assertTextEquals("")
                editor.focus()
                editor.performTextInput("One\nTwo\nThree\nFour\nFive\nSix")
                nextFrameAndSettle()
                assertNotNull(motion.flight)
                val duringSend = cardHeight()
                advanceAndSettle(400)
                assertNull(motion.flight)
                assertTrue(cardHeight() > closed)
                assertEquals(cardHeight(), duringSend)
            }
        }

    @Test
    fun aTallerKeyboardDuringSendKeepsTheNewDraftAboveTheFoldingToolbar() =
        withDraftComposer { model ->
            val motion = mountWithMotion(model, ComposerTarget(CHAT_PERSONAL))
            editor.performClick().performTextInput("First")
            keyboard(300)
            compose.waitForIdle()
            assertTrue(cardHeight() >= 116.dp)

            compose.runWithManualClock {
                desc(compose.activity.getString(UiR.string.composer_send)).performClick()
                keyboard(with(compose.density) { 500.dp.roundToPx() })
                repeat(3) { nextFrameAndSettle() }
                editor.assertTextEquals("")
                editor.focus()
                editor.performTextInput("One\nTwo\nThree\nFour\nFive\nSix")
                nextFrameAndSettle()
                assertEquals(0f, motion.fraction, 0f)
                assertTrue(editor.bounds().bottom <= tag("chat-options-button").bounds().top)

                repeat(24) {
                    nextFrameAndSettle()
                    assertTrue(editor.bounds().bottom <= card.bounds().bottom)
                }
                assertNull(motion.flight)
                assertEquals(editor.bounds().height, cardHeight())
            }
        }

    @Test
    fun sendingARestoredQuoteFoldsFromTheOpenSurface() {
        val draft =
            EditableComposerDraft(
                dirty = true,
                feedbackBlocks = listOf(ComposerFeedbackBlock("q", "Quoted message")),
                textGaps = listOf(ComposerTextGap("before"), ComposerTextGap("after")),
            )
        withDraftComposer(draft) { model ->
            val motion = mountWithMotion(model, ComposerTarget())
            text("Quoted message").assertIsDisplayed()
            val open = cardHeight()
            assertTrue(open >= 116.dp)
            compose.runWithManualClock {
                desc(compose.activity.getString(UiR.string.composer_send)).performClick()
                repeat(3) { nextFrameAndSettle() }
                editor.assertExists()
                assertEquals(open, cardHeight())
                compose.mainClock.advanceTimeUntil(1_000) { motion.fraction in 0.25f..0.65f }
                val folding = cardHeight()
                assertTrue(folding > 48.dp && folding < open)
                advanceAndSettle(400)
                assertEquals(48.dp, cardHeight())
            }
        }
    }

    @Test
    fun openingInTheLastThreeFramesOrOnLandingGetsTheFullComposerAnimation() {
        val motion = SendMotion()
        var reopenAt by mutableFloatStateOf(1f)
        compose.setSystemThemedContent {
            val open by remember { derivedStateOf { motion.fraction >= reopenAt } }
            val surface = SurfaceDefaults.motion(open, motion)
            OkouComposerSurfaceLayout(
                expansion = surface.expansion,
                open = open,
                modifier = Modifier.fillMaxWidth().testTag("chat_input_card"),
                motion = surface,
                leading = { Box(Modifier.size(48.dp)) },
                trailing = { Box(Modifier.size(48.dp)) },
            ) {
                Box(Modifier.fillMaxWidth())
            }
            SendFlightOverlay(motion)
        }
        val open = cardHeight()
        compose.runWithManualClock {
            // The last three eased steps of a 220 ms send at 16 ms per frame, then landing.
            for (threshold in listOf(0.90f, 0.96f, 0.99f, 1f)) {
                onIdle {
                    reopenAt = threshold
                    motion.takeOff(plainText = false, opensConversation = false)
                }
                val heights = mutableListOf<Dp>()
                repeat(30) {
                    if (motion.flight != null) {
                        nextFrameAndSettle()
                        if (motion.fraction >= threshold) heights += cardHeight()
                    }
                }
                assertNull(motion.flight)
                if (threshold == 1f) assertEquals(48.dp, heights.single())
                else assertTrue("Reopen before landing at $threshold", heights.size > 1)
                val landing = heights.last()
                assertTrue("Still opening at landing $heights", landing < (open + 48.dp) / 2)
                repeat(16) {
                    nextFrameAndSettle()
                    heights += cardHeight()
                }
                assertEquals(open, heights.last())
                assertTrue(
                    "Reopening at $threshold must not jump $heights",
                    heights.zipWithNext().all { (a, b) -> b >= a && b - a < (open - 48.dp) / 4 },
                )
            }
        }
    }

    @Test
    fun theSurfaceOpensOnOneProgressAndFoldsWhenTheKeyboardLeavesAnEmptyDraft() =
        withField { _, _ ->
            assertEquals(48.dp, cardHeight())
            compose.runWithManualClock {
                editor.performClick()
                repeat(5) {
                    nextFrameAndSettle()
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
        withDraftComposer { model ->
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
            text("Selectable chat reply").performTouchInput { longClick() }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                toolbarVisible
            }
            onIdle { assertTrue(selectionState.selectedTexts.any { it.isNotEmpty() }) }
            keyboard(0)
            compose.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            onIdle {
                assertTrue(selectionState.selectedTexts.any { it.isNotEmpty() })
                assertTrue(toolbarVisible)
            }
            assertEquals(48.dp, cardHeight())
        }

    @Test
    fun dismissingKeyboardWhileAnotherFieldHasFocusLeavesExternalFocusIntact() =
        withDraftComposer { model ->
            val target = ComposerTarget()
            compose.runOnUiThread { model.open(target) }
            compose.setSystemThemedContent {
                Column {
                    BasicTextField(rememberTextFieldState(), Modifier.testTag("external_input"))
                    ChatComposerField(model, target)
                }
            }
            val external = tag("external_input")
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
    fun foldingOrTypingRemovesTheInlineSuggestionAction() {
        val host = FakeComposerConversationHost(followup = "Next steps")
        withField(host) { _, _ ->
            val accept = desc(compose.activity.getString(R.string.composer_accept_followup))
            editor.performClick()
            accept.assertIsDisplayed()
            keyboard(300)
            compose.waitForIdle()
            keyboard(0)
            compose.waitForIdle()
            accept.assertDoesNotExist()
            editor.performClick()
            accept.assertIsDisplayed()
            editor.performTextInput("My own reply")
            accept.assertDoesNotExist()
            editor.assertTextEquals("My own reply")
        }
    }

    @Test
    fun acceptingTheSuggestionFillsTheDraftWithoutSendingIt() {
        val prompt =
            "Draft a release update with the date, owners, and a detailed checklist for each " +
                "of the remaining milestones before we ship the next version."
        val host = FakeComposerConversationHost(followup = prompt)
        withField(host) { model, target ->
            val accept = compose.activity.getString(R.string.composer_accept_followup)
            compose.onNodeWithContentDescription(accept).assertDoesNotExist()
            desc(compose.activity.getString(UiR.string.composer_send)).assertIsNotEnabled()
            editor.performClick().assertIsFocused().assertTextEquals("")
            compose.onNodeWithContentDescription(accept).assertIsDisplayed().performTouchInput {
                click()
            }
            editor.assertTextContains(prompt)
            compose.onNodeWithContentDescription(accept).assertDoesNotExist()
            desc(compose.activity.getString(UiR.string.composer_send)).assertIsDisplayed()
            onIdle {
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
        withDraftComposer(draft) { model ->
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
            tag("chat-draft-attachment").assertIsDisplayed()
            onIdle { compact.value = true }
            tag("chat-draft-attachment").assertDoesNotExist()
            desc(
                    compose.activity.getString(R.string.chat_attachment_count, 1),
                )
                .assertIsDisplayed()
            val chip = tag("composer_destination").bounds()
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
        val surface = tag("surface_layout")
        fun surfaceHeight(): Dp = surface.bounds().height

        assertEquals(48.dp, surfaceHeight())
        onIdle {
            open.value = true
            expansion.floatValue = 0.1f
        }
        compose.waitForIdle()
        val measuresAfterOpenStart = contentMeasures
        var previousHeight = surfaceHeight()
        for (step in listOf(0.25f, 0.5f, 0.75f, 0.9f)) {
            onIdle { expansion.floatValue = step }
            compose.waitForIdle()
            val height = surfaceHeight()
            assertTrue("Expected $height > $previousHeight at $step", height > previousHeight)
            previousHeight = height
        }
        assertEquals(measuresAfterOpenStart, contentMeasures)

        onIdle { expansion.floatValue = 1f }
        compose.waitForIdle()
        val openHeight = surfaceHeight()
        val diagnostic = "Expected open height $openHeight > $previousHeight"
        assertTrue(diagnostic, openHeight > previousHeight)

        onIdle {
            open.value = false
            expansion.floatValue = 0.9f
        }
        compose.waitForIdle()
        val measuresAfterFoldStart = contentMeasures
        previousHeight = surfaceHeight()
        for (step in listOf(0.75f, 0.5f, 0.25f, 0f)) {
            onIdle { expansion.floatValue = step }
            compose.waitForIdle()
            val height = surfaceHeight()
            assertTrue("Expected $height < $previousHeight at $step", height < previousHeight)
            previousHeight = height
        }
        assertEquals(measuresAfterFoldStart, contentMeasures)
        assertEquals(48.dp, surfaceHeight())
    }
}
