package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_RUN
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.historyEventWire
import ai.okou.android.resolvePalette
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h780dp", application = TestOkouApplication::class)
class ConversationShareMessageTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun assistantMarkdownPreservesReadableLabelsAndKeepsSelectionRowToggleable() {
        val markdown =
            """
            Read the [release notes](https://example.org/releases), <https://example.org/changelog>, [](https://example.org/docs), [previous thread](/chats/11111111-2222-3333-4444-555555555555), and [mail draft](/mail/drafts/draft-1).

            Artifacts: [Q1 deck](/artifacts/ab12cd34ef.pdf), [/artifacts/ab12cd34ef.pdf](/artifacts/ab12cd34ef.pdf), and [](/api/web/file-url?file_id=f1&filename=budget.xlsx).

            Visit www.example.org/#123456 or [email support](mailto:help@example.org). [Old Shell request](/computer-use/shell/authorize/22222222-2222-4222-8222-222222222222?callbackPrompt=Continue) and [Old Computer Use request](/computer-use/authorize/vm0_computer_use_authorization_request_${"A".repeat(43)}?callbackPrompt=Continue).

            Images: ![Release chart](https://example.org/chart.png), ![](https://example.org/photo.png), ![](/api/web/file-url?file_id=f2&filename=diagram.png), ![](/api/web/file-url?file_id=f3), ![](/artifacts/ab12cd34ef), ![](/artifacts/ab12cd34ef.png), ![](/artifacts/ab12cd34ef.pdf), ![](https://cdn.okou.io/artifacts/user_1/dir/hero.png), [![Architecture](https://example.org/arch.png)](https://example.org/specs), and [![](https://example.org/thumb.png)](https://example.org/specs).

            | Item | Target |
            | --- | --- |
            | Plan | [Spec](https://example.org/spec) |
            | Chart | ![Flow](https://example.org/flow.png) |

            > | Quoted | Link |
            > | --- | --- |
            > | Note | [Nested](https://example.org/nested) |

            Unsupported: [Script](javascript:alert(1)).
            """
                .trimIndent()
        val message =
            HistoryMessage(
                id = "reply-markdown",
                runId = "run-1",
                role = HistoryRole.Assistant,
                blocks = listOf(HistoryBlock(HistoryBlockKind.Text, markdown)),
                sourceSeqId = 2L,
            )
        var dark by mutableStateOf(false)
        var selected by mutableStateOf(false)

        compose.setContent {
            OkouTheme(dark = dark) {
                ConversationShareChoice(
                    message = message,
                    selected = selected,
                    onClick = { selected = !selected },
                )
            }
        }

        val linksLine =
            "Read the release notes, https://example.org/changelog, https://example.org/docs, previous thread, and mail draft."
        val artifactsLine = "Artifacts: Q1 deck, ab12cd34ef.pdf, and budget.xlsx."
        val contactLine =
            "Visit www.example.org/#123456 or email support. Old Shell request and Old Computer Use request."
        val imagesLine =
            "Images: Release chart, Image, diagram.png, Image, Image, Image, ab12cd34ef.pdf, hero.png, Architecture, and Image."
        val unsupportedLine = "Unsupported: Script (javascript:alert(1))."

