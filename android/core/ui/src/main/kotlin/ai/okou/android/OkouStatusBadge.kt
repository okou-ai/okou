package ai.okou.android

import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow

/** iOS `ComputerStatus`: a 6 dp status dot beside the words that name the state. */
@Composable
fun OkouStatusBadge(
    text: String,
    dotColor: Color?,
    color: Color = Color.Unspecified,
    style: TextStyle = MaterialTheme.typography.bodySmall,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(OkouSpace.six)) {
        if (dotColor != null) {
            // Keep the dot next to the first line even when a status wraps.
            val lineHeight = with(LocalDensity.current) { style.lineHeight.toDp() }
            Box(Modifier.height(lineHeight), contentAlignment = Alignment.Center) {
                Box(Modifier.size(OkouSpace.six).background(dotColor, CircleShape))
            }
        }
        Text(text, style = style, color = color, maxLines = maxLines, overflow = overflow)
    }
}
