package ai.okou.android.remotedevices

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSwitchRow
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouCheckRow
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouSectionNote
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.remotedevices.R
import ai.okou.android.hasSystemClipboardFeedback
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private enum class DesktopTool(@StringRes val label: Int) {
    Displays(R.string.computer_viewer_displays),
    Resolution(R.string.computer_resolution),
    Privacy(R.string.computer_privacy),
    Statistics(R.string.computer_stats),
    Clipboard(R.string.computer_clipboard),
}

@Composable
internal fun ViewerMenu(
    switch: WorkspaceMenuItem?,
    session: DesktopSession?,
    onResolution: (CaptureLimit) -> Unit,
) {
    val target = session?.targets?.state?.collectAsStateWithLifecycle()?.value
    val input = target?.input
    val owner = input?.control?.collectAsStateWithLifecycle()?.value
    val clipboard = session?.clipboard?.exchange?.collectAsStateWithLifecycle()?.value
    val displays = target?.takeIf { it.catalog?.showChoices == true }
    val privacy = target?.privacy
    val available = input != null || displays != null || privacy != null
    if (switch == null && !available) return
    var panel by remember(session) { mutableStateOf<DesktopTool?>(null) }
    Box {
        SettingsMenuTrigger(
            menu = { expanded, close ->
                val items = buildList {
                    if (available) {
                        for (tool in DesktopTool.entries) {
                            val visible =
                                when (tool) {
                                    DesktopTool.Displays -> displays != null
                                    DesktopTool.Privacy -> privacy != null
                                    DesktopTool.Clipboard -> clipboard != null && owner != null
                                    DesktopTool.Resolution,
                                    DesktopTool.Statistics -> input != null
                                }
                            if (!visible) continue
                            val changesCapture =
                                tool == DesktopTool.Displays || tool == DesktopTool.Resolution
                            add(
                                WorkspaceMenuItem(
                                    stringResource(tool.label),
                                    enabled = !changesCapture || privacy?.pending == null,
                                ) {
                                    close()
                                    panel = tool
                                },
                            )
                        }
                    }
                    if (switch != null)
                        add(
                            switch.copy(
                                onClick = {
                                    close()
                                    switch.onClick()
                                },
                            ),
                        )
                }
                WorkspaceMenu(expanded, items, close)
            },
        ) { modifier, open ->
            ViewerIcon(
                UiR.drawable.okou_ic_more_vert,
                UiR.string.chat_more_actions,
                open,
                modifier,
            )
        }
    }
    if (session == null) return
    val tool = panel ?: return
    val dismiss: () -> Unit = { panel = null }
    when (tool) {
        DesktopTool.Displays ->
            if (displays != null) {
                DisplaySheet(displays, session.targets, dismiss)
            } else {
                SideEffect(dismiss)
            }
        DesktopTool.Resolution -> {
            if (privacy != null && input == null) {
                SideEffect(dismiss)
                return
            }
            val supported by session.supported.collectAsStateWithLifecycle()
            ResolutionSheet(session.limit, supported, dismiss, live = privacy != null) { limit ->
                dismiss()
                if (privacy != null) session.targets.changeQuality(limit)
                else if (session.limit != limit) onResolution(limit)
            }
        }
        DesktopTool.Privacy ->
            if (privacy != null) {
                PrivacySheet(privacy, target.pending == null, dismiss, session.targets::setPrivacy)
            }
        DesktopTool.Statistics -> {
            val display by session.display.collectAsStateWithLifecycle()
            val stats by session.statistics.collectAsStateWithLifecycle()
            SettingsSheet(
                title = stringResource(tool.label),
                onDismiss = dismiss,
                secure = true,
                actions = { MetricActions(dismiss) },
            ) {
                SettingsGroup { StatisticsRows(display, stats) }
            }
        }
        DesktopTool.Clipboard ->
            if (clipboard != null && owner != null) {
                ClipboardSheet(clipboard, session.clipboard::reset, dismiss) {
                    panel == tool &&
                        owner === input.control.value &&
                        session.clipboard.exchange.value === clipboard
                }
            } else {
                SideEffect(dismiss)
            }
    }
}

@Composable
internal fun FullscreenDisplays(target: DesktopTarget, targets: DesktopTargets) {
    var open by remember { mutableStateOf(false) }
    ViewerIcon(
        R.drawable.okou_ic_desktop_windows,
        R.string.computer_viewer_displays,
        { open = true },
        enabled = target.privacy?.pending == null,
    )
    if (open) DisplaySheet(target, targets) { open = false }
}

