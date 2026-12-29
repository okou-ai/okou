package ai.okou.android.chat

import ai.okou.android.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.unit.width
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w412dp-h892dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class StructuredUserMessageLayoutTest : ActivityComposeFixture() {
    private val artifactId = "12345678-1234-4234-8234-123456789abc"
    private val projectId = "22222222-2222-4222-8222-222222222222"
    private val originRunId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"

    @Test
    fun forwardedNoteExposesItsOwnLinksAndKeepsTheUrlTitleBoundUnderFind() {
        val urlTitle = "https://example.test/spec"
        val url = "https://example.org/docs"
        val entry =
            entry(
                """{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","runId":"$originRunId","titleSnapshot":"Release review"}""",
                feedbackPart(
                    "Ship checklist",
                    noteParts =
                        listOf(
                                textPart("Check $url。"),
                                artifactPart(urlTitle),
                                textPart(" with "),
                                """{"type":"project","projectId":"$projectId","nameSnapshot":"Android"}""",
                            )
                            .joinToString(","),
                ),
                textPart("Follow up on "),
                """{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","titleSnapshot":"Triage"}""",
                voicePart(),
            )
        val target = ConversationFindTarget(entry.message.id, null, initiallyHighlighted = true)
        val highlight = ConversationFindHighlight(target, reveal = null)
        val opened = mutableListOf<ConversationLink>()
        val artifacts = mutableListOf<String>()
        val actions =
            UserMessageActions(
                ConversationActionContext(CHAT_PERSONAL),
                triggerLinks({ true }) { opened += it },
                testArtifactActions { id, _ -> artifacts += id }.toConversationPresentation(),
            ) {
                true
            }
        compose.setOkouContent {
            ConversationMessageRow(entry, findHighlight = highlight, userActions = actions)
        }

        assertDisplayedTexts("Forwarded from “Release review”", "Ship checklist")
        unmergedTag("voice-clip").assertIsDisplayed()
        val note = rawText("Check $url。Artifact $urlTitle with Project Android").assertIsDisplayed()
        val spoken = note.fetchSemanticsNode().config[SemanticsProperties.Text].first()
        val links = spoken.getLinkAnnotations(0, spoken.length)
        val expected = listOf(url, "Artifact $urlTitle", "Project Android")
        assertEquals(expected, links.map { spoken.text.substring(it.start, it.end) })
        assertTrue(opened.isEmpty() && artifacts.isEmpty())
        onIdle {
            for (range in links) checkNotNull(range.item.linkInteractionListener)
                .onClick(range.item)
        }
        assertEquals(listOf(artifactId), artifacts)
        assertEquals(conversationLink(url), opened.first())
        assertEquals("/projects/$projectId", (opened[1] as ConversationLink.Web).url.encodedPath)
        val body = rawText("Follow up on Chat Triage")
        val layout = body.textLayoutResult()
        val point = layout.getBoundingBox(layout.layoutInput.text.text.indexOf("Triage")).center
        body.performTouchInput { click(point) }
        assertEquals(ConversationLink.Chat(CHAT_IN_PROJECT, null), opened.last())
    }

    @Test
    fun bodyAndFeedbackArtifactTitlesStayLiteralWithoutAPreviewHost() {
        val title = "https://example.test/report"
        val noteTitle = "**Report** [final](https://example.test/final)"
        val attachment = artifactPart(title)
        val entry =
            entry(attachment, feedbackPart("Quoted passage", noteParts = artifactPart(noteTitle)))
        val context = ConversationActionContext(CHAT_PERSONAL)
        val actions = UserMessageActions(context, triggerLinks({ true }), artifacts = null) { true }
        compose.setOkouContent { ConversationMessageRow(entry, userActions = actions) }
        for (label in listOf("Artifact $title", "Quoted passage", "Artifact $noteTitle")) {
            val text =
                rawText(label)
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
                    .config[SemanticsProperties.Text]
                    .first()
            assertTrue(text.getLinkAnnotations(0, text.length).isEmpty())
        }
    }

    private fun setMessage(vararg parts: String) = setMessage(entry(*parts))

    private fun setMessage(
        entry: ConversationMessage,
        findHighlight: ConversationFindHighlight? = null,
        rtl: Boolean = false,
    ) = compose.setOkouContent {
        val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
        CompositionLocalProvider(
            LocalLayoutDirection provides direction,
            LocalConversationVisualizationSummary provides
                ConversationVisualizationFormatter { it.summary() },
        ) {
            ConversationMessageRow(entry, findHighlight = findHighlight)
        }
    }

    private fun assertDisplayedTexts(vararg labels: String) = labels.forEach {
        rawText(it).assertIsDisplayed()
    }

    private fun triggerLinks(available: () -> Boolean, onOpen: (ConversationLink) -> Unit = {}) =
        testLinkActions(canOpenTrigger = { available() }) { link, _ -> onOpen(link) }

    private fun artifactPart(title: String) =
        """{"type":"artifact","artifactId":"$artifactId","titleSnapshot":${JsonPrimitive(title)}}"""

    private fun voicePart() = """{"type":"voice","clips":[{"fileId":"$projectId"}]}"""

    private fun feedbackPart(
        quote: String,
        note: String? = null,
        source: String? = null,
        noteParts: String = note?.let(::textPart).orEmpty(),
    ): String {
        val sourceField = source?.let { ""","source":$it""" }.orEmpty()
        return """{"type":"feedback","quote":${JsonPrimitive(quote)}$sourceField,"note":[$noteParts]}"""
    }
}