        for (expected in
            listOf(linksLine, artifactsLine, contactLine, imagesLine, unsupportedLine)) {
            val node = compose.onNodeWithText(expected, useUnmergedTree = true).assertIsDisplayed()
            val text = textLayout(node).layoutInput.text
            assertTrue(
                "Expected no link annotations on read-only share text: $expected",
                text.getLinkAnnotations(0, text.length).isEmpty(),
            )
            assertTrue(
                "Expected no conversation link annotations on read-only share text: $expected",
                text.getStringAnnotations(ConversationLinkAnnotation, 0, text.length).isEmpty(),
            )
            assertTrue(
                "Expected no artifact annotations on read-only share text: $expected",
                text.getStringAnnotations("artifact", 0, text.length).isEmpty(),
            )
        }
        compose.onNodeWithText("Spec", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Flow", useUnmergedTree = true).assertIsDisplayed()
        compose
            .onNodeWithContentDescription("Copy table", useUnmergedTree = true)
            .assertDoesNotExist()
        compose
            .onNodeWithTag("conversation_markdown_quote", useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onNodeWithText("Note", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Nested", useUnmergedTree = true).assertIsDisplayed()
        compose
            .onNodeWithText("(https://example.org/", substring = true, useUnmergedTree = true)
            .assertDoesNotExist()
        compose
            .onNodeWithText("[https://example.org/", substring = true, useUnmergedTree = true)
            .assertDoesNotExist()
        compose
            .onNodeWithText("(/artifacts/", substring = true, useUnmergedTree = true)
            .assertDoesNotExist()
        compose
            .onNodeWithText("(/chats/", substring = true, useUnmergedTree = true)
            .assertDoesNotExist()
        compose
            .onNodeWithText("(/mail/", substring = true, useUnmergedTree = true)
            .assertDoesNotExist()

        fun assertAssistantForeground(isDark: Boolean, isSelected: Boolean) {
            val palette = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = isDark)
            val expected = if (isSelected) palette.onSecondaryContainer else palette.onSurface
            assertEquals(
                expected,
                textLayout(compose.onNodeWithText(linksLine, useUnmergedTree = true))
                    .layoutInput
                    .style
                    .color,
            )
        }

        val row = compose.onNodeWithTag("conversation_share_choice_reply-markdown")
        row.assertIsOff()
        assertAssistantForeground(isDark = false, isSelected = false)
        compose.onNodeWithText(linksLine, useUnmergedTree = true).performClick()
        row.assertIsOn()
        assertAssistantForeground(isDark = false, isSelected = true)
        compose.runOnIdle { dark = true }
        assertAssistantForeground(isDark = true, isSelected = true)
        compose.onNodeWithText("Spec", useUnmergedTree = true).performClick()
        row.assertIsOff()
        assertAssistantForeground(isDark = true, isSelected = false)
        compose.onNodeWithText(imagesLine, useUnmergedTree = true).performClick()
        row.assertIsOn()
    }

    @Test
    fun assistantMultiBlockMessageRendersDistinctBlocksAttachmentsAndReferenceFallback() {
        val message =
            HistoryMessage(
                id = "reply-multi",
                runId = "run-2",
                role = HistoryRole.Assistant,
                blocks =
                    listOf(
                        HistoryBlock(
                            HistoryBlockKind.Text,
                            "First [update](https://example.org/one).",
                        ),
                        HistoryBlock(
                            HistoryBlockKind.Text,
                            "Second [update](https://example.org/two).",
                        ),
                        HistoryBlock(HistoryBlockKind.Attachment, "", title = "summary.pdf"),
                        HistoryBlock(HistoryBlockKind.Attachment, "", title = "   "),
                        HistoryBlock(HistoryBlockKind.Reference, "", title = "Design doc"),
                        HistoryBlock(HistoryBlockKind.Reference, "", title = null),
                        HistoryBlock(HistoryBlockKind.Error, "Hidden error"),
                        HistoryBlock(HistoryBlockKind.Unsupported, "Hidden unsupported"),
                    ),
                sourceSeqId = 4L,
            )

        compose.setContent { OkouTheme(dark = false) { ConversationShareMessage(message) } }

        val palette = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
        compose.onNodeWithText("First update.").assertIsDisplayed()
        compose.onNodeWithText("Second update.").assertIsDisplayed()
        val attachment = textLayout(compose.onNodeWithText("summary.pdf").assertIsDisplayed())
        assertEquals(palette.onSurfaceVariant, attachment.layoutInput.style.color)
        assertEquals(14.sp, attachment.layoutInput.style.fontSize)

        val titledRef = textLayout(compose.onNodeWithText("Design doc").assertIsDisplayed())
        assertEquals(palette.onSurfaceVariant, titledRef.layoutInput.style.color)
        assertEquals(12.sp, titledRef.layoutInput.style.fontSize)

        val fallbackRef = textLayout(compose.onNodeWithText("Reference").assertIsDisplayed())
        assertEquals(palette.onSurfaceVariant, fallbackRef.layoutInput.style.color)
        assertEquals(12.sp, fallbackRef.layoutInput.style.fontSize)

        compose.onNodeWithText("Hidden error").assertDoesNotExist()
        compose.onNodeWithText("Hidden unsupported").assertDoesNotExist()
    }

    @Test
    fun userMessageReusesInlineReferencesStandaloneFallbackTriggersAndAttachments() {
        val inlineMessage =
            HistoryMessage(
                id = "user-inline",
                runId = "run-3",
                role = HistoryRole.User,
                blocks =
                    listOf(
                        HistoryBlock(HistoryBlockKind.Text, "Review "),
                        HistoryBlock(
                            HistoryBlockKind.Reference,
                            "",
                            title = "spec.md",
                            inlineReference = HistoryInlineReference.Title,
                        ),
                        HistoryBlock(HistoryBlockKind.Text, " before release"),
                        HistoryBlock(HistoryBlockKind.Reference, "", title = null),
                        HistoryBlock(HistoryBlockKind.Attachment, "", title = "brief.pdf"),
                    ),
                sourceSeqId = 5L,
            )
        val triggerMessage =
            HistoryMessage(
                id = "user-trigger",
                runId = "run-4",
                role = HistoryRole.User,
                blocks =
                    listOf(
                        HistoryBlock(
                            HistoryBlockKind.Text,
                            HistoryTriggerTemplate.Scheduled.wireText,
                        ),
                    ),
                sourceSeqId = 6L,
                trigger =
                    HistoryTrigger(
                        origin =
                            HistoryTriggerOrigin.Workflow(
                                name = "Daily Check",
                                workflowId = "wf-1",
                                kind = WorkflowTriggerKind.Scheduled,
                            ),
                        singleLine = true,
                        template = HistoryTriggerTemplate.Scheduled,
                    ),
            )
        val attachmentOnlyMessage =
            HistoryMessage(
                id = "user-attachment-only",
                runId = "run-5",
                role = HistoryRole.User,
                blocks = listOf(HistoryBlock(HistoryBlockKind.Attachment, "", title = "deck.pptx")),
                sourceSeqId = 7L,
            )

        compose.setContent {
            OkouTheme(dark = false) {
                Column {
                    ConversationShareMessage(inlineMessage)
                    ConversationShareMessage(triggerMessage)
                    ConversationShareMessage(attachmentOnlyMessage)
                }
            }
        }

        val palette = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
        compose.onNodeWithText("Review spec.md before release").assertIsDisplayed()
        compose.onNodeWithText("spec.md").assertDoesNotExist()

        val fallbackRef = textLayout(compose.onNodeWithText("Reference").assertIsDisplayed())
        assertEquals(palette.onSurfaceVariant, fallbackRef.layoutInput.style.color)
        assertEquals(12.sp, fallbackRef.layoutInput.style.fontSize)

        val attachment = textLayout(compose.onNodeWithText("brief.pdf").assertIsDisplayed())
        assertEquals(palette.onSurfaceVariant, attachment.layoutInput.style.color)
        assertEquals(14.sp, attachment.layoutInput.style.fontSize)

        val triggerLayout =
            textLayout(compose.onNodeWithText("Scheduled run started.").assertIsDisplayed())
        assertEquals(1, triggerLayout.lineCount)
        compose.onNodeWithText(HistoryTriggerTemplate.Scheduled.wireText).assertDoesNotExist()

        compose.onNodeWithText("deck.pptx").assertIsDisplayed()
    }

    @Test
    fun sharedFeedbackOmitsPrivateSourceAndAdaptsSelectionColors() {
        val message =
            HistoryMessage(
                id = "user-feedback",
                runId = "run-6",
                role = HistoryRole.User,
                blocks =
                    listOf(
                        HistoryBlock(
                            HistoryBlockKind.Feedback,
                            "",
                            feedback =
                                HistoryFeedback(
                                    quote = "Ship on Tuesday.",
                                    source = HistoryFeedbackSource.Artifact("f1", "launch-plan.md"),
                                    note =
                                        listOf(
                                            HistoryBlock(HistoryBlockKind.Text, "Check "),
                                            HistoryBlock(
                                                HistoryBlockKind.Reference,
                                                "",
                                                title = "checklist.md",
                                                inlineReference = HistoryInlineReference.Title,
                                            ),
                                            HistoryBlock(HistoryBlockKind.Text, " first."),
                                        ),
                                ),
                        ),
                        HistoryBlock(
                            HistoryBlockKind.Feedback,
                            "",
                            feedback =
                                HistoryFeedback(
                                    quote = "Confirm rollback owner.",
                                    source = HistoryFeedbackSource.Artifact("f1", "launch-plan.md"),
                                    note =
                                        listOf(
                                            HistoryBlock(
                                                HistoryBlockKind.Text,
                                                "Assign to release lead.",
                                            ),
                                        ),
                                ),
                        ),
                    ),
                sourceSeqId = 8L,
            )

        var dark by mutableStateOf(false)
        var selected by mutableStateOf(false)

        compose.setContent {
            OkouTheme(dark = dark) {
                ConversationShareChoice(
                    message = message,
                    selected = selected,
                    onClick = { selected = !selected },
                )
            }
        }

        fun assertHierarchyAndColors(isDark: Boolean, isSelected: Boolean) {
            val palette = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = isDark)
            val expectedForeground =
                if (isSelected) palette.onSecondaryContainer else palette.onSurface
            val expectedMuted =
                if (isSelected) palette.onSecondaryContainer else palette.onSurfaceVariant

            compose
                .onNodeWithText("launch-plan.md", substring = true, useUnmergedTree = true)
                .assertDoesNotExist()

            val quote =
                textLayout(
                    compose
                        .onNodeWithText("Ship on Tuesday.", useUnmergedTree = true)
                        .assertIsDisplayed(),
                )
            assertEquals(14.sp, quote.layoutInput.style.fontSize)
            assertEquals(expectedMuted, quote.layoutInput.style.color)

            val note =
                textLayout(
                    compose
                        .onNodeWithText("Check checklist.md first.", useUnmergedTree = true)
                        .assertIsDisplayed(),
                )
            assertEquals(16.sp, note.layoutInput.style.fontSize)
            assertEquals(expectedForeground, note.layoutInput.style.color)
            compose
                .onNodeWithText("Assign to release lead.", useUnmergedTree = true)
                .assertIsDisplayed()
        }

        val row = compose.onNodeWithTag("conversation_share_choice_user-feedback")
        row.assertIsOff()
        assertHierarchyAndColors(isDark = false, isSelected = false)

        // Tapping the quoted feedback toggles the whole row rather than being consumed.
        compose.onNodeWithText("Ship on Tuesday.", useUnmergedTree = true).performClick()
        row.assertIsOn()
        assertHierarchyAndColors(isDark = false, isSelected = true)

        compose.runOnIdle { dark = true }
        assertHierarchyAndColors(isDark = true, isSelected = true)

        compose.runOnIdle { selected = false }
        row.assertIsOff()
        assertHierarchyAndColors(isDark = true, isSelected = false)
    }

