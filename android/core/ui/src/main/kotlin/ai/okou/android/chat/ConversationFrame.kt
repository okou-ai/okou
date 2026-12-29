package ai.okou.android.chat

import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.HorizontalAlignmentLine
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp

private val ConversationFrameBottom = HorizontalAlignmentLine(::maxOf)

fun Modifier.conversationFrame() = layout { measurable, constraints ->
    val frame = measurable.measure(constraints)
    layout(frame.width, frame.height, mapOf(ConversationFrameBottom to frame.height)) {
        frame.placeRelative(0, 0)
    }
}

/** An outlined frame ends at its layout bounds. Text already has lower leading. */
fun Modifier.spaceAfterFinalFrame() = layout { measurable, constraints ->
    val message = measurable.measure(constraints)
    val extra = if (message[ConversationFrameBottom] == message.height) 4.dp.roundToPx() else 0
    layout(message.width, constraints.constrainHeight(message.height + extra)) {
        message.placeRelative(0, 0)
    }
}
