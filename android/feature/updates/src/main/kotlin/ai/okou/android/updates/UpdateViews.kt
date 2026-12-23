package ai.okou.android.updates

import ai.okou.android.EntryHeading
import ai.okou.android.EntryPage
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouFormActions
import ai.okou.android.OkouFormLayout
import ai.okou.android.SettingsDetailRow
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsRow
import ai.okou.android.SettingsSheet
import ai.okou.android.WithButtonFocusOutline
import ai.okou.android.api.generated.AndroidUpdatesRelease
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.OkouButtonDefaults
import ai.okou.android.designsystem.components.actions.OkouFloatingSurface
import ai.okou.android.designsystem.components.actions.okouFloatingContainer
import ai.okou.android.designsystem.components.listsandrows.OkouInsetDivider
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouSurfaceCard
import ai.okou.android.designsystem.components.statusandfeedback.OkouUnreadBadge
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.updates.R
import ai.okou.android.okouActionContentPadding
import ai.okou.android.state.rememberUpdateWorkspaceState
import ai.okou.android.updateFocusOutline
import android.text.format.Formatter
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.NumberFormat

data class UpdateToolbarAction(
    val label: String,
    val activate: (() -> Unit)?,
    val progress: String? = null,
    val installsPackage: Boolean = false,
    @DrawableRes val icon: Int = UiR.drawable.okou_ic_update,
    val opensDetails: Boolean = false,
    val detailsOpen: Boolean = false,
)

private fun UpdateTransfer.Downloading.percent(): Int? = downloadedBytes?.let {
    (it.coerceIn(0L, release.size) * 100 / release.size).toInt()
}

@Composable
private fun updatePercent(percent: Int): String {
    val locale = LocalConfiguration.current.locales[0]
    val format = remember(locale) { NumberFormat.getPercentInstance(locale) }
    return format.format(percent / 100.0)
}

@Composable
private fun downloadLabel(percent: Int?): String =
    if (percent == null) stringResource(R.string.updates_preparing)
    else stringResource(R.string.updates_downloading, updatePercent(percent))

private val UpdateUiState.interrupted
    get() = transfer is UpdateTransfer.Failed || transfer is UpdateTransfer.Interrupted

private val UpdateUiState.requiresNewerAndroid
    get() = offeredRelease?.let { it.minimumSdk > sdk } == true

@Composable
fun updateToolbarAction(
    state: UpdateUiState,
    download: (AndroidUpdatesRelease) -> Unit,
    install: (AndroidUpdatesRelease) -> Unit,
    @StringRes installProgress: Int?,
    openDetails: () -> Unit,
): UpdateToolbarAction? {
    if (state.preparing || state.required || !state.available) return null
    val transfer = state.transfer
    return when {
        transfer is UpdateTransfer.Downloading -> {
            val percent = updatePercent(transfer.percent() ?: 0)
            UpdateToolbarAction(
                stringResource(R.string.updates_downloading, percent),
                openDetails,
                progress = percent,
                opensDetails = true,
            )
        }
        transfer is UpdateTransfer.Ready && state.canInstall ->
            UpdateToolbarAction(
                stringResource(installProgress ?: R.string.updates_ready),
                if (installProgress == null) ({ install(transfer.release) }) else null,
                installsPackage = true,
            )
        state.interrupted || transfer is UpdateTransfer.Waiting ->
            UpdateToolbarAction(
                stringResource(
                    if (transfer is UpdateTransfer.Interrupted) R.string.updates_error_interrupted
                    else R.string.updates_download_failed,
                ),
                openDetails,
                icon = UiR.drawable.okou_ic_download,
                opensDetails = true,
            )
        state.canDownload -> {
            val release = checkNotNull(state.candidate)
            UpdateToolbarAction(
                stringResource(R.string.updates_download),
                { download(release) },
                icon = UiR.drawable.okou_ic_download,
            )
        }
        else ->
            UpdateToolbarAction(
                stringResource(
                    if (state.requiresNewerAndroid) R.string.updates_android_unsupported
                    else R.string.updates_toolbar,
                ),
                openDetails,
                opensDetails = true,
            )
    }
}

