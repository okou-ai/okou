package ai.okou.android.designsystem.components.content

import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign

/** Keep the original selection container when a selection can span several text nodes. */
@Composable
fun SelectionState.selectableTextColor(resting: Color): Color {
    val selecting by remember(this) { derivedStateOf { selectedTexts.isNotEmpty() } }
    return if (selecting) MaterialTheme.colorScheme.onSurface else resting
}

/** Muted and status colors can lose contrast against the workspace selection highlight. */
@Composable
fun OkouSelectableText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified,
    textAlign: TextAlign? = null,
) {
    val selection = rememberSelectionState()
    SelectionContainer(state = selection, modifier = modifier) {
        Text(
            text,
            style = style,
            color = selection.selectableTextColor(color),
            textAlign = textAlign,
        )
    }
}
