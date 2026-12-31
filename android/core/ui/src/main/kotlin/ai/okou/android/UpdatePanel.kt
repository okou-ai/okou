package ai.okou.android

import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.OkouButtonDefaults
import ai.okou.android.designsystem.components.actions.okouFloatingContainer
import ai.okou.android.designsystem.components.listsandrows.OkouInsetDivider
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouSurfaceCard
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.state.rememberSavedBoolean
import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import java.text.NumberFormat

data class UpdateProgress(val downloaded: Long, val total: Long) {
    val percent: Int?
        get() =
            if (total > 0 && downloaded >= 0)
                (downloaded.coerceAtMost(total) * 100.0 / total).toInt()
            else null
}

@Composable
fun UpdateProgress.sizeLabel(): String? {
    if (percent == null) return null
    val context = LocalContext.current
    return stringResource(
        UiR.string.updates_transfer_size,
        Formatter.formatShortFileSize(context, downloaded.coerceAtMost(total)),
        Formatter.formatShortFileSize(context, total),
    )
}

@Composable
fun updatePercent(percent: Int): String {
    val locale = LocalConfiguration.current.locales[0]
    val format = remember(locale) { NumberFormat.getPercentInstance(locale) }
    return format.format(percent / 100.0)
}

@Composable
fun updateDownloadLabel(percent: Int?): String =
    if (percent == null) stringResource(UiR.string.updates_preparing)
    else stringResource(UiR.string.updates_downloading, updatePercent(percent))

/** The overview observes download results even when the device group is offscreen. */
class UpdateSettings(
    val row: @Composable () -> Unit,
    val feedback: @Composable (SnackbarHostState) -> Unit,
)

@Composable
fun UpdateSettingsRow(
    installedVersion: String,
    status: String?,
    available: Boolean,
    detailsOpen: Boolean,
    open: () -> Unit,
) {
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val inputMode = LocalInputModeManager.current
    var focused by remember { mutableStateOf(false) }
    var restoreFocus by rememberSavedBoolean()
    if (restoreFocus) {
        PinSettingsRow()
        LaunchedWhenInteractive(enabled = !detailsOpen && LocalWindowInfo.current.isWindowFocused) {
            restoreFocus = false
            focus.restoreOrClearFocus(inputMode, focusManager, focused)
        }
    }
    // Two lines of body text can be taller than the title and its smaller version caption.
    val line = with(LocalDensity.current) { MaterialTheme.typography.bodyLarge.lineHeight.toDp() }
    SettingsRow(
        stringResource(UiR.string.updates_title),
        leading = { SettingsIcon(UiR.drawable.okou_ic_update) },
        modifier =
            Modifier.heightIn(
                    min = (OkouListDefaults.RowVerticalPadding + line) * 2 + OkouSpace.one,
                )
                .focusRequester(focus)
                .onFocusChanged { focused = it.isFocused },
        value = status,
        supportingText = stringResource(UiR.string.updates_installed, installedVersion),
        valueMaxLines = if (settingsDetailsStacked()) 1 else 2,
        reserveValueSpace = true,
        onClick = {
            if (focused) focusManager.clearFocus()
            restoreFocus = true
            open()
        },
        valueLeading =
            if (available) {
                {
                    Box(
                        Modifier.size(OkouControl.unreadDot)
                            .background(LocalOkouColors.current.running, CircleShape),
                    )
                }
            } else null,
    )
}

// Only report a transition seen by this pane. Returning to Settings must not replay old results.
@Composable
fun UpdateFeedback(
    snackbar: SnackbarHostState,
    detailsOpen: Boolean,
    transferring: Boolean,
    message: String?,
    label: String,
    ready: Boolean,
    onAction: () -> Unit,
) {
    var pending by remember { mutableStateOf(false) }
    val failed = message != null && !ready
    var previousFailure by remember { mutableStateOf(failed) }
    val latestAction by rememberUpdatedState(onAction)
    LaunchedEffect(detailsOpen, transferring, message, label, failed, snackbar) {
        val notify = !detailsOpen && (pending || (failed && !previousFailure))
        previousFailure = failed
        pending = transferring
        if (
            notify &&
                message != null &&
                snackbar.showFeedbackAction(message, label) == SnackbarResult.ActionPerformed
        ) {
            latestAction()
        }
    }
}

@Composable
fun UpdatePanel(
    labels: List<String>,
    close: () -> Unit,
    action: @Composable () -> Unit,
    details: @Composable () -> Unit,
) {
    SettingsSheet(
        title = stringResource(UiR.string.updates_title),
        onDismiss = close,
        modifier = Modifier.testTag("update-sheet"),
        actions = {
            OkouFormActions(
                cancelLabel = stringResource(UiR.string.updates_close),
                confirmLabel = null,
                cancel = close,
                confirm = {},
                confirmEnabled = false,
                secondaryAction = action,
            )
        },
        pinActions = true,
        actionSpacing = OkouSpace.lg,
        animateSize = true,
        keyboardReadingBody = true,
        compactActionHeight = updateActionsHeight(labels),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.sm)) { details() }
    }
}

