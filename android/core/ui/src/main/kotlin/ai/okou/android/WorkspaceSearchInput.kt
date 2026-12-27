package ai.okou.android

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.components.navigationandsearch.OkouSearchBarDefaults
import ai.okou.android.designsystem.components.navigationandsearch.OkouTopAppBarDefaults
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
fun WorkspaceSearchInput(
    state: TextFieldState,
    label: String,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
    clearLabel: String = stringResource(R.string.chat_search_clear),
    enabled: Boolean = true,
    inputTransformation: InputTransformation? = null,
    leadingAction: (@Composable () -> Unit)? = null,
    containerModifier: Modifier = Modifier,
    onSearchAction: (() -> Unit)? = null,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    // iOS OkouSearchField: Body text in the text colour with an ink caret; the prompt and the clear
    // glyph in placeholder gray, as the capsule's search glyph (OkouSearchBarDefaults).
    val style = workspaceSearchTextStyle().copy(color = MaterialTheme.colorScheme.onSurface)
    val cursor = SolidColor(MaterialTheme.colorScheme.primary)
    val commitHistory =
        remember(state) {
            val initialCommitted = state.committedSearchText()
            SearchInputCommitHistory(
                committedText = initialCommitted.orEmpty(),
                committedSelection =
                    if (initialCommitted != null) state.selection else TextRange.Zero,
                composing = initialCommitted == null,
            )
        }
    LaunchedEffect(state) {
        snapshotFlow {
            state.committedSearchText()?.let { CommittedSearchSnapshot(it, state.selection) }
        }
            .collect { committed ->
                if (committed == null) {
                    commitHistory.composing = true
                } else {
                    commitHistory.composing = false
                    commitHistory.committedText = committed.text
                    commitHistory.committedSelection = committed.selection
                }
            }
    }
    DisposableEffect(state) {
        onDispose {
            if (commitHistory.composing || state.composition != null) {
                commitHistory.composing = false
                state.revertUncommittedSearchText(
                    commitHistory.committedText,
                    commitHistory.committedSelection,
                )
            }
        }
    }
    val clearInput = {
        onClear()
        commitHistory.composing = state.composition != null
        if (state.composition == null) {
            commitHistory.committedText = state.text.toString()
            commitHistory.committedSelection = state.selection
        }
    }
    val revertOnBlur =
        LocalListPaneFocusObserver.current.onFocusChanged { focusState ->
            val wasFocused = commitHistory.focused
            commitHistory.focused = focusState.isFocused
            if (
                wasFocused &&
                    !focusState.isFocused &&
                    (commitHistory.composing || state.composition != null)
            ) {
                commitHistory.composing = false
                state.revertUncommittedSearchText(
                    commitHistory.committedText,
                    commitHistory.committedSelection,
                )
            }
        }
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
                    Modifier.weight(1f)
                        .fillMaxHeight()
                        .then(modifier)
                        .then(revertOnBlur)
                        .semantics { contentDescription = label },
                textStyle = style,
                lineLimits = TextFieldLineLimits.SingleLine,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                onKeyboardAction = { onSearchAction?.invoke() ?: keyboard?.hide() },
                cursorBrush = cursor,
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
                SearchClearIconButton(clearInput, clearLabel, enabled)
            }
        }
        return
    }
    BasicTextField(
        state = state,
        enabled = enabled,
        inputTransformation = inputTransformation,
        modifier = modifier.then(revertOnBlur).semantics { contentDescription = label },
        textStyle = style,
        lineLimits = TextFieldLineLimits.SingleLine,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        onKeyboardAction = { onSearchAction?.invoke() ?: keyboard?.hide() },
        cursorBrush = cursor,
        decorator = { input ->
            SearchInputDecoration(
                state.text.isNotEmpty(),
                label,
                clearLabel,
                style,
                clearInput,
                input,
                enabled = enabled,
            )
        },
    )
}