/**
 * A waiting update in the inbox header: a neutral floating control like the list menu beside it,
 * with a small dot on its glyph. The brand color stays on Install, where the update is decided.
 */
@Composable
fun UpdateToolbarButton(action: UpdateToolbarAction, height: Dp) {
    val focus = rememberUpdateControlFocus(away = action.activate == null || action.detailsOpen)
    val detailsLabel = stringResource(R.string.updates_title)
    val inputMode = LocalInputModeManager.current
    val maxTextSize = with(LocalDensity.current) { 16.dp.toSp() }
    val enabled = action.activate != null
    WithButtonFocusOutline(MaterialTheme.colorScheme.onSurface) {
        OkouFloatingSurface(
            onClick = {
                if (
                    action.installsPackage ||
                        (action.opensDetails && inputMode.inputMode == InputMode.Keyboard)
                )
                    focus.rememberTrigger()
                action.activate?.invoke()
            },
            enabled = enabled,
            modifier =
                Modifier.size(width = OkouControl.minimumTarget, height = height)
                    .then(focus.modifier)
                    .semantics {
                        contentDescription = action.label
                        if (action.opensDetails) onClick(label = detailsLabel, action = null)
                    },
        ) {
            Box(contentAlignment = Alignment.Center) { UpdateToolbarContent(action, maxTextSize) }
        }
    }
}

@Composable
private fun UpdateToolbarContent(action: UpdateToolbarAction, maxTextSize: TextUnit) {
    if (action.progress == null) {
        OkouUnreadBadge(visible = action.activate != null) {
            Icon(
                painterResource(action.icon),
                contentDescription = null,
                Modifier.size(OkouIconSize.toolbar),
            )
        }
    } else {
        Text(
            action.progress,
            style =
                MaterialTheme.typography.labelMedium.copy(
                    fontSize = minOf(12f, maxTextSize.value).sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.sp,
                    fontFeatureSettings = "tnum",
                ),
            maxLines = 1,
        )
    }
}

@Composable
fun UpdateHost(
    state: UpdateUiState,
    check: () -> Unit,
    download: (AndroidUpdatesRelease) -> Unit,
    install: (AndroidUpdatesRelease) -> Unit,
    @StringRes installProgress: Int?,
    detailsOpen: MutableState<Boolean>,
    content: @Composable (openUpdates: () -> Unit) -> Unit,
) {
    var details by detailsOpen
    val savedUi = rememberUpdateWorkspaceState()
    val showDetails = details && !state.required
    if (state.required) {
        LaunchedEffect(Unit) {
            details = false
            savedUi.removeState("update-details")
        }
        RequiredUpdateScreen(state, check, download, install, installProgress)
    } else {
        // Each page insets its own content, so its ground reaches the window's edges.
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            // Retain navigation metadata while the required screen owns the task.
            savedUi.SaveableStateProvider("workspace") {
                content { details = true }
            }
        }
    }
    if (showDetails) {
        savedUi.SaveableStateProvider("update-details") {
            UpdateSheet(
                state,
                check,
                download,
                install,
                installProgress,
                close = {
                    details = false
                    savedUi.removeState("update-details")
                },
            )
        }
    }
}

