package ai.okou.android.designsystem.components.statusandfeedback

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource

/**
 * A state the reader has to act on ("Reconnect required"), as iOS labels it: `triangle-alert` in
 * the status orange before a footnote. The words stay in the text colour, because orange on white
 * is 2.2:1 and only a glyph may carry it.
 */
@Composable
fun OkouAttentionLabel(text: String, modifier: Modifier = Modifier) {
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.six),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painterResource(R.drawable.okou_ic_triangle_alert),
            contentDescription = null,
            modifier = Modifier.size(OkouIconSize.inline),
            tint = LocalOkouColors.current.warning,
        )
        Text(
            text,
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
