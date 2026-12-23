package ai.okou.android.remotedevices

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsSheet
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.OkouFloatingControlDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouCheckRow
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.remotedevices.R
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.ui.text.font.FontWeight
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
    topBar: @Composable (String, @Composable RowScope.() -> Unit) -> Unit,
) {
    val state by session.state.collectAsStateWithLifecycle()
    val screen = state.screen
    val shells = state.shells
    val controlling = state.inputOwner != null
    var panel by remember { mutableStateOf(false) }
    var confirmEnd by remember(screen) { mutableStateOf(false) }
    var keyboard by remember(state.inputOwner) { mutableStateOf(false) }
    val choosing = state.choosing
    LaunchedEffect(choosing) { if (choosing) panel = true }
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
            R.drawable.okou_ic_keyboard,
            R.string.computer_viewer_keyboard,
            { keyboard = !keyboard },
            enabled = controlling,
        )
        ViewerIcon(
            UiR.drawable.okou_ic_terminal,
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
                    treatment = OkouActionTreatment.Outline,
                )
            }
        } else ViewerConnecting()
    } else {
        if (!controlling) {
            // iOS `terminalBanner`: above the terminal, the viewing state at the leading edge and
            // Take control at the trailing edge. Taking over is not a commit: the outline button.
            Row(
                Modifier.fillMaxWidth().padding(horizontal = OkouSpace.lg, vertical = OkouSpace.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
            ) {
                Text(
                    stringResource(R.string.computer_viewer_watching),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                )
                OkouActionButton(
                    stringResource(R.string.computer_viewer_take),
                    onClick = session::take,
                    enabled = !state.pending,
                    treatment = OkouActionTreatment.Outline,
                )
            }
        }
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
    }
    if (panel) {
        SettingsSheet(
            title = stringResource(R.string.computer_viewer_sessions),
            secure = true,
            onDismiss = { panel = false },
        ) {
            if (state.unavailable) {
                // A status, not a failed action: quiet, never red.
                Text(
                    stringResource(R.string.computer_viewer_missing),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = OkouSpace.sm),
                )
            }
            if (!shells.isNullOrEmpty()) {
                SettingsGroup {
                    Column(Modifier.selectableGroup()) {
                        shells.orEmpty().forEachIndexed { index, shell ->
                            key(shell.id) {
                                if (index > 0) {
                                    SettingsDivider(startInset = OkouListDefaults.DividerInset)
                                }
                                OkouCheckRow(
                                    title = shell.label(index),
                                    selected = screen?.id == shell.id,
                                    enabled = !state.pending,
                                    onClick = {
                                        panel = false
                                        session.attach(shell.id)
                                    },
                                )
                            }
                        }
                    }
                }
            }
            FlowRow(
                Modifier.fillMaxWidth().padding(top = OkouSpace.md),
                horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
            ) {
                OkouActionButton(
                    stringResource(R.string.computer_viewer_new),
                    onClick = {
                        panel = false
                        session.create()
                    },
                    enabled = !state.pending && shells.orEmpty().size < 16,
                    treatment = OkouActionTreatment.Outline,
                    leadingIcon = {
                        Icon(
                            painterResource(UiR.drawable.okou_ic_add),
                            null,
                            Modifier.size(OkouIconSize.inline),
                        )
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
            shells?.getOrNull(index)?.label(index)
                ?: stringResource(R.string.computer_viewer_terminal)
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

@Composable
private fun Shell.label(index: Int): String =
    title ?: stringResource(R.string.computer_viewer_shell, index + 1)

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

        ViewerKeyStrip {
            Shortcut("Ctrl", latched = modifiers.ctrl) { modifiers.ctrl = !modifiers.ctrl }
            Shortcut("Esc") { dispatch(VTermKey.ESCAPE) }
            Shortcut("Tab") { dispatch(VTermKey.TAB) }
            Shortcut("←") { dispatch(VTermKey.LEFT) }
            Shortcut("↑") { dispatch(VTermKey.UP) }
            Shortcut("↓") { dispatch(VTermKey.DOWN) }
            Shortcut("→") { dispatch(VTermKey.RIGHT) }
        }
    }
}

/** The keyboard's shortcut keys in one sideways-scrolling row, as the iOS key accessory. */
@Composable
internal fun ViewerKeyStrip(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = OkouSpace.sm, vertical = OkouSpace.xs),
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.xs),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

/**
 * A shortcut key, as iOS draws it: a subheadline-medium label on a nested-fill key at the small
 * radius, 48 dp square at least, as a themed Material button. The fill alone barely shows on the
 * session's dark ground, so every key carries a 1 dp edge. A latching key such as Ctrl takes the
 * pressed fill and a stronger edge while it is [latched], never the amber of a commit.
 */
@Composable
internal fun Shortcut(label: String, latched: Boolean = false, onClick: () -> Unit) {
    val okou = LocalOkouColors.current
    Button(
        onClick = onClick,
        modifier =
            Modifier.heightIn(min = OkouControl.minimumTarget)
                .widthIn(min = OkouControl.minimumTarget),
        shape = MaterialTheme.shapes.small,
        colors =
            ButtonDefaults.buttonColors(
                containerColor = if (latched) okou.fillPressed else okou.tokens.nestedFill,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ),
        border =
            if (latched) BorderStroke(OkouSpace.one, MaterialTheme.colorScheme.outline)
            else OkouFloatingControlDefaults.edge,
        contentPadding = PaddingValues(horizontal = OkouSpace.sm),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            maxLines = 1,
        )
    }
}
