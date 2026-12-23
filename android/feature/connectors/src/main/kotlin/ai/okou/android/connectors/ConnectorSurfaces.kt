package ai.okou.android.connectors

import ai.okou.android.designsystem.components.listsandrows.OkouSurfaceCard
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * A group of related fields inside a form or sheet: an [OkouSurfaceCard] with the 16dp corner iOS
 * gives cards inside content, 12dp padding and 12dp between fields.
 */
@Composable
internal fun ConnectorFieldGroup(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    OkouSurfaceCard(modifier, shape = RoundedCornerShape(OkouRadius.chat)) {
        Column(
            Modifier.fillMaxWidth().padding(OkouSpace.md),
            verticalArrangement = Arrangement.spacedBy(OkouSpace.md),
            content = content,
        )
    }
}
