package ai.okou.android.chat

import ai.okou.android.ContentComposeFixture
import ai.okou.android.CopyConfirmationPixels
import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.RecordingClipboard
import ai.okou.android.feature.conversation.R
import ai.okou.android.pixels
import ai.okou.android.setOkouContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performSemanticsAction
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConversationReplyCopyConfirmationTest : ContentComposeFixture() {
    private val clipboard = RecordingClipboard { compose.mainClock.currentTime }

    private fun showReply(
        feedback: (CopyFeedbackNotice) -> Unit = {},
        text: () -> String,
    ): SemanticsNodeInteraction {
        compose.setOkouContent {
            CompositionLocalProvider(LocalClipboard provides clipboard) {
                Surface(color = MaterialTheme.colorScheme.surface) {
                    ConversationReplyActions(
                        ResolvedTurnActions(copyReply = listOf(testReply(text()))),
                        onCopyFeedback = feedback,
                    )
                }
            }
        }
        return desc("Copy reply").assertIsDisplayed()
    }

    @Test
    fun secondSuccessfulCopyBeforeExpiryExtendsSharedConfirmationInterval() {
        val replyText = mutableStateOf("First copy")
        val copy = showReply { replyText.value }
        val glyph = CopyConfirmationPixels("reply", ::advanceUntil) { copy.pixels().buffer }

        val firstCopiedAt = copy.copyAt(1)
        assertEquals("First copy", clipboard.clipText())

        glyph.assertInterval(firstCopiedAt) {
            compose.runOnIdle { replyText.value = "Second copy" }
            val secondCopiedAt = copy.copyAt(2)
            assertEquals("Second copy", clipboard.clipText())
            secondCopiedAt
        }
    }

    @Test
    fun failedCopyReportsErrorAndKeepsCopyGlyph() {
        clipboard.rejection = SecurityException("Clipboard blocked")
        val notices = mutableListOf<CopyFeedbackNotice>()
        val copy = showReply(notices::add) { "Release notes" }
        val glyph = CopyConfirmationPixels("reply", ::advanceUntil) { copy.pixels().buffer }

        copy.performSemanticsAction(SemanticsActions.OnClick)
        waitIdle { clipboard.attempts == 1 && notices.size == 1 }
        compose.waitForIdle()
        assertEquals(
            listOf(CopyFeedbackNotice(R.string.conversation_reply_copy_failed, isError = true)),
            notices,
        )
        glyph.assertIdle()
    }

    private fun SemanticsNodeInteraction.copyAt(attempt: Int): Long {
        performSemanticsAction(SemanticsActions.OnClick)
        waitIdle { clipboard.attempts == attempt }
        compose.waitForIdle()
        return clipboard.lastWriteTimeMillis
    }

    private fun advanceUntil(targetMillis: Long) {
        val delta = targetMillis - compose.mainClock.currentTime
        if (delta > 0L) advanceAndSettle(delta) else compose.waitForIdle()
    }
}
