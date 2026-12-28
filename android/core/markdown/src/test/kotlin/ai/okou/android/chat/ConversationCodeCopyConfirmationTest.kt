package ai.okou.android.chat

import ai.okou.android.CopyConfirmationPixels
import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.RecordingClipboard
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.OkouControl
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
        val copy = copyButton()
        val idleBounds = copy.getUnclippedBoundsInRoot()
        assertEquals(OkouControl.minimumTarget, idleBounds.right - idleBounds.left)
        assertEquals(OkouControl.codeHeaderHeight, idleBounds.bottom - idleBounds.top)
        val glyph = copy.glyph()

        // Semantics click avoids Android RippleDrawable wall-clock tinting during virtual advances.
        val copiedAt = copy.copyAt(1)
        assertEquals(source.text, clipboard.clipText())
        assertTrue(notices.none { it.isError })
        assertEquals(idleBounds, copy.getUnclippedBoundsInRoot())

        glyph.assertInterval(copiedAt)
        assertEquals(idleBounds, copy.getUnclippedBoundsInRoot())
    }

    @Test
    fun secondSuccessfulCodeCopyBeforeExpiryExtendsSharedConfirmationInterval() {
        val codeText = mutableStateOf("val first = 1\n")
        showCode { ConversationCodeSource("kotlin", codeText.value, true) }
        val copy = copyButton()
        val glyph = copy.glyph()

        val firstCopiedAt = copy.copyAt(1)
        assertEquals("val first = 1\n", clipboard.clipText())

        glyph.assertInterval(firstCopiedAt) {
            compose.runOnIdle { codeText.value = "val second = 2\n" }
            val secondCopiedAt = copy.copyAt(2)
            assertEquals("val second = 2\n", clipboard.clipText())
            secondCopiedAt
        }
    }

    @Test
    fun failedCodeCopyReportsErrorAndKeepsCopyGlyph() {
        clipboard.rejection = SecurityException("Clipboard blocked")
        val notices = mutableListOf<CopyFeedbackNotice>()
        val source = ConversationCodeSource("kotlin", "val failed = true\n", closed = true)
        showCode(notices::add) { source }
        val copy = copyButton()
        val glyph = copy.glyph()

        copy.copyAt(1) { notices.size == 1 }
        assertEquals(
            listOf(CopyFeedbackNotice(UiR.string.conversation_code_copy_failed, isError = true)),
            notices,
        )
        glyph.assertIdle()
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
        val copy = copyButton("Copy diagram source")
        val glyph = copy.glyph("diagram")

        val copiedAt = copy.copyAt(1)
        assertEquals(source.text, clipboard.clipText())

        glyph.assertInterval(copiedAt)
    }

    private fun SemanticsNodeInteraction.glyph(label: String = "code") =
        CopyConfirmationPixels(label, ::advanceUntil) { captureToImage().toPixelMap().buffer }

    private fun copyButton(label: String = "Copy code") =
        compose.onNodeWithContentDescription(label).assertIsDisplayed()

    private fun SemanticsNodeInteraction.copyAt(
        attempt: Int,
        ready: () -> Boolean = { true },
    ): Long {
        performSemanticsAction(SemanticsActions.OnClick)
        compose.waitUntil(5_000) { compose.runOnIdle { clipboard.attempts == attempt && ready() } }
        compose.waitForIdle()
        return clipboard.lastWriteTimeMillis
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

    private fun advanceUntil(targetMillis: Long) {
        val delta = targetMillis - compose.mainClock.currentTime
        if (delta > 0L) compose.mainClock.advanceTimeBy(delta)
        compose.waitForIdle()
    }
}
