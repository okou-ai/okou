package ai.okou.android.chat

import ai.okou.android.CHAT_EVENT
import ai.okou.android.ComposerApiFixture
import ai.okou.android.HISTORY_RUN
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.MailDraftBatch
import ai.okou.android.api.generated.SendMailDraftsResponse
import ai.okou.android.auth.WorkspaceFeatureSwitches
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuItem
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuSession
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = TestOkouApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ComposerFeedbackUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private class CapturingToolbarProvider : TextContextMenuProvider {
        var dataProvider: TextContextMenuDataProvider? = null
            private set

        override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider) {
            this.dataProvider = dataProvider
            try {
                CompletableDeferred<Unit>().await()
            } finally {
                if (this.dataProvider === dataProvider) {
                    this.dataProvider = null
                }
            }
        }
    }

    private class FakeSession : TextContextMenuSession {
        var closed: Boolean = false
            private set

        override fun close() {
            closed = true
        }
    }

    private fun withComposerModel(
        draft: EditableComposerDraft = EditableComposerDraft(),
        test: (ChatComposerModel, ComposerTarget) -> Unit,
    ) {
        ComposerApiFixture().use { fixture ->
            val journal = ComposerJournalStore(compose.activity, temporary.root)
            val viewModels = ViewModelStore()
            val target = ComposerTarget()
            try {
                assertEquals(
                    ComposerCommit.Committed,
                    runBlocking {
                        journal
                            .persist(
                                fixture.identity,
                                ComposerJournal(
                                    format = CURRENT_COMPOSER_JOURNAL_FORMAT,
                                    drafts = mapOf(ServerDraftTarget().key to draft),
                                ),
                            )
                            .await()
                    },
                )
                val model =
                    ViewModelProvider.create(
                            viewModels,
                            viewModelFactory {
                                initializer {
                                    ChatComposerModel(
                                        fixture.service,
                                        journal,
                                        fixture.identity,
                                        { true },
                                        {},
                                        {},
                                    )
                                }
                            },
                        )[ChatComposerModel::class]
                compose.runOnUiThread { model.open(target) }
                compose.waitUntil(5_000) { model.uiState.value.journal != null }
                test(model, target)
            } finally {
                viewModels.clear()
                runBlocking { journal.close() }
            }
        }
    }

    private fun mailModel(scope: CoroutineScope): MailDraftModel {
        val service =
            object : MailDraftService {
                override suspend fun get(id: String): MailDraft = error("unused")

                override suspend fun getBatch(id: String): MailDraftBatch = error("unused")

                override suspend fun send(id: String): MailDraft = error("unused")

                override suspend fun sendBatch(ids: List<String>): SendMailDraftsResponse =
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
        return MailDraftModel(
            service = service,
            featureSwitches = WorkspaceFeatureSwitches({ emptySet() }),
            onSessionFailure = {},
            scope = scope,
        )
    }

    @Test
    fun singleAndMultiQuoteRenderOptionAChromeCountAndNoteEditing() {
        val mailSource = ComposerFeedbackSource.Mail("mail-1", ComposerFeedbackMailStatus.DRAFT)
        val firstBlock =
            ComposerFeedbackBlock(
                id = "q-1",
                quote = "First excerpt from email draft",
                source = mailSource,
            )
        val initial =
            EditableComposerDraft(
                feedbackBlocks = listOf(firstBlock),
                textGaps = listOf(ComposerTextGap("g-0"), ComposerTextGap("g-1")),
            )
        withComposerModel(initial) { model, target ->
            compose.setContent {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    OkouTheme { ChatComposerField(model, target) }
                }
            }
            compose.waitForIdle()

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
                .onNodeWithContentDescription(compose.activity.getString(R.string.composer_send))
                .assertIsEnabled()

            compose.onNodeWithTag("composer_quote_note_q-1").performTextInput("Tighten phrasing")
            compose.waitForIdle()
            assertEquals(
                "Tighten phrasing",
                model.uiState.value.draft(target)?.feedbackBlocks?.single()?.noteText,
            )

            compose.runOnIdle {
                assertTrue(model.addFeedback(target, ComposerFeedbackSelection("Second excerpt")))
            }
            compose.waitForIdle()
            compose.onNodeWithTag("composer_quote_count").assertIsDisplayed()
            compose.onNodeWithText("2 quotes").assertIsDisplayed()

            val secondId = model.uiState.value.draft(target)!!.feedbackBlocks[1].id
            compose.onNodeWithTag("composer_quote_remove_q-1").performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("composer_quote_count").assertDoesNotExist()

            compose.onNodeWithTag("composer_quote_remove_$secondId").performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("composer_feedback_blocks").assertDoesNotExist()
            compose.onNodeWithTag("message_input").assertIsDisplayed()
        }
    }

    @Test
    fun optionAQuoteLayoutFitsIn320dpAt200PercentFontScale() {
        val draft =
            EditableComposerDraft(
                feedbackBlocks =
                    listOf(
                        ComposerFeedbackBlock(
                            id = "q-1",
                            quote =
                                "Long quoted sentence that wraps across two lines inside narrow composer bounds",
                        ),
                        ComposerFeedbackBlock(
                            id = "q-2",
                            quote =
                                "Second long quoted sentence for multi-quote layout verification",
                        ),
                    ),
                textGaps =
                    listOf(
                        ComposerTextGap("g-0"),
                        ComposerTextGap("g-1"),
                        ComposerTextGap("g-2"),
                    ),
            )
        withComposerModel(draft) { model, target ->
            compose.setContent {
                val scaled = Density(LocalDensity.current.density, fontScale = 2f)
                CompositionLocalProvider(
                    LocalDensity provides scaled,
                    LocalDestinationInteractive provides true,
                ) {
                    OkouTheme {
                        Box(Modifier.width(320.dp).height(480.dp)) {
                            ChatComposerField(model, target)
                        }
                    }
                }
            }
            compose.waitForIdle()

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
                        compose.activity.getString(R.string.composer_send),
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
        val draft =
            EditableComposerDraft(
                feedbackBlocks =
                    listOf(ComposerFeedbackBlock(id = "q-rtl", quote = "RTL quoted passage")),
                textGaps = listOf(ComposerTextGap("g-0"), ComposerTextGap("g-1")),
            )
        withComposerModel(draft) { model, target ->
            compose.setContent {
                CompositionLocalProvider(
                    LocalLayoutDirection provides LayoutDirection.Rtl,
                    LocalDestinationInteractive provides true,
                ) {
                    OkouTheme { ChatComposerField(model, target) }
                }
            }
            compose.waitForIdle()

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
        val provider = CapturingToolbarProvider()
        val reply =
            HistoryMessage(
                id = CHAT_EVENT,
                runId = HISTORY_RUN,
                role = HistoryRole.Assistant,
                blocks =
                    listOf(HistoryBlock(HistoryBlockKind.Text, "Alpha bravo charlie delta echo.")),
                sourceSeqId = 7,
            )
        var quoted: ComposerFeedbackSelection? = null
        var forked: Pair<HistoryMessage, ComposerFeedbackSelection>? = null

        compose.setContent {
            CompositionLocalProvider(LocalTextContextMenuToolbarProvider provides provider) {
                OkouTheme {
                    ConversationMessageRow(
                        entry = ConversationMessage(reply),
                        onQuoteSelection = {
                            quoted = it
                            true
                        },
                        onForkSelection = { message, selection ->
                            forked = message to selection
                            true
                        },
                    )
                }
            }
        }
        compose.waitForIdle()

        compose
            .onNodeWithText("Alpha bravo charlie delta echo.", substring = true)
            .performTouchInput { longClick() }
        compose.waitUntil(5_000) { provider.dataProvider != null }

        val items =
            checkNotNull(provider.dataProvider)
                .data()
                .components
                .filterIsInstance<TextContextMenuItem>()
        assertTrue(items.any { it.key == TextContextMenuKeys.CopyKey })
        val quoteIndex = items.indexOfFirst { it.key == ConversationTextContextMenuKeys.Quote }
        val forkIndex = items.indexOfFirst { it.key == ConversationTextContextMenuKeys.Fork }
        assertTrue(quoteIndex >= 0)
        assertTrue(forkIndex > quoteIndex)

        val quoteSession = FakeSession()
        compose.runOnIdle { items[quoteIndex].onClick.invoke(quoteSession) }
        compose.waitForIdle()
        assertTrue(quoteSession.closed)
        val capturedQuote = checkNotNull(quoted)
        assertEquals(CHAT_EVENT, capturedQuote.eventId)
        val range = checkNotNull(capturedQuote.range)
        assertEquals(
            capturedQuote.quote,
            "Alpha bravo charlie delta echo.".substring(range.start, range.end),
        )

        compose
            .onNodeWithText("Alpha bravo charlie delta echo.", substring = true)
            .performTouchInput { longClick() }
        compose.waitUntil(5_000) { provider.dataProvider != null }
        val forkItem =
            checkNotNull(provider.dataProvider)
                .data()
                .components
                .filterIsInstance<TextContextMenuItem>()
                .single { it.key == ConversationTextContextMenuKeys.Fork }
        val forkSession = FakeSession()
        compose.runOnIdle { forkItem.onClick.invoke(forkSession) }
        compose.waitForIdle()
        assertTrue(forkSession.closed)
        val (forkedMessage, forkedSelection) = checkNotNull(forked)
        assertEquals(reply.id, forkedMessage.id)
        assertEquals(CHAT_EVENT, forkedSelection.eventId)
        assertNotNull(forkedSelection.range)
    }

    @Test
    fun streamingAndErrorAssistantRepliesDoNotInjectQuoteOrFork() {
        val streamingProvider = CapturingToolbarProvider()
        val streamingReply =
            HistoryMessage(
                id = CHAT_EVENT,
                runId = HISTORY_RUN,
                role = HistoryRole.Assistant,
                blocks = listOf(HistoryBlock(HistoryBlockKind.Text, "Streaming alpha bravo.")),
                sourceSeqId = 1,
                streaming = true,
            )
        compose.setContent {
            CompositionLocalProvider(
                LocalTextContextMenuToolbarProvider provides streamingProvider,
            ) {
                OkouTheme {
                    ConversationMessageRow(
                        entry = ConversationMessage(streamingReply),
                        onQuoteSelection = { true },
                        onForkSelection = { _, _ -> true },
                    )
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Streaming alpha bravo.", substring = true).performTouchInput {
            longClick()
        }
        compose.waitUntil(5_000) { streamingProvider.dataProvider != null }
        val streamingItems =
            checkNotNull(streamingProvider.dataProvider)
                .data()
                .components
                .filterIsInstance<TextContextMenuItem>()
        assertTrue(streamingItems.any { it.key == TextContextMenuKeys.CopyKey })
        assertFalse(streamingItems.any { it.key == ConversationTextContextMenuKeys.Quote })
        assertFalse(streamingItems.any { it.key == ConversationTextContextMenuKeys.Fork })

        val errorReply =
            HistoryMessage(
                id = "err-1",
                runId = HISTORY_RUN,
                role = HistoryRole.Assistant,
                blocks =
                    listOf(
                        HistoryBlock(HistoryBlockKind.Error, "Failure notice"),
                        HistoryBlock(HistoryBlockKind.Text, "Error fallback text."),
                    ),
                sourceSeqId = 2,
            )
        assertFalse(errorReply.canQuoteSelection())
    }

    @Test
    fun nonForkableCompletedAssistantReplyInjectsQuoteWithoutFork() {
        val provider = CapturingToolbarProvider()
        val nonForkable =
            HistoryMessage(
                id = CHAT_EVENT,
                runId = HISTORY_RUN,
                role = HistoryRole.Assistant,
                blocks = listOf(HistoryBlock(HistoryBlockKind.Text, "Completed nonforkable text.")),
                sourceSeqId = null,
            )
        assertTrue(nonForkable.canQuoteSelection())
        assertFalse(nonForkable.canFork())

        compose.setContent {
            CompositionLocalProvider(LocalTextContextMenuToolbarProvider provides provider) {
                OkouTheme {
                    ConversationMessageRow(
                        entry = ConversationMessage(nonForkable),
                        onQuoteSelection = { true },
                        onForkSelection = { _, _ -> true },
                    )
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Completed nonforkable text.", substring = true).performTouchInput {
            longClick()
        }
        compose.waitUntil(5_000) { provider.dataProvider != null }
        val items =
            checkNotNull(provider.dataProvider)
                .data()
                .components
                .filterIsInstance<TextContextMenuItem>()
        assertTrue(items.any { it.key == ConversationTextContextMenuKeys.Quote })
        assertFalse(items.any { it.key == ConversationTextContextMenuKeys.Fork })
    }

    @Test
    fun mailDraftBodyInjectsQuoteWithMailSourceAndOmitsFork() {
        val provider = CapturingToolbarProvider()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val model = mailModel(scope)
        val draft =
            mailDraft()
                .copy(
                    status = MailDraftStatus.SENT,
                    gmailMessageId = "gmail-msg-99",
                    body = "Quarterly forecast summary approved.",
                )
        var captured: ComposerFeedbackSelection? = null
        try {
            compose.setContent {
                CompositionLocalProvider(LocalTextContextMenuToolbarProvider provides provider) {
                    OkouTheme {
                        Box(Modifier.fillMaxWidth()) {
                            MailDraftBody(
                                model = model,
                                id = "mail-1",
                                draft = draft,
                                openLink = {},
                                effectiveStatus = MailDraftStatus.SENT,
                                onQuoteSelection = {
                                    captured = it
                                    true
                                },
                            )
                        }
                    }
                }
            }
            compose.waitForIdle()
            compose
                .onNodeWithText("Quarterly forecast summary approved.", substring = true)
                .performTouchInput { longClick() }
            compose.waitUntil(5_000) { provider.dataProvider != null }

            val items =
                checkNotNull(provider.dataProvider)
                    .data()
                    .components
                    .filterIsInstance<TextContextMenuItem>()
            assertTrue(items.any { it.key == TextContextMenuKeys.CopyKey })
            assertFalse(items.any { it.key == ConversationTextContextMenuKeys.Fork })
            val quoteItem = items.single { it.key == ConversationTextContextMenuKeys.Quote }
            val session = FakeSession()
            compose.runOnIdle { quoteItem.onClick.invoke(session) }
            compose.waitForIdle()
            assertTrue(session.closed)
            val selection = checkNotNull(captured)
            assertNull(selection.eventId)
            assertNull(selection.range)
            assertEquals(
                ComposerFeedbackSource.Mail(
                    id = "mail-1",
                    status = ComposerFeedbackMailStatus.SENT,
                    sentId = "gmail-msg-99",
                ),
                selection.source,
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun deletedMailDraftBodyDoesNotInjectQuote() {
        val provider = CapturingToolbarProvider()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val model = mailModel(scope)
        val draft =
            mailDraft()
                .copy(
                    status = MailDraftStatus.DELETED,
                    body = "Deleted email body text.",
                )
        try {
            compose.setContent {
                CompositionLocalProvider(LocalTextContextMenuToolbarProvider provides provider) {
                    OkouTheme {
                        Box(Modifier.fillMaxWidth()) {
                            MailDraftBody(
                                model = model,
                                id = "mail-del",
                                draft = draft,
                                openLink = {},
                                effectiveStatus = MailDraftStatus.DELETED,
                                onQuoteSelection = { true },
                            )
                        }
                    }
                }
            }
            compose.waitForIdle()
            compose.onNodeWithText("Deleted email body text.", substring = true).performTouchInput {
                longClick()
            }
            compose.waitUntil(5_000) { provider.dataProvider != null }
            val items =
                checkNotNull(provider.dataProvider)
                    .data()
                    .components
                    .filterIsInstance<TextContextMenuItem>()
            assertTrue(items.any { it.key == TextContextMenuKeys.CopyKey })
            assertFalse(items.any { it.key == ConversationTextContextMenuKeys.Quote })
            assertFalse(items.any { it.key == ConversationTextContextMenuKeys.Fork })
        } finally {
            scope.cancel()
        }
    }
}
