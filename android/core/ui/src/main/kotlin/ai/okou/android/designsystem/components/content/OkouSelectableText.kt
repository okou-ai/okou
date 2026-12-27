package ai.okou.android.designsystem.components.content

import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign

/** Muted and status colors can lose contrast against the workspace selection highlight. */
@Composable
internal fun OkouSelectableText(
    text: String,
    modifier: Modifier,
    style: TextStyle,
    color: Color,
    textAlign: TextAlign? = null,
) {
    val selection = rememberSelectionState()
    SelectionContainer(state = selection, modifier = modifier) {
        Text(
            text,
            style = style,
            color =
                if (selection.selectedTexts.isEmpty()) color
                else MaterialTheme.colorScheme.onSurface,
            textAlign = textAlign,
        )
    }
}
