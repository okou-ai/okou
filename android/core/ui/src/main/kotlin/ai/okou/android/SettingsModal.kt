package ai.okou.android

import ai.okou.android.designsystem.components.navigationandsearch.OkouNavigationBackButton
import ai.okou.android.designsystem.components.navigationandsearch.OkouSheetDefaults
import ai.okou.android.designsystem.components.navigationandsearch.OkouSheetDragHandle
import ai.okou.android.designsystem.components.navigationandsearch.OkouTopAppBar
import android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND
import android.view.WindowManager.LayoutParams.MATCH_PARENT
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.flow.first

// Dialogs and full-screen panels have no sheet expansion to wait for.
val LocalSettingsSheetExpanded = compositionLocalOf { true }

/** Ignore focus already behind the modal. Only a new move to the list cancels a delayed return. */
@Composable
internal fun YieldToListFocus(waiting: Boolean, onMove: () -> Unit) {
    if (!waiting) return
    val list = LocalListPaneFocus.current ?: return
    val move by rememberUpdatedState(onMove)
    LaunchedWhenInteractive(list) {
        list.gains.first()
        move()
    }
}

/** Only the control that opened a shared modal returns focus when its host is ready again. */
@Composable
fun rememberModalOpener(
    focus: FocusRequester,
    holdFocusReturn: Boolean,
    open: () -> Unit,
    enabled: Boolean = true,
): () -> Unit {
    var pending by remember(focus) { mutableStateOf(false) }
    val input = LocalInputModeManager.current
    val hostReady = pending && !holdFocusReturn
    YieldToListFocus(hostReady && !enabled) { pending = false }
    LaunchedWhenInteractive(pending, enabled = hostReady && enabled) {
        pending = false
        focus.restoreFocusIfKeyboard(input)
    }
    return {
        pending = true
        open()
    }
}

/**
 * Wait for a disabled detail action, yielding if it disappears or focus moves to either pane. Reuse
 * the observer on the toolbar and after verticalScroll. The scroll container is a focus group, so
 * its parent misses moves between controls inside it.
 */
@Composable
fun Modifier.restoreDetailFocusAfterModal(
    pending: Boolean,
    target: FocusRequester?,
    targetEnabled: Boolean,
    onConsumed: () -> Unit,
): Modifier {
    val windowFocused = pending && LocalWindowInfo.current.isWindowFocused
    val waiting = windowFocused && target != null && !targetEnabled
    YieldToListFocus(waiting, onConsumed)
    // Attaching an observer at dismissal can report existing focus as a new user move.
    val onMove by rememberUpdatedState(if (waiting) onConsumed else null)
    val observeFocus: (FocusState) -> Unit = remember {
        { focus -> if (focus.hasFocus) onMove?.invoke() }
    }
    if (pending) {
        val input = LocalInputModeManager.current
        LaunchedWhenInteractive(
            target,
            enabled = target == null || targetEnabled && windowFocused,
        ) {
            target?.restoreFocusIfKeyboard(input)
            onConsumed()
        }
    }
    return onFocusChanged(observeFocus)
}

/**
 * A sheet, or a centred dialog in a wide window: Material's `ModalBottomSheet` (drag, scrim, Back
 * and predictive Back) with Okou's sheet chrome ([OkouSheetDragHandle], the theme's 28 dp corners
 * and the grouped background). A [fullScreen] modal insets its content on that ground;
 * [pageOwnsGround] leaves both to the content, for a page that paints its own ([pageGround]).
 * [forceDark] draws the whole modal in the dark Okou theme, as iOS forces the remote session viewer
 * dark.
 */
