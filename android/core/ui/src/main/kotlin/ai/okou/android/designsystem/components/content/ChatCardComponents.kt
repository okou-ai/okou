package ai.okou.android.designsystem.components.content

import ai.okou.android.OkouTextStyles
import ai.okou.android.chat.messageLineHeight
import ai.okou.android.designsystem.components.listsandrows.OkouRowChevron
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardColors
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.ceil

/**
 * The transcript card, iOS `ChatCardSurface` (`OkouSurfaceStyle` at the chat radius) on Material's
 * `Card`: `cardFill` and 16 dp corners, no edge or elevation. The header and detail styles are iOS
 * `ChatCardHeader`'s: Callout medium for the title, and Subheadline, Material's `bodyMedium`, for
 * the details.
 */
object ChatCardDefaults {
    val shape: Shape = RoundedCornerShape(OkouRadius.chat)

    /** iOS `.padding(.horizontal, lg)` and `.padding(.vertical, md)` inside every card. */
    val contentPadding = PaddingValues(horizontal = OkouSpace.lg, vertical = OkouSpace.md)

    /** From the 16 dp glyph to the title, from the title to its details, and to a chevron. */
    val glyphGap = OkouSpace.ten
    val detailGap = OkouSpace.two
    val trailingGap = OkouSpace.md
    val trailingIconInset = trailingGap - glyphGap

    /** iOS `ChatActionCard`: actions beside the information from 608 dp of content width. */
    val wideContentWidth = 608.dp
    val wideActionWidth = 208.dp
    val informationMinHeight = 64.dp
    val verticalContentMinHeight = 120.dp

    @Composable
    fun colors(): CardColors {
        val okou = LocalOkouColors.current
        val tokens = okou.tokens
        return CardDefaults.cardColors(
            containerColor = okou.cardFill,
            contentColor = tokens.cardForeground,
            // A card that cannot open keeps its look, as iOS plain buttons do.
            disabledContainerColor = okou.cardFill,
            disabledContentColor = tokens.cardForeground,
        )
    }

    @Composable
    fun detailLines(): Int =
        if (LocalDensity.current.fontScale >= ChatCardAccessibilityFontScale) 2 else 1

    @Composable
    fun summaryHeight(): Dp =
        with(LocalDensity.current) {
            // Round each line up independently, as Compose does for its paragraph bounds.
            fun line(style: TextStyle) = ceil(messageLineHeight(style).toPx()).toInt()
            maxOf(
                OkouControl.minimumTarget,
                (OkouSpace.md.roundToPx() * 2 +
                        line(titleStyle()) +
                        detailGap.roundToPx() +
                        line(detailStyle()) * detailLines())
                    .toDp(),
            )
        }

    @Composable
    fun actionRowHeight(lines: Int = 1): Dp =
        with(LocalDensity.current) {
            maxOf(
                OkouControl.minimumTarget,
                (ceil(messageLineHeight(detailStyle()).toPx()).toInt() * lines +
                        OkouSpace.sm.roundToPx() * 2)
                    .toDp(),
            )
        }

    /** iOS Callout medium: a card's title. */
    @Composable
    @ReadOnlyComposable
    fun titleStyle(): TextStyle = OkouTextStyles.callout.copy(fontWeight = FontWeight.Medium)

    /** iOS Subheadline: every detail line under a card's title. */
    @Composable
    @ReadOnlyComposable
    fun detailStyle(): TextStyle = MaterialTheme.typography.bodyMedium
}

/**
 * iOS `ChatCardSurface` as a flat Material 3 filled `Card`: the tonal `cardFill`, no outline. With
 * [onClick] the whole card is the button (Material's ripple); without it the card is a plain
 * surface.
 */
@Composable
fun ChatCardSurface(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (onClick != null) {
        Card(
            onClick = onClick,
            // Material's clickable card announces no role of its own.
            modifier = modifier.semantics { role = Role.Button },
            enabled = enabled,
            shape = ChatCardDefaults.shape,
            colors = ChatCardDefaults.colors(),
            content = content,
        )
    } else {
        Card(
            modifier = modifier,
            shape = ChatCardDefaults.shape,
            colors = ChatCardDefaults.colors(),
            content = content,
        )
    }
}

/**
 * iOS `ChatCardHeader`, as the web's `AssistantErrorCard` draws it: a 16 dp glyph in muted text on
 * the title's first line with no tile behind it, 10 dp from the title; the title in Callout medium
 * and every detail line in muted Subheadline, 2 dp apart. Callers do not restyle the details.
 */