@Composable
private fun DisplaySheet(target: DesktopTarget, targets: DesktopTargets, dismiss: () -> Unit) {
    SettingsSheet(
        title = stringResource(R.string.computer_viewer_displays),
        onDismiss = dismiss,
        secure = true,
        actions = { MetricActions(dismiss) },
    ) {
        SelectableRows(target.catalog?.displays.orEmpty()) { display ->
            OkouCheckRow(
                stringResource(
                    if (display.primary) R.string.computer_viewer_display_primary
                    else R.string.computer_viewer_display,
                    display.id,
                    display.width,
                    display.height,
                ),
                selected = display.id == target.selected,
                enabled = target.privacy?.pending == null,
                onClick = {
                    dismiss()
                    targets.select(display.id)
                },
            )
        }
    }
}

@Composable
internal fun ResolutionSheet(
    selected: CaptureLimit,
    supported: List<CaptureLimit>,
    dismiss: () -> Unit,
    live: Boolean = false,
    choose: (CaptureLimit) -> Unit,
) {
    SettingsSheet(
        title = stringResource(R.string.computer_resolution),
        onDismiss = dismiss,
        secure = true,
        actions = { MetricActions(dismiss) },
    ) {
        SelectableRows(supported) { limit ->
            val label =
                when (limit) {
                    CaptureLimit.Auto -> stringResource(R.string.computer_auto)
                    CaptureLimit.FullHd -> "1080p"
                    CaptureLimit.Qhd -> "1440p"
                    CaptureLimit.UltraHd -> "4K"
                }
            OkouCheckRow(label, selected = limit == selected, onClick = { choose(limit) })
        }
        OkouSectionNote(
            stringResource(
                if (live) R.string.computer_resolution_live else R.string.computer_resolution_hint,
            ),
            Modifier.padding(top = OkouListDefaults.NoteSpacing),
        )
    }
}

@get:StringRes
internal val PrivacyEvent.notice: Int?
    get() =
        when (this) {
            PrivacyEvent.Applied -> null
            PrivacyEvent.Unavailable -> R.string.computer_privacy_unavailable
            PrivacyEvent.Locked -> R.string.computer_privacy_locked
            PrivacyEvent.LockFailed -> R.string.computer_privacy_lock_failed
        }

private class PrivacyPoster(
    val style: PrivacyStyle,
    @StringRes val name: Int,
    @DrawableRes val image: Int,
)

private val privacyPosters =
    listOf(
        PrivacyPoster(
            PrivacyStyle.Work,
            R.string.computer_privacy_work,
            R.drawable.okou_privacy_work,
        ),
        PrivacyPoster(
            PrivacyStyle.Cloud,
            R.string.computer_privacy_cloud,
            R.drawable.okou_privacy_cloud,
        ),
        PrivacyPoster(
            PrivacyStyle.Peek,
            R.string.computer_privacy_peek,
            R.drawable.okou_privacy_peek,
        ),
        PrivacyPoster(
            PrivacyStyle.Black,
            R.string.computer_privacy_black,
            R.drawable.okou_privacy_black,
        ),
    )

@Composable
private fun PrivacySheet(
    privacy: DesktopPrivacy,
    ready: Boolean,
    dismiss: () -> Unit,
    choose: (PrivacyStyle) -> Unit,
) {
    val enabled = ready && privacy.pending == null
    SettingsSheet(
        title = stringResource(R.string.computer_privacy),
        onDismiss = dismiss,
        secure = true,
        actions = { MetricActions(dismiss) },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
            SettingsGroup {
                SettingsSwitchRow(
                    title = stringResource(R.string.computer_privacy_cover),
                    leading = null,
                    checked = privacy.covered,
                    onCheckedChange =
                        if (enabled) { on -> choose(if (on) privacy.last else PrivacyStyle.Off) }
                        else null,
                    supportingText = stringResource(R.string.computer_privacy_hint),
                )
            }
            val status =
                if (privacy.pending != null) R.string.computer_privacy_waiting
                else
                    privacy.event?.notice
                        ?: if (privacy.covered) R.string.computer_privacy_on
                        else R.string.computer_privacy_choose
            Text(
                stringResource(status),
                Modifier.padding(horizontal = OkouSpace.md).semantics {
                    liveRegion = LiveRegionMode.Polite
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                minLines = 2,
            )
            SelectableRows(privacyPosters) { poster ->
                OkouCheckRow(
                    stringResource(poster.name),
                    selected = poster.style == privacy.current,
                    onClick = { choose(poster.style) },
                    enabled = enabled,
                    leading = {
                        Image(
                            painterResource(poster.image),
                            contentDescription = null,
                            modifier =
                                Modifier.width(56.dp).clip(RoundedCornerShape(OkouRadius.small)),
                        )
                    },
                )
            }
        }
    }
}