@Composable
fun AppUpdateSettings(
    state: UpdateUiState,
    open: () -> Unit,
    detailsOpen: Boolean = false,
) {
    val status =
        when (state.check) {
            UpdateCheck.Checking -> UiR.string.chat_project_checking
            UpdateCheck.Waiting,
            UpdateCheck.Failed -> R.string.updates_status_check_failed
            UpdateCheck.Unknown -> R.string.updates_needed.takeIf { state.available }
            UpdateCheck.Checked ->
                if (state.available) R.string.updates_needed else R.string.updates_not_needed
        }
    val focus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    var restoreFocus by remember { mutableStateOf(false) }
    LaunchedWhenInteractive(detailsOpen, restoreFocus) {
        if (!detailsOpen && restoreFocus) {
            restoreFocus = false
            focus.requestFocus()
        }
    }
    SettingsRow(
        stringResource(R.string.updates_title),
        leading = { SettingsIcon(UiR.drawable.okou_ic_update) },
        modifier = Modifier.focusRequester(focus).onFocusChanged { focused = it.isFocused },
        value = status?.let { stringResource(it) },
        valueMaxLines = 1,
        reserveValueSpace = true,
        onClick = {
            restoreFocus = focused
            open()
        },
        // The unread dot's sky blue marks something new, as iOS does; amber is for a commit.
        valueLeading =
            if (status == R.string.updates_needed) {
                {
                    Box(
                        Modifier.size(OkouControl.unreadDot)
                            .background(LocalOkouColors.current.running, CircleShape),
                    )
                }
            } else null,
    )
}

@Composable
fun UpdateSheet(
    state: UpdateUiState,
    check: () -> Unit,
    download: (AndroidUpdatesRelease) -> Unit,
    install: (AndroidUpdatesRelease) -> Unit,
    @StringRes installProgress: Int?,
    close: () -> Unit,
) {
    SettingsSheet(
        title = stringResource(R.string.updates_title),
        onDismiss = close,
        modifier = Modifier.testTag("update-sheet"),
        actions = {
            OkouFormActions(
                cancelLabel = stringResource(UiR.string.updates_close),
                confirmLabel = null,
                cancel = close,
                confirm = {},
                confirmEnabled = false,
                secondaryAction = {
                    UpdateAction(state, check, download, install, installProgress)
                },
            )
        },
        pinActions = true,
        actionSpacing = OkouSpace.lg,
        animateSize = true,
        keyboardReadingBody = true,
        compactActionHeight = updateActionsHeight(),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
            SettingsGroup { UpdateFacts(state) }
            // Beside the facts' own text, as every note under a card.
            UpdateStatus(
                state,
                Modifier.padding(horizontal = OkouListDefaults.RowEdge),
                current = state.offeredRelease == null && state.check == UpdateCheck.Checked,
            )
        }
    }
}

/**
 * The page a required update puts in front of the app: laid out as every other entry page, with the
 * update's facts in a card and its one action pinned at the bottom.
 */
@Composable
private fun RequiredUpdateScreen(
    state: UpdateUiState,
    check: () -> Unit,
    download: (AndroidUpdatesRelease) -> Unit,
    install: (AndroidUpdatesRelease) -> Unit,
    @StringRes installProgress: Int?,
) {
    val incompatible = state.requiresNewerAndroid
    EntryPage(
        footer = {
            UpdateAction(
                state,
                check,
                download,
                install,
                installProgress,
                Modifier.fillMaxWidth().heightIn(min = OkouControl.largeHeight),
            )
        },
    ) {
        EntryHeading(
            stringResource(
                if (incompatible) R.string.updates_required_incompatible
                else R.string.updates_required,
            ),
            stringResource(
                if (incompatible) R.string.updates_required_incompatible_description
                else R.string.updates_required_description,
            ),
        )
        Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
            OkouSurfaceCard { UpdateFacts(state) }
            UpdateStatus(state, Modifier.padding(horizontal = OkouListDefaults.RowEdge))
        }
    }
}

/** What is installed and what can replace it, one fact to a row as iOS lists facts. */
@Composable
private fun UpdateFacts(state: UpdateUiState) {
    val context = LocalContext.current
    val facts = buildList {
        add(R.string.updates_fact_installed to state.installedVersion)
        state.offeredRelease?.let {
            add(R.string.updates_fact_available to it.version)
            add(R.string.updates_fact_size to Formatter.formatShortFileSize(context, it.size))
        }
    }
    facts.forEachIndexed { index, (label, value) ->
        if (index > 0) OkouInsetDivider(startInset = OkouListDefaults.DividerInset)
        SettingsDetailRow(
            stringResource(label),
            value,
            Modifier.padding(OkouListDefaults.RowContentPadding),
        )
    }
}

