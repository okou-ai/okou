package ai.okou.android.remotedevices

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.SettingsModal
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.core.ui.R as UiR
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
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

/** One connection attempt. The recovery screen replaces the desktop, including fullscreen. */
internal class ComputerViewerState(private val dismiss: () -> Unit) {
    var failure by mutableStateOf<ViewerFailure?>(null)
        private set

    var fullscreen by mutableStateOf(false)
        private set

    fun toggleFullscreen() {
        fullscreen = !fullscreen
    }

    fun fail(reason: ViewerFailure) {
        fullscreen = false
        failure = reason
    }

    fun back() {
        if (fullscreen) fullscreen = false else dismiss()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ComputerSessionActions(
    device: RemoteDeviceItem,
    state: RemoteDeviceDirectoryUiState,
    model: RemoteDeviceDirectoryModel,
    enabled: Boolean,
) {
    val modes = ComputerMode.entries.filter { it.supportedBy(device) }
    if (modes.isEmpty()) return
    val switches by model.sessionSwitches.collectAsStateWithLifecycle()
    LaunchedWhenInteractive(model, device.id, enabled = enabled) { model.refreshSessionSwitches() }
    if (switches["computers"] != true) return
    var selected by remember(model, device.id) { mutableStateOf<ComputerMode?>(null) }
    val resumed = rememberDestinationResumed()
    FlowRow(
        Modifier.fillMaxWidth().padding(top = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        modes.forEachIndexed { index, mode ->
            OkouActionButton(
                label = stringResource(mode.label),
                enabled = enabled && resumed && state.sessionHost(device, mode) != null,
                treatment =
                    if (index == 0) OkouActionTreatment.Primary else OkouActionTreatment.Outline,
                leadingIcon = { Icon(painterResource(mode.icon), null, Modifier.size(18.dp)) },
                onClick = { selected = mode },
            )
        }
    }
    val mode = selected ?: return
    if (!enabled || mode !in modes || !LocalDestinationInteractive.current) {
        LaunchedEffect(mode) { selected = null }
        return
    }
    val alternate = modes.firstOrNull { it != mode }
    var lastTerminal by remember { mutableStateOf<String?>(null) }
    var openedTerminal by remember { mutableStateOf(false) }
    key(mode) {
        var retry by remember { mutableStateOf(0) }
        key(retry) {
            val dismiss = { selected = null }
            val viewer = remember { ComputerViewerState(dismiss) }
            SettingsModal(
                onDismiss = dismiss,
                onBack = viewer::back,
                fullScreen = true,
                secure = true,
            ) {
                ComputerViewer(
                    model,
                    device,
                    mode,
                    resumed,
                    resume = lastTerminal,
                    firstOpen = !openedTerminal,
                    onTerminal = { lastTerminal = it },
                    onTerminalOpen = { openedTerminal = true },
                    viewer = viewer,
                    reconnect = { retry++ },
                    alternate = alternate,
                    canSwitch = alternate != null && state.sessionHost(device, alternate) != null,
                    switch = { selected = alternate },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ComputerViewer(
    model: RemoteDeviceDirectoryModel,
    device: RemoteDeviceItem,
    mode: ComputerMode,
    resumed: Boolean,
    resume: String?,
    firstOpen: Boolean,
    onTerminal: (String) -> Unit,
    onTerminalOpen: () -> Unit,
    viewer: ComputerViewerState,
    reconnect: () -> Unit,
    alternate: ComputerMode?,
    canSwitch: Boolean,
    switch: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val terminal = remember {
        if (mode == ComputerMode.Terminal) TerminalSession(resume, firstOpen) else null
    }
    val desktop = remember { if (mode == ComputerMode.Desktop) DesktopSession() else null }
    var host by remember { mutableStateOf<String?>(null) }
    var sessionJob by remember { mutableStateOf<Job?>(null) }
    // Recomposition can be suspended while backgrounded or skip a quick pause/resume.
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        sessionJob?.let { job ->
            viewer.fail(ViewerFailure.Disconnected)
            job.cancel()
        }
    }
    val interrupted =
        host != null && device.connections.none { it.id == host && mode.supportedBy(it) }
    if (interrupted) {
        LaunchedEffect(Unit) { viewer.fail(ViewerFailure.Disconnected) }
    } else if (viewer.failure == null) {
        LaunchedEffect(model, device.id, mode) {
            try {
                model.withSession(device.id, mode) { access, id, checkOwner ->
                    // Workspace verification can open another activity before we own a stream.
                    sessionJob = coroutineContext.job
                    host = id
                    withContext(Dispatchers.IO) { IrohAndroid.installAndroidContext(context) }
                    access.run(id, mode, checkOwner) { stream, welcome ->
                        if (terminal != null) {
                            withContext(Dispatchers.Main.immediate) { onTerminalOpen() }
                            terminal.run(stream)
                        } else {
                            checkNotNull(desktop).run(stream, welcome.pixelScroll)
                        }
                    }
                }
                viewer.fail(ViewerFailure.Disconnected)
            } catch (cancelled: CancellationException) {
                ensureActive()
                // A dismissed workspace verification ends this attempt only.
                viewer.fail(ViewerFailure.Access)
            } catch (error: SessionException) {
                viewer.fail(error.failure)
            } catch (_: LinkageError) {
                viewer.fail(ViewerFailure.Unsupported)
            } finally {
                sessionJob = null
            }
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
                if (alternate != null) ViewerSwitch(alternate, canSwitch, switch)
            },
        )
    }
    Column(Modifier.fillMaxSize()) {
        val error = viewer.failure
        when {
            error != null || interrupted -> {
                topBar("") {}
                ViewerError(error ?: ViewerFailure.Disconnected, resumed, reconnect)
            }
            terminal != null -> TerminalViewer(terminal, onTerminal, topBar)
            desktop != null ->
                DesktopViewer(desktop, viewer.fullscreen, viewer::toggleFullscreen, topBar)
        }
    }
}

@Composable
private fun ViewerError(failure: ViewerFailure, enabled: Boolean, reconnect: () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            stringResource(
                when (failure) {
                    ViewerFailure.Offline -> R.string.computer_viewer_offline
                    ViewerFailure.Unsupported -> R.string.computer_viewer_unsupported
                    ViewerFailure.Access -> R.string.computer_viewer_denied
                    ViewerFailure.Disconnected -> R.string.computer_viewer_disconnected
                },
            ),
            textAlign = TextAlign.Center,
        )
        OkouActionButton(
            stringResource(R.string.computer_viewer_reconnect),
            onClick = reconnect,
            enabled = enabled,
        )
    }
}

@Composable
private fun ViewerSwitch(mode: ComputerMode, enabled: Boolean, switch: () -> Unit) {
    Box {
        SettingsMenuTrigger(
            menu = { expanded, close ->
                WorkspaceMenu(
                    expanded,
                    listOf(
                        WorkspaceMenuItem(
                            label = stringResource(mode.label),
                            icon = mode.icon,
                            enabled = enabled,
                        ) {
                            close()
                            switch()
                        },
                    ),
                    close,
                )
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