    @Test
    fun shareUsesPublicSuggestionAndAnnotatedImageWithoutChangingTheChat() {
        val context =
            """{"suggestionId":"$CHAT_PERSONAL","draftId":"$HISTORY_RUN","optionId":"custom","titleSnapshot":"Review plan","rationaleSnapshot":"Before publishing","contextVersion":"active","attachmentIds":[]}"""
        val metadata = JsonPrimitive("Okou suggestion context v1:\n$context")
        val file =
            """{"type":"file","fileId":"original","filenameSnapshot":"plan.v2.jpg","contentType":"image/jpeg","annotatedFileId":"marked","annotations":{"marks":[{"id":"hide","shape":"redact","rect":{"x":0.1,"y":0.2,"width":0.3,"height":0.4}}]}}"""
        val note =
            """{"type":"workspace_skill","workspaceId":"$CHAT_PERSONAL","name":"review","scope":"personal","path":"private/SKILL.md"}"""
        val document =
            Json.parseToJsonElement(
                """{"version":1,"parts":[{"type":"additional_info","text":$metadata},$file,{"type":"feedback","quote":"Original quote","note":[$note]}]}""",
            )
        val blocks = projectUserMessageBlocks(document)
        val message = HistoryMessage("input", HISTORY_RUN, HistoryRole.User, blocks)
        assertEquals("Original quote\n/review\nplan.v2.jpg", blocks.userSummaryText())
        assertEquals("original", blocks.first().attachment?.id)
        assertFalse(message.hasIncompleteSharePreview())
        var selecting by mutableStateOf(true)
        compose.setContent {
            OkouTheme {
                if (selecting) ConversationShareChoice(message, false, { selecting = false })
                else ConversationShareMessage(message)
            }
        }
        fun checkContent() {
            for (label in
                listOf("Review plan\nBefore publishing", "/review", "plan.v2.annotated.png")) {
                compose
                    .onNodeWithText(label, useUnmergedTree = true)
                    .assertIsDisplayed()
                    .assertHasNoClickAction()
            }
            for (privateValue in
                listOf("Original quote", "plan.v2.jpg", "marked", "redact", "private/SKILL.md")) {
                compose
                    .onNodeWithText(privateValue, substring = true, useUnmergedTree = true)
                    .assertDoesNotExist()
            }
        }
        checkContent()
        compose.onNodeWithTag("conversation_share_choice_input").performClick()
        checkContent()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h780dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun shareShowsTheEntireTriggerAndOnlyTheWorkflowNameUsedInTheSnapshot() {
        fun trigger(name: String, body: String): HistoryMessage {
            val payload =
                """{"userMessage":{"version":1,"parts":[$body,{"type":"automation","workflowName":"$name"}]}}"""
            val event =
                HistoryEvent.decode(
                    historyEventWire(HISTORY_RUN, 1, type = "input.automation", payload = payload),
                )
            val history =
                projectHistory(
                    HistoryCheckpoint(CHAT_PERSONAL, listOf(event), HistoryCursor(event.id, 1)),
                )
            return history.messages.single()
        }
        val subject =
            """A new email arrived from team@example.test with subject "December planning and review for the launch of the new project - private budget"."""
        val mail = trigger("Private source", """{"type":"text","text":${JsonPrimitive(subject)}}""")
        val attachment =
            trigger(
                "Weekly report",
                """{"type":"file","fileId":"f1","filenameSnapshot":"brief.pdf","contentType":"application/pdf"}""",
            )
        compose.setContent {
            OkouTheme {
                Column {
                    ConversationShareChoice(mail, selected = true, onClick = {})
                    ConversationShareMessage(attachment)
                }
            }
        }
        val text = compose.onNodeWithText(subject, useUnmergedTree = true).assertIsDisplayed()
        val layout = textLayout(text.assertHasNoClickAction())
        assertTrue(layout.lineCount > 1)
        assertFalse(layout.hasVisualOverflow)
        compose
            .onNodeWithText("Private source", substring = true, useUnmergedTree = true)
            .assertDoesNotExist()
        compose.onNodeWithText("Weekly report").assertIsDisplayed()
        compose.onNodeWithText("brief.pdf").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h780dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun longWorkspacePathWrapsLiterallyWithoutTakingOverTheSelectionGesture() {
        val path = "notes/" + "abcdefghij".repeat(6) + "/[draft].md"
        val document =
            Json.parseToJsonElement(
                """{"version":1,"parts":[{"type":"workspace_file","workspaceId":"12345678-1234-4234-8234-123456789abc","path":"$path","entryKind":"file"}]}""",
            )
        val message =
            HistoryMessage("path", "run", HistoryRole.User, projectUserMessageBlocks(document))
        var selected by mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, 2f),
            ) {
                OkouTheme(dark = selected) {
                    ConversationShareChoice(message, selected, onClick = { selected = !selected })
                }
            }
        }
        val row = compose.onNodeWithTag("conversation_share_choice_path")
        row.assertIsOff()
        val label = compose.onNodeWithText("@$path", useUnmergedTree = true)
        val layout = textLayout(label.assertIsDisplayed().assertHasNoClickAction())
        assertTrue(layout.lineCount > 1)
        assertFalse(layout.hasVisualOverflow)
        assertTrue(layout.layoutInput.text.getLinkAnnotations(0, path.length + 1).isEmpty())
        row.performClick().assertIsOn()
        label.assertIsDisplayed().assertHasNoClickAction()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp")
    fun compactWidthAndLargeFontScaleKeepSharePreviewAndFeedbackReadable() {
        val feedbackMessage =
            HistoryMessage(
                id = "compact-feedback",
                runId = "run-7",
                role = HistoryRole.User,
                blocks =
                    listOf(
                        HistoryBlock(
                            HistoryBlockKind.Feedback,
                            "",
                            feedback =
                                HistoryFeedback(
                                    quote = "First quoted sentence for narrow screen review.",
                                    source = HistoryFeedbackSource.Reply,
                                    note =
                                        listOf(
                                            HistoryBlock(
                                                HistoryBlockKind.Text,
                                                "Update with final release summary.",
                                            ),
                                        ),
                                ),
                        ),
                        HistoryBlock(HistoryBlockKind.Attachment, "", title = "release-notes.pdf"),
                    ),
                sourceSeqId = 9L,
            )
        val assistantMessage =
            HistoryMessage(
                id = "compact-reply",
                runId = "run-8",
                role = HistoryRole.Assistant,
                blocks =
                    listOf(
                        HistoryBlock(
                            HistoryBlockKind.Text,
                            "Reviewed [quarterly rollout milestone documentation](https://example.org/long/rollout/plan) and ![launch architecture overview](https://example.org/arch.png).",
                        ),
                    ),
                sourceSeqId = 10L,
            )
        var dark by mutableStateOf(false)

        compose.setContent {
            val scaledDensity = Density(LocalDensity.current.density, fontScale = 2f)
            CompositionLocalProvider(LocalDensity provides scaledDensity) {
                OkouTheme(dark = dark) {
                    Box(Modifier.width(320.dp).testTag("compact_share_container")) {
                        Column {
                            ConversationShareChoice(
                                message = feedbackMessage,
                                selected = true,
                                onClick = {},
                            )
                            ConversationShareMessage(assistantMessage)
                        }
                    }
                }
            }
        }

        val expectedAssistant =
            "Reviewed quarterly rollout milestone documentation and launch architecture overview."
        for (isDark in listOf(false, true)) {
            compose.runOnIdle { dark = isDark }
            val container =
                compose.onNodeWithTag("compact_share_container").getUnclippedBoundsInRoot()
            for (label in
                listOf(
                    "Quoted from your reply",
                    "First quoted sentence for narrow screen review.",
                    "Update with final release summary.",
                    "release-notes.pdf",
                    expectedAssistant,
                )) {
                val node = compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
                val layout = textLayout(node)
                assertFalse("$label overflowed vertically", layout.didOverflowHeight)
                val bounds = node.getUnclippedBoundsInRoot()
                assertTrue(
                    "$label exceeded container width: $bounds vs $container",
                    bounds.left >= container.left && bounds.right <= container.right,
                )
            }
        }
    }

    @Test
    fun liveNonLinkedMarkdownFallbackUnchangedWhenReadOnlyLabelsFalse() {
        val source =
            "Read [release notes](https://example.org/releases) and ![chart](https://example.org/chart.png)."
        val expected =
            "Read release notes (https://example.org/releases) and chart [https://example.org/chart.png]."

        compose.setContent {
            OkouTheme(dark = false) {
                HistoryMarkdown(
                    source = source,
                    style = MaterialTheme.typography.bodyLarge,
                    artifacts = null,
                    messageId = "live-non-linked",
                    artifactTurnKey = "live-non-linked",
                    links = null,
                )
            }
        }

        compose.onNodeWithText(expected).assertIsDisplayed()
    }

    private fun textLayout(node: SemanticsNodeInteraction): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        return layouts.single()
    }
}
