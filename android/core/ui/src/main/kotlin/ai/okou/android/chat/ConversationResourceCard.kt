package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.updateFocusOutline
import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private val ConversationResourceCardShape = RoundedCornerShape(16.dp)
private val ConversationResourceHeaderShape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)
private val ConversationResourceCardHeaderMinHeight = 60.dp
val ConversationResourceCardMediaMaxWidth = 480.dp

@Composable
fun ConversationResourceCard(
    modifier: Modifier = Modifier,
    contentModifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    headerOnly: Boolean = false,
    content: @Composable (Modifier) -> Unit,
) {
    val shape = if (headerOnly) ConversationResourceHeaderShape else ConversationResourceCardShape
    val interactive = LocalDestinationInteractive.current
    val latestInteractive by rememberUpdatedState(interactive)
    Surface(
        modifier,
        shape = ConversationResourceCardShape,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        val interaction =
            if (onClick == null) {
                Modifier.updateFocusOutline(
                        shape,
                        MaterialTheme.colorScheme.onSurface,
                    )
                    .focusable()
            } else {
                Modifier.clickable(
                    interactionSource = null,
                    indication = ripple(focusRingShape = shape),
                    role = Role.Button,
                ) {
                    if (latestInteractive) onClick()
                }
            }
        content(
            Modifier.clip(shape)
                .focusProperties { if (!interactive) canFocus = false }
                .then(contentModifier)
                .then(interaction),
        )
    }
}

@Composable
fun ConversationResourceCardHeader(
    leading: @Composable () -> Unit,
    trailing: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = ConversationResourceCardHeaderMinHeight)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leading()
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            content()
        }
        trailing()
    }
}

@Composable
fun ConversationResourceCardTitle(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
}

@Composable
fun ConversationResourceCardTrailingIcon(@DrawableRes icon: Int, size: Dp = 24.dp) {
    Icon(
        painterResource(icon),
        contentDescription = null,
        modifier = Modifier.size(size).testTag("resource-card-trailing-icon"),
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