@Composable
fun ChatCardHeader(
    title: String,
    @DrawableRes icon: Int?,
    modifier: Modifier = Modifier,
    titleMaxLines: Int = Int.MAX_VALUE,
    leadingIcon: (@Composable () -> Unit)? = null,
    details: @Composable ColumnScope.() -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    val titleStyle = ChatCardDefaults.titleStyle()
    val lineHeight = with(LocalDensity.current) { titleStyle.lineHeight.toDp() }
    Row(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(ChatCardDefaults.glyphGap),
    ) {
        if (leadingIcon != null || icon != null) {
            Box(Modifier.height(lineHeight), contentAlignment = Alignment.Center) {
                if (leadingIcon != null) leadingIcon()
                else if (icon != null)
                    Icon(
                        painterResource(icon),
                        contentDescription = null,
                        modifier = Modifier.size(OkouIconSize.inline),
                        tint = colors.onSurfaceVariant,
                    )
            }
        }
        Column(
            Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(ChatCardDefaults.detailGap),
        ) {
            Text(
                title,
                Modifier.semantics { heading() },
                style = titleStyle,
                color = colors.onSurface,
                maxLines = titleMaxLines,
                overflow = TextOverflow.Ellipsis,
            )
            ChatCardDetails(details)
        }
    }
}

/** Lays [content] out in the card's one detail style: muted Subheadline. */
@Composable
fun ChatCardDetails(content: @Composable ColumnScope.() -> Unit) {
    CompositionLocalProvider(
        LocalTextStyle provides ChatCardDefaults.detailStyle(),
        LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(ChatCardDefaults.detailGap)) {
            content()
        }
    }
}

/**
 * iOS `ChatCardSummary`: a card that keeps one line budget in every request state while its actions
 * run in a detail sheet. The title is one line; the status and subtitle share one detail line
 * ("Review access · staging Mac"), or wrap with [wrapsDetails]. At large font scales the details
 * take two reserved lines, as iOS does at accessibility sizes. A chevron says the card opens;
 * [onClick] makes the whole card the button. [media] is a picture under the heading, edge to edge.
 */
@Composable
fun ChatCardSummary(
    title: String,
    @DrawableRes icon: Int,
    subtitle: String?,
    status: String?,
    modifier: Modifier = Modifier,
    showsDisclosure: Boolean = true,
    wrapsDetails: Boolean = false,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    leadingIcon: (@Composable () -> Unit)? = null,
    media: (@Composable () -> Unit)? = null,
) {
    val lines = listOfNotNull(status, subtitle).filter { it.isNotEmpty() }
    val detailLines = ChatCardDefaults.detailLines()
    ChatCardSurface(modifier.fillMaxWidth(), onClick = onClick, enabled = enabled) {
        Row(
            Modifier.fillMaxWidth()
                .then(
                    if (wrapsDetails) Modifier.heightIn(min = OkouControl.minimumTarget)
                    else Modifier.height(ChatCardDefaults.summaryHeight()),
                )
                .padding(ChatCardDefaults.contentPadding),
            horizontalArrangement = Arrangement.spacedBy(ChatCardDefaults.trailingGap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ChatCardHeader(
                title,
                icon,
                Modifier.weight(1f),
                titleMaxLines = 1,
                leadingIcon = leadingIcon,
            ) {
                if (wrapsDetails) Text(lines.joinToString("\n"))
                else
                    Text(
                        lines.joinToString(if (detailLines > 1) "\n" else " · "),
                        maxLines = detailLines,
                        minLines = detailLines,
                        overflow = TextOverflow.Ellipsis,
                    )
            }
            if (showsDisclosure) OkouRowChevron()
        }
        media?.invoke()
    }
}

/**
 * iOS `ChatActionCard`: a card's information with its actions. From 608 dp of content width the
 * actions sit in a 208 dp column beside the information; narrower, or at large font scales, they
 * sit below it, 12 dp apart, and the card keeps at least 120 dp so async labels never change its
 * layout.
 */
@Composable
fun ChatActionCard(
    modifier: Modifier = Modifier,
    information: @Composable () -> Unit,
    actions: @Composable () -> Unit,
) {
    val accessibility = LocalDensity.current.fontScale >= ChatCardAccessibilityFontScale
    ChatCardSurface(modifier.fillMaxWidth()) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(ChatCardDefaults.contentPadding)) {
            if (!accessibility && maxWidth >= ChatCardDefaults.wideContentWidth) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = ChatCardDefaults.informationMinHeight),
                    horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.weight(1f)) { information() }
                    Box(Modifier.width(ChatCardDefaults.wideActionWidth)) { actions() }
                }
            } else {
                Column(
                    Modifier.fillMaxWidth()
                        .heightIn(min = ChatCardDefaults.verticalContentMinHeight),
                    verticalArrangement = Arrangement.spacedBy(OkouSpace.md),
                ) {
                    Box(
                        Modifier.fillMaxWidth()
                            .heightIn(min = ChatCardDefaults.informationMinHeight),
                    ) {
                        information()
                    }
                    Box(
                        Modifier.fillMaxWidth().heightIn(min = OkouControl.minimumTarget),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        actions()
                    }
                }
            }
        }
    }
}

