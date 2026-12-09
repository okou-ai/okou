package ai.okou.android

import ai.okou.android.state.rememberSettingsChoiceFocus
import ai.okou.android.state.rememberSettingsFlag
import ai.okou.android.updates.updateFocusOutline
import android.os.Build
import android.view.WindowManager.LayoutParams.MATCH_PARENT
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.annotation.DrawableRes
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.LocalRippleThemeConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.RippleThemeConfiguration
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import kotlinx.coroutines.launch

@Composable
internal fun SettingsSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            title,
            Modifier.padding(horizontal = 8.dp).semantics { heading() },
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.titleSmall,
        )
        content()
    }
}

private val LocalSettingsCardWidth = compositionLocalOf<Dp?> { null }

@Composable
internal fun SettingsGroup(
    color: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = color,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            CompositionLocalProvider(LocalSettingsCardWidth provides maxWidth) {
                Column(content = content)
            }
        }
    }
}

@Composable
internal fun SettingsIcon(@DrawableRes icon: Int) {
    Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(20.dp))
}

@Composable
internal fun settingsDetailsStacked(): Boolean {
    val cardWidth = LocalSettingsCardWidth.current
    val narrow = if (cardWidth != null) cardWidth < 312.dp else currentWindowSizeDp().width < 360
    return narrow || LocalDensity.current.fontScale > 1.3f
}

@Composable
internal fun SettingsDetailRow(label: String, value: String, modifier: Modifier = Modifier) {
    val style = MaterialTheme.typography.bodyMedium
    val valueStyle = style.copy(fontFeatureSettings = "tnum")
    val row = modifier.fillMaxWidth().semantics(mergeDescendants = true) {}
    if (settingsDetailsStacked()) {
        Column(row, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, Modifier.fillMaxWidth(), style = style)
            Text(value, Modifier.fillMaxWidth(), style = valueStyle)
        }
    } else {
        Row(row, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(label, Modifier.weight(1f), style = style)
            Text(value, Modifier.weight(1f), style = valueStyle, textAlign = TextAlign.End)
        }
    }
}

