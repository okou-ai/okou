package ai.okou.android

import android.os.Build
import android.view.WindowManager.LayoutParams.MATCH_PARENT
import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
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
import androidx.core.view.WindowCompat

// Dialogs and full-screen panels have no sheet expansion to wait for.
internal val LocalSettingsSheetExpanded = compositionLocalOf { true }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsModal(
    onDismiss: () -> Unit,
    dismissible: Boolean = true,
    fullScreen: Boolean = false,
    confirmDismiss: (() -> Boolean)? = null,
    snackbar: (@Composable (width: Dp, above: Boolean) -> Unit)? = null,
    onBack: (() -> Unit)? = null,
    secure: Boolean = false,
    handleBackInContent: Boolean = false,
    content: @Composable (centered: Boolean) -> Unit,
) {
    if (!LocalDestinationInteractive.current || !rememberDestinationActivated()) return
    val resumed = rememberDestinationResumed()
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
            if (!handleBackInContent) rememberSettingsModalBack(onBack, dismissible, confirmDismiss)
            val window = (LocalView.current.parent as DialogWindowProvider).window
            if (fullScreen) {
                val lightSystemBars = !LocalOkouDarkMode.current
                DisposableEffect(window, lightSystemBars) {
                    val bars = WindowCompat.getInsetsController(window, window.decorView)
                    val previousLightStatusBars = bars.isAppearanceLightStatusBars
                    val previousLightNavigationBars = bars.isAppearanceLightNavigationBars
                    bars.isAppearanceLightStatusBars = lightSystemBars
                    bars.isAppearanceLightNavigationBars = lightSystemBars
                    onDispose {
                        bars.isAppearanceLightStatusBars = previousLightStatusBars
                        bars.isAppearanceLightNavigationBars = previousLightNavigationBars
                    }
                }
            } else {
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
                // Keep the paged body mounted when a child changes its feedback placement.
                if (snackbar == null && !handleBackInContent) body()
                else
                    BoxWithConstraints(propagateMinConstraints = true) {
                        body()
                        snackbar?.invoke(maxWidth, false)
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
            dragHandle = {
                if (snackbar == null) BottomSheetDefaults.DragHandle()
                else
                    BoxWithConstraints {
                        BottomSheetDefaults.DragHandle()
                        snackbar(maxWidth, true)
                    }
            },
            properties =
                ModalBottomSheetProperties(
                    shouldDismissOnBackPress =
                        dismissible && resumed && confirmDismiss == null && onBack == null,
                    shouldDismissOnClickOutside = dismissible,
                    securePolicy = securePolicy,
                ),
        ) {
            if (!handleBackInContent || onBack == null) {
                rememberSettingsModalBack(
                    onBack ?: onDismiss.takeIf { confirmDismiss != null },
                    dismissible,
                    confirmDismiss,
                )
            }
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
internal fun rememberSettingsModalBack(
    onBack: (() -> Unit)?,
    dismissible: Boolean,
    confirmDismiss: (() -> Boolean)?,
    pageKey: Any? = null,
    parentKey: Any? = null,
    animate: Boolean = true,
): WorkspacePredictiveBackState? {
    val canSeek = pageKey != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
    val imeVisible = onBack != null && WindowInsets.isImeVisible
    val keyboard = if (imeVisible) LocalSoftwareKeyboardController.current else null
    val confirmNavigation: () -> Boolean = {
        if (imeVisible) {
            keyboard?.hide()
            false
        } else dismissible && confirmDismiss?.invoke() != false
    }
    val spec =
        if (canSeek && parentKey != null && onBack != null && dismissible)
            WorkspacePredictiveBackSpec(parentKey, onBack, confirmNavigation = confirmNavigation)
        else null
    if (spec == null && onBack != null) {
        SettingsDialogBackHandler { if (confirmNavigation()) onBack() }
    }
    if (!canSeek) return null
    // The handler resolves the modal's ComponentDialog owner from the view tree.
    // Keep its release state through the first composition of the parent page.
    return rememberWorkspacePredictiveBack(
        pageKey,
        enabled = animate,
        spec = spec,
        durationMillis = WorkspacePageMotion.Compact.durationMillis,
    )
}

@Composable
private fun SettingsDialogBackHandler(onBack: () -> Unit) {
    if (!rememberDestinationResumed()) return
    val owner = LocalView.current.findViewTreeOnBackPressedDispatcherOwner()
    if (owner == null) BackHandler(onBack = onBack)
    else
        CompositionLocalProvider(LocalOnBackPressedDispatcherOwner provides owner) {
            BackHandler(onBack = onBack)
        }
}

@Composable
internal fun SettingsModalSnackbar(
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

internal val CompactPanelDividerThickness = 1.dp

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
                IconButton(
                    back,
                    focus.size(48.dp).workspaceSearchFocusOutline(CircleShape),
                    enabled = backEnabled,
                ) {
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
