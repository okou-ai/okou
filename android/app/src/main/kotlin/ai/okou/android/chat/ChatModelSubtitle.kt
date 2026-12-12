package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.settings.title
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun Modifier.chatModelSelector(
    model: ChatModelPickerState?,
    onClick: () -> Unit,
): Modifier {
    if (model == null) return this
    return sizeIn(minWidth = 48.dp, minHeight = 48.dp)
        .clip(MaterialTheme.shapes.small)
        .testTag("chat-model-selector")
        .clickable(
            enabled = model.enabled,
            role = Role.Button,
            onClickLabel = stringResource(R.string.chat_options_model),
            onClick = onClick,
        )
}

@Composable
internal fun ChatModelSubtitle(model: ChatModelPickerState?, project: String?) {
    val style = MaterialTheme.typography.labelMedium
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (model != null) {
            val label = model.label()
            val effort = model.effort?.let { stringResource(it.title) }
            val speed =
                when {
                    model.ultrafast -> stringResource(R.string.conversation_speed_ultrafast)
                    model.fast -> stringResource(R.string.settings_model_fast)
                    else -> null
                }
            val description =
                listOfNotNull(stringResource(R.string.chat_options_model), label, effort, speed)
                    .joinToString(", ")
            Row(
                Modifier.weight(2f, fill = false).clearAndSetSemantics {
                    contentDescription = description
                },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    listOfNotNull(label, effort, speed.takeUnless { model.fast })
                        .joinToString(" · "),
                    modifier = Modifier.weight(1f, fill = false),
                    style = style,
                    color = color,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (model.fast)
                    Icon(
                        painterResource(R.drawable.ic_bolt),
                        null,
                        Modifier.size(14.dp),
                        tint = color,
                    )
                if (model.enabled)
                    Icon(
                        painterResource(R.drawable.ic_expand_more),
                        null,
                        Modifier.size(16.dp),
                        tint = color,
                    )
            }
        }
        if (project != null) {
            if (model != null) Text(" · ", style = style, color = color)
            Text(
                project,
                modifier = Modifier.weight(1f, fill = false).semantics(mergeDescendants = true) {},
                style = style,
                color = color,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