@Composable
internal fun SettingsRow(
    title: String,
    leading: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    value: String? = null,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    showChevron: Boolean = onClick != null,
    @DrawableRes trailingIcon: Int = R.drawable.ic_chevron_right,
    valueMaxLines: Int = Int.MAX_VALUE,
    valueLeading: (@Composable () -> Unit)? = null,
    supportingText: String? = null,
    supportingTextStyle: TextStyle = MaterialTheme.typography.bodyMedium,
    valueMaxWidth: Dp = 144.dp,
    reserveValueSpace: Boolean = false,
    valueBelowTitle: Boolean = settingsDetailsStacked(),
) {
    val colors = MaterialTheme.colorScheme
    val muted = colors.onSurfaceVariant
    val action = if (onClick == null) Modifier else Modifier.settingsRowClickable(enabled, onClick)
    Row(
        modifier
            .fillMaxWidth()
            .then(action)
            .heightIn(min = if (supportingText == null) 56.dp else 72.dp)
            .padding(ListItemDefaults.ContentPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        leading()
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
            )
            if (supportingText != null) {
                Text(
                    supportingText,
                    Modifier.padding(top = 2.dp),
                    color = muted,
                    style = supportingTextStyle,
                )
            }
            if (valueBelowTitle && (value != null || reserveValueSpace)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (value != null) valueLeading?.invoke()
                    Text(
                        value.orEmpty(),
                        modifier =
                            if (value == null) Modifier.clearAndSetSemantics {} else Modifier,
                        color = muted,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = valueMaxLines,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (!valueBelowTitle && (value != null || reserveValueSpace)) {
            Row(
                modifier = if (reserveValueSpace) Modifier.weight(0.8f) else Modifier,
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
            ) {
                if (value != null) {
                    valueLeading?.invoke()
                    Text(
                        value,
                        Modifier.widthIn(max = valueMaxWidth),
                        color = muted,
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.End,
                        maxLines = valueMaxLines,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (showChevron)
            Icon(
                painterResource(trailingIcon),
                contentDescription = null,
                tint = muted,
            )
    }
}

@Composable
internal fun SettingsSwitchRow(
    title: String,
    leading: @Composable () -> Unit,
    checked: Boolean?,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    supportingText: String? = null,
) {
    val interactions = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(12.dp)
    val action =
        if (checked == null) {
            Modifier.semantics(mergeDescendants = true) { disabled() }
        } else {
            Modifier.clip(shape)
                .updateFocusOutline(
                    shape,
                    MaterialTheme.colorScheme.onSurface,
                    keyboardOnly = true,
                )
                .toggleable(
                    checked,
                    interactionSource = interactions,
                    indication = settingsRowRipple,
                    enabled = onCheckedChange != null,
                    role = Role.Switch,
                    onValueChange = { onCheckedChange?.invoke(it) },
                )
        }
    Row(
        modifier
            .fillMaxWidth()
            .then(action)
            .heightIn(min = if (supportingText == null) 56.dp else 72.dp)
            .padding(ListItemDefaults.ContentPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        leading()
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (supportingText != null) {
                Text(
                    supportingText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Box(Modifier.width(52.dp)) {
            if (checked != null) {
                OkouSwitch(
                    checked,
                    enabled = onCheckedChange != null,
                    interactionSource = interactions,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OkouSwitch(
    checked: Boolean,
    enabled: Boolean,
    interactionSource: MutableInteractionSource,
) {
    // The owning row supplies the single press/hover ripple while Switch keeps thumb press motion.
    CompositionLocalProvider(LocalRippleConfiguration provides null) {
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = null,
            interactionSource = interactionSource,
        )
    }
}

@Composable
internal fun SettingsPickerRow(
    title: String,
    value: String?,
    leading: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    visible: Boolean = true,
    fallbackFocus: FocusRequester? = null,
    awaitFallbackFocus: Boolean = false,
    sheet: @Composable (dismiss: () -> Unit) -> Unit,
) {
    SettingsTrigger(
        enabled = enabled,
        visible = visible,
        fallbackFocus = fallbackFocus,
        awaitFallbackFocus = awaitFallbackFocus,
        content = sheet,
    ) { triggerModifier, open ->
        SettingsRow(
            title,
            leading,
            modifier.then(triggerModifier),
            value,
            onClick = open,
            enabled = enabled,
        )
    }
}

private class PendingFallbackFocus(var inputMode: InputMode? = null)

@Composable
internal fun SettingsTrigger(
    enabled: Boolean = true,
    visible: Boolean = true,
    fallbackFocus: FocusRequester? = null,
    awaitFallbackFocus: Boolean = false,
    keepOpenWhenHidden: Boolean = false,
    dismissToken: Int = 0,
    content: @Composable (dismiss: () -> Unit) -> Unit,
    trigger: @Composable (Modifier, open: () -> Unit) -> Unit,
) {
    var open by rememberSettingsFlag()
    var focused by remember { mutableStateOf(false) }
    var restoreFocus by rememberSettingsFlag()
    val pendingFallback = remember { PendingFallbackFocus() }
    val focus = remember { FocusRequester() }
    val inputMode = LocalInputModeManager.current.inputMode
    LaunchedEffect(dismissToken) {
        if (dismissToken > 0) {
            open = false
            restoreFocus = false
            pendingFallback.inputMode = null
        }
    }
    val interactive = LocalWorkspacePaneInteractive.current
    val showContent = interactive && open && enabled && (visible || keepOpenWhenHidden)
    // Latch return focus before Compose detaches the hidden trigger.
    val triggerHadFocus = !visible && (focused || restoreFocus)
    SideEffect {
        if (
            (pendingFallback.inputMode != null && pendingFallback.inputMode != inputMode) ||
                (!visible && !showContent && fallbackFocus == null && !awaitFallbackFocus)
        ) {
            pendingFallback.inputMode = null
        } else if (
            !visible && !showContent && triggerHadFocus && pendingFallback.inputMode == null
        ) {
            pendingFallback.inputMode = inputMode
        }
    }
    if (visible) {
        trigger(Modifier.focusRequester(focus).onFocusChanged { focused = it.isFocused }) {
            if (enabled) {
                restoreFocus = focused
                open = true
            }
        }
    }
    if (showContent) content { open = false }
    LaunchedEffect(
        open,
        interactive,
        enabled,
        visible,
        showContent,
        fallbackFocus,
        awaitFallbackFocus,
        inputMode,
    ) {
        if (!interactive) {
            open = false
            restoreFocus = false
            pendingFallback.inputMode = null
        } else if (!visible && !showContent) {
            open = false
            restoreFocus = false
            val waitingMode = pendingFallback.inputMode ?: inputMode.takeIf { triggerHadFocus }
            if (waitingMode == null) return@LaunchedEffect
            if (waitingMode != inputMode) {
                pendingFallback.inputMode = null
            } else if (fallbackFocus != null) {
                pendingFallback.inputMode = null
                fallbackFocus.requestFocus()
            } else {
                pendingFallback.inputMode = if (awaitFallbackFocus) waitingMode else null
            }
        } else if (visible) {
            if (open && !enabled) {
                open = false
            }
            val resumeOrigin = pendingFallback.inputMode == inputMode
            pendingFallback.inputMode = null
            val shouldRestore = restoreFocus || resumeOrigin
            if (!open && enabled && shouldRestore) {
                restoreFocus = false
                focus.requestFocus()
            } else if (resumeOrigin) {
                restoreFocus = true
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsModal(
    onDismiss: () -> Unit,
    dismissible: Boolean = true,
    fullScreen: Boolean = false,
    showDragHandle: Boolean = true,
    confirmDismiss: (() -> Boolean)? = null,
    snackbar: (@Composable (width: Dp, above: Boolean) -> Unit)? = null,
    onBack: (() -> Unit)? = null,
    content: @Composable (centered: Boolean) -> Unit,
) {
    val window = currentWindowSizeDp()
    if (fullScreen || isWidePanelWindow(window.width)) {
        Dialog(
            onDismissRequest = { if (confirmDismiss?.invoke() != false) onDismiss() },
            properties =
                DialogProperties(
                    dismissOnBackPress = dismissible,
                    dismissOnClickOutside = dismissible && !fullScreen,
                    usePlatformDefaultWidth = false,
                    decorFitsSystemWindows = !fullScreen,
                ),
        ) {
            if (onBack != null) {
                val imeVisible = WindowInsets.isImeVisible
                val keyboard = LocalSoftwareKeyboardController.current
                SettingsDialogBackHandler {
                    if (imeVisible) keyboard?.hide()
                    else if (dismissible && confirmDismiss?.invoke() != false) onBack()
                }
            }
            if (!fullScreen) {
                val window = (LocalView.current.parent as DialogWindowProvider).window
                SideEffect {
                    // Keep window measurement independent of panel height and its animations.
                    // Dialog still centers the measured panel and handles presses outside it.
                    if (window.attributes.height != MATCH_PARENT) {
                        window.setLayout(MATCH_PARENT, MATCH_PARENT)
                    }
                }
            }
            Surface(
                if (fullScreen) Modifier.fillMaxSize()
                else Modifier.padding(horizontal = 24.dp).widthIn(max = 460.dp).fillMaxWidth(),
                shape = if (fullScreen) RectangleShape else MaterialTheme.shapes.extraLarge,
                color =
                    if (fullScreen) MaterialTheme.colorScheme.surface
                    else MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                val body: @Composable () -> Unit = {
                    if (fullScreen) {
                        Box(Modifier.windowInsetsPadding(WindowInsets.safeDrawing)) {
                            content(true)
                        }
                    } else content(true)
                }
                if (snackbar == null) body()
                else
                    BoxWithConstraints(propagateMinConstraints = true) {
                        body()
                        snackbar(maxWidth, false)
                    }
            }
        }
    } else {
        val allowDismiss by rememberUpdatedState(dismissible)
        val confirm by rememberUpdatedState(confirmDismiss)
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            // Keep the content viewport stable as the sheet moves below the status bar.
            modifier =
                Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)),
            sheetState =
                rememberBottomSheetState(
                    initialValue = SheetValue.Hidden,
                    enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
                    confirmValueChange = {
                        it != SheetValue.Hidden || allowDismiss && confirm?.invoke() != false
                    },
                ),
            sheetGesturesEnabled = dismissible,
            dragHandle =
                if (showDragHandle) {
                    {
                        if (snackbar == null) BottomSheetDefaults.DragHandle()
                        else
                            BoxWithConstraints {
                                BottomSheetDefaults.DragHandle()
                                snackbar(maxWidth, true)
                            }
                    }
                } else null,
            properties =
                ModalBottomSheetProperties(
                    shouldDismissOnBackPress =
                        dismissible && confirmDismiss == null && onBack == null,
                    shouldDismissOnClickOutside = dismissible,
                ),
        ) {
            val imeVisible = WindowInsets.isImeVisible
            val keyboard = LocalSoftwareKeyboardController.current
            val handleBack: () -> Unit = {
                if (imeVisible) keyboard?.hide()
                else if (dismissible && confirmDismiss?.invoke() != false) (onBack ?: onDismiss)()
            }
            if (onBack == null) BackHandler(enabled = confirmDismiss != null, onBack = handleBack)
            else SettingsSheetBackHandler(handleBack)
            content(false)
        }
    }
}

@Composable
private fun SettingsSheetBackHandler(onBack: () -> Unit) {
    val view = LocalView.current
    val window = (view.parent as? DialogWindowProvider)?.window
    if (Build.VERSION.SDK_INT >= 33 && window != null) {
        val handleBack by rememberUpdatedState(onBack)
        // A nested page changes within this dialog and leaves the sheet in its expanded state.
        DisposableEffect(window) {
            val dispatcher = window.onBackInvokedDispatcher
            val callback = OnBackInvokedCallback { handleBack() }
            dispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_OVERLAY,
                callback,
            )
            onDispose { dispatcher.unregisterOnBackInvokedCallback(callback) }
        }
    } else {
        SettingsDialogBackHandler(onBack)
    }
}

@Composable
private fun SettingsDialogBackHandler(onBack: () -> Unit) {
    val owner = LocalView.current.findViewTreeOnBackPressedDispatcherOwner()
    if (owner == null) BackHandler(onBack = onBack)
    else
        CompositionLocalProvider(LocalOnBackPressedDispatcherOwner provides owner) {
            BackHandler(onBack = onBack)
        }
}

@Composable
private fun SettingsModalSnackbar(
    feedback: SettingsSheetFeedback,
    width: Dp,
    above: Boolean,
    bodyBottom: Int? = null,
) {
    val state = feedback.state
    var hasContent by remember(state) { mutableStateOf(false) }
    if (state.currentSnackbarData == null && !hasContent) return

    // The host can finish its exit animation while the popup remains measured.
    Popup(
        popupPositionProvider =
            remember(above, bodyBottom) { SettingsModalSnackbarPosition(above, bodyBottom) },
    ) {
        Box(Modifier.onSizeChanged { hasContent = it.height > 0 }) {
            WorkspaceFeedbackHost(
                state,
                feedback.modifier.widthIn(max = width).padding(vertical = 8.dp),
                manageTimeout = feedback.manageTimeout,
            )
        }
    }
}

private class SettingsModalSnackbarPosition(
    private val above: Boolean,
    private val bodyBottom: Int?,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val maxX = (windowSize.width - popupContentSize.width).coerceAtLeast(0)
        val maxY = (windowSize.height - popupContentSize.height).coerceAtLeast(0)
        val x = (anchorBounds.left + anchorBounds.right - popupContentSize.width) / 2
        val y =
            when {
                !above && anchorBounds.bottom <= maxY -> anchorBounds.bottom
                anchorBounds.top >= popupContentSize.height || bodyBottom == null ->
                    anchorBounds.top - popupContentSize.height
                // An expanded sheet or tall dialog can leave no space outside the panel.
                else -> bodyBottom - popupContentSize.height
            }
        return IntOffset(x.coerceIn(0, maxX), y.coerceIn(0, maxY))
    }
}

internal fun settingsPanelContentPadding(compactHeight: Boolean) =
    PaddingValues(start = 16.dp, end = 16.dp, bottom = if (compactHeight) 12.dp else 22.dp)

private val CompactPanelDividerThickness = 1.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CompactPanelTopAppBar(
    title: String,
    back: () -> Unit,
    backEnabled: Boolean = true,
    backFocus: FocusRequester? = null,
    titleFocus: FocusRequester? = null,
) {
    Column(Modifier.fillMaxWidth()) {
        TopAppBar(
            modifier = Modifier.testTag("compact-panel-top-app-bar"),
            title = {
                Text(
                    title,
                    Modifier.then(
                            if (titleFocus != null) Modifier.focusRequester(titleFocus).focusable()
                            else Modifier,
                        )
                        .semantics { heading() },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            navigationIcon = {
                val focus = if (backFocus == null) Modifier else Modifier.focusRequester(backFocus)
                IconButton(back, focus.size(48.dp), enabled = backEnabled) {
                    Icon(
                        painterResource(R.drawable.ic_arrow_back),
                        stringResource(R.string.back),
                    )
                }
            },
            // The modal already applies the window insets to the panel.
            windowInsets = WindowInsets(0),
        )
        HorizontalDivider(
            Modifier.testTag("compact-panel-divider"),
            thickness = CompactPanelDividerThickness,
            color = MaterialTheme.colorScheme.outlineVariant,
        )
    }
}

internal enum class SettingsSheetScroll {
    Panel,
    Body,
    None,
}

internal enum class SettingsSheetFeedbackPlacement {
    Body,
    BodyOverlay,
    OutsidePanel,
}

internal data class SettingsSheetFeedback(
    val state: SnackbarHostState,
    val placement: SettingsSheetFeedbackPlacement = SettingsSheetFeedbackPlacement.Body,
    val modifier: Modifier = Modifier,
    val manageTimeout: Boolean = true,
)

private val LocalSettingsSheetBodyHeight = compositionLocalOf { 0.dp }
private val LocalSettingsSheetSnackbarClearance = compositionLocalOf { 0.dp }

@Composable internal fun currentSettingsSheetBodyHeight(): Dp = LocalSettingsSheetBodyHeight.current

@Composable
internal fun currentSettingsSheetSnackbarClearance(): Dp =
    LocalSettingsSheetSnackbarClearance.current

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsSheet(
    title: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    actions: (@Composable () -> Unit)? = null,
    pinActions: Boolean = false,
    titleMaxLines: Int = Int.MAX_VALUE,
    progress: (@Composable () -> Unit)? = null,
    actionSpacing: Dp = 8.dp,
    scroll: SettingsSheetScroll = SettingsSheetScroll.Body,
    retainedScroll: ScrollState? = null,
    contentKey: Any = title,
    animateSize: Boolean = false,
    centerCompactContent: Boolean = false,
    dismissible: Boolean = true,
    fullScreenInShortWindow: Boolean = false,
    showDragHandle: Boolean = true,
    keyboardReadingBody: Boolean = false,
    showBack: Boolean = false,
    onBack: (() -> Unit)? = null,
    backFocus: FocusRequester? = null,
    titleFocus: FocusRequester? = null,
    confirmDismiss: (() -> Boolean)? = null,
    feedback: SettingsSheetFeedback? = null,
    alwaysFullScreen: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val window = currentWindowSizeDp()
    val compactHeight = isShortWindowHeight(window.height)
    val fullScreen = alwaysFullScreen || compactHeight && fullScreenInShortWindow
    val hasHeaderBack = showBack || onBack != null
    val headerBackAction = onBack ?: onDismiss
    val useFeedbackBody = pinActions || (actions == null && scroll == SettingsSheetScroll.Body)
    val scrollWholePanel = scroll == SettingsSheetScroll.Panel && !fullScreen && !useFeedbackBody
    val sheetScroll =
        if (scroll == SettingsSheetScroll.None) null
        else retainedScroll ?: key(contentKey) { rememberScrollState() }
    val scrollModifier = sheetScroll?.let { Modifier.verticalScroll(it) } ?: Modifier
    val modalFeedback = feedback?.takeIf {
        !fullScreen && it.placement == SettingsSheetFeedbackPlacement.OutsidePanel
    }
    val snackbarBodyBottom =
        if (modalFeedback != null) remember { mutableStateOf<Int?>(null) } else null
    val panelFeedback = feedback.takeIf { modalFeedback == null }
    val bodyOverlay = panelFeedback?.takeIf {
        it.placement == SettingsSheetFeedbackPlacement.BodyOverlay
    }
    val bodyFeedback = panelFeedback.takeIf { bodyOverlay == null }
    val panelPadding =
        if (fullScreen) PaddingValues(bottom = 12.dp)
        else settingsPanelContentPadding(compactHeight)
    val bodySidePadding = if (fullScreen) Modifier.padding(horizontal = 16.dp) else Modifier
    val titleStyle = MaterialTheme.typography.titleLarge
    SettingsModal(
        onDismiss,
        dismissible = dismissible,
        fullScreen = fullScreen,
        showDragHandle = showDragHandle,
        confirmDismiss = confirmDismiss,
        snackbar =
            modalFeedback?.let {
                { width, above ->
                    SettingsModalSnackbar(it, width, above, snackbarBodyBottom?.value)
                }
            },
        onBack = onBack,
    ) { centered ->
        val header: @Composable () -> Unit = {
            Box(Modifier.fillMaxWidth()) {
                val titleFocusModifier =
                    if (titleFocus != null) Modifier.focusRequester(titleFocus).focusable()
                    else Modifier
                val backFocusModifier =
                    if (backFocus != null) Modifier.focusRequester(backFocus) else Modifier
                if (fullScreen) {
                    Box(Modifier.padding(bottom = if (useFeedbackBody) 8.dp else 0.dp)) {
                        CompactPanelTopAppBar(
                            title,
                            back = headerBackAction,
                            backEnabled = dismissible,
                            backFocus = backFocus,
                            titleFocus = titleFocus,
                        )
                    }
                } else if (hasHeaderBack) {
                    Row(
                        Modifier.fillMaxWidth()
                            .padding(bottom = if (useFeedbackBody) 8.dp else 0.dp)
                            .heightIn(min = if (useFeedbackBody) 48.dp else 64.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(
                            headerBackAction,
                            backFocusModifier.size(48.dp),
                            enabled = dismissible,
                        ) {
                            Icon(
                                painterResource(R.drawable.ic_arrow_back),
                                stringResource(R.string.back),
                            )
                        }
                        Text(
                            title,
                            Modifier.weight(1f).then(titleFocusModifier).semantics { heading() },
                            style = titleStyle,
                            maxLines = titleMaxLines,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    Text(
                        title,
                        Modifier.padding(bottom = 8.dp).then(titleFocusModifier).semantics {
                            heading()
                        },
                        style = titleStyle,
                        maxLines = titleMaxLines,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (progress != null) Box(Modifier.align(Alignment.BottomCenter)) { progress() }
            }
        }
        val sizeAnimation =
            if (animateSize && !fullScreen) {
                Modifier.animateContentSize(
                    alignment = if (centered) Alignment.Center else Alignment.BottomCenter,
                )
            } else Modifier
        val topPadding =
            when {
                fullScreen -> 0.dp
                centered -> 16.dp
                !showDragHandle -> 12.dp
                else -> 0.dp
            }
        val frame = if (fullScreen) Modifier.fillMaxSize() else Modifier.fillMaxWidth()
        if (
            keyboardReadingBody &&
                pinActions &&
                actions != null &&
                sheetScroll != null &&
                panelFeedback == null &&
                snackbarBodyBottom == null
        ) {
            val measurer = rememberTextMeasurer(cacheSize = 1)
            val bodyStyle = MaterialTheme.typography.bodyMedium
            val bodyLineHeight = bodyStyle.lineHeight
            val pageKeys = if (centered) Modifier else Modifier.settingsSheetPageKeys(sheetScroll)
            SubcomposeLayout(
                modifier
                    .then(frame)
                    .then(sizeAnimation)
                    .padding(panelPadding)
                    .padding(top = topPadding),
            ) { constraints ->
                val loose = constraints.copy(minHeight = 0)
                val actionsPlaceables =
                    subcompose("actions") { Box(bodySidePadding) { actions() } }
                        .map { it.measure(loose) }
                val actionsHeight = actionsPlaceables.maxOfOrNull { it.height } ?: 0
                val actionGapPx = actionSpacing.roundToPx()
                val titleHeightPx =
                    measurer
                        .measure(
                            title,
                            titleStyle,
                            maxLines = titleMaxLines,
                            constraints = Constraints(maxWidth = constraints.maxWidth),
                        )
                        .size
                        .height + 8.dp.roundToPx()
                val bodyLineHeightPx =
                    if (bodyLineHeight.isSp) bodyLineHeight.roundToPx()
                    else measurer.measure("Ag", bodyStyle).size.height
                val scrollHeading =
                    constraints.hasBoundedHeight &&
                        constraints.maxHeight <
                            actionsHeight + actionGapPx + titleHeightPx + bodyLineHeightPx
                val headerPlaceables =
                    if (scrollHeading) emptyList()
                    else subcompose("header") { header() }.map { it.measure(loose) }
                val headerHeight = headerPlaceables.maxOfOrNull { it.height } ?: 0
                val maxBodyHeight =
                    if (constraints.hasBoundedHeight) {
                        (constraints.maxHeight - headerHeight - actionsHeight - actionGapPx)
                            .coerceAtLeast(0)
                    } else {
                        Constraints.Infinity
                    }
                val bodyPlaceables =
                    subcompose("body") {
                            Column(
                                Modifier.fillMaxWidth()
                                    .then(bodySidePadding)
                                    .then(pageKeys)
                                    .keyboardReadingScroll(sheetScroll),
                            ) {
                                if (scrollHeading) header()
                                Column(
                                    Modifier.fillMaxWidth(),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                    content = content,
                                )
                            }
                        }
                        .map {
                            it.measure(constraints.copy(minHeight = 0, maxHeight = maxBodyHeight))
                        }
                val bodyHeight = bodyPlaceables.maxOfOrNull { it.height } ?: 0
                val totalHeight =
                    (headerHeight + bodyHeight + actionGapPx + actionsHeight).coerceIn(
                        constraints.minHeight,
                        constraints.maxHeight,
                    )
                val actionsY = (totalHeight - actionsHeight).coerceAtLeast(0)
                layout(constraints.maxWidth, totalHeight) {
                    headerPlaceables.forEach { it.placeRelative(0, 0) }
                    bodyPlaceables.forEach { it.placeRelative(0, headerHeight) }
                    actionsPlaceables.forEach { it.placeRelative(0, actionsY) }
                }
            }
        } else if (useFeedbackBody) {
            BoxWithConstraints(
                modifier
                    .then(frame)
                    .then(sizeAnimation)
                    .padding(panelPadding)
                    .padding(top = topPadding),
            ) {
                val actionLineHeight = MaterialTheme.typography.labelLarge.lineHeight
                val minimumControlsHeight =
                    with(LocalDensity.current) {
                        titleStyle.lineHeight.toDp() * 2 +
                            maxOf(48.dp, actionLineHeight.toDp() + 16.dp) * 2 +
                            16.dp
                    }
                val scrollActions =
                    actions != null &&
                        scroll != SettingsSheetScroll.None &&
                        maxHeight < minimumControlsHeight
                // Keep compact Back fixed while there is room for a touch target below the bar.
                val scrollHeader =
                    scrollActions &&
                        (!fullScreen ||
                            maxHeight <
                                TopAppBarDefaults.TopAppBarExpandedHeight +
                                    CompactPanelDividerThickness +
                                    8.dp +
                                    48.dp)
                Column(
                    when {
                        scrollHeader -> Modifier.fillMaxWidth().then(scrollModifier)
                        fullScreen -> Modifier.fillMaxSize()
                        else -> Modifier.fillMaxWidth()
                    },
                ) {
                    header()
                    val controls =
                        if (scrollHeader) Modifier.fillMaxWidth()
                        else Modifier.weight(1f, fill = fullScreen).fillMaxWidth()
                    Column(
                        controls
                            .then(bodySidePadding)
                            .then(if (scrollActions && !scrollHeader) scrollModifier else Modifier),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val body =
                            if (scrollActions) Modifier.fillMaxWidth()
                            else Modifier.weight(1f, fill = fullScreen).fillMaxWidth()
                        BoxWithConstraints(
                            if (snackbarBodyBottom != null)
                                body.onGloballyPositioned {
                                    snackbarBodyBottom.value = it.boundsInWindow().bottom.toInt()
                                }
                            else body,
                            propagateMinConstraints = true,
                        ) {
                            val bodyHeight = if (scrollActions) 0.dp else maxHeight
                            val bodyScroll = if (scrollActions) Modifier else scrollModifier
                            SettingsSheetFeedbackBody(
                                contentKey = contentKey,
                                feedback = panelFeedback,
                                modifier = bodyScroll,
                                availableWidth = maxWidth,
                                availableHeight = maxHeight,
                                exposedBodyHeight = bodyHeight,
                                fullScreen = fullScreen,
                                centerCompactContent = centerCompactContent,
                                scrollTogether = scrollActions,
                                content = content,
                            )
                        }
                        if (actions != null) {
                            val extraSpacing = (actionSpacing - 8.dp).coerceAtLeast(0.dp)
                            if (extraSpacing > 0.dp)
                                Box(Modifier.padding(top = extraSpacing)) { actions() }
                            else actions()
                        }
                    }
                }
            }
        } else {
            val panelSnackbar = bodyFeedback?.state
            val density = LocalDensity.current
            var panelBottom by remember { mutableFloatStateOf(0f) }
            var actionTop by remember { mutableStateOf<Float?>(null) }
            var headerHeight by remember { mutableIntStateOf(0) }
            val latestBodyHeight = remember { IntArray(1) }
            var restingBodyHeight by remember { mutableIntStateOf(0) }
            var feedbackHeight by remember { mutableIntStateOf(0) }
            if (panelSnackbar == null && feedbackHeight != 0) {
                SideEffect { feedbackHeight = 0 }
            }
            val effectiveFeedbackHeight = if (panelSnackbar == null) 0 else feedbackHeight
            val hasActivePanelFeedback =
                panelSnackbar != null &&
                    (panelSnackbar.currentSnackbarData != null || effectiveFeedbackHeight > 0)
            if (!hasActivePanelFeedback) {
                SideEffect {
                    if (restingBodyHeight != latestBodyHeight[0]) {
                        restingBodyHeight = latestBodyHeight[0]
                    }
                }
            }
            val currentHasActivePanelFeedback = rememberUpdatedState(hasActivePanelFeedback)
            val bottomPadding = if (compactHeight) 12.dp else 22.dp
            val snackbarClearance =
                if (effectiveFeedbackHeight == 0 || actions != null) 0.dp
                else
                    (with(density) { effectiveFeedbackHeight.toDp() } + 16.dp - bottomPadding)
                        .coerceAtLeast(0.dp)
            val trackActions = panelSnackbar != null && actions != null
            // Keep the content and its focus targets mounted when feedback enters or leaves.
            Box(
                modifier.then(
                    if (trackActions)
                        Modifier.onGloballyPositioned {
                            panelBottom = it.positionInRoot().y + it.size.height
                        }
                    else Modifier,
                ),
                propagateMinConstraints = true,
            ) {
                Column(
                    frame
                        .then(sizeAnimation)
                        .padding(panelPadding)
                        .padding(top = topPadding)
                        .then(if (scrollWholePanel) scrollModifier else Modifier),
                ) {
                    Box(Modifier.onSizeChanged { headerHeight = it.height }) { header() }
                    val lockedBodyHeight =
                        if (
                            !fullScreen &&
                                !trackActions &&
                                effectiveFeedbackHeight > 0 &&
                                restingBodyHeight > 0
                        ) {
                            Modifier.heightIn(
                                max =
                                    with(density) {
                                        maxOf(
                                                restingBodyHeight,
                                                effectiveFeedbackHeight + 8.dp.roundToPx(),
                                            )
                                            .toDp()
                                    },
                            )
                        } else Modifier
                    val body =
                        Modifier.fillMaxWidth().then(lockedBodyHeight).onSizeChanged {
                            latestBodyHeight[0] = it.height
                            if (!currentHasActivePanelFeedback.value) {
                                restingBodyHeight = it.height
                            }
                        }
                    val bodyModifier =
                        if (scrollWholePanel) body
                        else body.weight(1f, fill = false).then(scrollModifier)
                    CompositionLocalProvider(
                        LocalSettingsSheetSnackbarClearance provides snackbarClearance,
                    ) {
                        Column(bodyModifier.then(bodySidePadding)) {
                            Column(
                                if (snackbarBodyBottom != null)
                                    Modifier.fillMaxWidth().onGloballyPositioned {
                                        snackbarBodyBottom.value =
                                            it.boundsInWindow().bottom.toInt()
                                    }
                                else Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                content = content,
                            )
                            if (actions != null) {
                                val anchor =
                                    if (panelSnackbar == null) Modifier
                                    else
                                        Modifier.onGloballyPositioned {
                                            actionTop = it.positionInRoot().y
                                        }
                                Box(Modifier.padding(top = actionSpacing).then(anchor)) {
                                    actions()
                                }
                            }
                        }
                    }
                }
                if (bodyOverlay != null) {
                    Box(
                        Modifier.align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .padding(panelPadding)
                            .then(bodySidePadding),
                    ) {
                        BoxWithConstraints {
                            SettingsModalSnackbar(bodyOverlay, maxWidth, above = true)
                        }
                    }
                } else if (bodyFeedback != null) {
                    val headerClearance =
                        with(density) { headerHeight.toDp() } +
                            if (centered && !fullScreen) 16.dp else 0.dp
                    val actionInset =
                        if (trackActions)
                            with(density) {
                                (panelBottom - (actionTop ?: panelBottom)).coerceAtLeast(0f).toDp()
                            }
                        else 0.dp
                    Box(
                        Modifier.matchParentSize()
                            .padding(top = headerClearance, bottom = actionInset + 8.dp),
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        Box(Modifier.onSizeChanged { feedbackHeight = it.height }) {
                            WorkspaceFeedbackHost(
                                bodyFeedback.state,
                                bodyFeedback.modifier,
                                manageTimeout = bodyFeedback.manageTimeout,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsSheetFeedbackBody(
    contentKey: Any,
    feedback: SettingsSheetFeedback?,
    modifier: Modifier,
    availableWidth: Dp,
    availableHeight: Dp,
    exposedBodyHeight: Dp,
    fullScreen: Boolean,
    centerCompactContent: Boolean,
    scrollTogether: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    val snackbar = feedback?.state
    val popupSnackbar = feedback?.placement == SettingsSheetFeedbackPlacement.BodyOverlay
    val density = LocalDensity.current
    val latestContentHeight = remember(contentKey) { IntArray(1) }
    var restingContentHeight by remember(contentKey) { mutableIntStateOf(0) }
    var feedbackHeight by remember { mutableIntStateOf(0) }
    val showInlineFeedback = snackbar != null && !popupSnackbar
    if (!showInlineFeedback && feedbackHeight != 0) {
        SideEffect { feedbackHeight = 0 }
    }
    val hasActiveInlineFeedback =
        showInlineFeedback && (snackbar.currentSnackbarData != null || feedbackHeight > 0)
    if (!hasActiveInlineFeedback) {
        SideEffect {
            if (restingContentHeight != latestContentHeight[0]) {
                restingContentHeight = latestContentHeight[0]
            }
        }
    }
    val currentHasActiveInlineFeedback = rememberUpdatedState(hasActiveInlineFeedback)
    val clearance = if (!showInlineFeedback) 0.dp else with(density) { feedbackHeight.toDp() }
    val scrollNotice: Boolean
    val viewport: Modifier
    if (clearance > 0.dp) {
        val restingDp = with(density) { restingContentHeight.toDp() }.coerceAtMost(availableHeight)
        val viewportCap =
            if (!scrollTogether && !fullScreen && restingDp > 0.dp) restingDp else availableHeight
        // If the overlay would leave less than one touch target, put it in the scroll content.
        scrollNotice = scrollTogether || viewportCap - clearance < 48.dp
        // Keep an already-open panel and its footer in place while the visible scroll viewport
        // shrinks.
        viewport =
            if (!scrollTogether && !fullScreen && restingDp > 0.dp)
                Modifier.heightIn(max = maxOf(restingDp, clearance.coerceAtMost(availableHeight)))
            else Modifier
    } else {
        scrollNotice = showInlineFeedback && scrollTogether
        viewport = Modifier
    }
    val centerCompact = fullScreen && centerCompactContent && !scrollTogether
    val appliedClearance = if (scrollNotice) 0.dp else clearance
    val currentAppliedClearancePx =
        rememberUpdatedState(with(density) { appliedClearance.roundToPx() })
    val settledClearancePx = remember(contentKey) { IntArray(1) }
    val defaultBringIntoViewSpec = LocalBringIntoViewSpec.current
    val feedbackBringIntoViewSpec =
        remember(defaultBringIntoViewSpec) {
            object : BringIntoViewSpec by defaultBringIntoViewSpec {
                override fun calculateScrollDistance(
                    offset: Float,
                    size: Float,
                    containerSize: Float,
                ): Float {
                    // Overlay feedback shrinks the scroll viewport without moving focused content.
                    val pendingShrink =
                        (currentAppliedClearancePx.value - settledClearancePx[0]).coerceAtLeast(0)
                    return defaultBringIntoViewSpec.calculateScrollDistance(
                        offset,
                        size,
                        containerSize + pendingShrink,
                    )
                }
            }
        }
    val notice: @Composable (SnackbarHostState) -> Unit = { host ->
        val hostFeedback = checkNotNull(feedback)
        Box(Modifier.onSizeChanged { feedbackHeight = it.height }) {
            WorkspaceFeedbackHost(
                host,
                hostFeedback.modifier.padding(
                    top = if (scrollNotice) 8.dp else 0.dp,
                    bottom = if (scrollNotice) 0.dp else 8.dp,
                ),
                hostFeedback.manageTimeout,
            )
        }
    }
    Box(Modifier.fillMaxWidth().then(viewport)) {
        CompositionLocalProvider(LocalBringIntoViewSpec provides feedbackBringIntoViewSpec) {
            Column(
                (if (fullScreen && !scrollTogether) Modifier.fillMaxSize()
                    else Modifier.fillMaxWidth())
                    .padding(bottom = appliedClearance)
                    .then(modifier)
                    .onPlaced { settledClearancePx[0] = currentAppliedClearancePx.value },
            ) {
                CompositionLocalProvider(
                    LocalBringIntoViewSpec provides defaultBringIntoViewSpec,
                    LocalSettingsSheetBodyHeight provides exposedBodyHeight,
                ) {
                    Column(
                        Modifier.fillMaxWidth()
                            .then(
                                if (centerCompact) Modifier.heightIn(min = availableHeight)
                                else Modifier,
                            )
                            .onSizeChanged {
                                latestContentHeight[0] = it.height
                                if (!currentHasActiveInlineFeedback.value) {
                                    restingContentHeight = it.height
                                }
                            },
                        verticalArrangement =
                            if (centerCompact)
                                Arrangement.spacedBy(8.dp, BiasAlignment.Vertical(-0.2f))
                            else Arrangement.spacedBy(8.dp),
                        content = content,
                    )
                }
                if (scrollNotice) notice(checkNotNull(snackbar))
            }
        }
        if (snackbar != null) {
            if (popupSnackbar) {
                // Anchor the popup at the bottom of the body.
                Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                    SettingsModalSnackbar(checkNotNull(feedback), availableWidth, above = true)
                }
            } else if (!scrollNotice) {
                Box(Modifier.align(Alignment.BottomCenter)) { notice(snackbar) }
            }
        }
    }
}

@Composable
internal fun SettingsSheetDescription(text: String) {
    Text(
        text,
        Modifier.padding(horizontal = 8.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
internal fun WithButtonFocusOutline(
    color: Color,
    inset: Dp = 1.dp,
    content: @Composable () -> Unit,
) {
    val theme =
        remember(inset) {
            RippleThemeConfiguration(
                focus =
                    RippleThemeConfiguration.Focus.InsetRing(
                        outerStrokeInset = inset,
                        outerStrokeWidth = 2.dp,
                        innerStrokeInset = 0.dp,
                        innerStrokeWidth = 0.dp,
                    ),
            )
        }
    CompositionLocalProvider(
        LocalRippleThemeConfiguration provides theme,
        LocalRippleConfiguration provides
            RippleConfiguration(
                focus =
                    RippleConfiguration.Focus.InsetRing(
                        outerStrokeColor = color,
                        innerStrokeColor = Color.Transparent,
                    ),
            ),
        content = content,
    )
}

@Composable
private fun Modifier.settingsSheetPageKeys(scroll: ScrollState): Modifier {
    val scope = rememberCoroutineScope()
    return onPreviewKeyEvent { event ->
        if (event.type != KeyEventType.KeyDown || event.isCtrlPressed)
            return@onPreviewKeyEvent false
        val page = scroll.viewportSize.toFloat()
        val distance =
            when (event.key) {
                Key.PageUp -> -page
                Key.PageDown -> page
                else -> return@onPreviewKeyEvent false
            }
        // The built-in Page keys send unused scroll to the draggable sheet at the content edge.
        scope.launch { scroll.scroll(MutatePriority.UserInput) { scrollBy(distance) } }
        true
    }
}

@Composable
internal fun Modifier.keyboardReadingScroll(scroll: ScrollState): Modifier =
    updateFocusOutline(
            RectangleShape,
            MaterialTheme.colorScheme.onSurface,
            includeDescendantFocus = true,
        )
        .verticalScroll(scroll)
        .focusable(scroll.canScrollForward || scroll.canScrollBackward)

@Composable
internal fun OkouConfirmationDialog(
    title: String,
    confirm: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    confirmEnabled: Boolean = true,
    dismissEnabled: Boolean = true,
    destructive: Boolean = false,
    dismissLabel: String = stringResource(R.string.settings_cancel),
    pendingConfirmLabel: String? = null,
    confirmPending: Boolean = false,
    actionStatus: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties =
            DialogProperties(
                usePlatformDefaultWidth = false,
                dismissOnBackPress = dismissEnabled,
                dismissOnClickOutside = dismissEnabled,
            ),
    ) {
        BoxWithConstraints {
            val compact = with(LocalDensity.current) { maxHeight < 16.sp.toDp() * 12 }
            val margin = if (compact) 12.dp else 24.dp
            val inset = if (compact) 16.dp else 24.dp
            val titleGap = if (compact) 8.dp else 16.dp
            val actionGap = if (compact) 12.dp else 24.dp
            val titleStyle =
                if (compact) MaterialTheme.typography.titleLarge
                else MaterialTheme.typography.headlineSmall
            val bodyStyle = MaterialTheme.typography.bodyMedium
            val colors = MaterialTheme.colorScheme
            val dialogWidth = minOf(360.dp, (maxWidth - margin * 2).coerceAtLeast(0.dp))
            val dialogHeight = (maxHeight - margin * 2).coerceAtLeast(0.dp)
            val contentHeight = (dialogHeight - inset * 2).coerceAtLeast(0.dp)
            Surface(
                Modifier.width(dialogWidth).heightIn(max = dialogHeight),
                shape = RoundedCornerShape(28.dp),
                color = colors.surfaceContainerHigh,
                contentColor = colors.onSurface,
            ) {
                Layout(
                    modifier = Modifier.verticalScroll(rememberScrollState()).padding(inset),
                    content = {
                        Text(
                            title,
                            Modifier.semantics { heading() },
                            style = titleStyle,
                        )
                        Surface(
                            Modifier.fillMaxWidth().keyboardReadingScroll(rememberScrollState()),
                            color = Color.Transparent,
                            contentColor = colors.onSurfaceVariant,
                        ) {
                            ProvideTextStyle(bodyStyle, content)
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            actionStatus?.invoke()
                            WithButtonFocusOutline(colors.onBackground) {
                                FlowRow(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement =
                                        Arrangement.spacedBy(8.dp, Alignment.End),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    val buttonPadding =
                                        if (compact)
                                            PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                                        else ButtonDefaults.TextButtonContentPadding
                                    TextButton(
                                        onClick = onDismiss,
                                        modifier = Modifier.heightIn(min = 48.dp),
                                        enabled = dismissEnabled,
                                        contentPadding = buttonPadding,
                                    ) {
                                        Text(dismissLabel)
                                    }
                                    TextButton(
                                        onClick = onConfirm,
                                        modifier =
                                            Modifier.heightIn(min = 48.dp).semantics {
                                                if (confirmPending) {
                                                    liveRegion = LiveRegionMode.Polite
                                                }
                                            },
                                        enabled = confirmEnabled && !confirmPending,
                                        contentPadding = buttonPadding,
                                        colors =
                                            if (destructive)
                                                ButtonDefaults.textButtonColors(
                                                    contentColor = colors.error,
                                                )
                                            else ButtonDefaults.textButtonColors(),
                                    ) {
                                        if (pendingConfirmLabel == null) {
                                            Text(confirm)
                                        } else {
                                            Box(contentAlignment = Alignment.Center) {
                                                val hidden =
                                                    Modifier.clearAndSetSemantics {}.alpha(0f)
                                                if (confirmPending) {
                                                    Text(confirm, hidden)
                                                    Text(pendingConfirmLabel)
                                                } else {
                                                    Text(pendingConfirmLabel, hidden)
                                                    Text(confirm)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    },
                ) { children, constraints ->
                    val loose = constraints.copy(minHeight = 0)
                    val heading = children[0].measure(loose)
                    val actions = children[2].measure(loose)
                    val titleSpace = titleGap.roundToPx()
                    val actionSpace = actionGap.roundToPx()
                    val bodySpace =
                        contentHeight.roundToPx() -
                            heading.height -
                            actions.height -
                            titleSpace -
                            actionSpace
                    // Let the whole dialog scroll if there is too little room for the body.
                    val minimumBodyHeight = bodyStyle.lineHeight.toDp().roundToPx() * 2
                    val body =
                        children[1].measure(
                            loose.copy(
                                maxHeight = maxOf(bodySpace, minimumBodyHeight),
                            ),
                        )
                    val bodyTop = heading.height + titleSpace
                    val actionsTop = bodyTop + body.height + actionSpace
                    layout(constraints.maxWidth, actionsTop + actions.height) {
                        heading.placeRelative(0, 0)
                        body.placeRelative(0, bodyTop)
                        actions.placeRelative(0, actionsTop)
                    }
                }
            }
        }
    }
}

@Composable
internal fun <T : Enum<T>> SettingsRadioSheet(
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
internal fun <T> SettingsChoiceSheet(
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
internal fun SettingsChoicePanel(
    title: String,
    dismiss: () -> Unit,
    initialKey: String?,
    isAvailable: (String) -> Boolean,
    snackbar: SnackbarHostState? = null,
    selectionPending: Boolean = false,
    fullScreenInShortWindow: Boolean = false,
    content: @Composable ((String) -> Modifier) -> Unit,
) {
    val focusedKey = rememberSettingsChoiceFocus()
    val inputMode = LocalInputModeManager.current
    SettingsSheet(
        title,
        dismiss,
        scroll = SettingsSheetScroll.None,
        fullScreenInShortWindow = fullScreenInShortWindow,
        dismissible = !selectionPending,
        feedback = snackbar?.let { SettingsSheetFeedback(it, manageTimeout = false) },
    ) {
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

@Composable
internal fun SettingsChoiceFocus(
    focusedKey: MutableState<String?>,
    initialKey: String?,
    isAvailable: (String) -> Boolean,
    inputMode: InputModeManager = LocalInputModeManager.current,
    selectionPending: Boolean = false,
    revealOnOpen: Boolean = false,
    content: @Composable ((String) -> Modifier) -> Unit,
) {
    // Keep the last option outside the modal so a replacement panel can restore it.
    val openingKey =
        remember(selectionPending) {
            if (selectionPending) null else focusedKey.value?.takeIf(isAvailable) ?: initialKey
        }
    val focus = remember(openingKey) { FocusRequester() }
    val reveal = if (revealOnOpen) remember(openingKey) { BringIntoViewRequester() } else null
    var positioned by remember(openingKey) { mutableStateOf(false) }
    var coordinates by remember(openingKey) { mutableStateOf<LayoutCoordinates?>(null) }
    LaunchedEffect(coordinates) {
        if (!positioned && coordinates?.isAttached == true) {
            positioned = true
            if (inputMode.inputMode == InputMode.Keyboard) focus.requestFocus()
            reveal?.bringIntoView()
        }
    }
    val anchor =
        Modifier.focusRequester(focus)
            .then(if (reveal == null) Modifier else Modifier.bringIntoViewRequester(reveal))
            .onGloballyPositioned {
                if (!positioned && coordinates?.isAttached != true) coordinates = it
            }
    content { key ->
        (if (key == openingKey) anchor else Modifier).onFocusChanged {
            if (it.isFocused) focusedKey.value = key
        }
    }
}

@Composable
internal fun SettingsRadioRow(
    title: String,
    selected: Boolean,
    enabled: Boolean,
    supportingText: String?,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    val radioColor = MaterialTheme.colorScheme.primary
    val disabledColor = colors.onSurface.copy(alpha = 0.38f)
    val foreground = if (selected) colors.onSecondaryContainer else colors.onSurface
    val supportingColor =
        when {
            !enabled -> foreground.copy(alpha = 0.38f)
            selected -> colors.onSecondaryContainer
            else -> colors.onSurfaceVariant
        }
    CompositionLocalProvider(LocalContentColor provides foreground) {
        Row(
            modifier
                .fillMaxWidth()
                .heightIn(min = if (supportingText == null) 56.dp else 72.dp)
                .clip(shape)
                .updateFocusOutline(shape, foreground, keyboardOnly = true)
                .then(if (selected) Modifier.background(colors.secondaryContainer) else Modifier)
                .selectable(
                    selected,
                    interactionSource = null,
                    indication = settingsRowRipple,
                    enabled = enabled,
                    role = Role.RadioButton,
                    onClick = onClick,
                )
                .padding(ListItemDefaults.ContentPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    color = if (enabled) foreground else foreground.copy(alpha = 0.38f),
                    style = MaterialTheme.typography.bodyLarge,
                )
                supportingText?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodyMedium,
                        color = supportingColor,
                    )
                }
            }
            RadioButton(
                selected,
                onClick = null,
                enabled = enabled,
                colors =
                    RadioButtonDefaults.colors(
                        selectedColor = radioColor,
                        unselectedColor = colors.onSurfaceVariant,
                        disabledSelectedColor = disabledColor,
                        disabledUnselectedColor = disabledColor,
                    ),
            )
        }
    }
}

internal val settingsRowRipple = ripple(enableFocusIndication = false)

@Composable
internal fun Modifier.settingsRowClickable(enabled: Boolean, onClick: () -> Unit): Modifier {
    val shape = RoundedCornerShape(12.dp)
    return updateFocusOutline(shape, MaterialTheme.colorScheme.onSurface, keyboardOnly = true)
        .clickable(
            interactionSource = null,
            indication = settingsRowRipple,
            enabled = enabled,
            role = Role.Button,
            onClick = onClick,
        )
}

@Composable
internal fun SettingsChoiceRow(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable (Color) -> Unit)? = null,
    selectionIndicator: (@Composable (Color) -> Unit)? = null,
    selectable: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val baseForeground = if (selected) colors.onSecondaryContainer else colors.onSurface
    val foreground = if (enabled) baseForeground else baseForeground.copy(alpha = 0.38f)
    val baseLeadingColor = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant
    val leadingColor = if (enabled) baseLeadingColor else colors.onSurface.copy(alpha = 0.38f)
    val shape = RoundedCornerShape(12.dp)
    val interaction =
        if (selectable) {
            Modifier.selectable(
                selected,
                interactionSource = null,
                indication = settingsRowRipple,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            )
        } else {
            Modifier.clickable(
                interactionSource = null,
                indication = settingsRowRipple,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
        }
    CompositionLocalProvider(LocalContentColor provides baseForeground) {
        Row(
            modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .clip(shape)
                .updateFocusOutline(shape, baseForeground, keyboardOnly = true)
                .then(if (selected) Modifier.background(colors.secondaryContainer) else Modifier)
                .then(interaction)
                .padding(ListItemDefaults.ContentPadding),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (leading != null) {
                CompositionLocalProvider(LocalContentColor provides leadingColor) {
                    leading()
                }
            }
            Text(
                label,
                Modifier.weight(1f),
                color = foreground,
                style = MaterialTheme.typography.bodyLarge,
            )
            trailing?.invoke(foreground)
            if (selectable || selectionIndicator != null) {
                Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                    if (selectionIndicator != null) selectionIndicator(baseForeground)
                    else if (selected)
                        Icon(
                            painterResource(R.drawable.ic_check),
                            contentDescription = null,
                            tint = foreground,
                        )
                }
            }
        }
    }
}
