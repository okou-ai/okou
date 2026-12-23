package ai.okou.android.settings

import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.settingsDetailsStacked
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp

/*
 * The parts of an iOS grouped card that Material 3 has no component for, shared by the Settings
 * pages: a block of row content on the card's text edge, a value row's two lines (`OkouValueRow`)
 * and the quiet loading line (`OkouLoadingRow`). Cards themselves are the shared `SettingsGroup`,
 * their separators `SettingsDivider`, and the notes under them `OkouSectionNote`.
 */

/** Content that fills one row of a grouped card: the card's 16 dp text edge, iOS row height. */
@Composable
internal fun SettingsCardBlock(
    modifier: Modifier = Modifier,
    verticalSpacing: Dp = OkouSpace.six,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier
            .fillMaxWidth()
            .heightIn(min = OkouControl.groupedRow)
            .padding(horizontal = OkouSpace.lg, vertical = OkouSpace.md),
        verticalArrangement = Arrangement.spacedBy(verticalSpacing, Alignment.CenterVertically),
        content = content,
    )
}

/**
 * iOS `OkouValueRow`'s two lines: the label in body text keeps its one line and the value yields at
 * the trailing edge in body-size `trailingValue`, a step lighter than the label. At narrow widths
 * and large text the value moves under the label, whole, on the same edge.
 */
@Composable
internal fun SettingsValueLine(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    val labelStyle = MaterialTheme.typography.bodyLarge
    val valueStyle = labelStyle.copy(fontFeatureSettings = "tnum")
    val labelColor = MaterialTheme.colorScheme.onSurface
    val valueColor = LocalOkouColors.current.trailingValue
    val merged = modifier.fillMaxWidth().semantics(mergeDescendants = true) {}
    if (settingsDetailsStacked()) {
        Column(merged, verticalArrangement = Arrangement.spacedBy(OkouSpace.two)) {
            Text(label, Modifier.fillMaxWidth(), style = labelStyle, color = labelColor)
            Text(value, Modifier.fillMaxWidth(), style = valueStyle, color = valueColor)
        }
    } else {
        Row(
            merged,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
        ) {
            Text(
                label,
                style = labelStyle,
                color = labelColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                value,
                Modifier.weight(1f),
                style = valueStyle,
                color = valueColor,
                textAlign = TextAlign.End,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
            )
        }
    }
}

/** iOS `OkouLoadingRow`: a small muted spinner and what is loading, in subheadline. */
@Composable
internal fun SettingsLoadingLine(title: String, modifier: Modifier = Modifier) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier.fillMaxWidth().heightIn(min = OkouControl.inlineActionHeight).semantics(
            mergeDescendants = true,
        ) {
            liveRegion = LiveRegionMode.Polite
        },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
    ) {
        OkouCircularProgressIndicator(
            Modifier.size(OkouIconSize.accessory),
            color = muted,
            strokeWidth = OkouSpace.two,
        )
        Text(title, color = muted, style = MaterialTheme.typography.bodyMedium)
    }
}
