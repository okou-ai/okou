package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.SettingsSheet
import ai.okou.android.core.markdown.R
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

internal class MarkdownFootnoteNavigation {
    var selected by mutableStateOf<Int?>(null)
    var returnTo by mutableStateOf<String?>(null)
}

internal val LocalMarkdownFootnotes = compositionLocalOf<MarkdownFootnoteNavigation?> { null }

@Composable
internal fun MarkdownFootnoteHost(
    items: List<MarkdownListItem>?,
    scope: String,
    interactive: Boolean,
    content: @Composable () -> Unit,
) {
    if (!interactive || items.isNullOrEmpty() || items.first().footnoteReferences == 0) {
        content()
        return
    }
    val navigation =
        remember(scope, LocalDestinationInteractive.current) { MarkdownFootnoteNavigation() }
    CompositionLocalProvider(LocalMarkdownFootnotes provides navigation, content = content)

    val number = navigation.selected ?: return
    val note = items.getOrNull(number - 1) ?: return
    val inputMode = LocalInputModeManager.current
    val titleFocus = remember { FocusRequester() }
    SettingsSheet(
        title = stringResource(R.string.markdown_footnote, number),
        onDismiss = { navigation.selected = null },
        titleFocus = titleFocus,
        keyboardReadingBody = true,
    ) {
        LaunchedEffect(Unit) {
            if (inputMode.inputMode == InputMode.Keyboard) titleFocus.requestFocus()
        }
        // Only the original document owns Find, table copy and navigation targets.
        CompositionLocalProvider(
            LocalMarkdownFind provides null,
            LocalConversationCopy provides null,
        ) {
            SelectionContainer {
                MarkdownBlocks(
                    note.blocks,
                    MaterialTheme.typography.bodyMedium,
                    "$scope/footnote/$number",
                )
            }
        }
    }
}

@Composable
internal fun FootnoteReturnActions(number: Int, references: Int) {
    val navigation = LocalMarkdownFootnotes.current ?: return
    DisableSelection {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            for (occurrence in 1..references) {
                val label =
                    if (references == 1) stringResource(R.string.markdown_footnote_back)
                    else stringResource(R.string.markdown_footnote_back_number, occurrence)
                ConversationTextAction(
                    onClick = { navigation.returnTo = footnoteKey(number, occurrence) },
                    modifier = Modifier,
                    enabled = LocalDestinationInteractive.current,
                    role = Role.Button,
                ) { color ->
                    Text(label, color = color, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}
