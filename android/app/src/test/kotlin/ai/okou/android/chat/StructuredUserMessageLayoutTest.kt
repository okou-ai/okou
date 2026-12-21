package ai.okou.android.chat

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_RUN
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.historyEventWire
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import kotlinx.serialization.json.JsonPrimitive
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
                compose.activity.getString(R.string.voice_message),
                useUnmergedTree = true,
            )
            .assertIsDisplayed()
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
                androidx.compose.foundation.layout.Column {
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