/**
 * The line under the facts: that Okou is [current], or what stops the update. Its room is kept
 * while there is nothing to say, so a check's result moves neither the facts nor the actions.
 */
@Composable
private fun UpdateStatus(
    state: UpdateUiState,
    modifier: Modifier = Modifier,
    current: Boolean = false,
) {
    val line = with(LocalDensity.current) { MaterialTheme.typography.bodyMedium.lineHeight.toDp() }
    val requiresNewerAndroid = state.requiresNewerAndroid
    Column(
        modifier.fillMaxWidth().heightIn(min = line),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.xs),
    ) {
        if (current) UpdateStatusText(R.string.updates_current)
        if (requiresNewerAndroid) {
            UpdateStatusText(
                if (state.required) R.string.updates_newer_android_required
                else R.string.updates_android_unsupported,
            )
        }
        state.updateProblemMessage(requiresNewerAndroid)?.let { UpdateStatusText(it) }
    }
}

@StringRes
private fun UpdateUiState.updateProblemMessage(requiresNewerAndroid: Boolean): Int? {
    val latestProblem =
        when (problem) {
            UpdateProblem.Check -> R.string.updates_error_check
            UpdateProblem.Download -> R.string.updates_error_download
            UpdateProblem.Integrity -> R.string.updates_error_integrity
            UpdateProblem.Identity -> R.string.updates_error_identity
            UpdateProblem.Storage -> R.string.updates_error_storage
            UpdateProblem.Interrupted -> R.string.updates_error_interrupted
            UpdateProblem.Install -> R.string.updates_error_install
            null -> null
        }
    return when {
        latestProblem != null -> latestProblem
        (check == UpdateCheck.Failed || check == UpdateCheck.Waiting) &&
            transfer !is UpdateTransfer.Downloading -> R.string.updates_error_check
        !requiresNewerAndroid &&
            check != UpdateCheck.Checking &&
            (required || available) &&
            displayedRelease?.let(::isEligible) != true -> R.string.updates_unavailable
        else -> null
    }
}

