package ai.okou.android.chat

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.RecordingClipboard
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouMotion
import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversationCodeCopyConfirmationTest {
    @get:Rule val compose = createComposeRule()
    private val clipboard = RecordingClipboard { compose.mainClock.currentTime }

    private fun showCode(
        feedback: (CopyFeedbackNotice) -> Unit = {},
        mermaid: ConversationMermaidRenderer? = null,
        source: () -> ConversationCodeSource,
    ) {
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(
                    LocalClipboard provides clipboard,
                    LocalDestinationInteractive provides true,
                ) {
                    Surface(color = MaterialTheme.colorScheme.surface) {
                        Box(Modifier.width(360.dp)) {
                            ConversationCodeCard(
                                source = source(),
                                body = codeBody(feedback, mermaid),
                                path = "0",
                            )
                        }
                    }
                }
            }
        }
    }

    @Test
    fun successfulCodeCopyShowsCheckmarkAndClearsAfterSharedDuration() {
        val notices = mutableListOf<CopyFeedbackNotice>()
        val source = ConversationCodeSource("kotlin", "val ready = true\n", closed = true)
        showCode(notices::add) { source }
        val copy = compose.onNodeWithContentDescription("Copy code").assertIsDisplayed()
        val idleBounds = copy.getUnclippedBoundsInRoot()
        assertEquals(OkouControl.minimumTarget, idleBounds.right - idleBounds.left)
        assertEquals(OkouControl.codeHeaderHeight, idleBounds.bottom - idleBounds.top)
        val idlePixels = copy.pixels().copyOf()

        // Semantics click avoids Android RippleDrawable wall-clock tinting during virtual advances.
        copy.performSemanticsAction(SemanticsActions.OnClick)
        waitForAttempts(1)
        val copiedAt = clipboard.lastWriteTimeMillis
        assertEquals(source.text, clipboard.clipText())
        assertTrue(notices.none { it.isError })
        assertEquals(idleBounds, copy.getUnclippedBoundsInRoot())

        assertConfirmation(copy, idlePixels, copiedAt, "code")
        assertEquals(idleBounds, copy.getUnclippedBoundsInRoot())
    }

    @Test
    fun secondSuccessfulCodeCopyBeforeExpiryExtendsSharedConfirmationInterval() {
        val codeText = mutableStateOf("val first = 1\n")
        showCode { ConversationCodeSource("kotlin", codeText.value, true) }
        val copy = compose.onNodeWithContentDescription("Copy code").assertIsDisplayed()
        val idlePixels = copy.pixels().copyOf()
        val duration = OkouMotion.confirmationMillis.toLong()

        copy.performSemanticsAction(SemanticsActions.OnClick)
        waitForAttempts(1)
        val firstCopiedAt = clipboard.lastWriteTimeMillis
        assertEquals("val first = 1\n", clipboard.clipText())

        val confirmedPixels = copy.pixels().copyOf()
        assertFalse(confirmedPixels.contentEquals(idlePixels))

        advanceUntil(firstCopiedAt + duration / 2)
        assertTrue(copy.pixels().contentEquals(confirmedPixels))

        compose.runOnIdle { codeText.value = "val second = 2\n" }
        copy.performSemanticsAction(SemanticsActions.OnClick)
        waitForAttempts(2)
        val secondCopiedAt = clipboard.lastWriteTimeMillis
        assertEquals("val second = 2\n", clipboard.clipText())
        val firstDeadline = firstCopiedAt + duration
        assertTrue(
            "Expected second copy ($secondCopiedAt) before first interval ended ($firstDeadline)",
            secondCopiedAt < firstDeadline,
        )

        advanceUntil(firstDeadline + BoundaryMarginMillis)
        assertTrue(
            "Expected second copy to keep confirmation active past first interval",
            copy.pixels().contentEquals(confirmedPixels),
        )

        advanceUntil(secondCopiedAt + duration - BoundaryMarginMillis)
        assertTrue(
            "Expected confirmation to remain active until second shared duration ends",
            copy.pixels().contentEquals(confirmedPixels),
        )

        advanceUntil(secondCopiedAt + duration + BoundaryMarginMillis)
        assertTrue(
            "Expected confirmation to clear after second shared duration",
            copy.pixels().contentEquals(idlePixels),
        )
    }

    @Test
    fun failedCodeCopyReportsErrorAndKeepsCopyGlyph() {
        clipboard.rejection = SecurityException("Clipboard blocked")
        val notices = mutableListOf<CopyFeedbackNotice>()
        val source = ConversationCodeSource("kotlin", "val failed = true\n", closed = true)
        showCode(notices::add) { source }
        val copy = compose.onNodeWithContentDescription("Copy code").assertIsDisplayed()
        val idlePixels = copy.pixels().copyOf()

        copy.performSemanticsAction(SemanticsActions.OnClick)
        waitForAttempts(1) { notices.size == 1 }
        assertEquals(
            listOf(CopyFeedbackNotice(UiR.string.conversation_code_copy_failed, isError = true)),
            notices,
        )
        assertTrue(
            "Expected failed code copy to retain the default copy glyph",
            copy.pixels().contentEquals(idlePixels),
        )
    }

    @Test
    fun mermaidDiagramCopyUsesSharedConfirmationInterval() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val renderer = ConversationMermaidRenderer(context)
        val source =
            checkNotNull(
                conversationMarkdownCode(
                    "```mermaid\nflowchart LR\n  A[Start] --> B[Done]\n```\n",
                    "0",
                ),
            )
        showCode(mermaid = renderer) { source }
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_mermaid_preview"), 10_000)
        val copy = compose.onNodeWithContentDescription("Copy diagram source").assertIsDisplayed()
        val idlePixels = copy.pixels().copyOf()

        copy.performSemanticsAction(SemanticsActions.OnClick)
        waitForAttempts(1)
        val copiedAt = clipboard.lastWriteTimeMillis
        assertEquals(source.text, clipboard.clipText())

        assertConfirmation(copy, idlePixels, copiedAt, "diagram")
    }

    private fun SemanticsNodeInteraction.pixels() = captureToImage().toPixelMap().buffer

    private fun assertConfirmation(
        copy: SemanticsNodeInteraction,
        idlePixels: IntArray,
        copiedAt: Long,
        label: String,
    ) {
        val confirmedPixels = copy.pixels().copyOf()
        assertFalse(
            "Expected $label copy glyph to change to confirmation check",
            confirmedPixels.contentEquals(idlePixels),
        )

        val duration = OkouMotion.confirmationMillis.toLong()
        advanceUntil(copiedAt + duration - BoundaryMarginMillis)
        assertTrue(
            "Expected $label confirmation check to stay visible before shared duration ends",
            copy.pixels().contentEquals(confirmedPixels),
        )

        advanceUntil(copiedAt + duration + BoundaryMarginMillis)
        assertTrue(
            "Expected $label confirmation check to clear after shared duration",
            copy.pixels().contentEquals(idlePixels),
        )
    }

    private fun codeBody(
        feedback: (CopyFeedbackNotice) -> Unit,
        mermaid: ConversationMermaidRenderer?,
    ) =
        ConversationCodeBody(
            reader =
                ConversationCodeActions(
                    open = null,
                    returning = null,
                    restored = {},
                    feedback = feedback,
                    mermaid = mermaid,
                ),
            messageId = "msg-1",
            index = 0,
            restoreReply = {},
        )

    private fun waitForAttempts(
        expected: Int,
        ready: () -> Boolean = { true },
    ) {
        compose.waitUntil(5_000) { compose.runOnIdle { clipboard.attempts == expected && ready() } }
        compose.waitForIdle()
    }

    private fun advanceUntil(targetMillis: Long) {
        val delta = targetMillis - compose.mainClock.currentTime
        if (delta > 0L) compose.mainClock.advanceTimeBy(delta)
        compose.waitForIdle()
    }

    private companion object {
        const val BoundaryMarginMillis = 100L
    }
}
