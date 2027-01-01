package ai.okou.android.designsystem.components.statusandfeedback

import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.designsystem.foundations.OkouAvatarSize
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription

/**
 * iOS `OkouChatSkeleton`: a chat while its first messages load, as the Web draws it. Two exchanges
 * of a trailing user bubble (60 % / 45 % wide, 40 dp, 14 dp corner) and an answer under a 28 dp
 * avatar block (lines 90 / 75 / 40 % and then 85 / 60 % wide, 16 dp tall), 24 dp apart, in the
 * `skeleton` grey, shimmering as one. Never a spinner in an empty page.
 */
@Composable
fun OkouChatSkeleton(
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    showReplyAvatars: Boolean = true,
    shimmer: Boolean = true,
) {
    Column(
        modifier.fillMaxWidth().clearAndSetSemantics {
            if (contentDescription != null) this.contentDescription = contentDescription
        },
        verticalArrangement = Arrangement.spacedBy(OkouSpace.xxl),
    ) {
        SkeletonExchange(compact = false, showReplyAvatars, shimmer)
        SkeletonExchange(compact = true, showReplyAvatars, shimmer)
    }
}

@Composable
private fun ColumnScope.SkeletonExchange(
    compact: Boolean,
    showReplyAvatars: Boolean,
    shimmer: Boolean,
) {
    OkouSkeletonBlock(
        Modifier.align(Alignment.End)
            .fillMaxWidth(if (compact) 0.45f else 0.6f)
            .height(OkouControl.skeletonBubble),
        cornerRadius = OkouRadius.control,
        shimmer = shimmer,
    )
    Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
        if (showReplyAvatars) {
            OkouSkeletonBlock(
                Modifier.size(OkouAvatarSize.message),
                cornerRadius = OkouRadius.small,
                shimmer = shimmer,
            )
        }
        SkeletonLine(if (compact) 0.85f else 0.9f, shimmer)
        SkeletonLine(if (compact) 0.6f else 0.75f, shimmer)
        if (!compact) SkeletonLine(0.4f, shimmer)
    }
}

@Composable
private fun SkeletonLine(fraction: Float, shimmer: Boolean) {
    OkouSkeletonBlock(
        Modifier.fillMaxWidth(fraction).height(OkouControl.skeletonLine),
        shimmer = shimmer,
    )
}
