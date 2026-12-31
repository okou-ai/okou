package ai.okou.android.chat

import ai.okou.android.designsystem.components.content.ChatCardDefaults
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics

/**
 * The authored question and translated actions determine the size, including stacked buttons.
 * During a check or after settlement, measure the disabled layout but only place and announce its
 * replacement. This also works when the first composition already has a receipt.
 */
@Composable
internal fun ConversationCardSlot(
    replacement: (@Composable () -> Unit)?,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Box(modifier.fillMaxWidth()) {
        Box(Modifier.measureOnlyIf(replacement != null)) { content() }
        if (replacement != null) {
            Box(Modifier.matchParentSize(), contentAlignment = Alignment.CenterStart) {
                replacement()
            }
        }
    }
}

internal fun Modifier.measureOnlyIf(hidden: Boolean): Modifier =
    if (!hidden) this
    else
        clearAndSetSemantics {}
            .layout { child, constraints ->
                val size = child.measure(constraints)
                layout(size.width, size.height) {}
            }

internal val preparingAction: @Composable () -> Unit = {
    ConversationActionWithoutModel(Modifier.fillMaxSize())
}

internal val unavailableAction: @Composable () -> Unit = {
    ConversationUnavailableActionCard(Modifier.fillMaxSize())
}

@Composable
internal fun CardFeedback(note: ActionStatusNote?) {
    val height =
        with(LocalDensity.current) { messageLineHeight(ChatCardDefaults.detailStyle()) * 2 }
    Box(Modifier.fillMaxWidth().height(OkouSpace.sm + height)) {
        if (note != null) {
            Box(Modifier.verticalScroll(rememberScrollState())) { ConversationActionNote(note) }
        }
    }
}