@Composable
fun UpdateDetails(
    installedVersion: String,
    required: Boolean,
    extraFacts: List<Pair<Int, String>> = emptyList(),
    feedback: @Composable () -> Unit,
) {
    val facts: @Composable () -> Unit = {
        SettingsDetailRow(
            stringResource(UiR.string.updates_fact_installed),
            installedVersion,
            Modifier.padding(OkouListDefaults.RowContentPadding),
        )
        for ((label, value) in extraFacts) {
            OkouInsetDivider(startInset = OkouListDefaults.DividerInset)
            SettingsDetailRow(
                stringResource(label),
                value,
                Modifier.padding(OkouListDefaults.RowContentPadding),
            )
        }
    }
    if (required) OkouSurfaceCard { facts() } else SettingsGroup { facts() }
    val line = with(LocalDensity.current) { MaterialTheme.typography.bodyMedium.lineHeight.toDp() }
    Column(
        Modifier.padding(horizontal = OkouListDefaults.RowEdge).fillMaxWidth().heightIn(min = line),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.xs),
    ) {
        feedback()
    }
}

@Composable
fun UpdateControl(
    modifier: Modifier,
    label: String,
    onClick: (() -> Unit)?,
    labels: List<String> = emptyList(),
    primary: Boolean = true,
    percent: Int? = null,
    waitingToInstall: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val shape = OkouButtonDefaults.capsuleShape
    val focus = remember { UpdateControlFocus() }
    val inputMode = LocalInputModeManager.current
    val showingProgress = onClick == null
    // Capture focus before the button and the progress target replace each other.
    val retainFocus = remember(showingProgress) { focus.isFocused }
    LaunchedWhenInteractive(showingProgress) {
        if (retainFocus) focus.requester.restoreFocusIfKeyboard(inputMode)
    }
    val controlModifier =
        modifier.heightIn(min = OkouButtonDefaults.CompactHeight).then(focus.modifier)
    if (onClick == null) {
        val fraction = percent?.let { it / 100f }
        val style = OkouButtonDefaults.textStyle(compact = true)
        Box(
            controlModifier
                .updateFocusOutline(shape, colors.onSurface)
                .focusable()
                .clip(shape)
                .okouFloatingContainer(shape)
                .semantics(mergeDescendants = true) {
                    if (waitingToInstall) {
                        disabled()
                    } else {
                        progressBarRangeInfo =
                            if (fraction == null) ProgressBarRangeInfo.Indeterminate
                            else ProgressBarRangeInfo(fraction, 0f..1f)
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.padding(okouActionContentPadding(OkouActionTreatment.Primary)),
                contentAlignment = Alignment.Center,
            ) {
                for (reserved in labels) {
                    Text(
                        reserved,
                        Modifier.clearAndSetSemantics {}.alpha(0f),
                        style = style,
                        textAlign = TextAlign.Center,
                    )
                }
                Text(
                    label,
                    color = colors.onSurface,
                    style = style.copy(fontFeatureSettings = "tnum"),
                    textAlign = TextAlign.Center,
                )
            }
            if (fraction != null) {
                // Work in progress takes the running sky, on a neutral track along the edge.
                Box(Modifier.matchParentSize(), contentAlignment = Alignment.BottomStart) {
                    Box(
                        Modifier.fillMaxWidth()
                            .height(OkouSpace.two)
                            .background(colors.secondaryContainer),
                    ) {
                        Box(
                            Modifier.fillMaxWidth(fraction)
                                .fillMaxHeight()
                                .background(LocalOkouColors.current.running),
                        )
                    }
                }
            }
        }
        return
    }

    OkouActionButton(
        label = label,
        onClick = onClick,
        modifier = controlModifier,
        treatment = if (primary) OkouActionTreatment.Primary else OkouActionTreatment.Outline,
        layoutLabels = labels,
        contentPadding = okouActionContentPadding(OkouActionTreatment.Primary),
    )
}

private class UpdateControlFocus {
    val requester = FocusRequester()
    var isFocused = false
        private set

    val modifier = Modifier.focusRequester(requester).onFocusChanged { isFocused = it.isFocused }
}

/** The sheet's action row at a width, for a short window to tell whether it can stay pinned. */
@Composable
private fun updateActionsHeight(labels: List<String>): (Dp) -> Dp {
    val close = stringResource(UiR.string.updates_close)
    val measurer = rememberTextMeasurer(cacheSize = labels.size + 1)
    val style = OkouButtonDefaults.textStyle(compact = true)
    val density = LocalDensity.current
    return { width ->
        with(density) {
            fun size(label: String, side: Dp): DpSize {
                val room = (width - side * 2).roundToPx().coerceAtLeast(0)
                val text =
                    measurer.measure(label, style, constraints = Constraints(maxWidth = room))
                return DpSize(
                    text.size.width.toDp() + side * 2,
                    (text.size.height.toDp() + OkouSpace.sm * 2).coerceAtLeast(
                        OkouButtonDefaults.CompactHeight,
                    ),
                )
            }
            val dismiss = size(close, OkouSpace.md)
            val action = labels.map { size(it, OkouButtonDefaults.CapsuleSidePadding) }
            val actionHeight = action.maxOf { it.height }
            val gap = OkouFormLayout.ActionGap
            if (dismiss.width + gap + action.maxOf { it.width } <= width)
                maxOf(dismiss.height, actionHeight)
            else dismiss.height + gap + actionHeight
        }
    }
}
