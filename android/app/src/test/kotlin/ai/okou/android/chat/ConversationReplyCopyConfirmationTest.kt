package ai.okou.android.chat

import ai.okou.android.ContentComposeFixture
import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.R
import ai.okou.android.bounds
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.pixels
import ai.okou.android.setOkouContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConversationReplyCopyConfirmationTest : ContentComposeFixture() {
    @Test
    fun successfulCopyShowsCheckmarkAndClearsAfterSharedDuration() {
        val clipboard = ClockAwareClipboard { compose.mainClock.currentTime }
        val notices = mutableListOf<CopyFeedbackNotice>()
        compose.setOkouContent {
            CompositionLocalProvider(LocalClipboard provides clipboard) {
                Surface(color = MaterialTheme.colorScheme.surface) {
                    ConversationReplyActions(
                        ResolvedTurnActions(copyReply = listOf(testReply("Release notes"))),
                        onCopyFeedback = notices::add,
                    )
                }
            }
        }
        val copy = desc("Copy reply").assertIsDisplayed()
        val idleBounds = copy.bounds()
        assertEquals(32.dp, idleBounds.right - idleBounds.left)
        assertEquals(32.dp, idleBounds.bottom - idleBounds.top)
        val idlePixels = copy.pixels().buffer.copyOf()

        // Semantics click avoids Android RippleDrawable wall-clock tinting during virtual advances.
        copy.performSemanticsAction(SemanticsActions.OnClick)
        waitIdle { clipboard.attempts == 1 }
        compose.waitForIdle()
        val copiedAt = clipboard.lastWriteTimeMillis
        assertEquals("Release notes", clipboard.clipText())
        assertTrue(notices.none { it.isError })
        assertEquals(idleBounds, copy.bounds())

        val confirmedPixels = copy.pixels().buffer.copyOf()
        assertFalse(
            "Expected reply copy glyph to change to confirmation check",
            confirmedPixels.contentEquals(idlePixels),
        )

        val duration = OkouMotion.confirmationMillis.toLong()
        advanceUntil(copiedAt + duration - BoundaryMarginMillis)
        assertTrue(
            "Expected reply confirmation check to stay visible before shared duration ends",
            copy.pixels().buffer.contentEquals(confirmedPixels),
        )

        advanceUntil(copiedAt + duration + BoundaryMarginMillis)
        assertTrue(
            "Expected reply confirmation check to clear after shared duration",
            copy.pixels().buffer.contentEquals(idlePixels),
        )
        assertEquals(idleBounds, copy.bounds())
    }

    @Test
    fun secondSuccessfulCopyBeforeExpiryExtendsSharedConfirmationInterval() {
        val clipboard = ClockAwareClipboard { compose.mainClock.currentTime }
        val replyText = mutableStateOf("First copy")
        compose.setOkouContent {
            CompositionLocalProvider(LocalClipboard provides clipboard) {
                Surface(color = MaterialTheme.colorScheme.surface) {
                    ConversationReplyActions(
                        ResolvedTurnActions(copyReply = listOf(testReply(replyText.value))),
                    )
                }
            }
        }
        val copy = desc("Copy reply").assertIsDisplayed()
        val idlePixels = copy.pixels().buffer.copyOf()
        val duration = OkouMotion.confirmationMillis.toLong()

        copy.performSemanticsAction(SemanticsActions.OnClick)
        waitIdle { clipboard.attempts == 1 }
        compose.waitForIdle()
        val firstCopiedAt = clipboard.lastWriteTimeMillis
        assertEquals("First copy", clipboard.clipText())

        val confirmedPixels = copy.pixels().buffer.copyOf()
        assertFalse(confirmedPixels.contentEquals(idlePixels))

        advanceUntil(firstCopiedAt + duration / 2)
        assertTrue(copy.pixels().buffer.contentEquals(confirmedPixels))

        compose.runOnIdle { replyText.value = "Second copy" }
        copy.performSemanticsAction(SemanticsActions.OnClick)
        waitIdle { clipboard.attempts == 2 }
        compose.waitForIdle()
        val secondCopiedAt = clipboard.lastWriteTimeMillis
        assertEquals("Second copy", clipboard.clipText())
        val firstDeadline = firstCopiedAt + duration
        assertTrue(
            "Expected second copy ($secondCopiedAt) before first interval ended ($firstDeadline)",
            secondCopiedAt < firstDeadline,
        )

        advanceUntil(firstDeadline + BoundaryMarginMillis)
        assertTrue(
            "Expected second copy to keep confirmation active past first interval",
            copy.pixels().buffer.contentEquals(confirmedPixels),
        )

        advanceUntil(secondCopiedAt + duration - BoundaryMarginMillis)
        assertTrue(
            "Expected confirmation to remain active until second shared duration ends",
            copy.pixels().buffer.contentEquals(confirmedPixels),
        )

        advanceUntil(secondCopiedAt + duration + BoundaryMarginMillis)
        assertTrue(
            "Expected confirmation to clear after second shared duration",
            copy.pixels().buffer.contentEquals(idlePixels),
        )
    }

    @Test
    fun failedCopyReportsErrorAndKeepsCopyGlyph() {
        val clipboard = ClockAwareClipboard { compose.mainClock.currentTime }
        clipboard.rejection = SecurityException("Clipboard blocked")
        val notices = mutableListOf<CopyFeedbackNotice>()
        compose.setOkouContent {
            CompositionLocalProvider(LocalClipboard provides clipboard) {
                Surface(color = MaterialTheme.colorScheme.surface) {
                    ConversationReplyActions(
                        ResolvedTurnActions(copyReply = listOf(testReply("Release notes"))),
                        onCopyFeedback = notices::add,
                    )
                }
            }
        }
        val copy = desc("Copy reply").assertIsDisplayed()
        val idlePixels = copy.pixels().buffer.copyOf()

        copy.performSemanticsAction(SemanticsActions.OnClick)
        waitIdle { clipboard.attempts == 1 && notices.size == 1 }
        compose.waitForIdle()
        assertEquals(
            listOf(CopyFeedbackNotice(R.string.conversation_reply_copy_failed, isError = true)),
            notices,
        )
        assertTrue(
            "Expected failed reply copy to retain the default copy glyph",
            copy.pixels().buffer.contentEquals(idlePixels),
        )
    }

    private fun advanceUntil(targetMillis: Long) {
        val delta = targetMillis - compose.mainClock.currentTime
        if (delta > 0L) advanceAndSettle(delta) else compose.waitForIdle()
    }

    private class ClockAwareClipboard(private val currentTimeMillis: () -> Long) : Clipboard {
        var rejection: RuntimeException? = null
        var attempts = 0
            private set

        var lastWriteTimeMillis = 0L
            private set

        private var entry: ClipEntry? = null

        fun clipText(): String? = entry?.clipData?.getItemAt(0)?.text?.toString()

        override suspend fun getClipEntry(): ClipEntry? = entry

        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            attempts++
            lastWriteTimeMillis = currentTimeMillis()
            rejection?.let { throw it }
            entry = clipEntry
        }
    }

    private companion object {
        const val BoundaryMarginMillis = 100L
    }
}
