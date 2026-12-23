package ai.okou.android

import ai.okou.android.core.ui.R as UiR
import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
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

@Composable
fun UpdateSettingsRow(
    installedVersion: String,
    status: String?,
    available: Boolean,
    detailsOpen: Boolean,
    open: () -> Unit,
) {
    val focus = remember { FocusRequester() }
    val inputMode = LocalInputModeManager.current
    var focused by remember { mutableStateOf(false) }
    var restoreFocus by remember { mutableStateOf(false) }
    LaunchedWhenInteractive(detailsOpen, restoreFocus) {
        if (!detailsOpen && restoreFocus) {
            restoreFocus = false
            focus.restoreFocusIfKeyboard(inputMode)
        }
    }
    SettingsRow(
        stringResource(UiR.string.updates_title),
        leading = { SettingsIcon(UiR.drawable.okou_ic_update) },
        modifier = Modifier.focusRequester(focus).onFocusChanged { focused = it.isFocused },
        value = status,
        supportingText = stringResource(UiR.string.updates_installed, installedVersion),
        // An inline value can use the height already occupied by title and version.
        valueMaxLines = if (settingsDetailsStacked()) 1 else 2,
        reserveValueSpace = true,
        onClick = {
            restoreFocus = focused
            open()
        },
        valueLeading =
            if (available) {
                {
                    Box(
                        Modifier.size(8.dp)
                            .background(MaterialTheme.colorScheme.primary, CircleShape),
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

data class UpdateLabels(val actions: List<String>, val progress: List<String>)

@Composable
fun UpdatePanel(
    installedVersion: String,
    labels: UpdateLabels,
    close: () -> Unit,
    action: @Composable (Modifier) -> Unit,
    details: @Composable (compact: Boolean) -> Unit,
) {
    val compactHeight = isShortWindowHeight(currentWindowSizeDp().height)
    val measureActions = updateActionSizer(labels, required = false)
    val resultSpacing = 4.dp
    // Match the rounding of each text row and the gap.
    val resultMinHeight =
        with(LocalDensity.current) {
            val bodyLineHeight = MaterialTheme.typography.bodyMedium.lineHeight.toDp()
            (bodyLineHeight.roundToPx() * 2 + resultSpacing.roundToPx()).toDp()
        }
    SettingsSheet(
        title = stringResource(UiR.string.updates_title),
        onDismiss = close,
        modifier = Modifier.testTag("update-sheet"),
        actions = {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val actions = measureActions(maxWidth)
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(updateSheetActionGap),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ActionText(
                        stringResource(UiR.string.updates_close),
                        close,
                        Modifier.width(actions.dismissWidth).heightIn(min = actions.height),
                    )
                    action(Modifier.weight(1f).heightIn(min = actions.height))
                }
            }
        },
        pinActions = true,
        actionSpacing = if (compactHeight) 12.dp else 16.dp,
        keyboardReadingBody = true,
        compactActionHeight = { measureActions(it).height },
    ) {
        UpdateCopy(
            stringResource(UiR.string.updates_installed, installedVersion),
            muted = true,
        )
        Column(
            Modifier.heightIn(min = resultMinHeight),
            verticalArrangement = Arrangement.spacedBy(resultSpacing),
        ) {
            details(compactHeight)
        }
    }
}

@Composable
fun UpdateCopy(label: String, modifier: Modifier = Modifier, muted: Boolean = false) {
    Text(
        label,
        modifier = modifier,
        color =
            if (muted) MaterialTheme.colorScheme.onSurfaceVariant
            else MaterialTheme.colorScheme.onSurface,
        style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
    )
}

@Composable
fun UpdateControl(
    modifier: Modifier,
    label: String,
    onClick: (() -> Unit)?,
    required: Boolean = false,
    percent: Int? = null,
    muted: Boolean = false,
    waitingToInstall: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val shape = ButtonDefaults.shape
    val contentPadding =
        if (required)
            PaddingValues(requiredUpdateActionHorizontalPadding, updateActionVerticalPadding)
        else updateActionPadding
    val focus = remember { UpdateControlFocus() }
    val inputMode = LocalInputModeManager.current

    val progress = label.takeIf { onClick == null }
    val showingProgress = progress != null
    // Capture focus before the button and the progress target replace each other.
    val retainFocus = remember(showingProgress) { focus.isFocused }
    LaunchedWhenInteractive(showingProgress) {
        if (retainFocus) focus.requester.restoreFocusIfKeyboard(inputMode)
    }
    val controlModifier = modifier.heightIn(min = updateActionMinHeight).then(focus.modifier)
    if (progress != null) {
        val fraction = percent?.let { it / 100f }
        val disabledColors = ButtonDefaults.buttonColors()
        val useDisabledColors = muted || waitingToInstall
        Box(
            controlModifier
                .updateFocusOutline(shape, colors.onSurface)
                .focusable()
                .clip(shape)
                .background(
                    if (useDisabledColors) disabledColors.disabledContainerColor
                    else colors.surfaceContainerHigh,
                )
                .semantics(
                    mergeDescendants = true,
                ) {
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
            Text(
                progress,
                modifier = Modifier.padding(contentPadding),
                color =
                    if (useDisabledColors) disabledColors.disabledContentColor
                    else colors.onSurface,
                style = updateProgressStyle(),
                textAlign = TextAlign.Center,
            )
            if (fraction != null) {
                Box(Modifier.align(Alignment.BottomStart).matchParentSize()) {
                    Box(
                        Modifier.align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .height(2.dp)
                            .background(colors.secondaryContainer),
                    ) {
                        Box(
                            Modifier.fillMaxWidth(fraction)
                                .fillMaxSize()
                                .background(colors.primary),
                        )
                    }
                }
            }
        }
        return
    }

    OkouActionButton(
        label = label,
        onClick = checkNotNull(onClick),
        modifier = controlModifier,
        contentPadding = contentPadding,
    )
}

private class UpdateControlFocus {
    val requester = FocusRequester()
    var isFocused = false
        private set

    val modifier = Modifier.focusRequester(requester).onFocusChanged { isFocused = it.isFocused }
}

@Composable
private fun ActionText(label: String, action: () -> Unit, modifier: Modifier = Modifier) {
    OkouActionButton(
        label = label,
        onClick = action,
        modifier = modifier.heightIn(min = updateActionMinHeight),
        treatment = OkouActionTreatment.Text,
        contentPadding = updateActionPadding,
    )
}

private val updateActionMinHeight = 48.dp
private val updateActionHorizontalPadding = 12.dp
private val requiredUpdateActionHorizontalPadding = 16.dp
private val updateActionVerticalPadding = 8.dp
private val updateSheetActionGap = 8.dp
private val updateActionPadding =
    PaddingValues(updateActionHorizontalPadding, updateActionVerticalPadding)

@Composable
private fun updateProgressStyle() =
    MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum")

private data class UpdateActionSize(val dismissWidth: Dp, val height: Dp)

// Reserve room for both buttons and progress so localized wrapping cannot move the footer.
@Composable
fun requiredUpdateActionHeight(labels: UpdateLabels, width: Dp) =
    updateActionSizer(labels, required = true)(width).height

@Composable
private fun updateActionSizer(labels: UpdateLabels, required: Boolean): (Dp) -> UpdateActionSize {
    val measurer = rememberTextMeasurer(cacheSize = 16)
    val dismissLabel = if (required) null else stringResource(UiR.string.updates_close)
    val horizontalPadding =
        if (required) requiredUpdateActionHorizontalPadding else updateActionHorizontalPadding

    val labelStyle = MaterialTheme.typography.labelLarge
    val progressStyle = updateProgressStyle()
    val density = LocalDensity.current
    return { width ->
        with(density) {
            val dismissWidth =
                dismissLabel?.let {
                    (measurer.measure(it, labelStyle, softWrap = false).size.width.toDp() +
                            horizontalPadding * 2)
                        .coerceAtLeast(72.dp)
                        .coerceAtMost((width - updateSheetActionGap - 48.dp).coerceAtLeast(0.dp))
                } ?: 0.dp
            val mainWidth = if (required) width else width - dismissWidth - updateSheetActionGap
            fun textHeight(label: String, style: TextStyle, slotWidth: Dp): Dp {
                val available = (slotWidth - horizontalPadding * 2).roundToPx().coerceAtLeast(0)
                return measurer
                    .measure(label, style, constraints = Constraints(maxWidth = available))
                    .size
                    .height
                    .toDp()
            }
            val textHeight =
                maxOf(
                    dismissLabel?.let { textHeight(it, labelStyle, dismissWidth) } ?: 0.dp,
                    labels.actions.maxOf { textHeight(it, labelStyle, mainWidth) },
                    labels.progress.maxOf { textHeight(it, progressStyle, mainWidth) },
                )
            UpdateActionSize(
                dismissWidth,
                (textHeight + updateActionVerticalPadding * 2).coerceAtLeast(updateActionMinHeight),
            )
        }
    }
}