@Composable
fun SettingsModal(
    onDismiss: () -> Unit,
    dismissible: Boolean = true,
    fullScreen: Boolean = false,
    confirmDismiss: (() -> Boolean)? = null,
    snackbar: (@Composable (width: Dp, above: Boolean) -> Unit)? = null,
    onBack: (() -> Unit)? = null,
    secure: Boolean = false,
    forceDark: Boolean = false,
    pageOwnsGround: Boolean = false,
    containerColor: Color = OkouSheetDefaults.containerColor,
    content: @Composable (centered: Boolean) -> Unit,
) {
    if (!LocalDestinationInteractive.current || !rememberDestinationActivated()) return
    val modal: @Composable () -> Unit = {
        SettingsModalPresentation(
            onDismiss,
            dismissible,
            fullScreen,
            confirmDismiss,
            snackbar,
            onBack,
            secure,
            pageOwnsGround,
            containerColor,
            content,
        )
    }
    if (forceDark) OkouTheme(dark = true, content = modal) else modal()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsModalPresentation(
    onDismiss: () -> Unit,
    dismissible: Boolean,
    fullScreen: Boolean,
    confirmDismiss: (() -> Boolean)?,
    snackbar: (@Composable (width: Dp, above: Boolean) -> Unit)?,
    onBack: (() -> Unit)?,
    secure: Boolean,
    pageOwnsGround: Boolean,
    containerColor: Color,
    content: @Composable (centered: Boolean) -> Unit,
) {
    val resumed = rememberDestinationResumed()
    val dark = LocalOkouDarkMode.current
    val window = currentWindowSizeDp()
    val securePolicy = if (secure) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit
    if (fullScreen || isWidePanelWindow(window.width)) {
        Dialog(
            onDismissRequest = { if (confirmDismiss?.invoke() != false) onDismiss() },
            properties =
                DialogProperties(
                    dismissOnBackPress = dismissible && resumed,
                    dismissOnClickOutside = dismissible && !fullScreen,
                    usePlatformDefaultWidth = false,
                    decorFitsSystemWindows = !fullScreen,
                    securePolicy = securePolicy,
                ),
        ) {
            SettingsModalBackHandler(onBack, dismissible, confirmDismiss)
            val window = (LocalView.current.parent as DialogWindowProvider).window
            SideEffect {
                // Match ModalBottomSheet by clearing platform dialog window animations, avoiding
                // Android 15's transition-sync animation leash race during display recreation.
                if (window.attributes.windowAnimations != 0) {
                    window.setWindowAnimations(0)
                }
                if (fullScreen) {
                    if (window.attributes.flags and FLAG_DIM_BEHIND != 0) {
                        window.clearFlags(FLAG_DIM_BEHIND)
                    }
                } else {
                    if (window.attributes.flags and FLAG_DIM_BEHIND == 0) {
                        window.addFlags(FLAG_DIM_BEHIND)
                    }
                    if (window.attributes.height != MATCH_PARENT) {
                        // Keep window measurement independent of panel height and its animations.
                        // Dialog still centers the measured panel and handles presses outside it.
                        window.setLayout(MATCH_PARENT, MATCH_PARENT)
                    }
                }
            }
            SyncOkouDialogSystemBars(dark = dark, edgeToEdge = fullScreen)
            Surface(
                if (fullScreen) Modifier.fillMaxSize()
                else Modifier.padding(horizontal = 24.dp).widthIn(max = 460.dp).fillMaxWidth(),
                shape = if (fullScreen) RectangleShape else MaterialTheme.shapes.extraLarge,
                // A page with its own ground may move, and shows the window beneath it then.
                color = if (fullScreen && pageOwnsGround) Color.Transparent else containerColor,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ) {
                val body: @Composable () -> Unit = {
                    if (fullScreen && !pageOwnsGround) {
                        Box(Modifier.windowInsetsPadding(WindowInsets.safeDrawing)) {
                            content(true)
                        }
                    } else content(true)
                }
                // Keep the paged body mounted when a child changes its feedback placement.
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
        var escapePressed by remember { mutableStateOf(false) }
        val sheetState =
            rememberBottomSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
                confirmValueChange = {
                    it != SheetValue.Hidden || allowDismiss && confirm?.invoke() != false
                },
            )
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            // Keep the content viewport stable as the sheet moves below the status bar.
            modifier =
                Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
                    .onKeyEvent { event ->
                        if (event.key != Key.Escape) return@onKeyEvent false
                        when (event.type) {
                            KeyEventType.KeyDown -> {
                                if (!allowDismiss) return@onKeyEvent false
                                if (event.nativeKeyEvent.repeatCount == 0) escapePressed = true
                                true
                            }
                            KeyEventType.KeyUp -> {
                                val dismissSheet =
                                    escapePressed &&
                                        allowDismiss &&
                                        !event.nativeKeyEvent.isCanceled
                                escapePressed = false
                                if (dismissSheet && confirm?.invoke() != false) onDismiss()
                                dismissSheet
                            }
                            else -> false
                        }
                    },
            sheetState = sheetState,
            sheetGesturesEnabled = dismissible,
            shape = OkouSheetDefaults.shape,
            containerColor = containerColor,
            contentColor = MaterialTheme.colorScheme.onSurface,
            dragHandle = {
                if (snackbar == null) OkouSheetDragHandle()
                else
                    BoxWithConstraints {
                        OkouSheetDragHandle()
                        snackbar(maxWidth, true)
                    }
            },
            properties =
                ModalBottomSheetProperties(
                    isAppearanceLightStatusBars = !dark,
                    isAppearanceLightNavigationBars = !dark,
                    shouldDismissOnBackPress =
                        dismissible && resumed && confirmDismiss == null && onBack == null,
                    shouldDismissOnClickOutside = dismissible,
                    securePolicy = securePolicy,
                ),
        ) {
            SyncOkouDialogSystemBars(dark = dark, edgeToEdge = true)
            SettingsModalBackHandler(
                onBack ?: onDismiss.takeIf { confirmDismiss != null },
                dismissible,
                confirmDismiss,
            )
            CompositionLocalProvider(
                LocalSettingsSheetExpanded provides
                    (sheetState.currentValue == SheetValue.Expanded),
            ) {
                content(false)
            }
        }
    }
}

@Composable
private fun SettingsModalBackHandler(
    onBack: (() -> Unit)?,
    dismissible: Boolean,
    confirmDismiss: (() -> Boolean)?,
) {
    val imeVisible = onBack != null && WindowInsets.isImeVisible
    val keyboard = if (imeVisible) LocalSoftwareKeyboardController.current else null
    if (onBack != null) {
        SettingsDialogBackHandler {
            if (imeVisible) {
                keyboard?.hide()
            } else if (dismissible && confirmDismiss?.invoke() != false) {
                onBack()
            }
        }
    }
}

@Composable
private fun SettingsDialogBackHandler(onBack: () -> Unit) {
    if (!rememberDestinationResumed()) return
    val owner = LocalView.current.findViewTreeOnBackPressedDispatcherOwner()
    if (owner == null) LiveDestinationBackHandler(onBack = onBack)
    else
        CompositionLocalProvider(LocalOnBackPressedDispatcherOwner provides owner) {
            LiveDestinationBackHandler(onBack = onBack)
        }
}

@Composable
fun SettingsModalSnackbar(
    feedback: SettingsSheetFeedback,
    width: Dp,
    above: Boolean,
    bodyBottom: Int? = null,
) {
    if (!LocalDestinationInteractive.current || !rememberDestinationActivated()) return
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

val CompactPanelDividerThickness = 1.dp

@Composable
fun CompactPanelTopAppBar(
    title: String,
    back: () -> Unit,
    backEnabled: Boolean = true,
    backFocus: FocusRequester? = null,
    titleFocus: FocusRequester? = null,
) {
    Column(Modifier.fillMaxWidth()) {
        OkouTopAppBar(
            title,
            modifier = Modifier.testTag("compact-panel-top-app-bar"),
            titleModifier =
                if (titleFocus != null) Modifier.focusRequester(titleFocus).focusable()
                else Modifier,
            navigationIcon = {
                val focus = if (backFocus == null) Modifier else Modifier.focusRequester(backFocus)
                OkouNavigationBackButton(back, focus.size(48.dp), enabled = backEnabled)
            },
            // The modal already applies the window insets to the panel.
            windowInsets = WindowInsets(0),
            containerColor = OkouSheetDefaults.containerColor,
        )
        HorizontalDivider(
            Modifier.testTag("compact-panel-divider"),
            thickness = CompactPanelDividerThickness,
            color = MaterialTheme.colorScheme.outlineVariant,
        )
    }
}
