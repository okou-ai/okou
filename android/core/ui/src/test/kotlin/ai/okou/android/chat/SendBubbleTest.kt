package ai.okou.android.chat

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.Density
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

internal class SendBubbleTest {
    @Test
    fun liftLeadsLateralTravelAndHandsOffAtTheExactBubble() {
        val start = Rect(28f, 84f, 128f, 136f)
        val end = Rect(200f, 18f, 300f, 70f)
        assertEquals(start, sendFrame(start, end, 0f, grows = false))
        val mid = sendFrame(start, end, 0.5f, grows = false)
        assertEquals(51f, mid.top, 0.01f)
        assertTrue(mid.left > start.left && mid.left < (start.left + end.left) / 2)
        assertEquals(end, sendFrame(start, end, 1f, grows = false))
    }

    @Test
    fun foldingDoesNotMoveTheSourceButDismissingTheKeyboardDoes() {
        val text = Rect(42f, 177f, 114f, 201f)
        val origin = Offset(-10f, -60f)
        val open = Rect(14f, 100f, 286f, 227f)
        val folded = open.copy(top = 179f)
        fun from(card: Rect) = sendStart(text, origin, 14f, composerBottom = 287f, card = card)
        val start = Rect(18f, 103f, 118f, 155f)
        assertEquals(start, from(open))
        assertEquals(start, from(folded))
        assertEquals(start.translate(0f, 250f), from(folded.translate(0f, 250f)))
    }

    @Test
    fun draggingTheDestinationBehindTheControlsClipsInkAndFillAtTheSameEdge() {
        val start = Rect(28f, 596f, 128f, 648f)
        val dragged = Rect(200f, 658f, 300f, 710f)
        val card = Rect(24f, 664f, 296f, 720f)
        val moving = sendFrame(start, dragged, 0.9f, grows = false)
        val density = Density(1f)
        val visible = density.aboveSendToolbar(moving, card, 0.9f)
        assertTrue(moving.bottom - 14f > 672f)
        assertEquals(moving.topLeft, visible.topLeft)
        assertEquals(671.6f, visible.bottom, 0.01f)
        assertTrue(density.aboveSendToolbar(moving.translate(0f, 32f), card, 0.9f).isEmpty)
    }

    @Test
    fun longDraftOpensAGapBeforeTheComposerFinishesFolding() {
        // Six visible 32 dp lines expand to fourteen. Holding the lower edge at its original
        // position would leave the message overlapping the card throughout the release.
        val start = Rect(28f, 452f, 292f, 672f)
        val end = Rect(62f, 126f, 300f, 602f)
        val fraction = 0.84f
        val cardTop = 449f + (666f - 449f) * fraction
        val frame = sendFrame(start, end, fraction, grows = true)
        assertTrue(cardTop - frame.bottom in 1f..32f)
    }

    @Test
    fun tallDraftRevealsTheBeginningAsItsViewportExpands() {
        val start = Rect(28f, 220f, 292f, 320f)
        val end = Rect(62f, -460f, 300f, 180f)
        val mid = sendFrame(start, end, 0.5f, grows = true)
        assertEquals(420f, sendScroll(420, start, start, null, 0.5f), 0.01f)
        assertEquals(420f, sendScroll(420, start, start, end, 0f), 0.01f)
        assertTrue(sendScroll(420, start, mid, end, 0.5f) in 1f..419f)
        assertEquals(0f, sendScroll(420, start, end, end, 1f), 0.01f)
    }

    @Test
    fun scrolledDraftKeepsItsVisibleLinesWhenTheWiderBubbleFirstAppears() {
        // With a tall keyboard, five lines in the compact editor can fit in four or fewer
        // lines in the bubble. Its height cannot tell us how far the text has travelled.
        val start = Rect(76f, 320f, 264f, 444f)
        for (height in listOf(124f, 100f)) {
            val end = Rect(76f, 80f, 340f, 80f + height)
            val mid = sendFrame(start, end, 0.5f, grows = false)
            assertEquals(24f, sendScroll(24, start, start, end, 0f), 0.01f)
            assertEquals(12f, sendScroll(24, start, mid, end, 0.5f), 0.01f)
            assertEquals(0f, sendScroll(24, start, end, end, 1f), 0.01f)
        }
    }

    @Test
    fun narrowLargeTextGainsHeightBeforeReflowWithoutGrowingOverTheToolbar() {
        val start = Rect(28f, 220f, 292f, 320f)
        val end = Rect(62f, 40f, 300f, 180f)
        val lifted = sendFrame(start, end, 0.25f, grows = true)
        assertEquals(start.width, lifted.width, 0.01f)
        assertTrue(lifted.height > start.height)
        val wrapping = sendFrame(start, end, 0.5f, grows = true)
        assertTrue(wrapping.width < start.width)
        assertEquals(end.height, wrapping.height, 0.01f)

        val tall = end.copy(top = -460f)
        for (step in 0..100) {
            val frame = sendFrame(start, tall, step / 100f, grows = true)
            assertTrue(frame.bottom <= start.bottom && frame.right <= tall.right)
        }
        assertEquals(tall, sendFrame(start, tall, 1f, grows = true))
    }
}
