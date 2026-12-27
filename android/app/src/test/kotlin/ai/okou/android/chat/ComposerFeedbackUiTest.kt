package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.chat.ComposerFeedbackBlock as Block
import ai.okou.android.chat.ComposerFeedbackMailStatus as MailStatus
import ai.okou.android.chat.ComposerFeedbackSelection as Selection
import ai.okou.android.chat.ComposerTextGap as TextGap
import ai.okou.android.chat.ConversationSelectionQuote as Quote
import ai.okou.android.chat.ConversationTextContextMenuKeys as MenuKeys
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.feature.conversation.R as ConversationR
import android.content.*
import android.content.pm.*
import android.os.Looper
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.contextmenu.data.*
import androidx.compose.foundation.text.contextmenu.provider.*
import androidx.compose.foundation.text.selection.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.*
import java.io.IOException
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

internal class ComposerFeedbackUiTest : TextSelectionFixture() {
    private fun awaitText(label: String) = waitMainIdle(5_000) { hasAny(hasText(label)) }

    private fun renderWithContextMenu(
        inputMode: InputModeManager? = null,
        content: @Composable () -> Unit,
    ): CapturingToolbarProvider {
        val provider = CapturingToolbarProvider()
        compose.setOkouContent {
            val providers = buildList {
                add(LocalTextContextMenuToolbarProvider provides provider)
                if (inputMode != null) add(LocalInputModeManager provides inputMode)
            }
            CompositionLocalProvider(*providers.toTypedArray(), content = content)
        }
        compose.waitForIdle()
        return provider
    }

    private fun openReplyMenu(
        reply: HistoryMessage,
        label: String,
        onQuote: ((Quote) -> Boolean)? = { true },
        onFork: ((HistoryMessage, Quote) -> Boolean)? = { _, _ -> true },
        inputMode: InputModeManager? = null,
    ): Pair<CapturingToolbarProvider, List<TextContextMenuItem>> {
        val provider =
            renderWithContextMenu(inputMode = inputMode) {
                val entry = ConversationMessage(reply)
                ConversationMessageRow(entry, onQuoteSelection = onQuote, onForkSelection = onFork)
            }
        return provider to longClickMenu(provider, label)
    }

