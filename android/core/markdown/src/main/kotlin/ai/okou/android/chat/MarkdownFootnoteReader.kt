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
    // A streaming definition can renumber earlier references while the sheet is open.
    var selected by mutableStateOf<String?>(null)
    var returnTo by mutableStateOf<String?>(null)
}

internal val LocalMarkdownFootnotes = compositionLocalOf<MarkdownFootnoteNavigation?> { null }

@Composable
internal fun MarkdownFootnoteHost(
    items: List<MarkdownListItem>?,
    scope: String,
    interactive: Boolean,
    renderImage: MarkdownImageSlot?,
    content: @Composable () -> Unit,
) {
    val navigation =
        if (interactive && items?.firstOrNull()?.footnote != null) {
            remember(scope, LocalDestinationInteractive.current) { MarkdownFootnoteNavigation() }
        } else null
    // Keep the body at one call site when a streaming reply gains its first definition.
    CompositionLocalProvider(LocalMarkdownFootnotes provides navigation, content = content)

    val label = navigation?.selected ?: return
    val index = items?.indexOfFirst { it.footnote?.label == label } ?: return
    val note = items.getOrNull(index) ?: return
    val inputMode = LocalInputModeManager.current
    val titleFocus = remember { FocusRequester() }
    SettingsSheet(
        title = stringResource(R.string.markdown_footnote, index + 1),
        contentKey = label,
        onDismiss = { navigation.selected = null },
        titleFocus = titleFocus,
        keyboardReadingBody = true,
    ) {
        LaunchedEffect(Unit) {
            if (inputMode.inputMode == InputMode.Keyboard) titleFocus.requestFocus()
        }
        // The document owns Find, table copy, navigation targets and the HTML viewport.
        CompositionLocalProvider(
            LocalMarkdownFind provides null,
            LocalConversationCopy provides null,
            LocalHtmlViewport provides null,
        ) {
            SelectionContainer {
                MarkdownBlocks(
                    note.blocks,
                    MaterialTheme.typography.bodyMedium,
                    "$scope/footnote/$label",
                    embeds =
                        MarkdownEmbedSlots(
                            renderImage =
                                if (renderImage == null) null
                                else {
                                    { image, _ -> renderImage(image, null) }
                                },
                        ),
                )
            }
        }
    }
}

@Composable
internal fun FootnoteReturnActions(note: MarkdownFootnote) {
    val navigation = LocalMarkdownFootnotes.current ?: return
    DisableSelection {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            for (occurrence in 1..note.references) {
                val label =
                    if (note.references == 1) stringResource(R.string.markdown_footnote_back)
                    else stringResource(R.string.markdown_footnote_back_number, occurrence)
                ConversationTextAction(
                    onClick = { navigation.returnTo = footnoteKey(note.label, occurrence) },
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
