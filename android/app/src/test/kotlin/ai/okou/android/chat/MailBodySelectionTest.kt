package ai.okou.android.chat

import ai.okou.android.assertAllNull
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.chat.ComposerFeedbackMailStatus as MailStatus
import ai.okou.android.chat.ComposerFeedbackSelection as Selection
import ai.okou.android.chat.ConversationTextContextMenuKeys as MenuKeys
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.contextmenu.data.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import java.io.IOException
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

internal class MailBodySelectionTest : TextSelectionFixture() {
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
            val provider = renderWithSelectionToolbar {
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
}