/** The options of one single choice in a grouped card. */
@Composable
private fun <T> SelectableRows(options: List<T>, row: @Composable (T) -> Unit) {
    SettingsGroup {
        Column(Modifier.selectableGroup()) {
            options.forEachIndexed { index, option ->
                if (index > 0) SettingsDivider(startInset = OkouListDefaults.DividerInset)
                row(option)
            }
        }
    }
}

@Composable
internal fun StatisticsRows(display: DisplaySpec?, sample: DesktopStatistics?) {
    val path = sample?.path
    MetricRow(
        stringResource(R.string.computer_resolution),
        display?.let {
            val codec = if (it.codec == Avc) "AVC" else "HEVC"
            "${it.width} × ${it.height} · $codec"
        },
    )
    MetricDivider()
    MetricRow(stringResource(R.string.computer_fps), sample?.framesPerSecond?.toString())
    MetricDivider()
    TrafficRows(sample?.download, sample?.upload)
    MetricDivider()
    MetricRow(
        stringResource(R.string.computer_path),
        if (path == null) null
        else stringResource(if (path.direct) R.string.computer_direct else R.string.computer_relay),
    )
    MetricDivider()
    MetricRow(
        stringResource(R.string.computer_rtt),
        path?.let { stringResource(R.string.computer_ms, it.rttMs) },
    )
}

@Composable
private fun ClipboardSheet(
    exchange: ClipboardExchange,
    retry: () -> Unit,
    dismiss: () -> Unit,
    active: () -> Boolean,
) {
    val current by exchange.state.collectAsStateWithLifecycle()
    val state = current
    val busy = state.status == TransferStatus.Busy
    val unavailable = state.status == TransferStatus.Unavailable
    val close: () -> Unit = {
        if (exchange.state.value.status == TransferStatus.Busy) retry()
        dismiss()
    }
    SettingsSheet(
        title = stringResource(R.string.computer_clipboard),
        onDismiss = close,
        secure = true,
        actions = { MetricActions(close, if (unavailable) retry else null) },
    ) {
        val view = LocalView.current
        val offer = state.offer
        Column(
            Modifier.fillMaxWidth().padding(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(R.string.computer_clip_hint),
                style = MaterialTheme.typography.bodyMedium,
            )
            OkouActionButton(
                stringResource(R.string.computer_clip_send),
                {
                    exchange.request(AndroidClipboardTransfer(view, active), state, receive = false)
                },
                enabled = state.canTransfer,
                pending = busy && offer == null,
            )
            OkouActionButton(
                stringResource(R.string.computer_clip_receive),
                { exchange.request(AndroidClipboardTransfer(view, active), state, receive = true) },
                enabled = state.canTransfer && offer != null,
                pending = busy && offer != null,
                treatment = OkouActionTreatment.Outline,
            )
            val feedback =
                when (state.status) {
                    TransferStatus.Waiting -> R.string.computer_clip_waiting
                    TransferStatus.Ready ->
                        if (offer == null) R.string.computer_clip_empty else null
                    TransferStatus.Busy -> null
                    TransferStatus.Sent -> R.string.computer_clip_sent
                    TransferStatus.Copied ->
                        if (hasSystemClipboardFeedback) null else R.string.computers_setup_copied
                    TransferStatus.Failed,
                    TransferStatus.Unavailable -> R.string.computer_clip_failed
                }
            val status =
                when {
                    feedback != null -> stringResource(feedback)
                    offer is ClipboardOffer.Text -> stringResource(R.string.computer_clip_text)
                    offer is ClipboardOffer.Image -> "PNG"
                    offer is ClipboardOffer.File -> offer.name
                    else -> ""
                }
            Text(
                status,
                minLines = 2,
                style = MaterialTheme.typography.bodyMedium,
                color =
                    if (feedback == R.string.computer_clip_failed) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}