@Composable
private fun UpdateStatusText(@StringRes message: Int) {
    val colors = MaterialTheme.colorScheme
    Text(
        stringResource(message),
        color =
            when (message) {
                R.string.updates_android_unsupported,
                R.string.updates_newer_android_required,
                R.string.updates_error_integrity,
                R.string.updates_error_identity,
                R.string.updates_error_storage,
                R.string.updates_error_install -> colors.error
                R.string.updates_current -> colors.onSurface
                else -> colors.onSurfaceVariant
            },
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

/**
 * The update's one control: a button, or, while it works, what it is doing. Both take the room of
 * the longest label either can show, so the control keeps its place from one state to the next.
 */
@Composable
private fun UpdateAction(
    state: UpdateUiState,
    check: () -> Unit,
    download: (AndroidUpdatesRelease) -> Unit,
    install: (AndroidUpdatesRelease) -> Unit,
    @StringRes installProgress: Int?,
    modifier: Modifier = Modifier,
) {
    val transfer = state.transfer
    val colors = MaterialTheme.colorScheme
    val shape = OkouButtonDefaults.capsuleShape
    val labels = updateActionLabels()
    val focus = remember { UpdateControlFocus() }
    val checking =
        state.check == UpdateCheck.Checking &&
            transfer !is UpdateTransfer.Downloading &&
            transfer !is UpdateTransfer.Waiting &&
            !state.canInstall &&
            !state.canDownload
    val downloadPercent = (transfer as? UpdateTransfer.Downloading)?.percent()
    val progress =
        when {
            transfer is UpdateTransfer.Downloading -> downloadLabel(downloadPercent)
            transfer is UpdateTransfer.Recovering && transfer.release != null ->
                stringResource(R.string.updates_preparing)
            state.canInstall && installProgress != null -> stringResource(installProgress)
            checking -> stringResource(UiR.string.chat_project_checking)
            else -> null
        }
    val showingProgress = progress != null
    // Capture focus before the button and the progress target replace each other.
    val retainFocus = remember(showingProgress) { focus.isFocused }
    LaunchedWhenInteractive(showingProgress) {
        if (retainFocus) focus.requestFocus()
    }
    val controlModifier =
        modifier.heightIn(min = OkouButtonDefaults.CompactHeight).then(focus.modifier)
    if (progress != null) {
        val fraction = downloadPercent?.let { it / 100f }
        val waitingToInstall =
            state.canInstall && installProgress == R.string.updates_waiting_to_install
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
                for (label in labels) {
                    Text(
                        label,
                        Modifier.clearAndSetSemantics {}.alpha(0f),
                        style = style,
                        textAlign = TextAlign.Center,
                    )
                }
                Text(
                    progress,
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
    val (label, action) =
        when {
            transfer is UpdateTransfer.Ready && state.canInstall ->
                R.string.updates_ready to { install(transfer.release) }
            transfer is UpdateTransfer.Waiting ->
                R.string.updates_retry_download to { download(transfer.release) }
            state.canDownload -> {
                val label =
                    if (state.interrupted) R.string.updates_retry_download
                    else R.string.updates_download
                label to { download(checkNotNull(state.candidate)) }
            }
            state.check == UpdateCheck.Waiting || state.check == UpdateCheck.Failed ->
                R.string.updates_retry_check to check
            state.required || state.requiresNewerAndroid ->
                R.string.updates_check_compatible to check
            else -> R.string.updates_check to check
        }
    // Amber marks the commits (download, install); checking is a neutral outline action.
    val commits =
        label == R.string.updates_ready ||
            label == R.string.updates_download ||
            label == R.string.updates_retry_download
    OkouActionButton(
        label = stringResource(label),
        onClick = action,
        modifier = controlModifier,
        treatment = if (commits) OkouActionTreatment.Primary else OkouActionTreatment.Outline,
        layoutLabels = labels,
        contentPadding = okouActionContentPadding(OkouActionTreatment.Primary),
    )
}

private class UpdateControlFocus {
    private val requester = FocusRequester()
    private var restore = false
    var isFocused = false
        private set

    val modifier = Modifier.focusRequester(requester).onFocusChanged { isFocused = it.isFocused }

    fun requestFocus() {
        requester.requestFocus()
    }

    fun rememberTrigger() {
        restore = isFocused
    }

    fun restoreTrigger() {
        if (restore) requestFocus()
        restore = false
    }
}

@Composable
private fun rememberUpdateControlFocus(away: Boolean): UpdateControlFocus {
    val focus = remember { UpdateControlFocus() }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    LaunchedWhenInteractive(away, windowFocused) {
        if (!away && windowFocused) focus.restoreTrigger()
    }
    return focus
}

/** Every label [UpdateAction] can show. */
@Composable
private fun updateActionLabels(): List<String> =
    listOf(
        stringResource(R.string.updates_download),
        stringResource(R.string.updates_check),
        stringResource(R.string.updates_check_compatible),
        stringResource(R.string.updates_retry_check),
        stringResource(R.string.updates_retry_download),
        stringResource(R.string.updates_ready),
        downloadLabel(null),
        downloadLabel(100),
        stringResource(UiR.string.chat_project_checking),
        stringResource(R.string.updates_installing),
        stringResource(R.string.updates_waiting_to_install),
    )

/** The sheet's action row at a width, for a short window to tell whether it can stay pinned. */
@Composable
private fun updateActionsHeight(): (Dp) -> Dp {
    val labels = updateActionLabels()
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
