package ai.okou.android.chat

import ai.okou.android.CHAT_EVENT
import ai.okou.android.ComposerApiFixture
import ai.okou.android.HISTORY_RUN
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.resolvePalette
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.os.Looper
import android.widget.Magnifier
import androidx.activity.ComponentActivity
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
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import java.io.File
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = TestOkouApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
    shadows = [NoOpMagnifierShadow::class],
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ComposerFeedbackUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private class CapturingToolbarProvider : TextContextMenuProvider {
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

    private class FakeSession : TextContextMenuSession {
        var closed: Boolean = false
            private set

        override fun close() {
            closed = true
        }
    }

    private fun await(condition: () -> Boolean) {
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
    }

    private fun readMenuItems(provider: CapturingToolbarProvider): List<TextContextMenuItem> =
        compose.runOnIdle {
            checkNotNull(provider.dataProvider)
                .data()
                .components
                .filterIsInstance<TextContextMenuItem>()
        }

    private fun renderWithContextMenu(
        inputMode: InputModeManager? = null,
        content: @Composable () -> Unit,
    ): CapturingToolbarProvider {
        val provider = CapturingToolbarProvider()
        compose.setContent {
            OkouTheme {
                val providers = buildList {
                    add(LocalTextContextMenuToolbarProvider provides provider)
                    if (inputMode != null) add(LocalInputModeManager provides inputMode)
                }
                CompositionLocalProvider(*providers.toTypedArray(), content = content)
            }
        }
        compose.waitForIdle()
        return provider
    }

    private fun registerProcessTextActivity(
        packageName: String,
        className: String,
        label: String,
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

    private fun longClickMenu(
        provider: CapturingToolbarProvider,
        text: String,
    ): List<TextContextMenuItem> {
        compose.onNodeWithText(text, substring = true).performTouchInput { longClick() }
        await { provider.dataProvider != null }
        return readMenuItems(provider)
    }

    private fun openReplyMenu(
        reply: HistoryMessage,
        text: String,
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
        return provider to longClickMenu(provider, text)
    }

    private fun invokeMenuItem(provider: CapturingToolbarProvider, item: TextContextMenuItem) {
        val session = FakeSession()
        compose.runOnIdle { item.onClick.invoke(session) }
        await { provider.dataProvider == null }
        assertTrue(session.closed)
    }

    private fun resetClipboard() {
        compose.runOnIdle {
            checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java))
                .setPrimaryClip(ClipData.newPlainText("test", "__clipboard_sentinel__"))
        }
    }

    private fun clipboardText(): String? = compose.runOnIdle {
        checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java))
            .primaryClip
            ?.getItemAt(0)
            ?.text
            ?.toString()
    }

    private fun awaitClipboardUpdate(): String {
        var copied: String? = null
        await {
            copied = clipboardText()?.takeUnless { it == "__clipboard_sentinel__" }
            copied != null
        }
        return checkNotNull(copied)
    }

    private fun selectAllAndCopy(
        provider: CapturingToolbarProvider,
        anchorText: String,
        selectAllKey: Any,
    ): String {
        compose.onNodeWithText(anchorText, substring = true).performScrollTo().performTouchInput {
            longClick()
        }
        await { provider.dataProvider != null }
        val selectAllItem = readMenuItems(provider).single { it.key == selectAllKey }
        val session = FakeSession()
        compose.runOnIdle { selectAllItem.onClick.invoke(session) }
        compose.waitForIdle()
        assertNotNull(provider.dataProvider)
        resetClipboard()
        val copyItem = readMenuItems(provider).single { it.key == TextContextMenuKeys.CopyKey }
        invokeMenuItem(provider, copyItem)
        return awaitClipboardUpdate()
    }

    private fun selectAllAndInvoke(
        provider: CapturingToolbarProvider,
        anchorText: String,
        actionKey: Any,
    ) {
        compose.onNodeWithText(anchorText, substring = true).performScrollTo().performTouchInput {
            longClick()
        }
        await { provider.dataProvider != null }
        val selectAllItem =
            readMenuItems(provider).single { it.key == ConversationTextContextMenuKeys.SelectAll }
        val session = FakeSession()
        compose.runOnIdle { selectAllItem.onClick.invoke(session) }
        compose.waitForIdle()
        assertNotNull(provider.dataProvider)
        val action = readMenuItems(provider).single { it.key == actionKey }
        invokeMenuItem(provider, action)
    }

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
    ) {
        ComposerApiFixture().use { fixture ->
            val journal = ComposerJournalStore(compose.activity, temporary.root)
            val viewModels = ViewModelStore()
            val target = ComposerTarget()
            try {
                val saved =
                    ComposerJournal(
                        CURRENT_COMPOSER_JOURNAL_FORMAT,
                        drafts = mapOf(ServerDraftTarget().key to draft),
                    )
                assertEquals(
                    ComposerCommit.Committed,
                    runBlocking { journal.persist(fixture.identity, saved).await() },
                )
                val model =
                    ChatComposerModel(fixture.service, journal, fixture.identity, { true }, {}, {})
                viewModels.put("composer", model)
                compose.runOnUiThread { model.open(target) }
                compose.setContent {
                    OkouTheme {
                        val themeColors = MaterialTheme.colorScheme
                        disabledQuoteRemoveTint =
                            IconButtonDefaults.iconButtonColors(
                                    contentColor = themeColors.onSurfaceVariant,
                                )
                                .disabledContentColor
                                .compositeOver(themeColors.surfaceContainerLow)
                        val providers = buildList {
                            add(LocalDestinationInteractive provides true)
                            if (inputMode != null) add(LocalInputModeManager provides inputMode)
                            if (fontScale != null) {
                                add(
                                    LocalDensity provides
                                        Density(LocalDensity.current.density, fontScale),
                                )
                            }
                            if (layoutDirection != null)
                                add(LocalLayoutDirection provides layoutDirection)
                        }
                        CompositionLocalProvider(*providers.toTypedArray()) {
                            if (boxSize != null)
                                Box(Modifier.size(boxSize)) {
                                    ChatComposerField(
                                        model,
                                        target,
                                        editAvailable = editAvailable.value,
                                    )
                                }
                            else
                                ChatComposerField(
                                    model,
                                    target,
                                    editAvailable = editAvailable.value,
                                )
                        }
                    }
                }
                await { model.uiState.value.journal != null }
                compose.waitForIdle()
                test(model, target)
            } finally {
                viewModels.clear()
                runBlocking { journal.close() }
            }
        }
    }

    private fun withMailBodyMenu(
        id: String,
        draft: MailDraft,
        status: MailDraftStatus,
        onQuote: (ComposerFeedbackSelection) -> Boolean = { true },
        test: (CapturingToolbarProvider, List<TextContextMenuItem>) -> Unit,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val model = mailModel(scope)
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

    private fun mailModel(scope: CoroutineScope): MailDraftModel {
        val service =
            object : MailDraftService {
                override suspend fun get(id: String): MailDraft = error("unused")

                override suspend fun getBatch(id: String): MailDraftBatch = error("unused")

                override fun reviewBatch(id: String) = error("unused")

                override suspend fun reviewGmail(
                    id: String,
                    messageId: String,
                    answer: GmailAnswer?,
                    action: GmailAction,
                ): Nothing = error("Unexpected Gmail review")

                override suspend fun send(id: String): MailDraft = error("unused")

                override suspend fun sendBatch(ids: List<String>): MailDraftBatchSendResponse =
                    error("unused")

                override suspend fun delete(id: String) = error("unused")

                override suspend fun part(id: String, partId: String, maxBytes: Long): ByteArray =
                    error("unused")

                override suspend fun downloadPart(
                    id: String,
                    partId: String,
                    file: File,
                    maxBytes: Long,
                ) = error("unused")
            }
        return MailDraftModel(service, WorkspaceFeatureSwitches({ emptySet() }), {}, scope)
    }

    @Test
    fun singleAndMultiQuoteRenderOptionAChromeCountAndNoteEditing() {
        val mailSource = ComposerFeedbackSource.Mail("mail-1", ComposerFeedbackMailStatus.DRAFT)
        val initial =
            feedbackDraft(
                ComposerFeedbackBlock("q-1", "First excerpt from email draft", source = mailSource),
            )
        withComposerField(initial) { model, target ->
            compose.onNodeWithTag("composer_feedback_blocks").assertIsDisplayed()
            compose.onNodeWithTag("composer_quote_q-1").assertIsDisplayed()
            compose.onNodeWithText("Quoted from an email draft").assertIsDisplayed()
            compose.onNodeWithText("First excerpt from email draft").assertIsDisplayed()
            compose
                .onNodeWithTag("composer_quote_remove_q-1")
                .assertIsDisplayed()
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
            compose.onNodeWithTag("composer_quote_count").assertDoesNotExist()
            compose
                .onNodeWithContentDescription(compose.activity.getString(UiR.string.composer_send))
                .assertIsEnabled()

            compose.onNodeWithTag("composer_quote_note_q-1").performTextInput("Tighten phrasing")
            await {
                model.uiState.value.draft(target)?.feedbackBlocks?.single()?.noteText ==
                    "Tighten phrasing"
            }

            compose.runOnIdle {
                assertTrue(model.addFeedback(target, ComposerFeedbackSelection("Second excerpt")))
            }
            await { model.uiState.value.draft(target)?.feedbackBlocks?.size == 2 }
            compose.waitForIdle()
            compose.onNodeWithTag("composer_quote_count").assertIsDisplayed()
            compose.onNodeWithText("2 quotes").assertIsDisplayed()

            val secondId = model.uiState.value.draft(target)!!.feedbackBlocks[1].id
            compose.onNodeWithTag("composer_quote_remove_q-1").performClick()
            await { model.uiState.value.draft(target)?.feedbackBlocks?.size == 1 }
            compose.waitForIdle()
            compose.onNodeWithTag("composer_quote_count").assertDoesNotExist()

            compose.onNodeWithTag("composer_quote_remove_$secondId").performClick()
            await { !model.uiState.value.hasFeedback(target) }
            compose.waitForIdle()
            compose.onNodeWithTag("composer_feedback_blocks").assertDoesNotExist()
            compose.onNodeWithTag("message_input").assertIsDisplayed()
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
            val cardBounds =
                compose
                    .onNodeWithTag("chat_input_card")
                    .assertIsDisplayed()
                    .getUnclippedBoundsInRoot()
            compose.onNodeWithTag("composer_feedback_blocks").assertIsDisplayed()
            compose.onNodeWithTag("composer_quote_count").assertIsDisplayed()
            val sendBounds =
                compose
                    .onNodeWithContentDescription(
                        compose.activity.getString(UiR.string.composer_send),
                    )
                    .assertIsDisplayed()
                    .assertIsEnabled()
                    .getUnclippedBoundsInRoot()
            assertTrue(sendBounds.right <= cardBounds.right)
            assertTrue(sendBounds.bottom <= cardBounds.bottom)
        }
    }

    @Test
    fun optionAQuoteHeaderRespectsRtlLayoutDirection() {
        val draft = feedbackDraft(ComposerFeedbackBlock("q-rtl", "RTL quoted passage"))
        withComposerField(draft, layoutDirection = LayoutDirection.Rtl) { _, _ ->
            val quoteTextBounds =
                compose
                    .onNodeWithText("RTL quoted passage")
                    .assertIsDisplayed()
                    .getUnclippedBoundsInRoot()
            val removeBounds =
                compose
                    .onNodeWithTag("composer_quote_remove_q-rtl")
                    .assertIsDisplayed()
                    .getUnclippedBoundsInRoot()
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
        val copyIndex = items.indexOfFirst { it.key == TextContextMenuKeys.CopyKey }
        val quoteIndex = items.indexOfFirst { it.key == ConversationTextContextMenuKeys.Quote }
        val forkIndex = items.indexOfFirst { it.key == ConversationTextContextMenuKeys.Fork }
        val selectAllIndex = items.indexOfFirst {
            it.key == ConversationTextContextMenuKeys.SelectAll
        }
        assertTrue(copyIndex >= 0)
        assertTrue(quoteIndex > copyIndex)
        assertTrue(forkIndex > quoteIndex)
        assertTrue(selectAllIndex > forkIndex)
        assertFalse(items.any { it.key == TextContextMenuKeys.SelectAllKey })

        invokeMenuItem(provider, items[quoteIndex])
        val capturedQuote = checkNotNull(quoted)
        assertEquals(CHAT_EVENT, capturedQuote.eventId)
        val range = checkNotNull(capturedQuote.range)
        assertEquals(capturedQuote.quote, text.substring(range.start, range.end))

        val forkItem =
            longClickMenu(provider, text).single { it.key == ConversationTextContextMenuKeys.Fork }
        invokeMenuItem(provider, forkItem)
        val (forkedMessage, forkedSelection) = checkNotNull(forked)
        assertEquals(reply.id, forkedMessage.id)
        assertEquals(CHAT_EVENT, forkedSelection.eventId)
        assertNotNull(forkedSelection.range)
    }

    @Test
    fun aSelectedWorkflowStepKeepsItsActionsWhenAConfirmationArrives() {
        val card = recapEvent(1)
        var history by mutableStateOf(recapHistory(card))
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
        val items = longClickMenu(provider, "Notify")
        assertTrue(items.any { it.key == ConversationTextContextMenuKeys.Quote })
        history = recapHistory(card, recapEvent(2, "Saved"))
        compose.onNodeWithText("Saved").assertIsDisplayed()
        val quote =
            readMenuItems(provider).single { it.key == ConversationTextContextMenuKeys.Quote }
        invokeMenuItem(provider, quote)
        assertEquals("Notify", quoted?.quote)
        assertEquals("save-1", quoted?.eventId)
        val fork =
            longClickMenu(provider, "Notify").single {
                it.key == ConversationTextContextMenuKeys.Fork
            }
        invokeMenuItem(provider, fork)
        assertEquals("save-1", forked?.id)
    }

    @Test
    fun streamingAndErrorAssistantRepliesDoNotInjectQuoteOrFork() {
        registerProcessTextActivity(
            packageName = "com.example.translate",
            className = "com.example.translate.TranslateActivity",
            label = "Translate",
            exported = true,
        )
        val text = "Streaming alpha bravo."
        val (_, streamingItems) =
            openReplyMenu(assistantReply(text, seqId = 1, streaming = true), text)
        assertTrue(streamingItems.any { it.key == TextContextMenuKeys.CopyKey })
        assertTrue(streamingItems.any { it.key == TextContextMenuKeys.SelectAllKey })
        assertTrue(streamingItems.any { it.key is ProcessTextKey && it.label == "Translate" })
        assertFalse(streamingItems.any { it.key == ConversationTextContextMenuKeys.Quote })
        assertFalse(streamingItems.any { it.key == ConversationTextContextMenuKeys.Fork })
        assertFalse(streamingItems.any { it.key == ConversationTextContextMenuKeys.SelectAll })
        assertFalse(streamingItems.any { it.key is ConversationTextContextMenuKeys.ProcessText })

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
        assertTrue(items.any { it.key == ConversationTextContextMenuKeys.Quote })
        assertFalse(items.any { it.key == ConversationTextContextMenuKeys.Fork })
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
        assertTrue(items.any { it.key == TextContextMenuKeys.CopyKey })
        assertFalse(items.any { it.key == ConversationTextContextMenuKeys.Quote })
        invokeMenuItem(provider, items.single { it.key == ConversationTextContextMenuKeys.Fork })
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
            val copyIndex = items.indexOfFirst { it.key == TextContextMenuKeys.CopyKey }
            val quoteIndex = items.indexOfFirst { it.key == ConversationTextContextMenuKeys.Quote }
            val selectAllIndex = items.indexOfFirst {
                it.key == ConversationTextContextMenuKeys.SelectAll
            }
            assertTrue(copyIndex >= 0)
            assertTrue(quoteIndex > copyIndex)
            assertTrue(selectAllIndex > quoteIndex)
            assertFalse(items.any { it.key == TextContextMenuKeys.SelectAllKey })
            assertFalse(items.any { it.key == ConversationTextContextMenuKeys.Fork })
            invokeMenuItem(
                provider,
                items[quoteIndex],
            )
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
            assertTrue(items.any { it.key == TextContextMenuKeys.CopyKey })
            assertTrue(items.any { it.key == TextContextMenuKeys.SelectAllKey })
            assertFalse(items.any { it.key == ConversationTextContextMenuKeys.Quote })
            assertFalse(items.any { it.key == ConversationTextContextMenuKeys.Fork })
            assertFalse(items.any { it.key == ConversationTextContextMenuKeys.SelectAll })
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
        val selectAllItem = items.single { it.key == ConversationTextContextMenuKeys.SelectAll }
        val touchSession = FakeSession()
        compose.runOnIdle { selectAllItem.onClick.invoke(touchSession) }
        compose.waitForIdle()
        assertFalse(touchSession.closed)
        assertNotNull(provider.dataProvider)

        val expandedItems = readMenuItems(provider)
        assertFalse(expandedItems.any { it.key == ConversationTextContextMenuKeys.SelectAll })
        assertFalse(expandedItems.any { it.key == TextContextMenuKeys.SelectAllKey })
        invokeMenuItem(
            provider,
            expandedItems.single { it.key == ConversationTextContextMenuKeys.Quote },
        )
        assertEquals(text, checkNotNull(quoted).quote)
    }

    @Test
    fun prioritizedSelectAllClosesMenuInKeyboardMode() {
        val text = "Alpha bravo charlie delta echo."
        val reply = assistantReply(text, seqId = 14)
        val keyboard =
            object : InputModeManager {
                override val inputMode = InputMode.Keyboard

                override fun requestInputMode(inputMode: InputMode) = true
            }
        val (_, keyboardItems) = openReplyMenu(reply, text, inputMode = keyboard)
        val keyboardSelectAll = keyboardItems.single {
            it.key == ConversationTextContextMenuKeys.SelectAll
        }
        val keyboardSession = FakeSession()
        compose.runOnIdle { keyboardSelectAll.onClick.invoke(keyboardSession) }
        compose.waitForIdle()
        assertTrue(keyboardSession.closed)
    }

    @Test
    fun processTextActionsAppearAfterQuoteForkAndSelectAllAndExcludePrivateTargets() {
        registerProcessTextActivity(
            packageName = "com.example.translate",
            className = "com.example.translate.TranslateActivity",
            label = "Translate",
            exported = true,
        )
        registerProcessTextActivity(
            packageName = "com.example.privateapp",
            className = "com.example.privateapp.PrivateActivity",
            label = "Private",
            exported = false,
        )
        registerProcessTextActivity(
            packageName = "com.example.protectedapp",
            className = "com.example.protectedapp.ProtectedActivity",
            label = "Protected",
            exported = true,
            permission = "com.example.permission.PROTECTED",
        )
        val text = "Alpha bravo charlie delta echo."
        val (_, items) = openReplyMenu(assistantReply(text, seqId = 12), text)
        val copyIndex = items.indexOfFirst { it.key == TextContextMenuKeys.CopyKey }
        val quoteIndex = items.indexOfFirst { it.key == ConversationTextContextMenuKeys.Quote }
        val forkIndex = items.indexOfFirst { it.key == ConversationTextContextMenuKeys.Fork }
        val selectAllIndex = items.indexOfFirst {
            it.key == ConversationTextContextMenuKeys.SelectAll
        }
        val translateIndex = items.indexOfFirst {
            it.key is ConversationTextContextMenuKeys.ProcessText && it.label == "Translate"
        }
        assertTrue(copyIndex >= 0)
        assertTrue(quoteIndex > copyIndex)
        assertTrue(forkIndex > quoteIndex)
        assertTrue(selectAllIndex > forkIndex)
        assertTrue(translateIndex > selectAllIndex)
        assertFalse(items.any { it.key is ProcessTextKey })
        assertFalse(items.any { it.label == "Private" })
        assertFalse(items.any { it.label == "Protected" })

        val session = FakeSession()
        compose.runOnIdle { items[translateIndex].onClick.invoke(session) }
        compose.waitForIdle()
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
        registerProcessTextActivity(
            packageName = "com.example.translate",
            className = "com.example.translate.TranslateActivity",
            label = "Translate",
            exported = true,
        )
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
        await { provider.dataProvider != null }
        val items = readMenuItems(provider)
        assertTrue(items.any { it.key == TextContextMenuKeys.CopyKey })
        assertTrue(items.any { it.key == TextContextMenuKeys.SelectAllKey })
        assertTrue(items.any { it.key is ProcessTextKey && it.label == "Translate" })
        assertFalse(items.any { it.key == ConversationTextContextMenuKeys.Quote })
        assertFalse(items.any { it.key == ConversationTextContextMenuKeys.Fork })
        assertFalse(items.any { it.key == ConversationTextContextMenuKeys.SelectAll })
        assertFalse(items.any { it.key is ConversationTextContextMenuKeys.ProcessText })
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
        val renderer = ConversationMermaidRenderer(compose.activity)
        val codeActions =
            ConversationCodeActions(
                open = { target, _ -> openedFullCode += target },
                returning = null,
                restored = {},
                feedback = {},
                mermaid = renderer,
            )

        val provider = renderWithContextMenu {
            CompositionLocalProvider(
                LocalDestinationInteractive provides true,
                LocalConversationCopy provides ConversationCopyActions {},
            ) {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    ConversationMessageRow(
                        ConversationMessage(reply),
                        code = codeActions,
                        onQuoteSelection = {
                            quoted += it
                            true
                        },
                        onForkSelection = { _, selection ->
                            forked += selection
                            true
                        },
                    )
                }
            }
        }
        await { compose.onAllNodes(hasText("Show source")).fetchSemanticsNodes().isNotEmpty() }
        await {
            compose
                .onAllNodes(hasText("Couldn’t render this diagram"))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }

        val forbiddenLabels =
            listOf(
                "Kotlin",
                "Mermaid",
                "Table",
                "Show source",
                "Hide source",
                "Couldn’t render this diagram",
                "Showing 12 / 16 lines",
                "View full code",
            )

        fun assertCleanSelection(text: String) {
            assertTrue("Expected intro prose in: $text", text.contains("Intro paragraph."))
            assertTrue("Expected table header Metric in: $text", text.contains("Metric"))
            assertTrue("Expected table header Value in: $text", text.contains("Value"))
            assertTrue("Expected table cell Latency in: $text", text.contains("Latency"))
            assertTrue("Expected table cell 42ms in: $text", text.contains("42ms"))
            assertTrue("Expected outro prose in: $text", text.contains("Outro paragraph."))
            for (label in forbiddenLabels) {
                assertFalse("Control label '$label' leaked into: $text", text.contains(label))
            }
        }

        // Control labels themselves cannot start a text selection toolbar.
        for (controlText in
            listOf(
                "Kotlin",
                "Table",
                "Couldn’t render this diagram",
                "Showing 12 / 16 lines",
            )) {
            compose.onNodeWithText(controlText).performScrollTo().performTouchInput { longClick() }
            compose.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertNull("Expected no selection toolbar on '$controlText'", provider.dataProvider)
        }
        compose.onAllNodesWithText("Mermaid")[0].performScrollTo().performTouchInput { longClick() }
        compose.waitForIdle()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull("Expected no selection toolbar on 'Mermaid'", provider.dataProvider)

        // Collapsed Mermaid state: Select all -> Copy, Quote, and Fork exclude all controls.
        assertCleanSelection(
            selectAllAndCopy(
                provider,
                "Intro paragraph.",
                ConversationTextContextMenuKeys.SelectAll,
            ),
        )
        selectAllAndInvoke(provider, "Intro paragraph.", ConversationTextContextMenuKeys.Quote)
        assertCleanSelection(quoted.last().quote)
        selectAllAndInvoke(provider, "Intro paragraph.", ConversationTextContextMenuKeys.Fork)
        assertCleanSelection(forked.last().quote)

        // Expand Mermaid source -> Hide source still excluded, expanded source directly copyable.
        compose.onNodeWithText("Show source").performScrollTo().performClick()
        await { compose.onAllNodes(hasText("Hide source")).fetchSemanticsNodes().isNotEmpty() }
        assertCleanSelection(
            selectAllAndCopy(
                provider,
                "Intro paragraph.",
                ConversationTextContextMenuKeys.SelectAll,
            ),
        )
        selectAllAndInvoke(provider, "Intro paragraph.", ConversationTextContextMenuKeys.Quote)
        assertCleanSelection(quoted.last().quote)

        // Direct selection inside expanded Mermaid source and Kotlin code card stays copyable.
        fun copySelectedCode(substring: String): String {
            resetClipboard()
            compose
                .onNode(
                    hasTestTag("conversation_code_source") and hasText(substring, substring = true),
                )
                .performScrollTo()
                .performTouchInput { longClick(Offset(16.dp.toPx(), 10.dp.toPx())) }
            await { provider.dataProvider != null }
            val copyItem = readMenuItems(provider).single { it.key == TextContextMenuKeys.CopyKey }
            val session = FakeSession()
            compose.runOnIdle { copyItem.onClick.invoke(session) }
            assertTrue(session.closed)
            val copied = awaitClipboardUpdate()
            provider.dismiss()
            await { provider.dataProvider == null }
            return copied
        }

        val copiedMermaidToken = copySelectedCode("flowchart LR")
        assertTrue(
            "Expected expanded Mermaid source token, got '$copiedMermaidToken'",
            copiedMermaidToken.isNotBlank() && validMermaid.contains(copiedMermaidToken),
        )

        val copiedCodeToken = copySelectedCode("const val checkpoint1")
        assertTrue(
            "Expected Kotlin code token, got '$copiedCodeToken'",
            copiedCodeToken.isNotBlank() && kotlinSource.contains(copiedCodeToken),
        )

        // Dedicated Copy code, Copy table, Hide source, and View full code actions remain intact.
        resetClipboard()
        compose.onAllNodesWithContentDescription("Copy code")[0].performScrollTo().performClick()
        assertEquals(kotlinSource, awaitClipboardUpdate())

        resetClipboard()
        compose.onNodeWithContentDescription("Copy table").performScrollTo().performClick()
        assertEquals("Metric\tValue\nLatency\t42ms", awaitClipboardUpdate())

        compose.onNodeWithText("View full code").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(1, openedFullCode.size)

        compose.onNodeWithText("Hide source").performScrollTo().performClick()
        await { compose.onAllNodes(hasText("Show source")).fetchSemanticsNodes().isNotEmpty() }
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
        val reply = assistantReply(markdown, seqId = 20, streaming = true)
        val codeActions =
            ConversationCodeActions(
                open = { _, _ -> },
                returning = null,
                restored = {},
                feedback = {},
            )
        val provider = renderWithContextMenu {
            CompositionLocalProvider(
                LocalDestinationInteractive provides true,
                LocalConversationCopy provides ConversationCopyActions {},
            ) {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    ConversationMessageRow(
                        ConversationMessage(reply),
                        code = codeActions,
                        onQuoteSelection = { true },
                        onForkSelection = { _, _ -> true },
                    )
                }
            }
        }
        compose.onNodeWithText("Streaming intro.").performScrollTo().performTouchInput {
            longClick()
        }
        await { provider.dataProvider != null }
        val items = readMenuItems(provider)
        assertTrue(items.any { it.key == TextContextMenuKeys.CopyKey })
        assertTrue(items.any { it.key == TextContextMenuKeys.SelectAllKey })
        assertFalse(items.any { it.key == ConversationTextContextMenuKeys.Quote })
        assertFalse(items.any { it.key == ConversationTextContextMenuKeys.Fork })

        val session = FakeSession()
        compose.runOnIdle {
            items.single { it.key == TextContextMenuKeys.SelectAllKey }.onClick.invoke(session)
        }
        compose.waitForIdle()
        assertNotNull(provider.dataProvider)
        resetClipboard()
        invokeMenuItem(
            provider,
            readMenuItems(provider).single { it.key == TextContextMenuKeys.CopyKey },
        )
        val copied = awaitClipboardUpdate()
        assertTrue(copied.contains("Streaming intro."))
        assertTrue(copied.contains("Service"))
        assertTrue(copied.contains("Ready"))
        assertFalse(copied.contains("Kotlin"))
        assertFalse(copied.contains("Table"))
    }

    @Test
    fun quoteRemoveButtonDrawsKeyboardFocusOutlineAndHonorsDisabledOpacity() {
        val keyboard =
            object : InputModeManager {
                override val inputMode = InputMode.Keyboard

                override fun requestInputMode(inputMode: InputMode) = true
            }
        val editAvailable = mutableStateOf(true)
        val initial = feedbackDraft(ComposerFeedbackBlock("q-1", "Quoted excerpt"))
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        withComposerField(initial, editAvailable = editAvailable, inputMode = keyboard) { _, _ ->
            val removeButton = compose.onNodeWithTag("composer_quote_remove_q-1")
            val unfocusedPixels = removeButton.captureToImage().toPixelMap()
            assertTrue(
                "Enabled quote-remove icon should tint with onSurfaceVariant",
                hasColorNear(unfocusedPixels, colors.onSurfaceVariant),
            )

            removeButton.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            val focusedPixels = removeButton.captureToImage().toPixelMap()
            assertTrue(
                "Focused quote-remove button should draw an onSurface keyboard focus outline",
                hasAddedColorPixels(unfocusedPixels, focusedPixels, colors.onSurface.toArgb()),
            )

            compose.runOnIdle { editAvailable.value = false }
            compose.waitForIdle()
            removeButton.assertIsNotEnabled()
            val disabledPixels = removeButton.captureToImage().toPixelMap()
            assertFalse(
                "Disabled quote-remove icon must not retain full-opacity onSurfaceVariant",
                hasColorNear(disabledPixels, colors.onSurfaceVariant),
            )
            assertTrue(
                "Disabled quote-remove icon should use M3 disabled content color",
                hasColorNear(disabledPixels, disabledQuoteRemoveTint),
            )
        }
    }

    private fun hasColorNear(pixels: PixelMap, expected: Color, tolerance: Float = 0.04f): Boolean {
        for (x in 0 until pixels.width) {
            for (y in 0 until pixels.height) {
                val c = pixels[x, y]
                if (
                    kotlin.math.abs(c.red - expected.red) <= tolerance &&
                        kotlin.math.abs(c.green - expected.green) <= tolerance &&
                        kotlin.math.abs(c.blue - expected.blue) <= tolerance
                ) {
                    return true
                }
            }
        }
        return false
    }

    private fun hasAddedColorPixels(
        before: PixelMap,
        after: PixelMap,
        targetArgb: Int,
    ): Boolean {
        for (x in 0 until minOf(before.width, after.width)) {
            for (y in 0 until minOf(before.height, after.height)) {
                if (after[x, y].toArgb() == targetArgb && before[x, y].toArgb() != targetArgb) {
                    return true
                }
            }
        }
        return false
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