/** iOS `ChatCardButtonStyle` metrics on Material's buttons. */
object ChatCardButtonDefaults {
    val shape: Shape = RoundedCornerShape(OkouRadius.small)
    val contentPadding = PaddingValues(horizontal = OkouSpace.md, vertical = OkouSpace.sm)

    /** iOS's 44 pt control; Material still pads the touch target to 48 dp. */
    val minHeight = 44.dp
}

/** True inside [ChatCardActions] so shared action buttons use [ChatCardButtonDefaults] there. */
val LocalChatCardActions = staticCompositionLocalOf { false }

/**
 * A card's actions as iOS lays out `ChatCardButtonStyle` buttons: side by side, 12 dp apart, each
 * stretched to share the row (a longer label keeps its width), when every label fits on one row;
 * otherwise stacked full width, 8 dp apart (iOS `ViewThatFits` from `HStack` to `VStack`). The
 * buttons themselves are Material's, through `OkouActionButton`.
 */
@Composable
fun ChatCardActions(
    modifier: Modifier = Modifier,
    horizontalGap: Dp = OkouSpace.md,
    verticalGap: Dp = OkouSpace.sm,
    content: @Composable () -> Unit,
) {
    val provided: @Composable () -> Unit = {
        CompositionLocalProvider(LocalChatCardActions provides true, content = content)
    }
    Layout(provided, modifier) { measurables, constraints ->
        if (measurables.isEmpty()) {
            return@Layout layout(constraints.minWidth, constraints.minHeight) {}
        }
        val rowGap = horizontalGap.roundToPx()
        val columnGap = verticalGap.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val natural = measurables.map { it.maxIntrinsicWidth(Constraints.Infinity) }
        val gaps = rowGap * (measurables.size - 1)
        val bounded = constraints.hasBoundedWidth
        if (!bounded || natural.sum() + gaps <= constraints.maxWidth) {
            val widths =
                if (bounded) shareRow(natural, constraints.maxWidth - gaps)
                else natural.toIntArray()
            val placeables = measurables.mapIndexed { index, measurable ->
                measurable.measure(
                    Constraints(
                        minWidth = widths[index],
                        maxWidth = widths[index],
                        minHeight = 0,
                        maxHeight = loose.maxHeight,
                    ),
                )
            }
            val width = if (bounded) constraints.maxWidth else placeables.sumOf { it.width } + gaps
            val height =
                placeables
                    .maxOf { it.height }
                    .coerceIn(constraints.minHeight, constraints.maxHeight)
            layout(width, height) {
                var x = 0
                for (placeable in placeables) {
                    placeable.placeRelative(x, (height - placeable.height) / 2)
                    x += placeable.width + rowGap
                }
            }
        } else {
            val placeables = measurables.map {
                it.measure(
                    Constraints.fixedWidth(constraints.maxWidth).copy(maxHeight = loose.maxHeight),
                )
            }
            val height =
                (placeables.sumOf { it.height } + columnGap * (placeables.size - 1)).coerceIn(
                    constraints.minHeight,
                    constraints.maxHeight,
                )
            layout(constraints.maxWidth, height) {
                var y = 0
                for (placeable in placeables) {
                    placeable.placeRelative(0, y)
                    y += placeable.height + columnGap
                }
            }
        }
    }
}

/** Equal shares of [available]; a child wider than its share keeps its width, the rest share. */
private fun shareRow(natural: List<Int>, available: Int): IntArray {
    val widths = IntArray(natural.size)
    val flexible = natural.indices.toMutableList()
    var remaining = available
    while (flexible.isNotEmpty()) {
        val share = remaining / flexible.size
        val wide = flexible.filter { natural[it] > share }
        if (wide.isEmpty()) break
        for (index in wide) {
            widths[index] = natural[index]
            remaining -= natural[index]
        }
        flexible.removeAll(wide)
    }
    flexible.forEachIndexed { position, index ->
        val share = remaining / flexible.size
        widths[index] = if (position == flexible.lastIndex) remaining - share * position else share
    }
    return widths
}

/** iOS switches card layouts at accessibility text sizes; Android's nearest step is 130 %. */
internal const val ChatCardAccessibilityFontScale = 1.3f
