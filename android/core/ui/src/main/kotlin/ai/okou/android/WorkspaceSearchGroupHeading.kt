package ai.okou.android

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
fun WorkspaceSearchGroupHeading(
    label: String?,
    modifier: Modifier = Modifier,
    topPadding: Dp = 12.dp,
    bottomPadding: Dp = 8.dp,
) {
    val line = modifier.padding(top = topPadding, bottom = bottomPadding)
    val style = MaterialTheme.typography.titleSmall
    if (label == null) {
        OkouSkeletonLine(style.lineHeight, line.width(96.dp))
        return
    }
    Text(
        label,
        line.semantics { heading() },
        // iOS okouSectionHeader: subheadline medium in the text colour.
        style = style,
        color = MaterialTheme.colorScheme.onSurface,
    )
}
