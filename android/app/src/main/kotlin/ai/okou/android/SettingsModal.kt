package ai.okou.android

import android.os.Build
import android.view.WindowManager.LayoutParams.MATCH_PARENT
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import androidx.navigationevent.findViewTreeNavigationEventDispatcherOwner
import kotlin.math.roundToInt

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

internal data class SettingsSheetBackCommit(
    val fromKey: Any,
    val toKey: Any,
    val startProgress: Float,
    val registration: Any,
    val awaitParent: Boolean = false,
)

private class SettingsSheetBackRebound(val release: SettingsSheetBackCommit) {
    val progress = Animatable(release.startProgress)
}

internal class SettingsSheetBackState(
    val previousKey: Any?,
    val dragging: Boolean,
    val commit: SettingsSheetBackCommit?,
    val progress: () -> Float,
)

@Composable
internal fun rememberSettingsModalBack(
    onBack: (() -> Unit)?,
    dismissible: Boolean,
    confirmDismiss: (() -> Boolean)?,
    pageKey: Any? = null,
    parentKey: Any? = null,
    animate: Boolean = true,
): SettingsSheetBackState? {
    val canSeek = pageKey != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
    val imeVisible = onBack != null && WindowInsets.isImeVisible
    val keyboard = if (imeVisible) LocalSoftwareKeyboardController.current else null
    val confirmNavigation: () -> Boolean = {
        if (imeVisible) {
            keyboard?.hide()
            false
        } else dismissible && confirmDismiss?.invoke() != false
    }
    val canHandlePredictiveBack = canSeek && parentKey != null && onBack != null && dismissible
    if (!canHandlePredictiveBack && onBack != null) {
        SettingsDialogBackHandler { if (confirmNavigation()) onBack() }
    }
    if (!canSeek) return null
    val dialogNavigationOwner = LocalView.current.findViewTreeNavigationEventDispatcherOwner()
    var result: SettingsSheetBackState? = null
    val content: @Composable () -> Unit = {
        result =
            rememberSettingsSheetBack(
                currentKey = pageKey,
                parentKey = parentKey.takeIf { canHandlePredictiveBack },
                onBack = onBack.takeIf { canHandlePredictiveBack },
                confirmNavigation = confirmNavigation,
                animate = animate,
            )
    }
    if (dialogNavigationOwner != null) {
        CompositionLocalProvider(
            LocalNavigationEventDispatcherOwner provides dialogNavigationOwner,
            content = content,
        )
    } else {
        content()
    }
    return result
}

@Composable
private fun rememberSettingsSheetBack(
    currentKey: Any,
    parentKey: Any?,
    onBack: (() -> Unit)?,
    confirmNavigation: () -> Boolean,
    animate: Boolean,
): SettingsSheetBackState {
    val backEnabled = parentKey != null && onBack != null && rememberDestinationResumed()
    val source = currentKey.takeIf { backEnabled }
    val backRegistration = remember(source, parentKey.takeIf { backEnabled }) { Any() }
    val navigation =
        key(backRegistration) { rememberNavigationEventState(NavigationEventInfo.None) }
    val dispatcher = LocalNavigationEventDispatcherOwner.current?.navigationEventDispatcher
    val previousTransition =
        remember(navigation, dispatcher) {
            if (source == null) null else dispatcher?.transitionState?.value
        }
    val seek = backEnabled && animate && !rememberReducedMotion() && !WindowInsets.isImeVisible
    val dragging by
        remember(navigation, seek) {
            derivedStateOf { seek && navigation.transitionState.workspaceBackEvent() != null }
        }
    var pending by remember { mutableStateOf<SettingsSheetBackCommit?>(null) }
    var rebound by remember { mutableStateOf<SettingsSheetBackRebound?>(null) }

    fun release(): SettingsSheetBackCommit? {
        if (parentKey == null) return null
        val event =
            if (seek) {
                dispatcher
                    ?.transitionState
                    ?.value
                    ?.takeUnless { it === previousTransition }
                    ?.workspaceBackEvent()
            } else null
        return SettingsSheetBackCommit(
            fromKey = currentKey,
            toKey = parentKey,
            startProgress = event?.progress?.coerceIn(0f, 1f) ?: 0f,
            registration = backRegistration,
        )
    }

    key(backRegistration) {
        NavigationBackHandler(
            navigation,
            isBackEnabled = backEnabled,
            onBackCancelled = {
                rebound =
                    release()?.takeIf { it.startProgress > 0f }?.let(::SettingsSheetBackRebound)
            },
            onBackCompleted = {
                if (onBack != null && pending == null) {
                    val commit = release()
                    val confirmed = confirmNavigation()
                    pending =
                        if (confirmed) {
                            commit?.copy(awaitParent = commit.startProgress > 0f)
                        } else commit
                    rebound = null
                    if (confirmed) onBack()
                }
            },
        )
    }

    fun SettingsSheetBackCommit.matchesRegistration(): Boolean =
        seek && registration === backRegistration

    val completion = pending
    val waitingForParent = completion?.awaitParent == true && completion.matchesRegistration()
    if (completion != null && !waitingForParent) {
        SideEffect {
            if (completion.matchesRegistration() && completion.startProgress > 0f) {
                rebound = SettingsSheetBackRebound(completion)
            }
            pending = null
        }
    }

    val returning = rebound
    if (returning != null) {
        if (dragging || !returning.release.matchesRegistration()) {
            SideEffect { if (rebound === returning) rebound = null }
        } else {
            LaunchedEffect(returning) {
                returning.progress.animateTo(
                    0f,
                    tween(
                        (OkouMotion.Short4 * returning.release.startProgress).roundToInt(),
                        easing = OkouMotion.Standard,
                    ),
                )
                if (rebound === returning) rebound = null
            }
        }
    }

    fun returningOnPage() = rebound?.takeIf { it.release.matchesRegistration() }
    fun completedOnPage() = pending?.takeIf { it.matchesRegistration() }
    val drawingPreview = dragging || returningOnPage() != null || completedOnPage() != null
    return SettingsSheetBackState(
        previousKey = parentKey?.takeIf { drawingPreview },
        dragging = dragging,
        commit = completion,
        progress = {
            navigation.transitionState.workspaceBackEvent()?.progress?.coerceIn(0f, 1f)
                ?: completedOnPage()?.startProgress
                ?: returningOnPage()?.progress?.value
                ?: 0f
        },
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
