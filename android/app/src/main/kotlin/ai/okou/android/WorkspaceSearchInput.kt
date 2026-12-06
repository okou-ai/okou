package ai.okou.android

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun WorkspaceSearchInput(
    state: TextFieldState,
    label: String,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
    clearLabel: String = stringResource(R.string.chat_search_clear),
    enabled: Boolean = true,
    inputTransformation: InputTransformation? = null,
    leadingAction: (@Composable () -> Unit)? = null,
    containerModifier: Modifier = Modifier,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val style = workspaceSearchTextStyle().copy(color = MaterialTheme.colorScheme.onSurface)
    if (leadingAction != null) {
        val hasText = state.text.isNotEmpty()
        WorkspaceSearchField(
            containerModifier.fillMaxWidth(),
            hasTrailingAction = hasText,
            leadingAction = leadingAction,
        ) {
            BasicTextField(
                state = state,
                enabled = enabled,
                inputTransformation = inputTransformation,
                modifier =
                    Modifier.weight(1f).fillMaxHeight().then(modifier).semantics {
                        contentDescription = label
                    },
                textStyle = style,
                lineLimits = TextFieldLineLimits.SingleLine,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                onKeyboardAction = { keyboard?.hide() },
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                decorator = { input ->
                    SearchInputPlaceholderBox(
                        hasText,
                        label,
                        style,
                        Modifier.fillMaxSize()
                            .padding(start = 4.dp, end = if (hasText) 4.dp else 12.dp),
                        input,
                    )
                },
            )
            if (hasText) {
                SearchClearIconButton(onClear, clearLabel, enabled)
            }
        }
        return
    }
    BasicTextField(
        state = state,
        enabled = enabled,
        inputTransformation = inputTransformation,
        modifier = modifier.semantics { contentDescription = label },
        textStyle = style,
        lineLimits = TextFieldLineLimits.SingleLine,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        onKeyboardAction = { keyboard?.hide() },
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        decorator = { input ->
            SearchInputDecoration(
                state.text.isNotEmpty(),
                label,
                clearLabel,
                style,
                onClear,
                input,
                enabled = enabled,
            )
        },
    )
}

@Composable
internal fun WorkspaceSearchBackButton(
    onBack: () -> Unit,
    label: String = stringResource(R.string.back),
) {
    IconButton(
        onClick = onBack,
        modifier = Modifier.workspaceSearchFocusOutline(CircleShape),
    ) {
        Icon(
            painterResource(R.drawable.ic_arrow_back),
            label,
            tint = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun SearchInputPlaceholderBox(
    hasText: Boolean,
    label: String,
    style: TextStyle,
    modifier: Modifier = Modifier,
    input: @Composable () -> Unit,
) {
    Box(
        modifier.padding(vertical = 8.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (!hasText) {
            Text(
                label,
                style = style,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        input()
    }
}

@Composable
private fun SearchClearIconButton(onClear: () -> Unit, clearLabel: String, enabled: Boolean) {
    IconButton(
        onClick = onClear,
        enabled = enabled,
        modifier = Modifier.workspaceSearchFocusOutline(CircleShape),
    ) {
        Icon(
            painterResource(R.drawable.ic_close),
            clearLabel,
            modifier = Modifier.size(20.dp),
            tint =
                if (enabled) MaterialTheme.colorScheme.onSurfaceVariant
                else LocalContentColor.current,
        )
    }
}

@Composable
private fun SearchInputDecoration(
    hasText: Boolean,
    label: String,
    clearLabel: String,
    style: TextStyle,
    onClear: () -> Unit,
    input: @Composable () -> Unit,
    enabled: Boolean = true,
) {
    WorkspaceSearchField(
        Modifier.fillMaxWidth(),
        hasTrailingAction = hasText,
    ) {
        SearchInputPlaceholderBox(hasText, label, style, Modifier.weight(1f), input)
        if (hasText) {
            SearchClearIconButton(onClear, clearLabel, enabled)
        }
    }
}

@Composable
internal fun searchClearAction(focus: FocusRequester, clear: () -> Unit): () -> Unit {
    val keyboard = LocalSoftwareKeyboardController.current
    return {
        clear()
        if (focus.requestFocus()) keyboard?.show()
    }
}

internal fun TextFieldState.committedSearchText(): String? =
    if (composition == null) text.toString() else null

@Composable
internal fun ObserveCommittedSearchInput(
    input: TextFieldState,
    onComposingChange: (Boolean) -> Unit = {},
    onCommit: (String) -> Unit,
) {
    val composingChange by rememberUpdatedState(onComposingChange)
    val commit by rememberUpdatedState(onCommit)
    LaunchedEffect(input) {
        snapshotFlow { input.committedSearchText() }
            .collect { text ->
                composingChange(text == null)
                if (text != null) commit(text)
            }
    }
}

internal fun TextFieldState.revertUncommittedSearchText(
    committedText: String,
    committedSelection: TextRange,
) {
    if (text.toString() != committedText || composition != null) {
        edit {
            replace(0, length, committedText)
            val start = committedSelection.start.coerceIn(0, length)
            val end = committedSelection.end.coerceIn(0, length)
            selection = TextRange(start, end)
        }
    }
}

// An IME can mark an already committed word while offering suggestions.
internal fun hasPendingSearchText(
    text: CharSequence,
    composition: TextRange?,
    committedKeyword: String,
): Boolean = composition != null && text.trim().toString() != committedKeyword

private class DisplayedSearchValue<T>(var value: T)

@Composable
internal fun <T> retainSearchResultsWhileComposing(current: T, composing: Boolean): T {
    val displayed = remember { DisplayedSearchValue(current) }
    if (composing) return displayed.value
    // A refresh and an IME edit can arrive in the same frame. Keep the last rendered snapshot.
    SideEffect { displayed.value = current }
    return current
}
