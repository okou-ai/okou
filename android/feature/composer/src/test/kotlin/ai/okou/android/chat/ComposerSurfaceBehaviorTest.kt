package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.chat.OkouComposerSurfaceDefaults as SurfaceDefaults
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.composer.R
import android.graphics.Insets
import android.view.WindowInsets
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.*
import kotlin.math.roundToInt
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    shadows = [NoOpMagnifierShadow::class],
)
internal class ComposerSurfaceBehaviorTest : ActivityFileFixture() {
    private val scale = mutableFloatStateOf(1f)
    private val wrappedPrompt =
        "Review the remaining changes in these pull requests and report any blockers."

    @get:Rule
    override val compose =
        createAndroidComposeRule<ComponentActivity>(
            ComposeUiTestConfig(TestMotionDurationScale(scale)),
        )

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
            CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                ChatComposerField(model, target, conversationHost = conversationHost)
            }
        }
        test(model, target)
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
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-w320dp-h800dp-mdpi")
    fun aWrappedSuggestionFoldsFromItsVisibleHeightAndCanReverse() {
        withField(FakeComposerConversationHost(followup = wrappedPrompt)) { _, _ ->
            val accept = desc(compose.activity.getString(R.string.composer_accept_followup))
            val compact = cardHeight()
            editor.performClick()
            keyboard(300)
            accept.assertIsDisplayed()
            val opened = cardHeight()
            compose.runWithManualClock {
                keyboard(0)
                advance(48)
                accept.assertDoesNotExist()
                // The old target swap dropped a full line before the fold had even started.
                assertTrue(cardHeight() > opened - 12.dp)
                advance(80)
                val folding = cardHeight()
                assertTrue(folding > compact && folding < opened)
                // Request focus at this frame. A touch gesture advances time between down and up.
                editor.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
                advance(32)
                val turning = cardHeight()
                assertTrue("Reversal snapped to $turning", turning > compact && turning < opened)
                advance(112)
                accept.assertDoesNotExist()
                editor.assertTextEquals("")
                val growing = cardHeight()
                assertTrue(
                    "Reopening from $turning reached $growing",
                    growing > turning && growing < opened,
                )
                advance(240)
                assertEquals(opened, cardHeight())
                accept.assertIsDisplayed()
            }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-w320dp-h800dp-mdpi")
    fun aLateWrappedSuggestionDoesNotReopenTheFoldingCard() {
        val host = FakeComposerConversationHost()
        scale.floatValue = 3f
        withField(host) { _, _ ->
            val accept = desc(compose.activity.getString(R.string.composer_accept_followup))
            val compact = cardHeight()
            editor.performClick()
            keyboard(300)
            val opened = cardHeight()
            compose.runWithManualClock {
                keyboard(0)
                advance(192)
                val folding = cardHeight()
                assertTrue(folding > compact && folding < opened)
                // Deliver the response early in the fold, while a second line could grow the card.
                onIdle { host.followup = wrappedPrompt }
                advance(32)
                val after = cardHeight()
                assertTrue(
                    "Late suggestion grew the folding card from $folding to $after",
                    after < folding,
                )
                accept.assertDoesNotExist()
                advance(560)
                assertEquals(compact, cardHeight())
            }
            editor.performClick()
            accept.assertIsDisplayed()
            assertTrue(cardHeight() > opened)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-w320dp-h800dp-mdpi")
    fun typingWhileAWrappedSuggestionOpensContinuesFromTheVisibleHeight() {
        scale.floatValue = 3f
        withField(FakeComposerConversationHost(followup = wrappedPrompt)) { _, _ ->
            val compact = cardHeight()
            compose.runWithManualClock {
                editor.performSemanticsAction(SemanticsActions.RequestFocus)
                advance(432)
                val before = cardHeight()
                assertTrue(before > compact)
                editor.performTextInput("A")
                advance(32)
                editor.assertTextEquals("A")
                val after = cardHeight()
                assertTrue("Typing shrank the opening card from $before to $after", after >= before)
                advance(320)
                assertTrue(cardHeight() > after)
                desc(compose.activity.getString(R.string.composer_accept_followup))
                    .assertDoesNotExist()
            }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun theFirstEditHidesBothHintLayoutsBeforeTheHostRemovesThem() {
        val draft = TextFieldState()
        compose.setOkouContent {
            // Keep both suggestions mounted across the edit, as they are between an input
            // event and the next composition of the surrounding card.
            OkouComposerSurfaceLayout(
                expansion = { 0.75f },
                open = true,
                draftLineHeight = { if (draft.text.isEmpty()) null else 24.dp },
                leading = {},
                trailing = { Spacer(Modifier.size(48.dp)) },
                followup = {
                    Text(if (it == FollowupPresentation.Compact) "Compact" else "Expanded")
                },
            ) {
                BasicTextField(state = draft)
            }
        }
        text("Compact").assertIsDisplayed()
        text("Expanded").assertIsDisplayed()
        val field = node(hasSetTextAction())
        field.performTextInput("7")
        field.assertIsFocused().assertTextEquals("7")
        text("Compact").assertIsNotDisplayed()
        text("Expanded").assertIsNotDisplayed()
    }

    private fun assertDraftAboveToolbar() {
        // The middle of the toolbar is empty between Add and the trailing actions.
        val send = desc(compose.activity.getString(UiR.string.composer_send))
        val frame = card.captureToImage().asAndroidBitmap()
        val toolbar =
            (send.fetchSemanticsNode().boundsInRoot.top -
                    card.fetchSemanticsNode().boundsInRoot.top)
                .roundToInt()
        val center = frame.width / 2
        val fill = frame.getPixel(center, 2)
        fun hasInk(rows: IntRange) = rows.any { y ->
            (center - 16..center + 16).any { x -> frame.getPixel(x, y) != fill }
        }
        assertTrue("Draft should be visible", hasInk(0 until toolbar))
        assertFalse("Draft overlaps the toolbar", hasInk(toolbar until frame.height))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-w320dp-h800dp-mdpi")
    fun multilineInputReplacesTheOpeningHintWithoutDrawingThroughTheToolbar() {
        scale.floatValue = 3f
        withField(FakeComposerConversationHost(followup = wrappedPrompt)) { _, _ ->
            val draft = "Review these changes before release. ".repeat(5)
            compose.runWithManualClock {
                editor.performSemanticsAction(SemanticsActions.RequestFocus)
                advance(336)
                editor.performTextInput(draft)
                advance(32)
                editor.assertIsFocused().assertTextEquals(draft)

                val openingHeight = cardHeight()
                assertDraftAboveToolbar()

                advance(400)
                assertTrue(cardHeight() > openingHeight)
                editor.assertIsFocused().assertTextEquals(draft)
            }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-w320dp-h800dp-mdpi")
    fun multilineDraftStaysAboveTheToolbarWhenEditingResumesDuringSend() =
        withDraftComposer { model ->
            scale.floatValue = 3f
            val motion = SendMotion()
            val target = ComposerTarget(CHAT_PERSONAL)
            compose.runOnUiThread { model.open(target) }
            waitMainIdle { model.uiState.value.journal != null }
            compose.setSystemThemedContent {
                CompositionLocalProvider(
                    LocalPlatformAnimationScale provides scale,
                    LocalSendMotion provides motion,
                ) {
                    Column(Modifier.fillMaxSize()) {
                        Box(Modifier.weight(1f)) { SendFlightOverlay(motion) }
                        ChatComposerField(model, target)
                    }
                }
            }
            val compact = cardHeight()
            editor.performTextInput("First message")
            val opened = cardHeight()
            val draft = "Review these changes before release. ".repeat(5)
            compose.runWithManualClock {
                desc(compose.activity.getString(UiR.string.composer_send)).performClick()
                assertNotNull(motion.flight)
                compose.mainClock.advanceTimeUntil(1_000) { motion.fraction >= 0.45f }
                editor.assertTextEquals("")
                editor.performSemanticsAction(SemanticsActions.RequestFocus)
                advance(48)
                val reopening = cardHeight()
                assertTrue(reopening > compact && reopening < opened)

                editor.performTextInput(draft)
                advance(32)
                editor.assertIsFocused().assertTextEquals(draft)
                assertDraftAboveToolbar()
                advance(700)
                assertNull(motion.flight)
                assertTrue(cardHeight() > opened)
                editor.assertIsFocused().assertTextEquals(draft)
            }
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-w320dp-h800dp-mdpi")
    fun pastingOnReversalAfterALateSuggestionKeepsTheDraftClearOfTheToolbar() {
        val host = FakeComposerConversationHost()
        val draft = "Review these changes before release. ".repeat(5)
        scale.floatValue = 3f
        withField(host) { model, target ->
            val accept = desc(compose.activity.getString(R.string.composer_accept_followup))
            val compact = cardHeight()
            editor.performClick()
            keyboard(300)
            val opened = cardHeight()
            compose.runWithManualClock {
                keyboard(0)
                advance(240)
                val folding = cardHeight()
                onIdle { host.followup = wrappedPrompt }
                advance(32)
                val afterHint = cardHeight()
                assertTrue(compact < afterHint && afterHint < folding && folding < opened)
                editor.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
                advance(32)
                accept.assertDoesNotExist()
                var previous = cardHeight()
                assertTrue(previous > compact && previous < opened)
                editor.performTextInput(draft)
                // Inspect the first frames individually. Switching directly to the new endpoint
                // would add several lines at once, even at this slowed animation speed.
                repeat(3) {
                    compose.mainClock.advanceTimeByFrame()
                    val height = cardHeight()
                    assertTrue(
                        "Paste jumped from $previous to $height",
                        height >= previous && height < previous + 12.dp,
                    )
                    previous = height
                    editor.assertIsFocused().assertTextEquals(draft)
                    accept.assertDoesNotExist()
                    assertDraftAboveToolbar()
                }
                advance(680)
                assertTrue(cardHeight() > opened)
                editor.assertIsFocused().assertTextEquals(draft)
                onIdle { assertNull(model.uiState.value.entry(target).pending) }
            }
        }
    }

    @Test
    fun aSuggestionBecomesActionableWithoutWaitingForMotionAtZeroScale() {
        scale.floatValue = 0f
        withField(FakeComposerConversationHost(followup = "Next steps")) { _, _ ->
            val accept = desc(compose.activity.getString(R.string.composer_accept_followup))
            compose.runWithManualClock {
                editor.performClick()
                advance(64)
                accept.assertIsDisplayed()
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h440dp")
    fun aShortWindowKeepsTheSuggestionInTheCapsule() {
        withField(FakeComposerConversationHost(followup = "Next steps")) { _, _ ->
            val compact = cardHeight()
            editor.performClick().assertIsFocused().assertTextEquals("")
            desc(compose.activity.getString(R.string.composer_accept_followup)).assertDoesNotExist()
            assertEquals(compact, cardHeight())
        }
    }

    @Test
    fun useCannotAppendToADraftThatArrivesBeforeTheEditorRedraws() {
        withField(FakeComposerConversationHost(followup = "Next steps")) { model, target ->
            editor.performClick()
            val accept = desc(compose.activity.getString(R.string.composer_accept_followup))
            accept.performSemanticsAction(SemanticsActions.OnClick) { use ->
                // The model is current but the native field still displays the empty draft.
                model.edit(target, "Synced draft")
                assertTrue(use())
            }
            editor.assertTextEquals("Synced draft")
            accept.assertDoesNotExist()
            onIdle { assertEquals("Synced draft", model.uiState.value.entry(target).text) }
        }
    }

    @Test
    fun useOnlyAcceptsTheSuggestionThatIsStillOffered() {
        val host = FakeComposerConversationHost(followup = "Old suggestion")
        withField(host) { _, _ ->
            editor.performClick()
            val accept = desc(compose.activity.getString(R.string.composer_accept_followup))
            accept.performSemanticsAction(SemanticsActions.OnClick) { use ->
                host.followup = "New suggestion"
                assertTrue(use())
            }
            editor.assertTextEquals("")
            accept.assertIsDisplayed().performClick()
            editor.assertTextEquals("New suggestion")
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
    fun composerSurfaceReusesCachedShapesAcrossExpansionFrames() {
        val compact = SurfaceDefaults.shape(0f)
        val open = SurfaceDefaults.shape(1f)
        assertEquals(RoundedCornerShape(SurfaceDefaults.CompactRadius), compact)
        assertEquals(RoundedCornerShape(SurfaceDefaults.OpenRadius), open)
        assertSame(compact, SurfaceDefaults.shape(-0.5f))
        assertSame(open, SurfaceDefaults.shape(1.5f))
        assertSame(SurfaceDefaults.shape(0.5f), SurfaceDefaults.shape(0.501f))
    }
}
