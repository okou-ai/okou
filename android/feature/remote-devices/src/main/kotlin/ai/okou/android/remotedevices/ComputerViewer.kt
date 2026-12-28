package ai.okou.android.remotedevices

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.SettingsModal
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.selectionandinput.OkouSegment
import ai.okou.android.designsystem.components.selectionandinput.OkouSegmentControl
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.remotedevices.R
import ai.okou.android.okouActionSkeleton
import ai.okou.android.pageBottomInset
import ai.okou.android.pageGround
import ai.okou.android.rememberDestinationResumed
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.core.view.SoftwareKeyboardControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val ComputerMode.label: Int
    @StringRes
    get() =
        if (this == ComputerMode.Desktop) R.string.computer_viewer_desktop
        else R.string.computer_viewer_terminal

private val ComputerMode.icon: Int
    @DrawableRes
    get() =
        if (this == ComputerMode.Desktop) R.drawable.okou_ic_desktop_windows
        else UiR.drawable.okou_ic_terminal

/** The sessions the computer offers now. While its first check runs they are listed but wait. */
internal fun RemoteDeviceDirectoryUiState.offeredSessions(
    device: RemoteDeviceItem,
): List<ComputerMode> =
    ComputerMode.entries.filter { mode ->
        sessionHost(device, mode) != null ||
            (mode.supportedBy(device) &&
                device.connections.any {
                    mode.supportedBy(it) &&
                        (presenceByHostId[it.id]?.state ?: RemoteDeviceHostLiveState.Checking) ==
                            RemoteDeviceHostLiveState.Checking
                })
    }

/**
 * iOS `ComputerActions`: Desktop and Terminal share the card's width, stacked at large font sizes.
 * Desktop is filled in ink and Terminal in the neutral fill. A computer that offers neither draws
 * nothing.
 */
@Composable
internal fun ComputerSessionActions(
    device: RemoteDeviceItem,
    state: RemoteDeviceDirectoryUiState,
    onOpen: (ComputerMode) -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val modes = state.offeredSessions(device)
    if (modes.isEmpty()) return
    val ready = enabled && LocalDestinationInteractive.current && rememberDestinationResumed()
    ComputerSessionLayout(modifier) { button ->
        modes.forEach { mode ->
            ComputerModeButton(
                mode = mode,
                enabled = ready && state.sessionHost(device, mode) != null,
                onClick = { onOpen(mode) },
                modifier = button,
            )
        }
    }
}

@Composable
internal fun ComputerSessionSkeleton() {
    ComputerSessionLayout(Modifier.clearAndSetSemantics {}) { button ->
        val placeholder = button.okouActionSkeleton(OkouRadius.control)
        for (mode in ComputerMode.entries) {
            ComputerModeButton(mode, enabled = false, onClick = {}, modifier = placeholder)
        }
    }
}

@Composable
private fun ComputerSessionLayout(
    modifier: Modifier,
    content: @Composable (Modifier) -> Unit,
) {
    val layout = Modifier.testTag("computer-session-actions").then(modifier).fillMaxWidth()
    if (LocalDensity.current.fontScale > 1.3f) {
        Column(
            layout,
            verticalArrangement = Arrangement.spacedBy(OkouSpace.sm),
        ) {
            content(Modifier.fillMaxWidth())
        }
    } else {
        Row(
            layout,
            horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
        ) {
            content(Modifier.weight(1f))
        }
    }
}

