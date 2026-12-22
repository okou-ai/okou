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
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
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
    selectionPending: Boolean = false,
    choice: @Composable (T, Modifier) -> Unit,
) {
    val body =
        settingsChoiceListContent(options, selectedIndex, optionKey, selectionPending, choice)
    SettingsChoiceModal(title, dismiss, snackbar, selectionPending, body)
}

/** Keep list position and keyboard focus outside the modal when its layout changes. */
@Composable
fun <T> settingsChoiceListContent(
    options: List<T>,
    selectedIndex: Int,
    optionKey: (T) -> String,
    selectionPending: Boolean = false,
    choice: @Composable (T, Modifier) -> Unit,
): @Composable () -> Unit {
    val initialIndex = remember { if (selectedIndex in options.indices) selectedIndex else 0 }
    val scroll = rememberLazyListState(initialFirstVisibleItemIndex = initialIndex)
    return settingsChoicePanelContent(
        initialKey = options.getOrNull(initialIndex)?.let(optionKey),
        isAvailable = { key -> options.any { optionKey(it) == key } },
        selectionPending = selectionPending,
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
    val body = settingsChoicePanelContent(initialKey, isAvailable, selectionPending, content)
    SettingsChoiceModal(title, dismiss, snackbar, selectionPending, body)
}

@Composable
private fun SettingsChoiceModal(
    title: String,
    dismiss: () -> Unit,
    snackbar: SnackbarHostState?,
    selectionPending: Boolean,
    body: @Composable () -> Unit,
) {
    SettingsSheet(
        title,
        dismiss,
        scroll = SettingsSheetScroll.None,
        dismissible = !selectionPending,
        feedback = snackbar?.let { SettingsSheetFeedback(it, manageTimeout = false) },
    ) {
        body()
    }
}

@Composable
fun settingsChoicePanelContent(
    initialKey: String?,
    isAvailable: (String) -> Boolean,
    selectionPending: Boolean = false,
    content: @Composable ((String) -> Modifier) -> Unit,
): @Composable () -> Unit {
    val focusedKey = rememberSettingsChoiceFocus()
    val inputMode = LocalInputModeManager.current
    val topPadding = if (isShortWindowHeight()) 8.dp else 0.dp
    return {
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