    private fun renderMarkdownReply(
        reply: HistoryMessage,
        mermaid: ConversationMermaidRenderer? = null,
        onOpenFullCode: (ConversationCodeTarget) -> Unit = {},
        onQuote: (Quote) -> Boolean = { true },
        onFork: (HistoryMessage, Quote) -> Boolean = { _, _ -> true },
    ): CapturingToolbarProvider {
        val codeActions =
            ConversationCodeActions(
                open = { target, _ -> onOpenFullCode(target) },
                returning = null,
                restored = {},
                feedback = {},
                mermaid = mermaid,
            )
        return renderWithContextMenu {
            CompositionLocalProvider(
                LocalDestinationInteractive provides true,
                LocalConversationCopy provides ConversationCopyActions {},
            ) {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    ConversationMessageRow(
                        ConversationMessage(reply),
                        code = codeActions,
                        onQuoteSelection = onQuote,
                        onForkSelection = onFork,
                    )
                }
            }
        }
    }

    private fun List<TextContextMenuItem>.hasKey(key: Any) = any { it.key == key }

    private fun List<TextContextMenuItem>.item(key: Any) = single { it.key == key }

    private fun assertNativeOnlyMenu(
        items: List<TextContextMenuItem>,
        processTextLabel: String? = null,
    ) {
        assertTrue(items.hasKey(TextContextMenuKeys.CopyKey))
        assertTrue(items.hasKey(TextContextMenuKeys.SelectAllKey))
        if (processTextLabel != null) {
            assertTrue(items.any { it.key is ProcessTextKey && it.label == processTextLabel })
        }
        assertFalse(items.hasKey(MenuKeys.Quote))
        assertFalse(items.hasKey(MenuKeys.Fork))
        assertFalse(items.hasKey(MenuKeys.SelectAll))
        assertFalse(items.any { it.key is MenuKeys.ProcessText })
    }

    private fun assertMenuOrder(
        items: List<TextContextMenuItem>,
        vararg keys: Any,
        trailing: ((TextContextMenuItem) -> Boolean)? = null,
    ): List<TextContextMenuItem> {
        val indices =
            keys.map { key -> items.indexOfFirst { it.key == key } } +
                listOfNotNull(trailing?.let { items.indexOfFirst(it) })
        assertTrue(indices.first() >= 0)
        indices.zipWithNext().forEach { (prev, next) -> assertTrue(next > prev) }
        return indices.map(items::get)
    }

    private fun selectAll(
        provider: CapturingToolbarProvider,
        anchorText: String,
        selectAllKey: Any = MenuKeys.SelectAll,
    ): List<TextContextMenuItem> =
        selectAll(provider, longClickMenu(provider, anchorText, scroll = true), selectAllKey).second

    private fun selectAllAndCopy(provider: CapturingToolbarProvider, anchorText: String): String {
        val items = selectAll(provider, anchorText)
        resetClipboard()
        invokeMenuItem(provider, items.item(TextContextMenuKeys.CopyKey))
        return awaitClipboardUpdate()
    }

    private fun selectAllAndInvoke(
        provider: CapturingToolbarProvider,
        anchorText: String,
        actionKey: Any,
    ) = invokeMenuItem(provider, selectAll(provider, anchorText).item(actionKey))

    private fun assistantReply(
        text: String,
        seqId: Long?,
        streaming: Boolean = false,
        id: String = CHAT_EVENT,
        leadingBlocks: List<HistoryBlock> = emptyList(),
    ) =
        HistoryMessage(
            id,
            HISTORY_RUN,
            HistoryRole.Assistant,
            leadingBlocks + HistoryBlock(HistoryBlockKind.Text, text),
            sourceSeqId = seqId,
            streaming = streaming,
        )

    private fun feedbackDraft(vararg blocks: Block) =
        EditableComposerDraft(
            dirty = true,
            feedbackBlocks = blocks.toList(),
            textGaps = List(blocks.size + 1) { TextGap("g-$it") },
        )

    private var disabledQuoteRemoveTint = Color.Unspecified

    private fun withComposerField(
        draft: EditableComposerDraft,
        fontScale: Float? = null,
        layoutDirection: LayoutDirection? = null,
        boxSize: DpSize? = null,
        editAvailable: State<Boolean> = mutableStateOf(true),
        inputMode: InputModeManager? = null,
        test: (ChatComposerModel, ComposerTarget) -> Unit,
    ) =
        withDraftComposer(draft) { model ->
            val target = ComposerTarget()
            compose.runOnUiThread { model.open(target) }
            compose.setOkouContent {
                val themeColors = MaterialTheme.colorScheme
                disabledQuoteRemoveTint =
                    IconButtonDefaults.iconButtonColors(contentColor = themeColors.onSurfaceVariant)
                        .disabledContentColor
                        .compositeOver(LocalOkouColors.current.composerFill)
                val providers = buildList {
                    add(LocalDestinationInteractive provides true)
                    if (inputMode != null) add(LocalInputModeManager provides inputMode)
                    if (fontScale != null) {
                        add(LocalDensity provides Density(LocalDensity.current.density, fontScale))
                    }
                    if (layoutDirection != null) add(LocalLayoutDirection provides layoutDirection)
                }
                CompositionLocalProvider(*providers.toTypedArray()) {
                    val field: @Composable () -> Unit = {
                        ChatComposerField(model, target, editAvailable = editAvailable.value)
                    }
                    if (boxSize != null) Box(Modifier.size(boxSize)) { field() } else field()
                }
            }
            waitMainIdle(5_000) { model.uiState.value.journal != null }
            compose.waitForIdle()
            test(model, target)
        }

    private fun withMailBodyMenu(
        id: String,
        draft: MailDraft,
        status: MailDraftStatus,
        imageUnavailable: Boolean = false,
        onQuote: (Selection) -> Boolean = { true },
        test: (CapturingToolbarProvider, List<TextContextMenuItem>) -> Unit,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val service =
            testMailDraftService(
                part = { _, _, _ ->
                    if (imageUnavailable) throw IOException("Inline image unavailable")
                    mailDiagramPng()
                },
            )
        val model = MailDraftModel(service, WorkspaceFeatureSwitches({ emptySet() }), {}, scope)
        try {
            val provider = renderWithContextMenu {
                Box(Modifier.fillMaxWidth()) {
                    MailDraftBody(model, id, draft, status, mailSelectionQuoteModifier(onQuote)) {}
                }
            }
            for (image in draft.inlineImages.orEmpty()) {
                val result =
                    if (imageUnavailable) hasTestTag("mail_inline_image_unavailable")
                    else hasContentDescription(image.alt)
                compose.waitUntilAtLeastOneExists(result, 5_000)
            }
            test(provider, longClickMenu(provider, draft.body))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun singleAndMultiQuoteRenderOptionAChromeCountAndNoteEditing() {
        val mailSource = ComposerFeedbackSource.Mail("mail-1", MailStatus.DRAFT)
        val composerFeedbackBlock =
            Block("q-1", "First excerpt from email draft", source = mailSource)
        val initial = feedbackDraft(composerFeedbackBlock)
        withComposerField(initial) { model, target ->
            assertDisplayed(
                tag("composer_feedback_blocks"),
                tag("composer_quote_q-1"),
                text("Quoted from an email draft"),
                text("First excerpt from email draft"),
            )
            tag("composer_quote_remove_q-1")
                .assertIsDisplayed()
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
            tag("composer_quote_count").assertDoesNotExist()
            desc(compose.activity.getString(UiR.string.composer_send)).assertIsEnabled()
            tag("composer_quote_note_q-1").performTextInput("Tighten phrasing")
            waitMainIdle(5_000) {
                model.uiState.value.draft(target)?.feedbackBlocks?.single()?.noteText ==
                    "Tighten phrasing"
            }
            onIdle { assertTrue(model.addFeedback(target, Selection("Second excerpt"))) }
            waitMainIdle(5_000) { model.uiState.value.draft(target)?.feedbackBlocks?.size == 2 }
            compose.waitForIdle()
            assertDisplayed(tag("composer_quote_count"), text("2 quotes"))
            val secondId = model.uiState.value.draft(target)!!.feedbackBlocks[1].id
            tag("composer_quote_remove_q-1").performClick()
            waitMainIdle(5_000) { model.uiState.value.draft(target)?.feedbackBlocks?.size == 1 }
            compose.expectAfterIdle { tag("composer_quote_count").assertDoesNotExist() }
            tag("composer_quote_remove_$secondId").performClick()
            waitMainIdle(5_000) { !model.uiState.value.hasFeedback(target) }
            compose.waitForIdle()
            assertMissingThenDisplayed(tag("composer_feedback_blocks"), tag("message_input"))
        }
    }

    @Test
    fun userSelectionSpansQuotedTextAndQuestionsWithoutLosingTheOriginalColorsOnClear() {
        val quote = "Release checklist"
        val question = "Target environment"
        val answers =
            HistoryQuestionAnswer(
                "env",
                listOf(HistoryQuestionAnswerItem("target", question, listOf("Staging"))),
            )
        val message =
            HistoryMessage(
                CHAT_EVENT,
                HISTORY_RUN,
                HistoryRole.User,
                listOf(
                    HistoryBlock(HistoryBlockKind.Feedback, "", feedback = HistoryFeedback(quote)),
                    HistoryBlock(
                        HistoryBlockKind.QuestionAnswer,
                        formatQuestionAnswerText(answers.items),
                        questionAnswer = answers,
                    ),
                ),
            )
        val provider = renderWithContextMenu {
            ConversationMessageRow(ConversationMessage(message))
        }
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        fun checkColors(secondary: Color) {
            unmergedText(quote).assertTextColor(secondary)
            unmergedText(question).assertTextColor(secondary)
            unmergedText("Staging").assertTextColor(colors.onSurface)
        }
        checkColors(colors.onSurfaceVariant)
        val menu = longClickMenu(provider, quote)
        val (_, all) = selectAll(provider, menu, TextContextMenuKeys.SelectAllKey)
        checkColors(colors.onSurface)
        resetClipboard()
        invokeMenuItem(provider, all.item(TextContextMenuKeys.CopyKey))
        val copied = awaitClipboardUpdate()
        for (part in listOf(quote, question, "Staging")) assertTrue(copied, copied.contains(part))
        checkColors(colors.onSurfaceVariant)
    }

    @Test
    fun selectedUserParagraphCopiesOnlyLiteralProseAndReferenceNames() {
        val message =
            HistoryMessage(
                CHAT_EVENT,
                HISTORY_RUN,
                HistoryRole.User,
                listOf(
                    HistoryBlock(HistoryBlockKind.Text, "Check "),
                    HistoryBlock(
                        HistoryBlockKind.Reference,
                        "{}",
                        "Weekly 周报",
                        inlineReference = HistoryInlineReference.Chat(CHAT_PERSONAL),
                    ),
                    HistoryBlock(HistoryBlockKind.Text, " before launch at https://okou.ai."),
                ),
            )
        val opened = mutableListOf<ConversationLink>()
        val actions =
            UserMessageActions(
                ConversationActionContext(CHAT_PERSONAL),
                testLinkActions { link, _ -> opened += link },
                artifacts = null,
            ) {
                true
            }
        val provider =
            renderWithContextMenu(testInputModeManager({ InputMode.Touch })) {
                ConversationMessageRow(ConversationMessage(message), userActions = actions)
            }
        val paragraph = text("Check Chat Weekly 周报 before launch at https://okou.ai.")
        val linkColor = resolvePalette(OkouColorPalette.DEFAULT, dark = false).tertiary
        assertTrue(paragraph.pixels().containsColor(linkColor, .06f))
        val layout = paragraph.textLayoutResult()
        val point = layout.getBoundingBox(layout.layoutInput.text.text.indexOf("Weekly")).center
        paragraph.performTouchInput { longClick(point) }
        waitMainIdle(5_000) { provider.dataProvider != null }
        assertTrue(opened.isEmpty())
        val items = readMenuItems(provider)
        assertNativeOnlyMenu(items)
        val (_, expanded) = selectAll(provider, items, TextContextMenuKeys.SelectAllKey)
        assertFalse(paragraph.pixels().containsColor(linkColor, .06f))
        resetClipboard()
        invokeMenuItem(provider, expanded.item(TextContextMenuKeys.CopyKey))
        assertEquals("Check Weekly 周报 before launch at https://okou.ai.", awaitClipboardUpdate())
    }

    @Test
    fun gapAndNoteUseBodyTextAndCopyTheOriginalToken() {
        val name = "Weekly 周报"
        val raw = "@$name"
        val chat =
            ComposerInlineMention(0, raw.length, ComposerMentionTarget.Chat(CHAT_PERSONAL, name))
        val project = chat.copy(target = ComposerMentionTarget.Project(CHAT_PERSONAL, name))
        val draft =
            feedbackDraft(Block("q", "Quote", raw, listOf(project)))
                .copy(
                    textGaps = listOf(TextGap("before", raw, listOf(chat)), TextGap("after")),
                )
        withComposerField(draft) { model, target ->
            val gap = tag("composer_gap_before")
            val note = tag("composer_quote_note_q")
            for ((editor, type) in listOf(gap to "Chat", note to "Project")) {
                val layout = editor.textLayoutResult()
                assertEquals(16.sp, layout.layoutInput.style.fontSize)
                assertEquals(24.sp, layout.layoutInput.style.lineHeight)
                editor.assertRawDraft(raw)
                editor.assertTextContains(type, substring = true)
            }
            resetClipboard()
            note.performClick().performTextInputSelection(TextRange(0, raw.length))
            note.performSemanticsAction(SemanticsActions.CopyText)
            assertEquals(raw, awaitClipboardUpdate())
            onIdle {
                val saved = checkNotNull(model.uiState.value.draft(target))
                assertEquals(listOf(project), saved.feedbackBlocks.single().noteMentions)
                assertEquals(listOf(chat), saved.textGaps.first().mentions)
            }
            resetClipboard()
            note.performTextInputSelection(TextRange(0, raw.length))
            note.performSemanticsAction(SemanticsActions.CutText)
            assertEquals(raw, awaitClipboardUpdate())
            onIdle {
                val saved = checkNotNull(model.uiState.value.draft(target))
                assertTrue(saved.feedbackBlocks.single().noteText.isEmpty())
                assertTrue(saved.feedbackBlocks.single().noteMentions.isEmpty())
                assertEquals(listOf(chat), saved.textGaps.first().mentions)
            }
        }
    }

    @Test
    fun optionAQuoteLayoutFitsIn320dpAt200PercentFontScale() {
        val draft =
            feedbackDraft(
                Block(
                    "q-1",
                    "Long quoted sentence that wraps across two lines inside narrow composer bounds",
                ),
                Block("q-2", "Second long quoted sentence for multi-quote layout verification"),
            )
        withComposerField(draft, fontScale = 2f, boxSize = DpSize(320.dp, 480.dp)) { _, _ ->
            val cardBounds = tag("chat_input_card").displayedBounds()
            assertDisplayed(tag("composer_feedback_blocks"), tag("composer_quote_count"))
            val sendBounds =
                desc(compose.activity.getString(UiR.string.composer_send))
                    .assertDisplayedAndEnabled()
                    .bounds()
            assertTrue(sendBounds.right <= cardBounds.right)
            assertTrue(sendBounds.bottom <= cardBounds.bottom)
        }
    }

    @Test
    fun optionAQuoteHeaderRespectsRtlLayoutDirection() {
        val draft = feedbackDraft(Block("q-rtl", "RTL quoted passage"))
        withComposerField(draft, layoutDirection = LayoutDirection.Rtl) { _, _ ->
            val quoteTextBounds = text("RTL quoted passage").displayedBounds()
            val removeBounds = tag("composer_quote_remove_q-rtl").displayedBounds()
            assertTrue(removeBounds.right <= quoteTextBounds.left)
        }
    }

    @Test
    fun completedForkableAssistantReplyInjectsQuoteAndForkIntoNativeContextMenu() {
        val text = "Alpha bravo charlie delta echo."
        val reply = assistantReply(text, seqId = 7)
        var quoted: Quote? = null
        var forked: Pair<HistoryMessage, Quote>? = null
        val (provider, items) =
            openReplyMenu(
                reply,
                text,
                onQuote = {
                    quoted = it
                    true
                },
                onFork = { message, selection ->
                    forked = message to selection
                    true
                },
            )
        val (_, quoteItem) =
            assertMenuOrder(
                items,
                TextContextMenuKeys.CopyKey,
                MenuKeys.Quote,
                MenuKeys.Fork,
                MenuKeys.SelectAll,
            )
        assertFalse(items.hasKey(TextContextMenuKeys.SelectAllKey))
        invokeMenuItem(provider, quoteItem)
        val capturedQuote = checkNotNull(quoted)
        assertEquals(CHAT_EVENT, capturedQuote.eventId)
        val range = checkNotNull(capturedQuote.range)
        assertEquals(capturedQuote.quote, text.substring(range.start, range.end))
        invokeMenuItem(provider, longClickMenu(provider, text).item(MenuKeys.Fork))
        val (forkedMessage, forkedSelection) = checkNotNull(forked)
        assertEquals(reply.id, forkedMessage.id)
        assertEquals(CHAT_EVENT, forkedSelection.eventId)
        assertNotNull(forkedSelection.range)
    }

    @Test
    fun aSelectedWorkflowStepKeepsItsActionsWhenAConfirmationArrives() {
        val card = recapEvent(1)
        var history by mutableStateOf(projectEvents(card))
        var quoted: Quote? = null
        var forked: HistoryMessage? = null
        val provider = renderWithContextMenu {
            ConversationMessageRow(
                conversationTurns(history.messages, emptySet()).messages.single(),
                onQuoteSelection = {
                    quoted = it
                    true
                },
                onForkSelection = { message, _ ->
                    forked = message
                    true
                },
            )
        }
        assertTrue(longClickMenu(provider, "Notify").hasKey(MenuKeys.Quote))
        history = projectEvents(card, recapEvent(2, "Saved"))
        text("Saved").assertIsDisplayed()
        invokeMenuItem(provider, readMenuItems(provider).item(MenuKeys.Quote))
        assertEquals("Notify", quoted?.quote)
        assertEquals("save-1", quoted?.eventId)
        invokeMenuItem(provider, longClickMenu(provider, "Notify").item(MenuKeys.Fork))
        assertEquals("save-1", forked?.id)
    }

    @Test
    fun streamingAndErrorAssistantRepliesDoNotInjectQuoteOrFork() {
        registerProcessTextActivity()
        val text = "Streaming alpha bravo."
        val (_, streamingItems) =
            openReplyMenu(assistantReply(text, seqId = 1, streaming = true), text)
        assertNativeOnlyMenu(streamingItems, processTextLabel = "Translate")
        val errorReply =
            assistantReply(
                "Error fallback text.",
                seqId = 2,
                id = "err-1",
                leadingBlocks = listOf(HistoryBlock(HistoryBlockKind.Error, "Failure notice")),
            )
        assertFalse(errorReply.canQuoteSelection())
    }

    @Test
    fun nonForkableCompletedAssistantReplyInjectsQuoteWithoutFork() {
        val text = "Completed nonforkable text."
        val nonForkable = assistantReply(text, seqId = null)
        assertTrue(nonForkable.canQuoteSelection())
        assertFalse(nonForkable.canFork())
        val (_, items) = openReplyMenu(nonForkable, text)
        assertTrue(items.hasKey(MenuKeys.Quote))
        assertFalse(items.hasKey(MenuKeys.Fork))
    }

    @Test
    fun forkableAssistantReplyStillInjectsForkWhenQuoteIsUnavailable() {
        val text = "Forkable unsupported reply."
        val reply = assistantReply(text, seqId = 9)
        var forked: Pair<HistoryMessage, Quote>? = null
        val (provider, items) =
            openReplyMenu(
                reply,
                text,
                onQuote = null,
                onFork = { message, selection ->
                    forked = message to selection
                    true
                },
            )
        assertTrue(items.hasKey(TextContextMenuKeys.CopyKey))
        assertFalse(items.hasKey(MenuKeys.Quote))
        invokeMenuItem(provider, items.item(MenuKeys.Fork))
        assertEquals(reply.id, checkNotNull(forked).first.id)
    }

    @Test
    fun mailDraftBodyInjectsQuoteWithMailSourceAndOmitsFork() {
        val message = "Quarterly forecast summary approved."
        val draft =
            mailDraft()
                .copy(
                    status = MailDraftStatus.SENT,
                    gmailMessageId = "gmail-msg-99",
                    body = message,
                    bodyHtml = """$message<img src="cid:forecast">""",
                    inlineImages = listOf(MailDraftImage("forecast", "figure", "Forecast chart")),
                )
        var captured: Selection? = null
        withMailBodyMenu(
            "mail-1",
            draft,
            MailDraftStatus.SENT,
            onQuote = {
                captured = it
                true
            },
        ) { provider, items ->
            val (_, quoteItem) =
                assertMenuOrder(
                    items,
                    TextContextMenuKeys.CopyKey,
                    MenuKeys.Quote,
                    MenuKeys.SelectAll,
                )
            assertFalse(items.hasKey(TextContextMenuKeys.SelectAllKey))
            assertFalse(items.hasKey(MenuKeys.Fork))
            invokeMenuItem(provider, quoteItem)
            val selection = checkNotNull(captured)
            assertTrue(selection.quote.isNotBlank() && message.contains(selection.quote))
            assertAllNull(selection.eventId, selection.range)
            val expected =
                ComposerFeedbackSource.Mail("mail-1", MailStatus.SENT, sentId = "gmail-msg-99")
            assertEquals(expected, selection.source)
        }
    }

    @Test
    fun selectingMailAcrossAFailedImageCopiesAndQuotesOnlyTheBody() {
        val intro = "Quarterly forecast summary."
        val closing = "Please review the totals."
        val expected = "$intro\n$closing"
        val draft =
            mailDraft()
                .copy(
                    body = intro,
                    bodyHtml = """$intro<img src="cid:forecast">$closing""",
                    inlineImages = listOf(MailDraftImage("forecast", "figure", "Forecast chart")),
                )
        var quoted: Selection? = null
        withMailBodyMenu(
            "mail-failed-image",
            draft,
            MailDraftStatus.DRAFT,
            imageUnavailable = true,
            onQuote = {
                quoted = it
                true
            },
        ) { provider, items ->
            val (_, copyMenu) = selectAll(provider, items)
            resetClipboard()
            invokeMenuItem(provider, copyMenu.item(TextContextMenuKeys.CopyKey))
            assertEquals(expected, awaitClipboardUpdate())
            val (_, quoteMenu) = selectAll(provider, longClickMenu(provider, intro))
            invokeMenuItem(provider, quoteMenu.item(MenuKeys.Quote))
            assertEquals(expected, quoted?.quote)
        }
    }

    @Test
    fun deletedMailDraftBodyDoesNotInjectQuote() {
        val draft =
            mailDraft().copy(status = MailDraftStatus.DELETED, body = "Deleted email body text.")
        withMailBodyMenu("mail-del", draft, MailDraftStatus.DELETED) { _, items ->
            assertNativeOnlyMenu(items)
        }
    }

    @Test
    fun prioritizedSelectAllSelectsFullReplyAndKeepsTouchToolbarOpen() {
        val text = "Alpha bravo charlie delta echo."
        val reply = assistantReply(text, seqId = 11)
        var quoted: Quote? = null
        val (provider, items) =
            openReplyMenu(
                reply,
                text,
                onQuote = {
                    quoted = it
                    true
                },
            )
        val (touchSession, expandedItems) = selectAll(provider, items)
        assertFalse(touchSession.closed)
        assertFalse(expandedItems.hasKey(MenuKeys.SelectAll))
        assertFalse(expandedItems.hasKey(TextContextMenuKeys.SelectAllKey))
        invokeMenuItem(provider, expandedItems.item(MenuKeys.Quote))
        assertEquals(text, checkNotNull(quoted).quote)
    }

    @Test
    fun prioritizedSelectAllClosesMenuInKeyboardMode() {
        val text = "Alpha bravo charlie delta echo."
        val reply = assistantReply(text, seqId = 14)
        val keyboard = testInputModeManager({ InputMode.Keyboard }) { true }
        val (_, keyboardItems) = openReplyMenu(reply, text, inputMode = keyboard)
        val keyboardSession = FakeSession()
        updateAndSettle { keyboardItems.item(MenuKeys.SelectAll).onClick.invoke(keyboardSession) }
        assertTrue(keyboardSession.closed)
    }

    @Test
    fun processTextActionsAppearAfterQuoteForkAndSelectAllAndExcludePrivateTargets() {
        registerProcessTextActivity()
        registerProcessTextActivity(
            "com.example.privateapp",
            "com.example.privateapp.PrivateActivity",
            "Private",
            exported = false,
        )
        registerProcessTextActivity(
            "com.example.protectedapp",
            "com.example.protectedapp.ProtectedActivity",
            "Protected",
            permission = "com.example.permission.PROTECTED",
        )
        val text = "Alpha bravo charlie delta echo."
        val (_, items) = openReplyMenu(assistantReply(text, seqId = 12), text)
        val ordered =
            assertMenuOrder(
                items,
                TextContextMenuKeys.CopyKey,
                MenuKeys.Quote,
                MenuKeys.Fork,
                MenuKeys.SelectAll,
                trailing = { it.key is MenuKeys.ProcessText && it.label == "Translate" },
            )
        assertFalse(items.any { it.key is ProcessTextKey })
        assertFalse(items.any { it.label == "Private" })
        assertFalse(items.any { it.label == "Protected" })
        val session = FakeSession()
        updateAndSettle { ordered.last().onClick.invoke(session) }
        assertTrue(session.closed)
        val launched = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals(Intent.ACTION_PROCESS_TEXT, launched.action)
        assertEquals("text/plain", launched.type)
        val expected =
            ComponentName("com.example.translate", "com.example.translate.TranslateActivity")
        assertEquals(expected, launched.component)
        assertTrue(launched.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, false))
        val processText = checkNotNull(launched.getStringExtra(Intent.EXTRA_PROCESS_TEXT))
        assertTrue(processText.isNotEmpty() && text.contains(processText))
    }

    @Test
    fun whitespaceOnlySelectionPreservesNativeSelectAllAndProcessText() {
        registerProcessTextActivity()
        val selectionState = SelectionState()
        val provider = renderWithContextMenu {
            val context = LocalContext.current
            val inputModeManager = LocalInputModeManager.current
            val selectAllLabel = stringResource(android.R.string.selectAll)
            val quoteLabel = stringResource(ConversationR.string.conversation_selection_quote)
            val forkLabel = stringResource(ConversationR.string.conversation_selection_fork)
            SelectionContainer(
                state = selectionState,
                modifier =
                    Modifier.conversationSelectionContextMenu(
                        selectionState = selectionState,
                        context = context,
                        selectAllLabel = selectAllLabel,
                        inputModeManager = inputModeManager,
                        quoteLabel = quoteLabel,
                        forkLabel = forkLabel,
                        eventId = CHAT_EVENT,
                        onQuote = { true },
                        onFork = { true },
                    ),
            ) {
                Text("Alpha   Bravo")
            }
        }
        onIdle { selectionState.select(TextRange(5, 8)) }
        waitMainIdle(5_000) { provider.dataProvider != null }
        assertNativeOnlyMenu(readMenuItems(provider), processTextLabel = "Translate")
    }

    @Test
    fun markdownReplySelectionCopyAndQuoteExcludeCardControlsAndPreserveTableAndExpandedSource() {
        val kotlinSource =
            (1..16).joinToString("\n", postfix = "\n") { "const val checkpoint$it = $it" }
        val validMermaid = "flowchart LR\n  AlphaNode[Start] --> BetaNode[Done]\n"
        val invalidMermaid = "journey\n section Launch\n  Task 1: 5: Team\n"
        val markdown =
            listOf(
                    "Intro paragraph.",
                    "```kt\n$kotlinSource```",
                    "```mermaid\n$validMermaid```",
                    "```mermaid\n$invalidMermaid```",
                    "| Metric | Value |\n| --- | --- |\n| Latency | 42ms |",
                    "Outro paragraph.",
                )
                .joinToString("\n\n")
        val reply = assistantReply(markdown, seqId = 19)
        val quoted = mutableListOf<Quote>()
        val forked = mutableListOf<Quote>()
        val openedFullCode = mutableListOf<ConversationCodeTarget>()
        val provider =
            renderMarkdownReply(
                reply,
                mermaid = ConversationMermaidRenderer(compose.activity),
                onOpenFullCode = { openedFullCode += it },
                onQuote = {
                    quoted += it
                    true
                },
            ) { _, selection ->
                forked += selection
                true
            }
        awaitText("Diagram source")
        awaitText("Couldn’t render this diagram")
        fun assertCleanSelection(selected: String) =
            assertSelectionContent(
                selected,
                listOf(
                    "Intro paragraph.",
                    "Metric",
                    "Value",
                    "Latency",
                    "42ms",
                    "Outro paragraph.",
                ),
            )

        // Control labels themselves cannot start a text selection toolbar.
        for (controlText in
            listOf("Kotlin", "Diagram", "Couldn’t render this diagram", "Showing 12 / 16 lines")) {
            compose.onAllNodesWithText(controlText)[0].performScrollTo().performTouchInput {
                longClick()
            }
            compose.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertNull("Expected no selection toolbar on '$controlText'", provider.dataProvider)
        }
        fun assertCopyAndQuoteClean(includeFork: Boolean = false) {
            assertCleanSelection(selectAllAndCopy(provider, "Intro paragraph."))
            selectAllAndInvoke(provider, "Intro paragraph.", MenuKeys.Quote)
            assertCleanSelection(quoted.last().quote)
            if (includeFork) {
                selectAllAndInvoke(provider, "Intro paragraph.", MenuKeys.Fork)
                assertCleanSelection(forked.last().quote)
            }
        }
        // Collapsed Mermaid state: Select all -> Copy, Quote, and Fork exclude all controls.
        assertCopyAndQuoteClean(includeFork = true)
        // Expand Mermaid source -> its label still excluded, expanded source directly copyable.
        val mermaidSource =
            hasTestTag("conversation_code_source") and hasText("flowchart LR", substring = true)
        text("Diagram source").scrollAndClick()
        waitMainIdle(5_000) { hasAny(mermaidSource) }
        assertCopyAndQuoteClean()
        // Direct selection inside expanded Mermaid source and Kotlin code card stays copyable.
        for ((needle, source, label) in
            listOf(
                Triple("flowchart LR", validMermaid, "expanded Mermaid source"),
                Triple("const val checkpoint1", kotlinSource, "Kotlin code"),
            )) {
            val token = copySelectedCode(provider, needle)
            val diagnostic = "Expected $label token, got '$token'"
            assertTrue(diagnostic, token.isNotBlank() && source.contains(token))
        }
        // Dedicated Copy code, Copy table, Diagram source, and View full code actions stay intact.
        resetClipboard()
        compose.onAllNodesWithContentDescription("Copy code")[0].scrollAndClick()
        assertEquals(kotlinSource, awaitClipboardUpdate())
        resetClipboard()
        val table = node(hasTableCopy)
        onIdle { table.copyTable() }
        assertEquals("Metric\tValue\nLatency\t42ms", awaitClipboardUpdate())

        text("View full code").performScrollTo().clickAndSettle()
        assertEquals(1, openedFullCode.size)
        text("Diagram source").scrollAndClick()
        waitMainIdle(5_000) { !hasAny(mermaidSource) }
    }

    @Test
    fun markdownReplyControlBoundariesPreserveStreamingQuoteAuthorization() {
        val markdown =
            listOf(
                    "Streaming intro.",
                    "```kt\nconst val streaming = true\n```",
                    "| Service | State |\n| --- | --- |\n| API | Ready |",
                )
                .joinToString("\n\n")
        val provider = renderMarkdownReply(assistantReply(markdown, seqId = 20, streaming = true))
        val items = longClickMenu(provider, "Streaming intro.", scroll = true)
        assertNativeOnlyMenu(items)
        val (_, expanded) = selectAll(provider, items, TextContextMenuKeys.SelectAllKey)
        resetClipboard()
        invokeMenuItem(provider, expanded.item(TextContextMenuKeys.CopyKey))
        val copied = awaitClipboardUpdate()
        for (expected in listOf("Streaming intro.", "Service", "Ready")) {
            assertTrue(copied.contains(expected))
        }
        for (forbidden in listOf("Kotlin", "Table")) assertFalse(copied.contains(forbidden))
    }

    @Test
    fun quoteRemoveButtonDrawsKeyboardFocusOutlineAndHonorsDisabledOpacity() {
        val keyboard = testInputModeManager({ InputMode.Keyboard }) { true }
        val editAvailable = mutableStateOf(true)
        val initial = feedbackDraft(Block("q-1", "Quoted excerpt"))
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        withComposerField(initial, editAvailable = editAvailable, inputMode = keyboard) { _, _ ->
            val removeButton = tag("composer_quote_remove_q-1")
            val unfocusedPixels = removeButton.pixels()
            assertTrue(
                "Enabled quote-remove icon should tint with onSurfaceVariant",
                unfocusedPixels.containsColor(colors.onSurfaceVariant, tolerance = 0.04f),
            )
            removeButton.focus(assertSuccess = false).assertIsFocused()
            val focusedPixels = removeButton.pixels()
            assertTrue(
                "Focused quote-remove button should draw an onSurface keyboard focus outline",
                hasAddedColorPixels(unfocusedPixels, focusedPixels, colors.onSurface.toArgb()),
            )

            updateAndSettle { editAvailable.value = false }
            removeButton.assertIsNotEnabled()
            val disabledPixels = removeButton.pixels()
            assertFalse(
                "Disabled quote-remove icon must not retain full-opacity onSurfaceVariant",
                disabledPixels.containsColor(colors.onSurfaceVariant, tolerance = 0.04f),
            )
            assertTrue(
                "Disabled quote-remove icon should use M3 disabled content color",
                disabledPixels.containsColor(disabledQuoteRemoveTint, tolerance = 0.04f),
            )
        }
    }

    private fun hasAddedColorPixels(before: PixelMap, after: PixelMap, targetArgb: Int): Boolean =
        (0 until minOf(before.width, after.width)).any { x ->
            (0 until minOf(before.height, after.height)).any { y ->
                after[x, y].toArgb() == targetArgb && before[x, y].toArgb() != targetArgb
            }
        }
}
