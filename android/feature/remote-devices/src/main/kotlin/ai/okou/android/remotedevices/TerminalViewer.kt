package ai.okou.android.remotedevices

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.SettingsChoiceRow
import ai.okou.android.SettingsSheet
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.remotedevices.R
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Icon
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import org.connectbot.terminal.ModifierManager
import org.connectbot.terminal.Terminal
import org.connectbot.terminal.TerminalEmulatorFactory
import org.connectbot.terminal.VTermKey

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ColumnScope.TerminalViewer(
    session: TerminalSession,
    onTerminal: (String) -> Unit,
    topBar: @Composable (String, @Composable RowScope.() -> Unit) -> Unit,
) {
    val state by session.state.collectAsStateWithLifecycle()
    val screen = state.screen
    val shells = state.shells
    val controlling = state.control != null && !state.pending
    var panel by remember { mutableStateOf(false) }
    var confirmEnd by remember(screen) { mutableStateOf(false) }
    var keyboard by remember(state.control) { mutableStateOf(false) }
    val choosing = screen == null && shells != null && !state.pending
    LaunchedEffect(screen, choosing) {
        if (screen != null) onTerminal(screen.id)
        if (choosing) panel = true
    }
    val status =
        when {
            state.unavailable -> R.string.computer_viewer_missing
            state.pending || (screen == null && !choosing) -> R.string.computer_viewer_connecting
            choosing -> R.string.computer_viewer_sessions
            controlling -> R.string.computer_viewer_control
            else -> R.string.computer_viewer_watching
        }
    topBar(stringResource(status)) {
        ViewerIcon(
            R.drawable.ic_keyboard,
            R.string.computer_viewer_keyboard,
            { keyboard = !keyboard },
            enabled = controlling,
        )
        ViewerIcon(
            R.drawable.ic_terminal,
            R.string.computer_viewer_sessions,
            { panel = true },
            enabled = shells != null && !state.pending,
        )
    }

    if (screen == null) {
        if (choosing) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                OkouActionButton(
                    stringResource(R.string.computer_viewer_sessions),
                    { panel = true },
                )
            }
        } else ViewerConnecting()
    } else {
        key(screen) {
            TerminalPane(
                session,
                screen,
                checkNotNull(state.size),
                controlling,
                keyboard,
                showKeyboard = { keyboard = it },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }
        if (!controlling) {
            OkouActionButton(
                stringResource(R.string.computer_viewer_take),
                onClick = session::take,
                enabled = !state.pending,
                modifier = Modifier.align(Alignment.CenterHorizontally).padding(vertical = 4.dp),
            )
        }
    }
    if (panel) {
        SettingsSheet(
            title = stringResource(R.string.computer_viewer_sessions),
            secure = true,
            onDismiss = { panel = false },
        ) {
            if (state.unavailable) {
                Text(
                    stringResource(R.string.computer_viewer_missing),
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }
            shells.orEmpty().forEachIndexed { index, shell ->
                key(shell.id) {
                    SettingsChoiceRow(
                        label =
                            shell.title
                                ?: stringResource(R.string.computer_viewer_shell, index + 1),
                        selected = screen?.id == shell.id,
                        enabled = !state.pending,
                        onClick = {
                            panel = false
                            session.attach(shell.id)
                        },
                    )
                }
            }
            FlowRow(
                Modifier.fillMaxWidth().padding(top = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OkouActionButton(
                    stringResource(R.string.computer_viewer_new),
                    onClick = {
                        panel = false
                        session.create()
                    },
                    enabled = !state.pending && shells.orEmpty().size < 16,
                    leadingIcon = {
                        Icon(painterResource(UiR.drawable.okou_ic_add), null, Modifier.size(18.dp))
                    },
                )
                if (screen != null) {
                    OkouActionButton(
                        stringResource(R.string.computer_viewer_end),
                        onClick = {
                            panel = false
                            confirmEnd = true
                        },
                        enabled = !state.pending,
                        treatment = OkouActionTreatment.Text,
                        destructive = true,
                    )
                }
            }
        }
    }

    if (confirmEnd && screen != null) {
        val index = shells.orEmpty().indexOfFirst { it.id == screen.id }
        val name =
            shells?.getOrNull(index)?.title
                ?: if (index >= 0) stringResource(R.string.computer_viewer_shell, index + 1)
                else stringResource(R.string.computer_viewer_terminal)
        OkouConfirmationDialog(
            title = stringResource(R.string.computer_viewer_end_title, name),
            confirm = stringResource(R.string.computer_viewer_end),
            onDismiss = { confirmEnd = false },
            onConfirm = {
                confirmEnd = false
                session.end(screen.id)
            },
            destructive = true,
            secure = true,
        ) {
            Text(stringResource(R.string.computer_viewer_end_body))
        }
    }
}

// libvterm's VTERM_MOD_CTRL bit for TerminalEmulator.dispatchKey.
private const val VTermCtrl = 4

private class TerminalModifiers : ModifierManager {
    var ctrl by mutableStateOf(false)

    override fun isCtrlActive() = ctrl

    override fun isAltActive() = false

    override fun isShiftActive() = false

    override fun clearTransients() {
        ctrl = false
    }
}

@Composable
private fun ColumnScope.TerminalPane(
    session: TerminalSession,
    screen: TerminalScreen,
    size: TerminalSize,
    controlling: Boolean,
    keyboard: Boolean,
    showKeyboard: (Boolean) -> Unit,
    modifier: Modifier,
) {
    val modifiers = remember { TerminalModifiers() }
    val emulator =
        remember(screen) {
            TerminalEmulatorFactory.create(
                initialRows = size.rows,
                initialCols = size.columns,
                onKeyboardInput = { session.input(screen, it.decodeToString()) },
                onResize = { session.resize(screen, it.rows, it.columns) },
            )
        }
    LaunchedEffect(screen) {
        try {
            withContext(Dispatchers.Default) {
                for (bytes in screen.output) emulator.writeInput(bytes)
                // Keep the native handle until its view has left composition.
                awaitCancellation()
            }
        } finally {
            emulator.close()
        }
    }
    LaunchedEffect(controlling) {
        if (!controlling) modifiers.clearTransients()
    }
    Terminal(
        terminalEmulator = emulator,
        modifier = modifier,
        initialFontSize = 14.sp,
        keyboardEnabled = controlling,
        showSoftKeyboard = keyboard,
        onTerminalTap = { if (controlling) showKeyboard(true) },
        onImeVisibilityChanged = { if (!it) showKeyboard(false) },
        modifierManager = modifiers,
        forcedSize = if (controlling) null else size.rows to size.columns,
    )
    if (controlling) {
        fun dispatch(key: Int) {
            emulator.dispatchKey(if (modifiers.ctrl) VTermCtrl else 0, key)
            modifiers.clearTransients()
        }

        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            OkouActionButton(
                "Ctrl",
                onClick = { modifiers.ctrl = !modifiers.ctrl },
                treatment =
                    if (modifiers.ctrl) OkouActionTreatment.Primary else OkouActionTreatment.Text,
            )
            Shortcut("Esc") { dispatch(VTermKey.ESCAPE) }
            Shortcut("Tab") { dispatch(VTermKey.TAB) }
            Shortcut("←") { dispatch(VTermKey.LEFT) }
            Shortcut("↑") { dispatch(VTermKey.UP) }
            Shortcut("↓") { dispatch(VTermKey.DOWN) }
            Shortcut("→") { dispatch(VTermKey.RIGHT) }
        }
    }
}

@Composable
internal fun Shortcut(label: String, onClick: () -> Unit) {
    OkouActionButton(label = label, onClick = onClick, treatment = OkouActionTreatment.Text)
}
