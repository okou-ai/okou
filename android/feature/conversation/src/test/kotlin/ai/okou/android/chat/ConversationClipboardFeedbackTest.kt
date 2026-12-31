package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.core.ui.R as UiR
import android.os.*
import androidx.compose.ui.platform.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConversationClipboardFeedbackTest {
    @Test
    @Config(sdk = [32, 35])
    fun writesTheFullTextAndConfirmsOnlyWithoutSystemFeedback() = runTest {
        val clipboard = RecordingClipboard()
        val source = "  first line\r\n\tSecond line\n".repeat(1_024)

        val notice = clipboard.copyCode(source)

        val clip = checkNotNull(clipboard.getClipEntry()).clipData
        assertEquals("text/plain", clip.description.getMimeType(0))
        assertEquals(source, clip.getItemAt(0).text.toString())
        if (Build.VERSION.SDK_INT == 32)
            assertEquals(CopyFeedbackNotice(UiR.string.conversation_code_copied), notice)
        else assertNull(notice)
    }

    @Test
    fun binderAndPermissionRejectionsReportCopyFailure() = runTest {
        val clipboard = RecordingClipboard()
        val failure = CopyFeedbackNotice(UiR.string.conversation_code_copy_failed, isError = true)
        clipboard.rejection = RuntimeException(TransactionTooLargeException())
        assertEquals(failure, clipboard.copyCode("Large clipboard write"))
        clipboard.rejection = SecurityException()
        assertEquals(failure, clipboard.copyCode("Disallowed clipboard write"))
        assertNull(clipboard.getClipEntry())
    }

    @Test
    fun preservesCancellationFromTheClipboard() {
        val cancellation = CancellationException("Copy cancelled")
        val clipboard = RecordingClipboard().apply { rejection = cancellation }

        val actual =
            assertThrows(CancellationException::class.java) {
                runTest { clipboard.copyCode("Cancelled clipboard write") }
            }
        assertSame(cancellation, actual)
    }

    private suspend fun Clipboard.copyCode(text: String) =
        copyPlainTextWithFeedback(
            text,
            UiR.string.conversation_code_copied,
            UiR.string.conversation_code_copy_failed,
        )
}
