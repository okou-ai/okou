package ai.okou.android.chat

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_RUN
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.WORKFLOW_RELEASE
import ai.okou.android.historyEventWire
import ai.okou.android.textLayoutResult
import ai.okou.android.withKeyboardInput
import androidx.activity.ComponentActivity
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isNotFocusable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.width
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StructuredUserMessageLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val suggestionId = "a1111111-1111-4111-8111-111111111111"
    private val artifactId = "12345678-1234-4234-8234-123456789abc"
    private val projectId = "22222222-2222-4222-8222-222222222222"
    private val originRunId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"

    @Test
    fun suggestionFeedbackShowsSummaryAndUserNoteWithoutRawDiagnosticDump() {
        val rawQuote = "Raw agent diagnostic dump with internal line numbers 1283-1309."
        val title = "Fix image save permission recovery"
        val rationale = "Denied save permission should not restore on 404."
        val note = "Fix this with Option A"
        val context =
            """{"suggestionId":"$suggestionId","draftId":"$suggestionId","optionId":"custom","titleSnapshot":${JsonPrimitive(title)},"rationaleSnapshot":${JsonPrimitive(rationale)},"contextVersion":"v1","attachmentIds":[]}"""
        val entry =
            entry(
                """{"type":"additional_info","text":${JsonPrimitive("Okou suggestion context v1:\n$context")}}""",
                """{"type":"feedback","quote":${JsonPrimitive(rawQuote)},"note":[{"type":"text","text":${JsonPrimitive(note)}}]}""",
            )
        compose.setContent { OkouTheme { ConversationMessageRow(entry) } }

        val heading =
            compose.onNodeWithText("Suggestion", useUnmergedTree = true).assertIsDisplayed()
        val summary =
            compose
                .onNodeWithText("$title\n$rationale", useUnmergedTree = true)
                .assertIsDisplayed()
                .assertHasNoClickAction()
        val userNote = compose.onNodeWithText(note, useUnmergedTree = true).assertIsDisplayed()
        compose
            .onNodeWithText(rawQuote, substring = true, useUnmergedTree = true)
            .assertDoesNotExist()

        assertTrue(
            heading.getUnclippedBoundsInRoot().bottom <= summary.getUnclippedBoundsInRoot().top,
        )
        assertTrue(
            summary.getUnclippedBoundsInRoot().bottom <= userNote.getUnclippedBoundsInRoot().top,
        )
    }

    @Test
    fun multiQuoteAndDistinctSourceGroupsRenderMatchingLocalizedHeadingsAndNotes() {
        val entry =
            entry(
                """{"type":"feedback","quote":"First reply line","note":[{"type":"text","text":"First note"}]}""",
                """{"type":"feedback","quote":"Second reply line","note":[{"type":"text","text":"Second note"}]}""",
                """{"type":"feedback","quote":"Spec excerpt","source":{"type":"artifact","fileId":"f-1","filenameSnapshot":"plan.md"},"note":[{"type":"text","text":"Tighten scope"}]}""",
                """{"type":"feedback","quote":"Draft sentence","source":{"type":"mail","id":"m-1","status":"draft"},"note":[]}""",
                """{"type":"feedback","quote":"Sent sentence","source":{"type":"mail","id":"m-2","status":"sent","sentId":"s-2"},"note":[]}""",
            )
        compose.setContent { OkouTheme { ConversationMessageRow(entry) } }

        compose
            .onNodeWithText("Quoted 2 parts of your reply", useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onNodeWithText("First reply line", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("First note", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Second reply line", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Second note", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Quoted from plan.md", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Spec excerpt", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Tighten scope", useUnmergedTree = true).assertIsDisplayed()
        compose
            .onNodeWithText("Quoted from an email draft", useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onNodeWithText("Draft sentence", useUnmergedTree = true).assertIsDisplayed()
        compose
            .onNodeWithText("Quoted from a sent email", useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onNodeWithText("Sent sentence", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun forwardedChatQuoteAndInlineReferencesMergeWithoutClickActions() {
        val urlTitle = "https://example.test/spec"
        val entry =
            entry(
                """{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","runId":"$originRunId","titleSnapshot":"Release review"}""",
                """{"type":"feedback","quote":"Ship checklist","note":[{"type":"text","text":"Check "},{"type":"artifact","artifactId":"$artifactId","titleSnapshot":${JsonPrimitive(urlTitle)}},{"type":"text","text":" with "},{"type":"project","projectId":"$projectId","nameSnapshot":"Android"}]}""",
                """{"type":"text","text":"Follow up on "}""",
                """{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","titleSnapshot":"Triage"}""",
                """{"type":"voice","clips":[{"fileId":"$projectId"}]}""",
            )
        val highlight =
            ConversationFindHighlight(
                ConversationFindTarget(entry.message.id, null, initiallyHighlighted = true),
                reveal = null,
            )
        compose.setContent {
            OkouTheme { ConversationMessageRow(entry, findHighlight = highlight) }
        }

        compose
            .onNodeWithText("Forwarded from “Release review”", useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onNodeWithText("Ship checklist", useUnmergedTree = true).assertIsDisplayed()
        compose
            .onNodeWithText("Check $urlTitle with Android", useUnmergedTree = true)
            .assertIsDisplayed()
            .assertHasNoClickAction()
        compose
            .onNodeWithText("Follow up on Triage", useUnmergedTree = true)
            .assertIsDisplayed()
            .assertHasNoClickAction()
        compose
            .onNodeWithText(
                compose.activity.getString(R.string.voice_short),
                useUnmergedTree = true,
            )
            .assertIsDisplayed()
    }

    @Test
    fun mixedVoiceAndTextKeepSeparateTargetsAtLargeFontScale() {
        val entry =
            entry(
                """{"type":"voice","clips":[{"fileId":"$projectId"}]}""",
                """{"type":"text","text":"Meeting notes"}""",
            )
        compose.setContent {
            val density = Density(LocalDensity.current.density, fontScale = 2f)
            CompositionLocalProvider(LocalDensity provides density) {
                OkouTheme {
                    Box(Modifier.width(320.dp).padding(horizontal = 24.dp)) {
                        ConversationMessageRow(entry)
                    }
                }
            }
        }
        val voice = compose.onNodeWithText("Voice").assertIsDisplayed().assert(hasClickAction())
        val text =
            compose.onNodeWithText("Meeting notes").assertIsDisplayed().assertHasNoClickAction()
        val bounds = voice.getUnclippedBoundsInRoot()
        assertTrue(bounds.height >= 48.dp)
        assertTrue(bounds.width <= 200.dp)
        assertTrue(bounds.bottom <= text.getUnclippedBoundsInRoot().top)
    }

    @Test
    fun interveningAttachmentsStayGroupedAndInlineInRtl() {
        val entry =
            entry(
                """{"type":"feedback","quote":"One","note":[]}""",
                """{"type":"file","fileId":"f-1","filenameSnapshot":"notes.txt","contentType":"text/plain"}""",
                """{"type":"feedback","quote":"Two","note":[]}""",
                """{"type":"text","text":"See "}""",
                """{"type":"file","fileId":"f-2","filenameSnapshot":"extra.txt","contentType":"text/plain"}""",
                """{"type":"artifact","artifactId":"$artifactId","titleSnapshot":"Spec"}""",
            )
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                OkouTheme { ConversationMessageRow(entry) }
            }
        }

        compose
            .onNodeWithText("Quoted 2 parts of your reply", useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onNodeWithText("One", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Two", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("See Spec", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun shortMultiQuoteGroupStaysCompactAloneAndExpandsWithWiderContent() {
        val compact =
            entry(
                """{"type":"feedback","quote":"One","note":[]}""",
                """{"type":"feedback","quote":"Two","note":[]}""",
            )
        val withWiderText =
            entry(
                """{"type":"feedback","quote":"One","note":[]}""",
                """{"type":"feedback","quote":"Two","note":[]}""",
                """{"type":"text","text":"Combine both quoted items into the updated summary section below."}""",
            )
        compose.setContent {
            OkouTheme {
                Column {
                    ConversationMessageRow(compact)
                    ConversationMessageRow(
                        ConversationMessage(withWiderText.message.copy(id = "wider-bubble")),
                    )
                }
            }
        }

        val compactWidth =
            compose
                .onNodeWithTag("message_body_${compact.message.id}")
                .getUnclippedBoundsInRoot()
                .width
        val widerWidth =
            compose.onNodeWithTag("message_body_wider-bubble").getUnclippedBoundsInRoot().width
        assertTrue(compactWidth < 260.dp)
        assertTrue(widerWidth > 280.dp)
    }

    @Test
    fun rejectedUserMessageOmitsErrorMarkerAndKeepsNotSentIndicator() {
        val event =
            HistoryEvent.decode(
                historyEventWire(
                    HISTORY_RUN,
                    1,
                    type = "input.rejected",
                    run = null,
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Hello"}]},"error":"insufficient_credits"}""",
                ),
            )
        val transcript =
            projectHistory(
                HistoryCheckpoint(
                    CHAT_PERSONAL,
                    listOf(event),
                    HistoryCursor(event.id, event.seqId),
                ),
            )
        val entry = ConversationMessage(transcript.messages.single())
        compose.setContent { OkouTheme { ConversationMessageRow(entry) } }

        compose.onNodeWithText("Hello", useUnmergedTree = true).assertIsDisplayed()
        compose
            .onNodeWithText("insufficient_credits", substring = true, useUnmergedTree = true)
            .assertDoesNotExist()
        compose
            .onNodeWithTag("message_delivery_indicator", useUnmergedTree = true)
            .assertIsDisplayed()
        compose
            .onNode(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    compose.activity.getString(R.string.history_rejected),
                ),
                useUnmergedTree = true,
            )
            .assertIsDisplayed()
    }

    @Test
    fun bodyAndFeedbackArtifactTitlesRenderLiterallyWithoutNavigation() {
        val title = "https://example.test/report"
        val noteTitle = "**Report** [final](https://example.test/final)"
        val artifact =
            """{"type":"artifact","artifactId":"$artifactId","titleSnapshot":${JsonPrimitive(title)}}"""
        val noteArtifact =
            """{"type":"artifact","artifactId":"$artifactId","titleSnapshot":${JsonPrimitive(noteTitle)}}"""
        val feedback = """{"type":"feedback","quote":"Quoted passage","note":[$noteArtifact]}"""
        val entry = entry(artifact, feedback)
        compose.setContent { OkouTheme { ConversationMessageRow(entry) } }

        for (text in listOf(title, "Quoted passage", noteTitle)) {
            compose
                .onNodeWithText(text, useUnmergedTree = true)
                .assertIsDisplayed()
                .assertHasNoClickAction()
        }
    }

    @Test
    fun triggerSourceExtendsIntoTheEndGutterAndRetainsFullText() {
        val title = "Release checklist with a long name that must fit beside the source icons"
        val body =
            "A new email arrived with subject \"This full subject remains accessible even when its line is too long\"."
        val id = HISTORY_RUN
        val entry = workflowTriggerMessage(id, title, body)
        val available = mutableStateOf(true)
        var opened: ConversationLink? = null
        compose.setContent {
            OkouTheme {
                LazyColumn(
                    Modifier.width(412.dp),
                    contentPadding = PaddingValues(horizontal = 24.dp),
                ) {
                    item {
                        ConversationMessageRow(
                            entry,
                            links =
                                ConversationLinkActions(
                                    open = { link, _ -> opened = link },
                                    restoreKey = null,
                                    restored = {},
                                    canOpenTrigger = { available.value },
                                ),
                        )
                    }
                }
            }
        }
        val sourceTag = "trigger_source_$id"
        val source = compose.onNodeWithTag(sourceTag)
        val bubble = compose.onNodeWithTag("message_body_$id")
        val sourceBounds = source.getUnclippedBoundsInRoot()
        val bubbleBounds = bubble.getUnclippedBoundsInRoot()
        assertEquals(bubbleBounds.right + 8.dp, sourceBounds.right)
        assertEquals(8.dp, bubbleBounds.top - sourceBounds.bottom)
        val messageBounds = compose.onNodeWithTag("message_$id").getUnclippedBoundsInRoot()
        val cap = messageBounds.width * .85f + 1.dp
        assertTrue(sourceBounds.left >= messageBounds.right - cap)
        assertTrue(sourceBounds.width <= cap + 8.dp)
        assertTrue(bubbleBounds.width <= cap)
        source.assertTouchHeightIsEqualTo(48.dp)
        val label = "Event trigger · $title"
        val labelBounds =
            compose.onNodeWithText(label, useUnmergedTree = true).getUnclippedBoundsInRoot()
        // Leading 8dp action padding + 16dp icon + 8dp gap = 32dp; trailing 8dp gap + 16dp chevron
        // = 24dp.
        assertEquals(32.dp, labelBounds.left - sourceBounds.left)
        assertEquals(24.dp, bubbleBounds.right - labelBounds.right)
        for (text in listOf(label, body)) {
            val layout = compose.onNodeWithText(text, useUnmergedTree = true).textLayoutResult()
            assertEquals(1, layout.lineCount)
            assertTrue(layout.isLineEllipsized(0))
            assertEquals(if (text == label) 14.sp else 16.sp, layout.layoutInput.style.fontSize)
            assertEquals(if (text == label) 20.sp else 24.sp, layout.layoutInput.style.lineHeight)
        }
        source.performTouchInput { down(Offset(right - 2f, centerY)) }
        compose.runOnIdle { assertEquals(null, opened) }
        source.performTouchInput { cancel() }
        compose.runOnIdle { assertEquals(null, opened) }
        source.performTouchInput {
            down(Offset(right - 2f, centerY))
            up()
        }
        compose.runOnIdle {
            assertEquals(ConversationLink.Workflow(WORKFLOW_RELEASE), opened)
            available.value = false
        }
        compose.onNode(hasTestTag(sourceTag) and hasClickAction()).assertDoesNotExist()
        val staticBounds = source.getUnclippedBoundsInRoot()
        assertEquals(bubbleBounds.right, staticBounds.right)
        assertTrue(staticBounds.height in 28.dp..47.dp)
        compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun triggerSourceMirrorsEndGutterExtensionInRtl() {
        val id = HISTORY_RUN
        val title = "Release checklist"
        val entry = workflowTriggerMessage(id, title, "This workflow started on schedule.")
        val available = mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                OkouTheme {
                    LazyColumn(
                        Modifier.width(412.dp),
                        contentPadding = PaddingValues(horizontal = 24.dp),
                    ) {
                        item {
                            ConversationMessageRow(
                                entry,
                                links =
                                    ConversationLinkActions(
                                        open = { _, _ -> },
                                        restoreKey = null,
                                        restored = {},
                                        canOpenTrigger = { available.value },
                                    ),
                            )
                        }
                    }
                }
            }
        }
        val source = compose.onNodeWithTag("trigger_source_$id")
        val bubble = compose.onNodeWithTag("message_body_$id")
        val sourceBounds = source.getUnclippedBoundsInRoot()
        val bubbleBounds = bubble.getUnclippedBoundsInRoot()
        assertEquals(bubbleBounds.left - 8.dp, sourceBounds.left)
        val label = "Scheduled trigger · $title"
        val labelBounds =
            compose.onNodeWithText(label, useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertEquals(32.dp, sourceBounds.right - labelBounds.right)
        assertEquals(24.dp, labelBounds.left - bubbleBounds.left)

        compose.runOnIdle { available.value = false }
        val staticBounds = source.getUnclippedBoundsInRoot()
        assertEquals(bubbleBounds.left, staticBounds.left)
    }

    @Test
    fun focusedTriggerRetainsFocusWhenBecomingUnavailableWithoutGrabbingUnfocusedTrigger() =
        compose.withKeyboardInput {
            val focusedId = HISTORY_RUN
            val unfocusedId = "22222222-2222-4222-8222-222222222222"
            val focusedEntry = workflowTriggerMessage(focusedId, "First", "First body")
            val unfocusedEntry = workflowTriggerMessage(unfocusedId, "Second", "Second body")
            val available = mutableStateOf(true)
            compose.setContent {
                OkouTheme {
                    Column(Modifier.width(412.dp).padding(horizontal = 24.dp)) {
                        val links =
                            ConversationLinkActions(
                                open = { _, _ -> },
                                restoreKey = null,
                                restored = {},
                                canOpenTrigger = { available.value },
                            )
                        ConversationMessageRow(focusedEntry, links = links)
                        ConversationMessageRow(unfocusedEntry, links = links)
                        Box(Modifier.size(16.dp).focusable().testTag("other_focus"))
                    }
                }
            }
            val focusedTag = "trigger_source_$focusedId"
            val unfocusedTag = "trigger_source_$unfocusedId"
            val focusedNode = compose.onNodeWithTag(focusedTag)
            val unfocusedNode = compose.onNodeWithTag(unfocusedTag)
            focusedNode.performSemanticsAction(SemanticsActions.RequestFocus)
            focusedNode.assertIsFocused()
            unfocusedNode.assertIsNotFocused()

            compose.runOnIdle { available.value = false }
            compose.onNode(hasTestTag(focusedTag) and hasClickAction()).assertDoesNotExist()
            focusedNode.assertIsFocused()
            unfocusedNode.assert(isNotFocusable())

            compose
                .onNodeWithTag("other_focus")
                .performSemanticsAction(SemanticsActions.RequestFocus)
            compose.onNodeWithTag("other_focus").assertIsFocused()
            focusedNode.assert(isNotFocusable())
        }

    @Test
    fun narrowEndAlignedInlineActionAlignsContentToEndEdgeWithinMinimumTouchWidth() {
        compose.setContent {
            OkouTheme {
                Box(Modifier.width(200.dp).padding(horizontal = 24.dp)) {
                    Column(
                        Modifier.width(152.dp).testTag("end_column"),
                        horizontalAlignment = Alignment.End,
                    ) {
                        ConversationTextAction(
                            onClick = {},
                            modifier = Modifier.testTag("narrow_end_action"),
                            endAligned = true,
                        ) {
                            Box(Modifier.size(16.dp).testTag("narrow_content"))
                        }
                    }
                }
            }
        }
        val columnBounds = compose.onNodeWithTag("end_column").getUnclippedBoundsInRoot()
        val action = compose.onNodeWithTag("narrow_end_action")
        val actionBounds = action.getUnclippedBoundsInRoot()
        val contentBounds =
            compose
                .onNodeWithTag("narrow_content", useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
        action.assertHeightIsEqualTo(48.dp)
        assertEquals(48.dp, actionBounds.width)
        assertEquals(columnBounds.right + 8.dp, actionBounds.right)
        assertEquals(columnBounds.right, contentBounds.right)
    }

    private fun workflowTriggerMessage(
        id: String,
        title: String,
        body: String,
    ): ConversationMessage {
        val payload =
            """{"userMessage":{"version":1,"parts":[{"type":"automation","workflowId":"$WORKFLOW_RELEASE","workflowName":${JsonPrimitive(title)}},{"type":"text","text":${JsonPrimitive(body)}}]}}"""
        val event =
            HistoryEvent.decode(
                historyEventWire(id, 1, type = "input.automation", payload = payload),
            )
        val transcript =
            projectHistory(HistoryCheckpoint(CHAT_PERSONAL, listOf(event), HistoryCursor(id, 1)))
        return ConversationMessage(transcript.messages.single())
    }

    private fun entry(vararg parts: String): ConversationMessage {
        val event =
            HistoryEvent.decode(
                historyEventWire(
                    HISTORY_RUN,
                    1,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[${parts.joinToString(",")}]}}""",
                ),
            )
        val transcript =
            projectHistory(
                HistoryCheckpoint(
                    CHAT_PERSONAL,
                    listOf(event),
                    HistoryCursor(event.id, event.seqId),
                ),
            )
        return ConversationMessage(transcript.messages.single())
    }
}
