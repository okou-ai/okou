package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_RUN
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.historyEventWire
import ai.okou.android.resolvePalette
import ai.okou.android.textLayoutResult
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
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
            shareMessage(
                "reply-markdown",
                HistoryRole.Assistant,
                textBlock(markdown),
                runId = "run-1",
                sourceSeqId = 2L,
            )
        var dark by mutableStateOf(false)
        var selected by mutableStateOf(false)

        compose.setContent {
            OkouTheme(dark = dark) {
                ConversationShareChoice(
                    message,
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
            val text =
                compose
                    .onNodeWithText(expected, useUnmergedTree = true)
                    .assertIsDisplayed()
                    .textLayoutResult()
                    .layoutInput
                    .text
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
        for (label in listOf("Spec", "Flow", "Note", "Nested")) {
            compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
        }
        compose
            .onNodeWithContentDescription("Copy table", useUnmergedTree = true)
            .assertDoesNotExist()
        compose
            .onNodeWithTag("conversation_markdown_quote", useUnmergedTree = true)
            .assertIsDisplayed()
        assertSubstringsAbsent(
            "(https://example.org/",
            "[https://example.org/",
            "(/artifacts/",
            "(/chats/",
            "(/mail/",
        )

        fun assertAssistantForeground(isDark: Boolean, isSelected: Boolean) {
            val palette = resolvePalette(OkouColorPalette.DEFAULT, dark = isDark)
            assertEquals(
                if (isSelected) palette.onSecondaryContainer else palette.onSurface,
                compose
                    .onNodeWithText(linksLine, useUnmergedTree = true)
                    .textLayoutResult()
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
    fun inlineOptionsInShareUseTheOriginalBlockSelectionWithoutCardControls() {
        val json =
            PlanOptionsJson.replace("Hidden detail", "[Hidden detail](/chats/$CHAT_PERSONAL)")
        val reply =
            shareMessage(
                "reply",
                HistoryRole.Assistant,
                textBlock("Choose"),
                textBlock("```okou-options\n$json\n```"),
            )
        val card = checkNotNull(parseOptionsFence(json, CHAT_PERSONAL, "reply/1", 0))
        val text = OptionsText(CHAT_PERSONAL, mapOf(card.requestId to "two"))
        compose.setContent {
            OkouTheme(dark = false) { ConversationShareMessage(reply, optionsText = text) }
        }
        compose.onNodeWithText("Choose").assertIsDisplayed()
        compose
            .onNodeWithText("Plan\nLong\nHidden detail")
            .assertIsDisplayed()
            .assertHasNoClickAction()
        compose.onNodeWithText("Brief", substring = true).assertDoesNotExist()
        compose.onNodeWithText("confirm", substring = true).assertDoesNotExist()
        compose.onNodeWithTag("options-action-card").assertDoesNotExist()
    }

    @Test
    fun assistantMultiBlockMessageRendersDistinctBlocksAttachmentsAndReferenceFallback() {
        val message =
            shareMessage(
                "reply-multi",
                HistoryRole.Assistant,
                textBlock("First [update](https://example.org/one)."),
                textBlock("Second [update](https://example.org/two)."),
                attachmentBlock("summary.pdf"),
                attachmentBlock("   "),
                referenceBlock("Design doc"),
                referenceBlock(),
                HistoryBlock(HistoryBlockKind.Error, "Hidden error"),
                HistoryBlock(HistoryBlockKind.Unsupported, "Hidden unsupported"),
                runId = "run-2",
                sourceSeqId = 4L,
            )

        compose.setContent { OkouTheme(dark = false) { ConversationShareMessage(message) } }

        val palette = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        compose.onNodeWithText("First update.").assertIsDisplayed()
        compose.onNodeWithText("Second update.").assertIsDisplayed()
        assertStyledText("summary.pdf", 14.sp, palette.onSurfaceVariant)
        assertStyledText("Design doc", 12.sp, palette.onSurfaceVariant)
        assertStyledText("Reference", 12.sp, palette.onSurfaceVariant)
        compose.onNodeWithText("Hidden error").assertDoesNotExist()
        compose.onNodeWithText("Hidden unsupported").assertDoesNotExist()
    }

    @Test
    fun userMessageReusesInlineReferencesStandaloneFallbackTriggersAndAttachments() {
        val inlineMessage =
            shareMessage(
                "user-inline",
                HistoryRole.User,
                textBlock("Review "),
                referenceBlock("spec.md", HistoryInlineReference.Title),
                textBlock(" before release"),
                referenceBlock(),
                attachmentBlock("brief.pdf"),
                runId = "run-3",
                sourceSeqId = 5L,
            )
        val triggerMessage =
            shareMessage(
                "user-trigger",
                HistoryRole.User,
                textBlock(HistoryTriggerTemplate.Scheduled.wireText),
                runId = "run-4",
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
            shareMessage(
                "user-attachment-only",
                HistoryRole.User,
                attachmentBlock("deck.pptx"),
                runId = "run-5",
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

        val palette = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        compose.onNodeWithText("Review spec.md before release").assertIsDisplayed()
        compose.onNodeWithText("spec.md").assertDoesNotExist()
        assertStyledText("Reference", 12.sp, palette.onSurfaceVariant)
        assertStyledText("brief.pdf", 14.sp, palette.onSurfaceVariant)
        assertEquals(
            1,
            compose
                .onNodeWithText("Scheduled run started.")
                .assertIsDisplayed()
                .textLayoutResult()
                .lineCount,
        )
        compose.onNodeWithText(HistoryTriggerTemplate.Scheduled.wireText).assertDoesNotExist()
        compose.onNodeWithText("deck.pptx").assertIsDisplayed()
    }

    @Test
    fun sharedFeedbackOmitsPrivateSourceAndAdaptsSelectionColors() {
        val artifact = HistoryFeedbackSource.Artifact("f1", "launch-plan.md")
        val message =
            shareMessage(
                "user-feedback",
                HistoryRole.User,
                feedbackBlock(
                    "Ship on Tuesday.",
                    artifact,
                    textBlock("Check "),
                    referenceBlock("checklist.md", HistoryInlineReference.Title),
                    textBlock(" first."),
                ),
                feedbackBlock(
                    "Confirm rollback owner.",
                    artifact,
                    textBlock("Assign to release lead."),
                ),
                runId = "run-6",
                sourceSeqId = 8L,
            )

        var dark by mutableStateOf(false)
        var selected by mutableStateOf(false)

        compose.setContent {
            OkouTheme(dark = dark) {
                ConversationShareChoice(
                    message,
                    selected = selected,
                    onClick = { selected = !selected },
                )
            }
        }

        fun assertHierarchyAndColors(isDark: Boolean, isSelected: Boolean) {
            val palette = resolvePalette(OkouColorPalette.DEFAULT, dark = isDark)
            val expectedForeground =
                if (isSelected) palette.onSecondaryContainer else palette.onSurface
            val expectedMuted =
                if (isSelected) palette.onSecondaryContainer else palette.onSurfaceVariant

            assertSubstringsAbsent("launch-plan.md")
            assertStyledText("Ship on Tuesday.", 14.sp, expectedMuted, useUnmergedTree = true)
            assertStyledText(
                "Check checklist.md first.",
                16.sp,
                expectedForeground,
                useUnmergedTree = true,
            )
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
            assertSubstringsAbsent(
                "Original quote",
                "plan.v2.jpg",
                "marked",
                "redact",
                "private/SKILL.md",
            )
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
            return projectHistory(
                    HistoryCheckpoint(CHAT_PERSONAL, listOf(event), HistoryCursor(event.id, 1)),
                )
                .messages
                .single()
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
        val layout = text.assertHasNoClickAction().textLayoutResult()
        assertTrue(layout.lineCount > 1)
        assertFalse(layout.hasVisualOverflow)
        assertSubstringsAbsent("Private source")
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
        val layout = label.assertIsDisplayed().assertHasNoClickAction().textLayoutResult()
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
            shareMessage(
                "compact-feedback",
                HistoryRole.User,
                feedbackBlock(
                    "First quoted sentence for narrow screen review.",
                    HistoryFeedbackSource.Reply,
                    textBlock("Update with final release summary."),
                ),
                attachmentBlock("release-notes.pdf"),
                runId = "run-7",
                sourceSeqId = 9L,
            )
        val assistantMessage =
            shareMessage(
                "compact-reply",
                HistoryRole.Assistant,
                textBlock(
                    "Reviewed [quarterly rollout milestone documentation](https://example.org/long/rollout/plan) and ![launch architecture overview](https://example.org/arch.png).",
                ),
                runId = "run-8",
                sourceSeqId = 10L,
            )
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f),
            ) {
                OkouTheme(dark = false) {
                    Box(Modifier.width(320.dp).testTag("compact_share_container")) {
                        Column {
                            ConversationShareChoice(feedbackMessage, selected = true, onClick = {})
                            ConversationShareMessage(assistantMessage)
                        }
                    }
                }
            }
        }

        val expectedAssistant =
            "Reviewed quarterly rollout milestone documentation and launch architecture overview."
        val container = compose.onNodeWithTag("compact_share_container").getUnclippedBoundsInRoot()
        for (label in
            listOf(
                "Quoted from your reply",
                "First quoted sentence for narrow screen review.",
                "Update with final release summary.",
                "release-notes.pdf",
                expectedAssistant,
            )) {
            val node = compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
            assertFalse("$label overflowed vertically", node.textLayoutResult().didOverflowHeight)
            val bounds = node.getUnclippedBoundsInRoot()
            assertTrue(
                "$label exceeded container width: $bounds vs $container",
                bounds.left >= container.left && bounds.right <= container.right,
            )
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

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun selectedShareChoiceUsesPairedKeyboardFocusOutlineColor() {
        val message =
            HistoryMessage(
                id = "focus-choice",
                runId = "run-9",
                role = HistoryRole.User,
                blocks = listOf(HistoryBlock(HistoryBlockKind.Text, "Share this turn")),
                sourceSeqId = 11L,
            )
        var selected by mutableStateOf(false)
        val keyboard =
            object : InputModeManager {
                override val inputMode = InputMode.Keyboard

                override fun requestInputMode(inputMode: InputMode) = inputMode == this.inputMode
            }

        compose.setContent {
            CompositionLocalProvider(LocalInputModeManager provides keyboard) {
                OkouTheme(dark = false) {
                    Box(Modifier.width(320.dp)) {
                        ConversationShareChoice(
                            message = message,
                            selected = selected,
                            onClick = { selected = !selected },
                        )
                    }
                }
            }
        }

        val palette = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        val row = compose.onNodeWithTag("conversation_share_choice_focus-choice")
        val outlineY = with(compose.density) { 2.dp.roundToPx() }
        fun assertOutlineColor(expected: Color) {
            val pixels = row.captureToImage().toPixelMap()
            val actual = pixels[pixels.width / 2, outlineY]
            val tolerance = 1.01f / 255f
            assertTrue(
                "Expected focus outline $expected, saw $actual",
                abs(actual.red - expected.red) <= tolerance &&
                    abs(actual.green - expected.green) <= tolerance &&
                    abs(actual.blue - expected.blue) <= tolerance,
            )
        }

        row.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        assertOutlineColor(palette.onSurface)

        compose.runOnIdle { selected = true }
        row.assertIsFocused()
        assertOutlineColor(palette.onSecondaryContainer)
    }

    private fun shareMessage(
        id: String,
        role: HistoryRole,
        vararg blocks: HistoryBlock,
        runId: String = "run",
        sourceSeqId: Long? = null,
        trigger: HistoryTrigger? = null,
    ) =
        HistoryMessage(
            id,
            runId,
            role,
            blocks.toList(),
            sourceSeqId = sourceSeqId,
            trigger = trigger,
        )

    private fun textBlock(text: String) = HistoryBlock(HistoryBlockKind.Text, text)

    private fun attachmentBlock(title: String) =
        HistoryBlock(HistoryBlockKind.Attachment, "", title = title)

    private fun referenceBlock(title: String? = null, inline: HistoryInlineReference? = null) =
        HistoryBlock(HistoryBlockKind.Reference, "", title = title, inlineReference = inline)

    private fun feedbackBlock(
        quote: String,
        source: HistoryFeedbackSource,
        vararg note: HistoryBlock,
    ) =
        HistoryBlock(
            HistoryBlockKind.Feedback,
            "",
            feedback = HistoryFeedback(quote = quote, source = source, note = note.toList()),
        )

    private fun assertSubstringsAbsent(vararg values: String) {
        for (value in values) {
            compose
                .onNodeWithText(value, substring = true, useUnmergedTree = true)
                .assertDoesNotExist()
        }
    }

    private fun assertStyledText(
        text: String,
        fontSize: TextUnit,
        color: Color,
        useUnmergedTree: Boolean = false,
    ) {
        val style =
            compose
                .onNodeWithText(text, useUnmergedTree = useUnmergedTree)
                .assertIsDisplayed()
                .textLayoutResult()
                .layoutInput
                .style
        assertEquals(fontSize, style.fontSize)
        assertEquals(color, style.color)
    }
}