/** Shows the active remote session owned by [model] over the workspace. */
@Composable
fun ComputerSessionHost(model: RemoteDeviceDirectoryModel) {
    val sessions = model.viewer
    val page = key(model) { sessions.page.collectAsStateWithLifecycle().value } ?: return
    val state = key(model) { model.uiState.collectAsStateWithLifecycle().value }
    val resumed = rememberDestinationResumed()
    val attempt = page.attempt
    val mode = attempt.mode
    val device = state.deviceById(attempt.deviceId)
    if (device == null || !mode.supportedBy(device)) {
        LaunchedEffect(sessions, attempt) { sessions.retire(attempt) }
        return
    }
    val modes = ComputerMode.entries.filter { it.supportedBy(device) }
    val alternate = modes.firstOrNull { it != mode }
    key(attempt) {
        SettingsModal(
            onDismiss = sessions::close,
            onBack = sessions::back,
            fullScreen = true,
            secure = true,
            // iOS draws the remote session dark whatever the system appearance.
            forceDark = true,
            pageOwnsGround = true,
        ) {
            ComputerViewer(
                model,
                device,
                sessions,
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
    // iOS `ComputerSessionView` header: the computer's name over the session status, the session
    // tools at the trailing edge, and the Desktop / Terminal switch as a segmented control below.
    val topBar: @Composable (String, @Composable RowScope.() -> Unit) -> Unit = { status, actions ->
        val imeVisible = WindowInsets.isImeVisible
        val view = LocalView.current
        WorkspaceDetailTopBar(
            title = device.displayName,
            titleStyle = MaterialTheme.typography.titleMedium,
            onBack = {
                // Termlib owns a native editor, so target the viewer window for both input paths.
                if (imeVisible) SoftwareKeyboardControllerCompat(view).hide() else viewer.back()
            },
            subtitle =
                status.takeIf(String::isNotBlank)?.let {
                    {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
            showDivider = alternate == null,
            actions = {
                actions()
                // The mode switch is the segmented control below, not a menu item.
                ViewerMenu(
                    switch = null,
                    (session as? DesktopSession)?.takeIf { active != null },
                    onResolution = {
                        viewer.open(device.id, ComputerMode.Desktop, attempt.origin, it)
                    },
                )
            },
        )
        if (alternate != null) {
            OkouSegmentControl(
                options =
                    ComputerMode.entries
                        .filter { it == mode || it == alternate }
                        .map {
                            OkouSegment(
                                it,
                                stringResource(it.label),
                                enabled = it == mode || canSwitch,
                            )
                        },
                selection = mode,
                onSelect = { if (it != mode) viewer.open(device.id, it, attempt.origin) },
                modifier = Modifier.padding(horizontal = OkouSpace.lg, vertical = OkouSpace.sm),
            )
        }
    }
    // As on iOS, the session stands on the dark page ground, which runs behind the system bars
    // around the picture or terminal.
    Column(
        Modifier.fillMaxSize().pageGround(MaterialTheme.colorScheme.background).pageBottomInset(),
    ) {
        if (page is ComputerViewerState.Recovery) {
            topBar("") {}
            ViewerError(
                page,
                resumed,
                resetResolution =
                    if (
                        mode == ComputerMode.Desktop &&
                            attempt.desktop.resolution != CaptureLimit.FullHd
                    )
                        ({ viewer.open(device.id, mode, attempt.origin, CaptureLimit.FullHd) })
                    else null,
            ) {
                viewer.open(device.id, mode, attempt.origin)
            }
            return@Column
        }

        val context = LocalContext.current.applicationContext
        LaunchedEffect(attempt) {
            viewer.connect(attempt) { acquired ->
                model.withSession(
                    attempt = attempt,
                    session = session,
                    onHost = acquired,
                    prepareTransport = {
                        withContext(Dispatchers.IO) { NodeTransport.install(context) }
                    },
                )
            }
        }
        when (session) {
            is TerminalSession -> TerminalViewer(session, topBar)
            is DesktopSession -> {
                val request = session.handoff.collectAsStateWithLifecycle().value
                if (request != null) {
                    OkouConfirmationDialog(
                        title = stringResource(R.string.computer_viewer_take_over),
                        confirm = stringResource(R.string.computer_viewer_take_over),
                        onDismiss = { viewer.retire(attempt) },
                        onConfirm = { request.confirmed.complete(Unit) },
                        secure = true,
                    ) {
                        Text(
                            stringResource(
                                R.string.computer_viewer_handoff,
                                stringResource(request.owner.label),
                                device.displayName,
                            ),
                        )
                    }
                }
                DesktopViewer(session, active?.fullscreen == true, viewer::toggleFullscreen, topBar)
            }
        }
    }
}

private val DesktopController.label: Int
    @StringRes
    get() =
        when (this) {
            DesktopController.Mac -> R.string.computers_setup_mac
            DesktopController.Phone -> R.string.computer_viewer_iphone
            DesktopController.Tablet -> R.string.computer_viewer_ipad
            DesktopController.Browser -> R.string.computer_viewer_browser
            DesktopController.Android -> R.string.computer_viewer_android
            DesktopController.Other -> R.string.computer_viewer_other_device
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
    page: ComputerViewerState.Recovery,
    enabled: Boolean,
    resetResolution: (() -> Unit)?,
    reconnect: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(OkouSpace.xl),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.md, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            if (page.replacedBy != null)
                stringResource(
                    R.string.computer_viewer_replaced,
                    stringResource(page.replacedBy.label),
                )
            else stringResource(page.reason.label),
            style = MaterialTheme.typography.bodyLarge,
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

/** A quiet spinner where the session will appear; over the remote picture it takes [color]. */
@Composable
internal fun ViewerConnecting(color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        // iOS `ProgressView()` at its regular size, tinted like the content around it.
        OkouCircularProgressIndicator(
            Modifier.size(OkouIconSize.standard),
            color = color,
            strokeWidth = OkouSpace.two,
        )
    }
}

/**
 * One session button: a borderless Material button at the control radius, with a 16 dp glyph 6 dp
 * before a subheadline-medium label (`onSurface` when filled, `floatingControl` otherwise).
 * Disabled reads at half opacity.
 */
@Composable
private fun ComputerModeButton(
    mode: ComputerMode,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val filled = mode == ComputerMode.Desktop
    val container = if (filled) colors.onSurface else LocalOkouColors.current.floatingControl
    val content = if (filled) colors.surface else colors.onSurface
    Button(
        onClick = onClick,
        modifier = modifier.heightIn(min = OkouControl.minimumTarget),
        enabled = enabled,
        shape = RoundedCornerShape(OkouRadius.control),
        colors =
            ButtonDefaults.buttonColors(
                containerColor = container,
                contentColor = content,
                disabledContainerColor = container.copy(alpha = 0.5f),
                disabledContentColor = content.copy(alpha = 0.5f),
            ),
        contentPadding = PaddingValues(horizontal = OkouSpace.md, vertical = OkouSpace.sm),
    ) {
        Icon(painterResource(mode.icon), null, Modifier.size(OkouIconSize.inline))
        Spacer(Modifier.width(OkouSpace.six))
        Text(
            stringResource(mode.label),
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            textAlign = TextAlign.Center,
        )
    }
}
