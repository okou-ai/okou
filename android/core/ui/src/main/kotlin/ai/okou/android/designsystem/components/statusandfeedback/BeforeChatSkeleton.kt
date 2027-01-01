package ai.okou.android.designsystem.components.statusandfeedback

import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.designsystem.foundations.OkouAvatarSize
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Dp

/**
 * iOS `BeforeChatSkeleton`: a chat while its first messages load, as the Web draws it. Two
 * exchanges of a trailing user bubble (60 % / 45 % wide, 40 dp, 14 dp corner) and an answer under a
 * 28 dp avatar block (lines 90 / 75 / 40 % and then 85 / 60 % wide, 16 dp tall), 24 dp apart, in
 * the `skeleton` grey, shimmering as one. Never a spinner in an empty page.
 */
@Composable
fun BeforeChatSkeleton(
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    showReplyAvatars: Boolean = true,
) {
    BoxWithConstraints(
        modifier.fillMaxWidth().clearAndSetSemantics {
            if (contentDescription != null) this.contentDescription = contentDescription
        },
    ) {
        val width = maxWidth
        Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.xxl)) {
            SkeletonExchange(width, compact = false, showReplyAvatars)
            SkeletonExchange(width, compact = true, showReplyAvatars)
        }
    }
}

@Composable
private fun SkeletonExchange(width: Dp, compact: Boolean, showReplyAvatars: Boolean) {
    OkouSkeletonBlock(
        Modifier.fillMaxWidth()
            .wrapContentWidth(Alignment.End)
            .width(width * if (compact) 0.45f else 0.6f)
            .height(OkouControl.skeletonBubble),
        cornerRadius = OkouRadius.control,
    )
    Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
        if (showReplyAvatars) {
            OkouSkeletonBlock(
                Modifier.size(OkouAvatarSize.message),
                cornerRadius = OkouRadius.small,
            )
        }
        SkeletonLine(width * if (compact) 0.85f else 0.9f)
        SkeletonLine(width * if (compact) 0.6f else 0.75f)
        if (!compact) SkeletonLine(width * 0.4f)
    }
}

@Composable
private fun SkeletonLine(width: Dp) {
    OkouSkeletonBlock(Modifier.width(width).height(OkouControl.skeletonLine))
}