@Config(qualifiers = "en-rUS-w412dp-h892dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class TemplateMessageLayoutTest : ActivityComposeFixture() {
    private val weeklyReview =
        """{"type":"template","titleSnapshot":"Weekly Review","template":{"type":"presentation","selection":{"templateId":"deck:review","outputFormat":"pptx"}}}"""

    @Test
    fun multiwordTemplateMovesTogetherWhenItFitsOnAFreshLine() {
        val message = entry(textPart("Use this "), weeklyReview)
        compose.setOkouContent { Box(Modifier.width(328.dp)) { ConversationMessageRow(message) } }
        val layout = rawText("Use this Template Weekly Review").textLayoutResult()
        val rendered = layout.layoutInput.text
        val reference = rendered.spanStyles.single()
        val icon =
            (reference.start until reference.end).first { Character.isSpaceChar(rendered[it]) }
        assertEquals(2, layout.lineCount)
        assertEquals(1, layout.getLineForOffset(icon))
        assertEquals(1, layout.getLineForOffset(rendered.text.indexOf("Review")))
        assertEquals("Use this Weekly Review", rendered.withoutReferenceDecorations())
    }

    @Test
    fun templateOnlyBubbleStartsOnTheFirstLineAtDoubleFontScale() {
        val message = entry(weeklyReview)
        compose.setOkouContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f),
            ) {
                Box(Modifier.width(288.dp)) { ConversationMessageRow(message) }
            }
        }
        val layout = rawText("Template Weekly Review").textLayoutResult()
        val rendered = layout.layoutInput.text
        assertEquals(0, layout.getLineForOffset(rendered.text.indexOf("Template")))
        assertTrue(layout.lineCount > 1)
        assertEquals("Weekly Review", rendered.withoutReferenceDecorations())
    }
}

private fun ActivityComposeFixture.rawText(label: String, substring: Boolean = false) =
    text(label, substring = substring, useUnmergedTree = true)

private fun textPart(value: String) = """{"type":"text","text":${JsonPrimitive(value)}}"""

private fun entry(
    vararg parts: String,
    id: String = HISTORY_RUN,
    type: String = "input.prompt",
    run: String? = HISTORY_RUN,
    extraFields: String = "",
): ConversationMessage {
    val suffix = if (extraFields.isEmpty()) "}" else ",$extraFields}"
    val payload = """{"userMessage":{"version":1,"parts":[${parts.joinToString(",")}]}""" + suffix
    val event = testHistoryEvent(id, 1, type = type, run = run, payload = payload)
    return ConversationMessage(projectEvents(event).messages.single())
}
