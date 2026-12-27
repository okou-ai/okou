package ai.okou.android

import ai.okou.android.designsystem.components.listsandrows.OkouSectionHeader
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
fun WorkspaceSearchGroupHeading(
    label: String?,
    modifier: Modifier = Modifier,
    topPadding: Dp = 12.dp,
    bottomPadding: Dp = 8.dp,
) {
    OkouSectionHeader(
        text = label,
        modifier = modifier.padding(top = topPadding, bottom = bottomPadding),
        inset = 0.dp,
    )
}
