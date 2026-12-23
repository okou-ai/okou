package ai.okou.android.chat

import ai.okou.android.ActivityFileFixture
import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_RUN
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouColorPalette
import ai.okou.android.R
import ai.okou.android.assertDisplayed
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.bounds
import ai.okou.android.clipboardManager
import ai.okou.android.containsColor
import ai.okou.android.copyTable
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouLineHeightRatio
import ai.okou.android.displayedBounds
import ai.okou.android.focus
import ai.okou.android.hasTableCopy
import ai.okou.android.resolvePalette
import ai.okou.android.setOkouContent
import ai.okou.android.testInputModeManager
import ai.okou.android.textLayoutResult
import ai.okou.android.waitMainIdle
import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.os.Looper
import android.widget.Magnifier
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.contextmenu.data.ProcessTextKey
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuItem
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuSession
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@Config(qualifiers = "en-rUS-w412dp-h892dp-mdpi", shadows = [NoOpMagnifierShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal abstract class TextSelectionFixture : ActivityFileFixture() {
    protected class CapturingToolbarProvider : TextContextMenuProvider {
        var dataProvider: TextContextMenuDataProvider? = null
            private set

        private var activeSession: CompletableDeferred<Unit>? = null

        override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider) {
            val deferred = CompletableDeferred<Unit>()
            this.dataProvider = dataProvider
            this.activeSession = deferred
            try {
                deferred.await()
            } finally {
                if (this.dataProvider === dataProvider) this.dataProvider = null
                if (this.activeSession === deferred) this.activeSession = null
            }
        }

        fun dismiss() {
            activeSession?.complete(Unit)
        }
    }

    protected class FakeSession : TextContextMenuSession {
        var closed: Boolean = false
            private set

        override fun close() {
            closed = true
        }
    }

    protected fun readMenuItems(provider: CapturingToolbarProvider): List<TextContextMenuItem> =
        compose.runOnIdle {
            checkNotNull(provider.dataProvider)
                .data()
                .components
                .filterIsInstance<TextContextMenuItem>()
        }

    protected fun registerProcessTextActivity(
        packageName: String = "com.example.translate",
        className: String = "$packageName.TranslateActivity",
        label: String = "Translate",
        exported: Boolean = true,
        permission: String? = null,
    ) {
        val component = ComponentName(packageName, className)
        val activityInfo =
            ActivityInfo().apply {
                this.packageName = packageName
                this.name = className
                this.exported = exported
                this.permission = permission
                nonLocalizedLabel = label
                applicationInfo =
                    ApplicationInfo().apply {
                        this.packageName = packageName
                        flags = ApplicationInfo.FLAG_INSTALLED
                    }
            }
        val filter =
            IntentFilter(Intent.ACTION_PROCESS_TEXT).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addDataType("text/plain")
            }
        val packageManager = shadowOf(compose.activity.packageManager)
        packageManager.addOrUpdateActivity(activityInfo)
        packageManager.addIntentFilterForActivity(component, filter)
    }

    protected fun selectAll(
        provider: CapturingToolbarProvider,
        items: List<TextContextMenuItem>,
        selectAllKey: Any = ConversationTextContextMenuKeys.SelectAll,
    ): Pair<FakeSession, List<TextContextMenuItem>> {
        val session = FakeSession()
        updateAndSettle { items.single { it.key == selectAllKey }.onClick.invoke(session) }
        assertNotNull(provider.dataProvider)
        return session to readMenuItems(provider)
    }

    protected fun assertSelectionContent(selected: String, expectedContent: List<String>) {
        val forbiddenLabels =
            listOf(
                "Kotlin",
                "Diagram",
                "Table",
                "Diagram source",
                "Couldn’t render this diagram",
                "Showing 12 / 16 lines",
                "View full code",
            )

        for (token in expectedContent) {
            assertTrue("Expected '$token' in: $selected", selected.contains(token))
        }
        for (label in forbiddenLabels) {
            assertFalse(
                "Control label '$label' leaked into: $selected",
                selected.contains(label),
            )
        }
    }

    protected fun longClickMenu(
        provider: CapturingToolbarProvider,
        label: String,
        scroll: Boolean = false,
    ): List<TextContextMenuItem> {
        partialText(label)
            .let { if (scroll) it.performScrollTo() else it }
            .performTouchInput { longClick() }
        waitMainIdle(5_000) { provider.dataProvider != null }
        return readMenuItems(provider)
    }

    protected fun invokeMenuItem(provider: CapturingToolbarProvider, item: TextContextMenuItem) {
        val session = FakeSession()
        compose.runOnIdle { item.onClick.invoke(session) }
        waitMainIdle(5_000) { provider.dataProvider == null }
        assertTrue(session.closed)
    }

    protected fun resetClipboard(): Unit = compose.runOnIdle {
        compose.activity
            .clipboardManager()
            .setPrimaryClip(ClipData.newPlainText("test", "__clipboard_sentinel__"))
    }

    private fun clipboardText(): String? = compose.runOnIdle {
        compose.activity.clipboardManager().primaryClip?.getItemAt(0)?.text?.toString()
    }

    protected fun awaitClipboardUpdate(): String {
        var copied: String? = null
        waitMainIdle(5_000) {
            copied = clipboardText()?.takeUnless { it == "__clipboard_sentinel__" }
            copied != null
        }
        return checkNotNull(copied)
    }

    protected fun copySelectedCode(provider: CapturingToolbarProvider, substring: String): String {
        resetClipboard()
        node(hasTestTag("conversation_code_source") and hasText(substring, substring = true))
            .performScrollTo()
            .performTouchInput { longClick(Offset(16.dp.toPx(), 10.dp.toPx())) }
        waitMainIdle(5_000) { provider.dataProvider != null }
        val session = FakeSession()
        compose.runOnIdle {
            readMenuItems(provider)
                .single { it.key == TextContextMenuKeys.CopyKey }
                .onClick
                .invoke(session)
        }
        assertTrue(session.closed)
        val copied = awaitClipboardUpdate()
        provider.dismiss()
        waitMainIdle(5_000) { provider.dataProvider == null }
        return copied
    }
}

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
        onQuote: ((ComposerFeedbackSelection) -> Boolean)? = { true },
        onFork: ((HistoryMessage, ComposerFeedbackSelection) -> Boolean)? = { _, _ -> true },
        inputMode: InputModeManager? = null,
    ): Pair<CapturingToolbarProvider, List<TextContextMenuItem>> {
        val provider =
            renderWithContextMenu(inputMode = inputMode) {
                ConversationMessageRow(
                    ConversationMessage(reply),
                    onQuoteSelection = onQuote,
                    onForkSelection = onFork,
                )
            }
        return provider to longClickMenu(provider, label)
    }

    private fun renderMarkdownReply(
        reply: HistoryMessage,
        mermaid: ConversationMermaidRenderer? = null,
        onOpenFullCode: (ConversationCodeTarget) -> Unit = {},
        onQuote: (ComposerFeedbackSelection) -> Boolean = { true },
        onFork: (HistoryMessage, ComposerFeedbackSelection) -> Boolean = { _, _ -> true },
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
        assertFalse(items.hasKey(ConversationTextContextMenuKeys.Quote))
        assertFalse(items.hasKey(ConversationTextContextMenuKeys.Fork))
        assertFalse(items.hasKey(ConversationTextContextMenuKeys.SelectAll))
        assertFalse(items.any { it.key is ConversationTextContextMenuKeys.ProcessText })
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
        selectAllKey: Any = ConversationTextContextMenuKeys.SelectAll,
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

    private fun feedbackDraft(vararg blocks: ComposerFeedbackBlock) =
        EditableComposerDraft(
            dirty = true,
            feedbackBlocks = blocks.toList(),
            textGaps = List(blocks.size + 1) { ComposerTextGap("g-$it") },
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
        withDraftComposer(compose.activity, temporary.root, draft) { model ->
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
        onQuote: (ComposerFeedbackSelection) -> Boolean = { true },
        test: (CapturingToolbarProvider, List<TextContextMenuItem>) -> Unit,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val model =
            MailDraftModel(
                testMailDraftService(),
                WorkspaceFeatureSwitches({ emptySet() }),
                {},
                scope,
            )
        try {
            val provider = renderWithContextMenu {
                Box(Modifier.fillMaxWidth()) {
                    MailDraftBody(
                        model = model,
                        id = id,
                        draft = draft,
                        effectiveStatus = status,
                        selectionModifier = mailSelectionQuoteModifier(onQuote),
                    ) {}
                }
            }
            test(provider, longClickMenu(provider, draft.body))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun singleAndMultiQuoteRenderOptionAChromeCountAndNoteEditing() {
        val mailSource = ComposerFeedbackSource.Mail("mail-1", ComposerFeedbackMailStatus.DRAFT)
        val initial =
            feedbackDraft(
                ComposerFeedbackBlock("q-1", "First excerpt from email draft", source = mailSource),
            )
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
            compose.runOnIdle {
                assertTrue(model.addFeedback(target, ComposerFeedbackSelection("Second excerpt")))
            }
            waitMainIdle(5_000) { model.uiState.value.draft(target)?.feedbackBlocks?.size == 2 }
            compose.waitForIdle()
            assertDisplayed(tag("composer_quote_count"), text("2 quotes"))
            val secondId = model.uiState.value.draft(target)!!.feedbackBlocks[1].id
            tag("composer_quote_remove_q-1").performClick()
            waitMainIdle(5_000) { model.uiState.value.draft(target)?.feedbackBlocks?.size == 1 }
            compose.waitForIdle()
            tag("composer_quote_count").assertDoesNotExist()
            tag("composer_quote_remove_$secondId").performClick()
            waitMainIdle(5_000) { !model.uiState.value.hasFeedback(target) }
            compose.waitForIdle()
            tag("composer_feedback_blocks").assertDoesNotExist()
            tag("message_input").assertIsDisplayed()
        }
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
                ConversationLinkActions({ link, _ -> opened += link }, null, {}),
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
        assertTrue(paragraph.captureToImage().toPixelMap().containsColor(linkColor, .06f))
        val layout = paragraph.textLayoutResult()
        val point = layout.getBoundingBox(layout.layoutInput.text.text.indexOf("Weekly")).center
        paragraph.performTouchInput { longClick(point) }
        waitMainIdle(5_000) { provider.dataProvider != null }
        assertTrue(opened.isEmpty())
        val items = readMenuItems(provider)
        assertNativeOnlyMenu(items)
        val (_, expanded) = selectAll(provider, items, TextContextMenuKeys.SelectAllKey)
        assertFalse(paragraph.captureToImage().toPixelMap().containsColor(linkColor, .06f))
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
            feedbackDraft(ComposerFeedbackBlock("q", "Quote", raw, listOf(project)))
                .copy(
                    textGaps =
                        listOf(
                            ComposerTextGap("before", raw, listOf(chat)),
                            ComposerTextGap("after"),
                        ),
                )
        withComposerField(draft) { model, target ->
            val gap = tag("composer_gap_before")
            val note = tag("composer_quote_note_q")
            for ((editor, type) in listOf(gap to "Chat", note to "Project")) {
                val layout = editor.textLayoutResult()
                assertEquals(17.sp, layout.layoutInput.style.fontSize)
                assertEquals((17 * OkouLineHeightRatio).sp, layout.layoutInput.style.lineHeight)
                assertEquals(
                    raw,
                    editor.fetchSemanticsNode().config[SemanticsProperties.InputText].text,
                )
                editor.assertTextContains(type, substring = true)
            }
            resetClipboard()
            note.performClick().performTextInputSelection(TextRange(0, raw.length))
            note.performSemanticsAction(SemanticsActions.CopyText)
            assertEquals(raw, awaitClipboardUpdate())
            compose.runOnIdle {
                val saved = checkNotNull(model.uiState.value.draft(target))
                assertEquals(listOf(project), saved.feedbackBlocks.single().noteMentions)
                assertEquals(listOf(chat), saved.textGaps.first().mentions)
            }
            resetClipboard()
            note.performTextInputSelection(TextRange(0, raw.length))
            note.performSemanticsAction(SemanticsActions.CutText)
            assertEquals(raw, awaitClipboardUpdate())
            compose.runOnIdle {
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
                ComposerFeedbackBlock(
                    "q-1",
                    "Long quoted sentence that wraps across two lines inside narrow composer bounds",
                ),
                ComposerFeedbackBlock(
                    "q-2",
                    "Second long quoted sentence for multi-quote layout verification",
                ),
            )
        withComposerField(draft, fontScale = 2f, boxSize = DpSize(320.dp, 480.dp)) { _, _ ->
            val cardBounds = tag("chat_input_card").displayedBounds()
            assertDisplayed(tag("composer_feedback_blocks"), tag("composer_quote_count"))
            val sendBounds =
                desc(compose.activity.getString(UiR.string.composer_send))
                    .assertIsDisplayed()
                    .assertIsEnabled()
                    .bounds()
            assertTrue(sendBounds.right <= cardBounds.right)
            assertTrue(sendBounds.bottom <= cardBounds.bottom)
        }
    }

    @Test
    fun optionAQuoteHeaderRespectsRtlLayoutDirection() {
        val draft = feedbackDraft(ComposerFeedbackBlock("q-rtl", "RTL quoted passage"))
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
        var quoted: ComposerFeedbackSelection? = null
        var forked: Pair<HistoryMessage, ComposerFeedbackSelection>? = null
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
                ConversationTextContextMenuKeys.Quote,
                ConversationTextContextMenuKeys.Fork,
                ConversationTextContextMenuKeys.SelectAll,
            )
        assertFalse(items.hasKey(TextContextMenuKeys.SelectAllKey))
        invokeMenuItem(provider, quoteItem)
        val capturedQuote = checkNotNull(quoted)
        assertEquals(CHAT_EVENT, capturedQuote.eventId)
        val range = checkNotNull(capturedQuote.range)
        assertEquals(capturedQuote.quote, text.substring(range.start, range.end))
        invokeMenuItem(
            provider,
            longClickMenu(provider, text).item(ConversationTextContextMenuKeys.Fork),
        )
        val (forkedMessage, forkedSelection) = checkNotNull(forked)
        assertEquals(reply.id, forkedMessage.id)
        assertEquals(CHAT_EVENT, forkedSelection.eventId)
        assertNotNull(forkedSelection.range)
    }

    @Test
    fun aSelectedWorkflowStepKeepsItsActionsWhenAConfirmationArrives() {
        val card = recapEvent(1)
        var history by mutableStateOf(projectEvents(card))
        var quoted: ComposerFeedbackSelection? = null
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
        assertTrue(longClickMenu(provider, "Notify").hasKey(ConversationTextContextMenuKeys.Quote))
        history = projectEvents(card, recapEvent(2, "Saved"))
        text("Saved").assertIsDisplayed()
        invokeMenuItem(
            provider,
            readMenuItems(provider).item(ConversationTextContextMenuKeys.Quote),
        )
        assertEquals("Notify", quoted?.quote)
        assertEquals("save-1", quoted?.eventId)
        invokeMenuItem(
            provider,
            longClickMenu(provider, "Notify").item(ConversationTextContextMenuKeys.Fork),
        )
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
        assertTrue(items.hasKey(ConversationTextContextMenuKeys.Quote))
        assertFalse(items.hasKey(ConversationTextContextMenuKeys.Fork))
    }

    @Test
    fun forkableAssistantReplyStillInjectsForkWhenQuoteIsUnavailable() {
        val text = "Forkable unsupported reply."
        val reply = assistantReply(text, seqId = 9)
        var forked: Pair<HistoryMessage, ComposerFeedbackSelection>? = null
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
        assertFalse(items.hasKey(ConversationTextContextMenuKeys.Quote))
        invokeMenuItem(provider, items.item(ConversationTextContextMenuKeys.Fork))
        assertEquals(reply.id, checkNotNull(forked).first.id)
    }

    @Test
    fun mailDraftBodyInjectsQuoteWithMailSourceAndOmitsFork() {
        val draft =
            mailDraft()
                .copy(
                    status = MailDraftStatus.SENT,
                    gmailMessageId = "gmail-msg-99",
                    body = "Quarterly forecast summary approved.",
                )
        var captured: ComposerFeedbackSelection? = null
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
                    ConversationTextContextMenuKeys.Quote,
                    ConversationTextContextMenuKeys.SelectAll,
                )
            assertFalse(items.hasKey(TextContextMenuKeys.SelectAllKey))
            assertFalse(items.hasKey(ConversationTextContextMenuKeys.Fork))
            invokeMenuItem(provider, quoteItem)
            val selection = checkNotNull(captured)
            assertNull(selection.eventId)
            assertNull(selection.range)
            assertEquals(
                ComposerFeedbackSource.Mail(
                    "mail-1",
                    ComposerFeedbackMailStatus.SENT,
                    sentId = "gmail-msg-99",
                ),
                selection.source,
            )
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
        var quoted: ComposerFeedbackSelection? = null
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
        assertFalse(expandedItems.hasKey(ConversationTextContextMenuKeys.SelectAll))
        assertFalse(expandedItems.hasKey(TextContextMenuKeys.SelectAllKey))
        invokeMenuItem(provider, expandedItems.item(ConversationTextContextMenuKeys.Quote))
        assertEquals(text, checkNotNull(quoted).quote)
    }

    @Test
    fun prioritizedSelectAllClosesMenuInKeyboardMode() {
        val text = "Alpha bravo charlie delta echo."
        val reply = assistantReply(text, seqId = 14)
        val keyboard = testInputModeManager({ InputMode.Keyboard }) { true }
        val (_, keyboardItems) = openReplyMenu(reply, text, inputMode = keyboard)
        val keyboardSession = FakeSession()
        updateAndSettle {
            keyboardItems
                .item(ConversationTextContextMenuKeys.SelectAll)
                .onClick
                .invoke(keyboardSession)
        }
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
                ConversationTextContextMenuKeys.Quote,
                ConversationTextContextMenuKeys.Fork,
                ConversationTextContextMenuKeys.SelectAll,
                trailing = {
                    it.key is ConversationTextContextMenuKeys.ProcessText && it.label == "Translate"
                },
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
        assertEquals(
            ComponentName("com.example.translate", "com.example.translate.TranslateActivity"),
            launched.component,
        )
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
            val quoteLabel = stringResource(R.string.conversation_selection_quote)
            val forkLabel = stringResource(R.string.conversation_selection_fork)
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
        compose.runOnIdle { selectionState.select(TextRange(5, 8)) }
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
        val quoted = mutableListOf<ComposerFeedbackSelection>()
        val forked = mutableListOf<ComposerFeedbackSelection>()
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
                onFork = { _, selection ->
                    forked += selection
                    true
                },
            )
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
            selectAllAndInvoke(provider, "Intro paragraph.", ConversationTextContextMenuKeys.Quote)
            assertCleanSelection(quoted.last().quote)
            if (includeFork) {
                selectAllAndInvoke(
                    provider,
                    "Intro paragraph.",
                    ConversationTextContextMenuKeys.Fork,
                )
                assertCleanSelection(forked.last().quote)
            }
        }
        // Collapsed Mermaid state: Select all -> Copy, Quote, and Fork exclude all controls.
        assertCopyAndQuoteClean(includeFork = true)
        // Expand Mermaid source -> its label still excluded, expanded source directly copyable.
        val mermaidSource =
            hasTestTag("conversation_code_source") and hasText("flowchart LR", substring = true)
        text("Diagram source").performScrollTo().performClick()
        waitMainIdle(5_000) { hasAny(mermaidSource) }
        assertCopyAndQuoteClean()
        // Direct selection inside expanded Mermaid source and Kotlin code card stays copyable.
        for ((needle, source, label) in
            listOf(
                Triple("flowchart LR", validMermaid, "expanded Mermaid source"),
                Triple("const val checkpoint1", kotlinSource, "Kotlin code"),
            )) {
            val token = copySelectedCode(provider, needle)
            assertTrue(
                "Expected $label token, got '$token'",
                token.isNotBlank() && source.contains(token),
            )
        }
        // Dedicated Copy code, Copy table, Diagram source, and View full code actions stay intact.
        resetClipboard()
        compose.onAllNodesWithContentDescription("Copy code")[0].performScrollTo().performClick()
        assertEquals(kotlinSource, awaitClipboardUpdate())
        resetClipboard()
        val table = node(hasTableCopy)
        compose.runOnIdle { table.copyTable() }
        assertEquals("Metric\tValue\nLatency\t42ms", awaitClipboardUpdate())

        text("View full code").performScrollTo().clickAndSettle()
        assertEquals(1, openedFullCode.size)
        text("Diagram source").performScrollTo().performClick()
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
        for (forbidden in listOf("Kotlin", "Table")) {
            assertFalse(copied.contains(forbidden))
        }
    }

    @Test
    fun quoteRemoveButtonDrawsKeyboardFocusOutlineAndHonorsDisabledOpacity() {
        val keyboard = testInputModeManager({ InputMode.Keyboard }) { true }
        val editAvailable = mutableStateOf(true)
        val initial = feedbackDraft(ComposerFeedbackBlock("q-1", "Quoted excerpt"))
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        withComposerField(initial, editAvailable = editAvailable, inputMode = keyboard) { _, _ ->
            val removeButton = tag("composer_quote_remove_q-1")
            val unfocusedPixels = removeButton.captureToImage().toPixelMap()
            assertTrue(
                "Enabled quote-remove icon should tint with onSurfaceVariant",
                unfocusedPixels.containsColor(colors.onSurfaceVariant, tolerance = 0.04f),
            )
            removeButton.focus(assertSuccess = false).assertIsFocused()
            val focusedPixels = removeButton.captureToImage().toPixelMap()
            assertTrue(
                "Focused quote-remove button should draw an onSurface keyboard focus outline",
                hasAddedColorPixels(unfocusedPixels, focusedPixels, colors.onSurface.toArgb()),
            )

            updateAndSettle { editAvailable.value = false }
            removeButton.assertIsNotEnabled()
            val disabledPixels = removeButton.captureToImage().toPixelMap()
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

/** Robolectric API 35 lacks a Surface-backed Magnifier popup; avoid NPE on selection dismiss. */
@Implements(Magnifier::class)
class NoOpMagnifierShadow {
    @Implementation fun show(sourceCenterX: Float, sourceCenterY: Float) = Unit

    @Implementation
    fun show(
        sourceCenterX: Float,
        sourceCenterY: Float,
        magnifierCenterX: Float,
        magnifierCenterY: Float,
    ) = Unit

    @Implementation fun update() = Unit

    @Implementation fun dismiss() = Unit

    @Implementation fun getWidth(): Int = 100

    @Implementation fun getHeight(): Int = 48
}