@Composable
fun WorkspaceSearchBackButton(
    onBack: () -> Unit,
    label: String = stringResource(R.string.okou_back),
) {
    IconButton(
        onClick = onBack,
        modifier = LocalListPaneFocusObserver.current,
    ) {
        // The same 20 dp back glyph as the top app bar's.
        Icon(
            painterResource(R.drawable.okou_ic_arrow_back),
            label,
            Modifier.size(OkouTopAppBarDefaults.iconSize),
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
                color = OkouSearchBarDefaults.placeholderColor,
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
        modifier = LocalListPaneFocusObserver.current,
    ) {
        Icon(
            painterResource(R.drawable.okou_ic_close),
            clearLabel,
            modifier = Modifier.size(OkouSearchBarDefaults.IconSize),
            tint =
                if (enabled) OkouSearchBarDefaults.placeholderColor else LocalContentColor.current,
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
fun searchClearAction(focus: FocusRequester, clear: () -> Unit): () -> Unit {
    val keyboard = LocalSoftwareKeyboardController.current
    return {
        clear()
        if (focus.requestFocus()) keyboard?.show()
    }
}

fun TextFieldState.committedSearchText(): String? =
    if (composition == null) text.toString() else null

@Composable
fun ObserveCommittedSearchInput(
    input: TextFieldState,
    onComposingChange: (Boolean) -> Unit = {},
    onCommit: (String) -> Unit,
) {
    val composingChange by rememberUpdatedState(onComposingChange)
    val commit by rememberUpdatedState(onCommit)
    LaunchedWhileInteractive(input) {
        snapshotFlow { input.committedSearchText() }
            .collect { text ->
                composingChange(text == null)
                if (text != null) commit(text)
            }
    }
}

class CommittedSearchInput(
    initialText: String = "",
    initialSelection: TextRange = TextRange(initialText.length),
) {
    val state = TextFieldState(initialText, initialSelection)
    var committedText by mutableStateOf(state.committedSearchText() ?: initialText)
        private set

    private var committedSelection =
        if (state.composition == null) initialSelection else TextRange(committedText.length)
    private var composing = state.composition != null

    fun onComposingChange(active: Boolean) {
        composing = active
    }

    fun commit(value: String): Boolean {
        composing = false
        committedSelection = state.selection
        if (committedText == value) return false
        committedText = value
        return true
    }

    fun clear(): Boolean {
        composing = false
        state.clearText()
        committedSelection = TextRange.Zero
        if (committedText.isEmpty()) return false
        committedText = ""
        return true
    }

    fun cancelComposition() {
        val hadComposition = composing || state.composition != null
        composing = false
        if (hadComposition) state.revertUncommittedSearchText(committedText, committedSelection)
    }

    fun savedQuery(): TextFieldValue {
        val uncommitted = composing || state.composition != null
        val text = if (!uncommitted) state.text.toString() else committedText
        val selection = if (!uncommitted) state.selection else committedSelection
        return TextFieldValue(text, selection)
    }
}

fun TextFieldState.revertUncommittedSearchText(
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
fun hasPendingSearchText(
    text: CharSequence,
    composition: TextRange?,
    committedKeyword: String,
): Boolean = composition != null && text.trim().toString() != committedKeyword

private data class CommittedSearchSnapshot(val text: String, val selection: TextRange)

private class SearchInputCommitHistory(
    var committedText: String,
    var committedSelection: TextRange,
    var composing: Boolean,
    var focused: Boolean = false,
)

private class DisplayedSearchValue<T>(var value: T)

@Composable
fun <T> retainSearchResultsWhileComposing(current: T, composing: Boolean): T {
    val displayed = remember { DisplayedSearchValue(current) }
    if (composing) return displayed.value
    // A refresh and an IME edit can arrive in the same frame. Keep the last rendered snapshot.
    SideEffect { displayed.value = current }
    return current
}

/** Keep the committed order and labels while the IME composes, excluding withdrawn rows. */
fun <T, K> List<T>.visibleSearchRows(current: List<T>, id: (T) -> K): List<T> {
    if (this === current || isEmpty()) return this
    if (current.isEmpty()) return emptyList()
    val visible = current.mapTo(mutableSetOf(), id)
    return filter { id(it) in visible }
}
