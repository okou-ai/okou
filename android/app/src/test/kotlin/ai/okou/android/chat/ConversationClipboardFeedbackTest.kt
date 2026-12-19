package ai.okou.android.chat

import ai.okou.android.ConversationCopyFeedback
import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.copyPlainTextWithFeedback
import ai.okou.android.core.ui.R as UiR
import android.os.Build
import android.os.TransactionTooLargeException
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class ConversationClipboardFeedbackTest {
    @Test
    @Config(sdk = [32, 35])
    fun writesTheFullTextAndConfirmsOnlyWithoutSystemFeedback() = runTest {
        val clipboard = ConversationTestClipboard()
        val source = "  first line\r\n\tSecond line\n".repeat(1_024)

        val notice = clipboard.copyCode(source)

        val clip = checkNotNull(clipboard.getClipEntry()).clipData
        assertEquals("text/plain", clip.description.getMimeType(0))
        assertEquals(source, clip.getItemAt(0).text.toString())
        if (Build.VERSION.SDK_INT == 32) {
            assertEquals(CopyFeedbackNotice(UiR.string.conversation_code_copied), notice)
        } else {
            assertNull(notice)
        }
    }

    @Test
    fun binderAndPermissionRejectionsReportCopyFailure() = runTest {
        val clipboard = ConversationTestClipboard()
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
        val clipboard = ConversationTestClipboard().apply { rejection = cancellation }

        val actual =
            assertThrows(CancellationException::class.java) {
                runTest { clipboard.copyCode("Cancelled clipboard write") }
            }
        assertSame(cancellation, actual)
    }

    @Test
    fun keepsErrorsInOrderReplacesResultsAndRetiresThePreviousThread() {
        val feedback = ConversationCopyFeedback()
        val failedReply =
            CopyFeedbackNotice(R.string.conversation_reply_copy_failed, isError = true)
        val failedCode =
            CopyFeedbackNotice(UiR.string.conversation_code_copy_failed, isError = true)
        val copiedCode = CopyFeedbackNotice(UiR.string.conversation_code_copied)
        feedback.showFor("first")
        feedback.report("first", CopyFeedbackNotice(R.string.conversation_reply_copied))
        feedback.report("first", failedReply)
        feedback.report("first", failedCode)
        feedback.report("first", copiedCode)
        assertEquals(listOf(failedReply, failedCode, copiedCode), feedback.notices.map { it.value })
        assertEquals(
            listOf(failedReply, failedCode, copiedCode),
            feedback.noticesFor("first").map { it.value },
        )
        assertTrue(feedback.noticesFor("second").isEmpty())
        assertTrue(feedback.noticesFor(null).isEmpty())

        feedback.dismiss(feedback.notices.first())
        assertEquals(listOf(failedCode, copiedCode), feedback.notices.map { it.value })
        feedback.showFor("second")
        feedback.report("first", failedReply)
        assertTrue(feedback.notices.isEmpty())

        feedback.report("second", failedReply)
        assertEquals(listOf(failedReply), feedback.noticesFor("second").map { it.value })
        assertTrue(feedback.noticesFor("first").isEmpty())
        feedback.showFor(null)
        assertTrue(feedback.notices.isEmpty())
        assertTrue(feedback.noticesFor("second").isEmpty())
    }

    private suspend fun Clipboard.copyCode(text: String) =
        copyPlainTextWithFeedback(
            text,
            UiR.string.conversation_code_copied,
            UiR.string.conversation_code_copy_failed,
        )
}

internal class ConversationTestClipboard : Clipboard {
    var rejection: RuntimeException? = null
    var attempts = 0
        private set

    private var entry: ClipEntry? = null

    override suspend fun getClipEntry(): ClipEntry? = entry

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        attempts++
        rejection?.let { throw it }
        entry = clipEntry
    }
}
