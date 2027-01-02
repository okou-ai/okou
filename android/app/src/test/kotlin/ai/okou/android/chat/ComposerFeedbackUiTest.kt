package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.chat.ConversationSelectionQuote as Quote
import ai.okou.android.chat.ConversationTextContextMenuKeys as MenuKeys
import android.content.*
import android.content.pm.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.contextmenu.data.*
import androidx.compose.foundation.text.selection.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

internal class ComposerFeedbackUiTest : TextSelectionFixture() {
    private fun openReplyMenu(
        reply: HistoryMessage,
        label: String,
        onQuote: ((Quote) -> Boolean)? = { true },
        onFork: ((HistoryMessage, Quote) -> Boolean)? = { _, _ -> true },
        inputMode: InputModeManager? = null,
    ): Pair<CapturingToolbarProvider, List<TextContextMenuItem>> {
        val provider =
            renderWithSelectionToolbar(inputMode = inputMode) {
                val entry = ConversationMessage(reply)
                ConversationMessageRow(entry, onQuoteSelection = onQuote, onForkSelection = onFork)
            }
        return provider to longClickMenu(provider, label)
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
    fun selectAllIncludesEarlierParagraphsOutsideTheInitialViewportInReadingOrder() {
        val paragraphs = (1..12).map { "Paragraph $it" }
        checkSelectAllFromEnd(paragraphs.joinToString("\n\n"), paragraphs)
    }

    @Test
    fun selectingFromTheLastCellIncludesTheOffscreenHeaderAndEarlierRows() {
        val rows = (1..32).map { "Item $it" }
        val source = "| Inventory |\n| --- |\n" + rows.joinToString("\n") { "| $it |" }
        checkSelectAllFromEnd(source, listOf("Inventory") + rows)
    }

    private fun checkSelectAllFromEnd(source: String, lines: List<String>) {
        val reply = assistantReply(source, seqId = 12)
        var selected: Quote? = null
        val toolbar =
            renderWithSelectionToolbar(inputMode = testInputModeManager({ InputMode.Touch })) {
                LazyColumn(Modifier.height(100.dp), reverseLayout = true) {
                    item {
                        ConversationMessageRow(
                            ConversationMessage(reply),
                            measureFromEnd = { MarkdownDemand.Viewport(90) },
                            onQuoteSelection = {
                                selected = it
                                true
                            },
                        )
                    }
                }
            }
        text(lines.first()).assertDoesNotExist()
        val menu = longClickMenu(toolbar, lines.last())
        val (_, all) = selectAll(toolbar, menu)
        invokeMenuItem(toolbar, all.item(MenuKeys.Quote))
        assertEquals(lines.joinToString("\n"), selected?.quote)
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
}
