package ai.okou.android

import ai.okou.android.state.rememberSettingsChoiceFocus
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.key
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
fun <T : Enum<T>> SettingsRadioSheet(
    title: String,
    dismiss: () -> Unit,
    options: List<T>,
    selected: T,
    label: (T) -> Int,
    onSelect: (T) -> Unit,
) {
    SettingsChoiceSheet(title, dismiss, options, options.indexOf(selected), { it.name }) {
        option,
        position ->
        SettingsChoiceRow(
            stringResource(label(option)),
            selected = option == selected,
            enabled = true,
            onClick = {
                dismiss()
                onSelect(option)
            },
            modifier = position,
        )
    }
}

@Composable
fun <T> SettingsChoiceSheet(
    title: String,
    dismiss: () -> Unit,
    options: List<T>,
    selectedIndex: Int,
    optionKey: (T) -> String,
    snackbar: SnackbarHostState? = null,
    choice: @Composable (T, Modifier) -> Unit,
) {
    val initialIndex = remember { if (selectedIndex in options.indices) selectedIndex else 0 }
    val scroll = rememberLazyListState(initialFirstVisibleItemIndex = initialIndex)
    SettingsChoicePanel(
        title,
        dismiss,
        initialKey = options.getOrNull(initialIndex)?.let(optionKey),
        isAvailable = { key -> options.any { optionKey(it) == key } },
        snackbar = snackbar,
    ) { position ->
        LazyColumn(
            Modifier.fillMaxWidth().selectableGroup(),
            state = scroll,
            contentPadding = PaddingValues(bottom = currentSettingsSheetSnackbarClearance()),
        ) {
            items(options, key = optionKey) { option ->
                choice(option, position(optionKey(option)))
            }
        }
    }
}

@Composable
fun SettingsChoicePanel(
    title: String,
    dismiss: () -> Unit,
    initialKey: String?,
    isAvailable: (String) -> Boolean,
    snackbar: SnackbarHostState? = null,
    selectionPending: Boolean = false,
    content: @Composable ((String) -> Modifier) -> Unit,
) {
    val focusedKey = rememberSettingsChoiceFocus()
    val inputMode = LocalInputModeManager.current
    val topPadding = if (isShortWindowHeight()) 8.dp else 0.dp
    SettingsSheet(
        title,
        dismiss,
        scroll = SettingsSheetScroll.None,
        dismissible = !selectionPending,
        feedback = snackbar?.let { SettingsSheetFeedback(it, manageTimeout = false) },
    ) {
        Box(Modifier.padding(top = topPadding)) {
            SettingsChoiceFocus(
                focusedKey,
                initialKey,
                isAvailable,
                inputMode,
                selectionPending,
                content = content,
            )
        }
    }
}

/** Reserve the same space while the choice is idle, saving or showing a failure. */
@Composable
fun SettingsChoiceFeedback(message: String, failed: Boolean) {
    val style = MaterialTheme.typography.bodyMedium
    val inset = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
    Box(Modifier.fillMaxWidth()) {
        // Measure real lines at the current font scale without creating a hidden scroll target.
        Text(message, inset.clearAndSetSemantics {}.alpha(0f), maxLines = 2, style = style)
        if (failed) {
            Text(
                message,
                Modifier.matchParentSize()
                    .semantics { liveRegion = LiveRegionMode.Polite }
                    .keyboardReadingScroll(rememberScrollState())
                    .then(inset),
                color = MaterialTheme.colorScheme.error,
                style = style,
            )
        }
    }
}

@Composable
fun SettingsChoiceFocus(
    focusedKey: MutableState<String?>,
    initialKey: String?,
    isAvailable: (String) -> Boolean,
    inputMode: InputModeManager = LocalInputModeManager.current,
    selectionPending: Boolean = false,
    revealOnOpen: Boolean = false,
    content: @Composable ((String) -> Modifier) -> Unit,
) {
    val interactive = LocalDestinationInteractive.current
    val resumed = rememberDestinationResumed()
    // Keep the last option outside the modal so a replacement panel can restore it.
    val openingKey =
        remember(selectionPending, interactive) {
            if (selectionPending) null else focusedKey.value?.takeIf(isAvailable) ?: initialKey
        }
    val focus = remember(openingKey) { FocusRequester() }
    val reveal = if (revealOnOpen) remember(openingKey) { BringIntoViewRequester() } else null
    var positioned by remember(openingKey, interactive) { mutableStateOf(false) }
    var coordinates by remember(openingKey) { mutableStateOf<LayoutCoordinates?>(null) }
    LaunchedEffect(resumed, coordinates) {
        if (resumed && !positioned && coordinates?.isAttached == true) {
            positioned = true
            if (inputMode.inputMode == InputMode.Keyboard) focus.requestFocus()
            reveal?.bringIntoView()
        }
    }
    val anchor =
        Modifier.focusRequester(focus)
            .then(if (reveal == null) Modifier else Modifier.bringIntoViewRequester(reveal))
            .onGloballyPositioned {
                if (coordinates?.isAttached != true) coordinates = it
            }
    content { key ->
        (if (key == openingKey) anchor else Modifier).onFocusChanged {
            if (it.isFocused) focusedKey.value = key
        }
    }
}
