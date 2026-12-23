package ai.okou.android.designsystem.components.listsandrows

import ai.okou.android.AnimatedTitleText
import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.components.statusandfeedback.OkouRunningSpinner
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The one mark a chat row's trailing column draws, the first of its states in the Web's order:
 * working, muted, unread, draft, then the pin a pinned chat rests with. The row's state description
 * names every state, so a draft under a working chat is still announced.
 */
enum class OkouChatTrailing {
    None,
    Working,
    Muted,
    Unread,
    Draft,
    Pinned;

    companion object {
        fun of(
            working: Boolean,
            muted: Boolean,
            unread: Boolean,
            draft: Boolean,
            pinned: Boolean,
        ): OkouChatTrailing =
            when {
                working -> Working
                muted -> Muted
                unread -> Unread
                draft -> Draft
                pinned -> Pinned
                else -> None
            }
    }
}

/**
 * Every trailing mark centered in one standard-wide column, so spinners, dots, pencils and pins
 * line up down the list. Amber stays for a primary commit: unread is the Web's sky dot.
 */
@Composable
fun OkouChatTrailingMark(
    trailing: OkouChatTrailing,
    modifier: Modifier = Modifier,
    tint: Color = LocalOkouColors.current.quietMark,
) {
    val okou = LocalOkouColors.current
    Box(
        modifier.size(okouLeadingSize(OkouIconSize.standard)).clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        when (trailing) {
            OkouChatTrailing.None -> Unit
            OkouChatTrailing.Working -> OkouRunningSpinner()
            OkouChatTrailing.Muted -> QuietIcon(R.drawable.okou_ic_bell_off, tint)
            OkouChatTrailing.Unread ->
                Canvas(Modifier.size(okouLeadingSize(OkouControl.unreadDot))) {
                    drawCircle(okou.running)
                }
            OkouChatTrailing.Draft -> QuietIcon(R.drawable.okou_ic_pencil, tint)
            OkouChatTrailing.Pinned -> QuietIcon(R.drawable.okou_ic_pin, tint)
        }
    }
}

@Composable
private fun QuietIcon(@DrawableRes icon: Int, tint: Color) {
    Icon(
        painterResource(icon),
        null,
        Modifier.size(okouLeadingSize(OkouIconSize.standard)),
        tint = tint,
    )
}

/** iOS draws the status emoji at the body size, 17 pt. */
private val EmojiSize = 17.dp

/**
 * A chat's status column: its status emoji, or a quiet chat glyph when it has none, so every title
 * starts on one edge. The emoji, the glyph and the column grow together with the text up to 1.6
 * times ([okouLeadingSize]), so a large emoji is never cut by its column.
 *
 * The column is hidden from accessibility, so TalkBack does not read the emoji twice: the row that
 * shows it names the status in its own `stateDescription`, beside the trailing states, as iOS
 * VoiceOver reads it. A row that drops the emoji from its title must do so.
 */
@Composable
fun OkouChatStatusColumn(
    emoji: String?,
    modifier: Modifier = Modifier,
    width: Dp = OkouControl.statusColumn,
    tint: Color = LocalOkouColors.current.quietMark,
) {
    val side = okouLeadingSize(width)
    Box(modifier.size(side).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
        if (emoji != null) {
            // Sized from the column rather than in sp, so the two stop growing at the same point.
            val emojiSize = okouLeadingSize(EmojiSize)
            val (fontSize, lineHeight) =
                with(LocalDensity.current) { emojiSize.toSp() to side.toSp() }
            Text(
                emoji,
                fontSize = fontSize,
                lineHeight = lineHeight,
                maxLines = 1,
                softWrap = false,
            )
        } else {
            Icon(
                painterResource(R.drawable.okou_ic_chat),
                null,
                Modifier.size(okouLeadingSize(OkouIconSize.standard)),
                tint = tint,
            )
        }
    }
}

/**
 * iOS `OkouChatRowLabel`: a chat in a list, 48 dp tall: the optional status column ([status], 22 dp
 * wide, 10 dp before the title), the title on one body line (medium while [unread], as on the Web,
 * so a finished chat reads before its dot), and the one [trailing] mark in its 20 dp column. The
 * mark is hidden from accessibility; [stateDescription] names every state the chat is in.
 *
 * A row whose own frame is already 48 dp tall passes a [minHeight] of 0. With a [titleKey], which
 * names the chat, a new title for the same chat fades in place.
 */
@Composable
fun OkouChatRowLabel(
    title: String,
    modifier: Modifier = Modifier,
    trailing: OkouChatTrailing = OkouChatTrailing.None,
    unread: Boolean = false,
    stateDescription: String? = null,
    minHeight: Dp = OkouControl.listRow,
    titleKey: Any? = null,
    trailingModifier: Modifier = Modifier,
    trailingTint: Color = LocalOkouColors.current.quietMark,
    status: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = minHeight)
            .then(
                if (stateDescription == null) Modifier
                else Modifier.semantics { this.stateDescription = stateDescription },
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.ten),
    ) {
        if (status != null) {
            Box(
                Modifier.width(okouLeadingSize(OkouControl.statusColumn)),
                contentAlignment = Alignment.CenterStart,
            ) {
                status()
            }
        }
        AnimatedTitleText(
            title,
            transitionKey = titleKey,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = if (unread) FontWeight.Medium else FontWeight.Normal,
        )
        if (trailing != OkouChatTrailing.None)
            OkouChatTrailingMark(trailing, trailingModifier, tint = trailingTint)
    }
}

/** A hairline between list sections: the projects and the chats below them. */
@Composable
fun OkouListDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(
        modifier,
        thickness = OkouSpace.hairline,
        color = MaterialTheme.colorScheme.outlineVariant,
    )
}
