package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant4
import ai.okou.android.api.generated.SendRequestVariant4DestinationVariant3
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.composer.R
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Isolated composer presentation boundary tests covering model controls, attachment previews,
 * destination selection, active editor binding, and landed slash-workflow / Chrome-profile seams
 * without concrete sibling features, resources, or fixtures.
 */
@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ComposerEditorBoundaryUiTest : ActivityFileFixture() {
    private val target = ComposerTarget()

    private fun openComposer(model: ChatComposerModel, content: @Composable () -> Unit) {
        compose.runOnUiThread { model.open(target) }
        compose.setOkouContent {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) { content() }
        }
    }

    private fun str(id: Int) = compose.activity.getString(id)

    private fun recordingFirstInputs(
        captured: MutableList<SendRequestVariant4>,
    ): (ChatComposerService) -> ChatComposerService = { service ->
        object : ChatComposerService by service {
            override suspend fun sendFirstInput(request: SendRequestVariant4): AcceptedInput {
                captured += request
                return AcceptedInput(request.clientThreadId)
            }
        }
    }

    @Test
    fun destinationPickerBlocksSameFrameSendPreservesTypedTextAndSendsNamedProject() {
        val firstInputs = mutableListOf<SendRequestVariant4>()
        val projects = mapOf("proj-1" to "Roadmap")
        val picker = FakeComposerDestinationPicker(projects, newProjectName = "Q4 Launch")
        withDraftComposer(wrapService = recordingFirstInputs(firstInputs)) { model ->
            openComposer(model) {
                ChatComposerField(model, target, destinationPicker = picker)
            }
            waitMainIdle { model.uiState.value.journal != null }
            val editor = tag("message_input")
            editor.performClick()
            editor.performTextInput("Draft message")
            editor.performTextInputSelection(TextRange(5))

            // Opening the destination picker flips isOpen synchronously and blocks same-frame Send.
            clickBeforeNextFrame(tag("composer_destination"), desc(str(UiR.string.composer_send)))
            waitExists(hasTestTag("fake-destination-overlay"))
            assertTrue(firstInputs.isEmpty())

            // Naming a project updates the draft destination without creating a project early.
            tag("fake-destination-name-new").performClick()
            tag("fake-destination-overlay").assertDoesNotExist()
            assertTrue(firstInputs.isEmpty())
            tag("composer_destination")
                .assertIsDisplayed()
                .assertContentDescriptionEquals("${str(R.string.composer_send_to)} Q4 Launch")
            editor.assertTextContains("Draft message")
            waitMainIdle {
                editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange] ==
                    TextRange(5, 5)
            }
            editor.assertIsFocused()

            desc(str(UiR.string.composer_send)).assertIsEnabled().performClick()
            waitMainIdle { firstInputs.size == 1 }
            val destination =
                firstInputs.single().destination as SendRequestVariant4DestinationVariant3
            assertEquals("Q4 Launch", destination.name)
            assertEquals("Draft message", firstInputs.single().prompt)
        }
    }

    @Test
    fun keyboardFocusKeepsUseAvailableUntilLeavingOrAccepting() = compose.withKeyboardInput {
        val host = FakeComposerConversationHost(followup = "Next step")
        val picker = FakeComposerDestinationPicker()
        withDraftComposer { model ->
            openComposer(model) {
                ChatComposerField(
                    model,
                    target,
                    destinationPicker = picker,
                    conversationHost = host,
                )
            }
            waitMainIdle { model.uiState.value.journal != null }
            val editor = tag("message_input")
            val use = desc(str(R.string.composer_accept_followup))
            editor.focus().assertIsFocused()
            use.assertIsDisplayed().assertIsEnabled()
            use.focus()
            use.assertIsFocused()
            editor.assertIsNotFocused().assertTextEquals("")
            tag("composer_destination").focus().assertIsFocused()
            use.assertDoesNotExist()

            editor.focus().assertIsFocused()
            use.focus()
            use.assertIsFocused().press(Key.Enter)
            editor.assertIsFocused().assertTextEquals("Next step")
            use.assertDoesNotExist()
            onIdle { assertNull(model.uiState.value.entry(target).pending) }
        }
    }

    @Test
    fun conversationHostDrivesStopFollowupChangeModelAndSuspendsActiveEditorWhileCovered() {
        val host = FakeComposerConversationHost()
        val controls = FakeComposerModelControls(label = "GPT Test")
        val picker = FakeComposerDestinationPicker()
        withDraftComposer { model ->
            openComposer(model) {
                ChatComposerField(
                    model,
                    target,
                    modelControls = controls,
                    destinationPicker = picker,
                    conversationHost = host,
                )
            }
            waitMainIdle {
                host.activeEditor?.invoke() === model && model.uiState.value.journal != null
            }

            compose.runOnIdle { host.canStop = true }
            desc(str(R.string.controls_stop)).assertIsDisplayed().assertIsEnabled().performClick()
            assertEquals(1, host.stopCalls)

            compose.runOnIdle { host.stopping = true }
            node(
                    hasContentDescription(str(R.string.controls_stop)) and
                        hasStateDescription(str(R.string.composer_stopping)),
                )
                .assertIsNotEnabled()

            compose.runOnIdle {
                host.canStop = false
                host.stopping = false
                host.followup = "Next step"
            }
            desc(str(R.string.composer_accept_followup)).assertDoesNotExist()
            tag("message_input").performClick()
            desc(str(R.string.composer_accept_followup)).assertIsDisplayed().assertIsEnabled()

            // changeModel opens the model page and suspends activeEditor while covered.
            compose.runOnIdle { checkNotNull(host.changeModel).invoke() }
            waitExists(hasTestTag("fake-model-page"))
            assertNull(host.activeEditor?.invoke())
            node(hasContentDescription(str(UiR.string.okou_back)) and inTag("model-picker"))
                .performClick()
            waitGone(hasTestTag("model-picker"))
            waitMainIdle { host.activeEditor?.invoke() === model }

            // Destination picker also suspends activeEditor while open and restores it on dismiss.
            tag("composer_destination").performClick()
            waitExists(hasTestTag("fake-destination-overlay"))
            assertNull(host.activeEditor?.invoke())
            tag("fake-destination-dismiss").performClick()
            waitMainIdle { host.activeEditor?.invoke() === model }
            assertSame(model, host.activeEditor?.invoke())
        }
    }
}
