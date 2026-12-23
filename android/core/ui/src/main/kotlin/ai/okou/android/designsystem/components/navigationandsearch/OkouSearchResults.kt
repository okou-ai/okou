package ai.okou.android.designsystem.components.navigationandsearch

import ai.okou.android.WithButtonFocusOutline
import ai.okou.android.designsystem.components.statusandfeedback.OkouLoadingRow
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * The search page's results, as iOS `ChatSearchView` lists them in a plain list: no cards, rows on
 * the page with a hairline between a section's rows, and each section titled by its first row. Rows
 * are Material [ListItem]s (16 dp edge, 12 dp to the text after a leading glyph, 56 dp for one
 * line) with iOS's anatomy: the title in the body role on one line; a snippet in the subheadline
 * role, muted, on at most two lines; a caption line of metadata; and the kind's leading Lucide
 * glyph in the muted colour. A page that mixes kinds gives every row a glyph, so all its text
 * starts on one edge.
 */
object OkouSearchResultDefaults {
    /** The page edge the field, the filter chips and the rows share. */
    val HorizontalInset: Dp = OkouSpace.lg
    /** iOS `HStack(spacing: OkouSpace.md)` between a result's glyph and its text. */
    val LeadingGap: Dp = OkouSpace.md
    val IconSize: Dp = OkouIconSize.standard
    /** One line of Material's list item, for a line that stands in for a row. */
    val MinHeight: Dp = 56.dp

    @Composable
    fun colors(): ListItemColors {
        val colors = MaterialTheme.colorScheme
        return ListItemDefaults.colors(
            containerColor = Color.Transparent,
            contentColor = colors.onSurface,
            leadingContentColor = colors.onSurfaceVariant,
            trailingContentColor = colors.onSurfaceVariant,
            overlineContentColor = colors.onSurfaceVariant,
            supportingContentColor = colors.onSurfaceVariant,
        )
    }

    /** A result's leading glyph: Lucide at 20 dp in the row's muted leading colour. */
    @Composable
    fun Icon(@DrawableRes icon: Int) {
        Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(IconSize))
    }
}

/**
 * A section's title in the results, iOS `okouSectionHeader()`: subheadline medium in the foreground
 * colour, a heading for TalkBack. It scrolls with its rows; the caller pads it onto the rows' edge.
 */
@Composable
fun OkouSearchSectionTitle(title: String, modifier: Modifier = Modifier) {
    Text(
        title,
        modifier.semantics { heading() },
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface,
    )
}

/**
 * One result row. [separator] draws the iOS plain-list hairline under the row, from the text's
 * leading edge to 16 dp before the trailing edge. It divides a section's rows, so the section's
 * last row goes without. [leading] sits on the title's line, as iOS aligns the glyph to the first
 * line, however many lines follow; the title therefore stays on one line.
 */
@Composable
fun OkouSearchResultRow(
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    separator: Boolean = true,
    leading: (@Composable () -> Unit)? = null,
    overline: (@Composable () -> Unit)? = null,
    supporting: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    title: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val rowColors = OkouSearchResultDefaults.colors()
    val separatorColor = colors.outlineVariant
    val leadingColumn =
        if (leading == null) 0.dp
        else OkouSearchResultDefaults.IconSize + OkouSearchResultDefaults.LeadingGap
    val textStart = OkouSearchResultDefaults.HorizontalInset + leadingColumn
    // Material centres its leading slot on the whole row, so the glyph stands in the title's slot
    // and the other lines step past its column.
    val besideLeading: (@Composable () -> Unit) -> (@Composable () -> Unit) = { line ->
        if (leading == null) line
        else {
            { Box(Modifier.padding(start = leadingColumn)) { line() } }
        }
    }
    val hairline =
        if (separator) {
            Modifier.drawWithContent {
                drawContent()
                val stroke = OkouSpace.hairline.toPx()
                val y = size.height - stroke / 2
                val inset = textStart.toPx()
                val trailing = OkouSearchResultDefaults.HorizontalInset.toPx()
                val ltr = layoutDirection == LayoutDirection.Ltr
                val start = if (ltr) inset else trailing
                val end = if (ltr) size.width - trailing else size.width - inset
                drawLine(separatorColor, Offset(start, y), Offset(end, y), stroke)
            }
        } else Modifier
    val click =
        if (onClick != null) {
            Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        } else Modifier
    WithButtonFocusOutline(colors.onSurface) {
        ListItem(
            modifier = Modifier.fillMaxWidth().then(modifier).then(click).then(hairline),
            enabled = enabled,
            trailingContent = trailing,
            overlineContent = overline?.let(besideLeading),
            supportingContent = supporting?.let(besideLeading),
            colors = rowColors,
            content = {
                if (leading == null) title()
                else {
                    Row(
                        horizontalArrangement =
                            Arrangement.spacedBy(OkouSearchResultDefaults.LeadingGap),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CompositionLocalProvider(
                            LocalContentColor provides colors.onSurfaceVariant,
                            content = leading,
                        )
                        title()
                    }
                }
            },
        )
    }
}

/**
 * A result's supporting lines: the [snippet] (inherits the row's subheadline style, two lines at
 * most) over a caption line of [metadata], 4 dp apart as iOS stacks them.
 */
@Composable
fun OkouSearchResultSupporting(snippet: (@Composable () -> Unit)?, metadata: String?) {
    when {
        metadata == null -> snippet?.invoke()
        snippet == null -> OkouSearchResultMetadata(metadata)
        else ->
            Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.xs)) {
                snippet()
                OkouSearchResultMetadata(metadata)
            }
    }
}

/** The caption line under a result (date, project, kind), muted. */
@Composable
fun OkouSearchResultMetadata(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * iOS `OkouLoadingRow` among the results: one line for the section still searching, on the rows'
 * own edges and height, its spinner in the glyphs' column and its text where the titles start.
 */
@Composable
fun OkouSearchLoadingRow(title: String, modifier: Modifier = Modifier) {
    OkouLoadingRow(
        title,
        modifier
            .heightIn(min = OkouSearchResultDefaults.MinHeight)
            .padding(horizontal = OkouSearchResultDefaults.HorizontalInset),
        // The loading row leaves 10 dp after its spinner column; the rest of the gap widens it.
        statusColumnWidth =
            OkouSearchResultDefaults.IconSize + OkouSearchResultDefaults.LeadingGap - OkouSpace.ten,
    )
}
