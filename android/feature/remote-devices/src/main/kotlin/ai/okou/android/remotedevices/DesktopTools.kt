package ai.okou.android.remotedevices

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouFieldRadio
import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.SettingsSheet
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.remotedevices.R
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private enum class DesktopTool(@StringRes val label: Int) {
    Resolution(R.string.computer_resolution),
    Statistics(R.string.computer_stats),
    Clipboard(R.string.computer_clipboard),
}

@Composable
internal fun ViewerMenu(
    switch: WorkspaceMenuItem?,
    session: DesktopSession?,
    onResolution: (CaptureLimit) -> Unit,
) {
    val input = session?.input?.collectAsStateWithLifecycle()?.value
    val owner = input?.control?.collectAsStateWithLifecycle()?.value
    val clipboard = session?.clipboard?.exchange?.collectAsStateWithLifecycle()?.value
    val available = input != null
    if (switch == null && !available) return
    var panel by remember(session) { mutableStateOf<DesktopTool?>(null) }
    Box {
        SettingsMenuTrigger(
            menu = { expanded, close ->
                val items = buildList {
                    if (available) {
                        for (tool in DesktopTool.entries) {
                            if (
                                tool == DesktopTool.Clipboard &&
                                    (clipboard == null || owner == null)
                            )
                                continue
                            add(
                                WorkspaceMenuItem(stringResource(tool.label)) {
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
                UiR.drawable.okou_ic_more_horiz,
                UiR.string.chat_more_actions,
                open,
                modifier,
            )
        }
    }
    if (session == null || input == null) return
    val tool = panel ?: return
    val dismiss: () -> Unit = { panel = null }
    when (tool) {
        DesktopTool.Resolution -> {
            val supported by session.supported.collectAsStateWithLifecycle()
            ResolutionSheet(session.limit, supported, dismiss) { limit ->
                dismiss()
                if (session.limit != limit) onResolution(limit)
            }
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
                StatisticsRows(display, stats)
            }
        }
        DesktopTool.Clipboard ->
            if (clipboard != null && owner != null) {
                ClipboardSheet(clipboard, session.clipboard::reset, dismiss) {
                    panel == tool &&
                        owner === input.control.value &&
                        session.clipboard.exchange.value === clipboard
                }
            }
    }
}

@Composable
internal fun ResolutionSheet(
    selected: CaptureLimit,
    supported: List<CaptureLimit>,
    dismiss: () -> Unit,
    choose: (CaptureLimit) -> Unit,
) {
    SettingsSheet(
        title = stringResource(R.string.computer_resolution),
        onDismiss = dismiss,
        secure = true,
        actions = { MetricActions(dismiss) },
    ) {
        Text(
            stringResource(R.string.computer_resolution_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        Column(Modifier.selectableGroup()) {
            for (limit in supported) {
                val label =
                    when (limit) {
                        CaptureLimit.Auto -> stringResource(R.string.computer_auto)
                        CaptureLimit.FullHd -> "1080p"
                        CaptureLimit.Qhd -> "1440p"
                        CaptureLimit.UltraHd -> "4K"
                    }
                OkouFieldRadio(label, limit == selected, true) { choose(limit) }
            }
        }
    }
}

@Composable
internal fun StatisticsRows(display: DisplaySpec?, sample: DesktopStatistics?) {
    MetricRow(
        stringResource(R.string.computer_resolution),
        display?.let {
            val codec = if (it.codec == Avc) "AVC" else "HEVC"
            "${it.width} × ${it.height} · $codec"
        },
    )
    MetricRow(stringResource(R.string.computer_fps), sample?.framesPerSecond?.toString())
    TrafficRows(sample?.download, sample?.upload)
    val path = sample?.path
    MetricRow(
        stringResource(R.string.computer_path),
        if (path == null) null
        else stringResource(if (path.direct) R.string.computer_direct else R.string.computer_relay),
    )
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
            if (offer != null) {
                val label =
                    when (offer) {
                        is ClipboardOffer.Text -> stringResource(R.string.computer_clip_text)
                        is ClipboardOffer.Image -> "PNG"
                        is ClipboardOffer.File -> offer.name
                    }
                Text(label, style = MaterialTheme.typography.bodyMedium)
            }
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
                    TransferStatus.Copied -> R.string.computers_setup_copied
                    TransferStatus.Failed,
                    TransferStatus.Unavailable -> R.string.computer_clip_failed
                }
            if (feedback != null)
                Text(
                    stringResource(feedback),
                    style = MaterialTheme.typography.bodyMedium,
                    color =
                        if (feedback == R.string.computer_clip_failed)
                            MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
        }
    }
}
