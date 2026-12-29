package ai.okou.android.chat

import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.chat.ComposerFeedbackSelection as Selection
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
    fun deletedMailDraftBodyDoesNotInjectQuote() {
        val draft =
            mailDraft().copy(status = MailDraftStatus.DELETED, body = "Deleted email body text.")
        withMailBodyMenu("mail-del", draft, MailDraftStatus.DELETED) { _, items ->
            assertNativeOnlyMenu(items)
        }
    }
}
