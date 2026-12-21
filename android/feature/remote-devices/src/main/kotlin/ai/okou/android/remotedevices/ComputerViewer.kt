package ai.okou.android.remotedevices

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.SettingsModal
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.feature.remotedevices.R
import ai.okou.android.rememberDestinationResumed
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.SoftwareKeyboardControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import computer.iroh.IrohAndroid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val ComputerMode.label: Int
    @StringRes
    get() =
        if (this == ComputerMode.Desktop) R.string.chat_remote_service_desktop
        else R.string.computer_viewer_terminal

private val ComputerMode.icon: Int
    @DrawableRes
    get() =
        if (this == ComputerMode.Desktop) R.drawable.ic_desktop_windows else R.drawable.ic_terminal

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ComputerSessionActions(
    device: RemoteDeviceItem,
    state: RemoteDeviceDirectoryUiState,
    model: RemoteDeviceDirectoryModel,
    enabled: Boolean,
    onNewChat: (suspend (String, String) -> Boolean)?,
) {
    val modes = ComputerMode.entries.filter { it.supportedBy(device) }
    val showMacHelp =
        device.canManage &&
            device.software?.product == RemoteDeviceSoftwareProduct.DESKTOP &&
            state.presenceFor(device)?.state == RemoteDeviceHostLiveState.Offline
    val usage =
        device.supportsTunnelV3 && device.supportsResources && device.connections.isNotEmpty()
    val chat = onNewChat?.takeIf { device.connections.isNotEmpty() }
    if (modes.isEmpty() && !showMacHelp && !usage && chat == null) return
    val switches by model.sessionSwitches.collectAsStateWithLifecycle()
    LaunchedWhenInteractive(model, device.id, enabled = enabled) { model.refreshSessionSwitches() }
    if (switches["computers"] != true) return
    if (showMacHelp) MacPermissionHelp(Modifier.padding(top = 16.dp))
    if (modes.isEmpty() && !usage && chat == null) return
    val interactive = enabled && LocalDestinationInteractive.current
    val viewer = remember(model, device.id, interactive) { ComputerViewerState() }
    val resumed = rememberDestinationResumed()
    var chatFailed by remember(viewer) { mutableStateOf(false) }
    var openingChat by remember(viewer) { mutableStateOf(false) }
    FlowRow(
        Modifier.fillMaxWidth().padding(top = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        modes.forEachIndexed { index, mode ->
            OkouActionButton(
                label = stringResource(mode.label),
                enabled =
                    interactive &&
                        resumed &&
                        !openingChat &&
                        state.sessionHost(device, mode) != null,
                treatment =
                    if (index == 0) OkouActionTreatment.Primary else OkouActionTreatment.Outline,
                leadingIcon = { Icon(painterResource(mode.icon), null, Modifier.size(18.dp)) },
                onClick = { viewer.open(mode) },
            )
        }
        if (usage) ComputerUsageAction(device, state, model, interactive && !openingChat, resumed)
        if (chat != null) {
            key(viewer) {
                val scope = rememberCoroutineScope()
                OkouActionButton(
                    stringResource(R.string.computer_new_chat),
                    enabled = interactive && resumed && !openingChat,
                    pending = openingChat,
                    treatment = OkouActionTreatment.Outline,
                    onClick = {
                        openingChat = true
                        chatFailed = false
                        scope.launch {
                            try {
                                chatFailed = !chat(device.id, device.displayName)
                            } finally {
                                openingChat = false
                            }
                        }
                    },
                )
            }
        }
    }
    if (chatFailed)
        Text(stringResource(R.string.computer_chat_failed), color = MaterialTheme.colorScheme.error)

    val page = key(viewer) { viewer.page.collectAsStateWithLifecycle().value } ?: return
    val mode = page.attempt.mode
    if (mode !in modes) {
        LaunchedEffect(viewer) { viewer.close() }
        return
    }
    val alternate = modes.firstOrNull { it != mode }
    key(page.attempt) {
        SettingsModal(
            onDismiss = viewer::close,
            onBack = viewer::back,
            fullScreen = true,
            secure = true,
        ) {
            ComputerViewer(
                model,
                device,
                viewer,
                page,
                resumed,
                alternate,
                canSwitch = alternate != null && state.sessionHost(device, alternate) != null,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ComputerViewer(
    model: RemoteDeviceDirectoryModel,
    device: RemoteDeviceItem,
    viewer: ComputerViewerState,
    page: ComputerViewerState.Page,
    resumed: Boolean,
    alternate: ComputerMode?,
    canSwitch: Boolean,
) {
    val attempt = page.attempt
    val mode = attempt.mode
    val active = page as? ComputerViewerState.Active
    // Pause can be followed by resume before another frame is drawn.
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { viewer.interrupt() }
    if (
        active != null && device.connections.none { it.id == active.host && mode.supportedBy(it) }
    ) {
        LaunchedEffect(attempt) { viewer.interrupt() }
    }

    val session =
        remember(attempt) {
            when (mode) {
                ComputerMode.Terminal -> TerminalSession(attempt.history)
                ComputerMode.Desktop -> DesktopSession(attempt.desktop)
            }
        }
    val topBar: @Composable (String, @Composable RowScope.() -> Unit) -> Unit = { status, actions ->
        val imeVisible = WindowInsets.isImeVisible
        val view = LocalView.current
        WorkspaceDetailTopBar(
            title = stringResource(mode.label),
            onBack = {
                // Termlib owns a native editor, so target the viewer window for both input paths.
                if (imeVisible) SoftwareKeyboardControllerCompat(view).hide() else viewer.back()
            },
            subtitle = {
                Text(
                    listOf(status, device.displayName)
                        .filter(String::isNotBlank)
                        .joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            actions = {
                actions()
                val switch = alternate?.let {
                    WorkspaceMenuItem(
                        label = stringResource(it.label),
                        icon = it.icon,
                        enabled = canSwitch,
                    ) {
                        viewer.open(it)
                    }
                }
                ViewerMenu(
                    switch,
                    (session as? DesktopSession)?.takeIf { active != null },
                    onResolution = { viewer.open(ComputerMode.Desktop, it) },
                )
            },
        )
    }
    Column(Modifier.fillMaxSize()) {
        if (page is ComputerViewerState.Recovery) {
            topBar("") {}
            ViewerError(
                page.reason,
                resumed,
                resetResolution =
                    if (
                        mode == ComputerMode.Desktop &&
                            attempt.desktop.resolution != CaptureLimit.FullHd
                    )
                        ({ viewer.open(mode, CaptureLimit.FullHd) })
                    else null,
            ) {
                viewer.open(mode)
            }
            return@Column
        }

        val context = LocalContext.current.applicationContext
        LaunchedEffect(attempt) {
            viewer.connect(attempt) { acquired ->
                model.withSession(device.id, mode, session) { host ->
                    acquired(host)
                    withContext(Dispatchers.IO) { IrohAndroid.installAndroidContext(context) }
                }
            }
        }
        when (session) {
            is TerminalSession -> TerminalViewer(session, topBar)
            is DesktopSession ->
                DesktopViewer(session, active?.fullscreen == true, viewer::toggleFullscreen, topBar)
        }
    }
}

internal val ViewerFailure.label: Int
    @StringRes
    get() =
        when (this) {
            ViewerFailure.Offline -> R.string.computer_viewer_offline
            ViewerFailure.Unsupported -> R.string.computer_viewer_unsupported
            ViewerFailure.Access -> R.string.computer_viewer_denied
            ViewerFailure.Disconnected -> R.string.computer_viewer_disconnected
        }

@Composable
private fun ViewerError(
    failure: ViewerFailure,
    enabled: Boolean,
    resetResolution: (() -> Unit)?,
    reconnect: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            stringResource(failure.label),
            textAlign = TextAlign.Center,
        )
        OkouActionButton(
            stringResource(R.string.computer_viewer_reconnect),
            onClick = reconnect,
            enabled = enabled,
        )
        if (resetResolution != null) {
            OkouActionButton(
                stringResource(R.string.computer_retry_hd),
                onClick = resetResolution,
                enabled = enabled,
                treatment = OkouActionTreatment.Text,
            )
        }
    }
}

@Composable
internal fun ViewerIcon(
    @DrawableRes icon: Int,
    @StringRes label: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    IconButton(onClick = onClick, modifier = modifier, enabled = enabled) {
        Icon(painterResource(icon), stringResource(label))
    }
}

@Composable
internal fun ViewerConnecting() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        OkouCircularProgressIndicator()
    }
}
