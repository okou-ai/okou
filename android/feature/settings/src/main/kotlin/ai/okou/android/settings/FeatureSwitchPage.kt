package ai.okou.android.settings

import ai.okou.android.ContentEmpty
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.ObserveCommittedSearchInput
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouFilterChip
import ai.okou.android.SettingsChoicePanel
import ai.okou.android.SettingsChoiceRow
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.SettingsSection
import ai.okou.android.SettingsSwitchRow
import ai.okou.android.SettingsTrigger
import ai.okou.android.WithButtonFocusOutline
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.WorkspaceSearchInput
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.searchClearAction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun FeatureSwitchToolbar(
    model: FeatureSwitchSettings,
    workspace: String,
    enabled: Boolean,
) {
    val state by model.state.collectAsStateWithLifecycle()
    val inputMode = LocalInputModeManager.current
    val moreFocus = remember(model) { FocusRequester() }
    var confirm by remember(model) { mutableStateOf(false) }
    var restoreMoreFocus by remember(model) { mutableStateOf(false) }
    var menuDismissToken by remember(model) { mutableIntStateOf(0) }
    val canChange = enabled && state.catalog.value != null && state.pending == null
    LaunchedWhenInteractive(restoreMoreFocus, confirm) {
        if (!restoreMoreFocus || confirm) return@LaunchedWhenInteractive
        restoreMoreFocus = false
        if (inputMode.inputMode == InputMode.Keyboard) moreFocus.requestFocus()
    }
    Box {
        key(model) {
            SettingsMenuTrigger(
                dismissToken = menuDismissToken,
                menu = { expanded, dismiss ->
                    WorkspaceMenu(
                        expanded = expanded,
                        items =
                            if (!expanded) emptyList()
                            else
                                listOf(
                                    WorkspaceMenuItem(
                                        stringResource(R.string.settings_feature_switches_reset),
                                        enabled = canChange,
                                    ) {
                                        restoreMoreFocus = inputMode.inputMode == InputMode.Keyboard
                                        menuDismissToken++
                                        dismiss()
                                        confirm = true
                                    },
                                ),
                        close = dismiss,
                    )
                },
            ) { trigger, open ->
                WithButtonFocusOutline(MaterialTheme.colorScheme.onSurface) {
                    IconButton(onClick = open, modifier = trigger.focusRequester(moreFocus)) {
                        Icon(
                            painterResource(UiR.drawable.okou_ic_more_horiz),
                            stringResource(UiR.string.chat_more_actions),
                        )
                    }
                }
            }
        }
    }
    if (confirm) {
        OkouConfirmationDialog(
            stringResource(R.string.settings_feature_switches_reset_title),
            stringResource(R.string.settings_feature_switches_reset),
            onDismiss = { confirm = false },
            onConfirm = {
                confirm = false
                model.resetAll()
            },
            confirmEnabled = canChange,
        ) {
            Text(stringResource(R.string.settings_feature_switches_reset_body, workspace))
        }
    }
}

@Composable
fun FeatureSwitchPage(
    model: FeatureSwitchSettings,
    actionsEnabled: Boolean,
    viewportHeight: Dp,
) {
    val activated = rememberDestinationActivated(model)
    val active = rememberDestinationResumed()
    if (activated) {
        DisposableEffect(model) {
            model.show(foreground = active)
            onDispose { model.hide() }
        }
        DisposableEffect(model, active) {
            model.setForeground(active)
            onDispose { model.setForeground(false) }
        }
    }
    val state by model.state.collectAsStateWithLifecycle()
    FeatureSwitchContent(state, actionsEnabled, viewportHeight, model::toggle)
}

@Composable
fun FeatureSwitchContent(
    state: FeatureSwitchState,
    actionsEnabled: Boolean,
    viewportHeight: Dp,
    toggle: (String, Boolean) -> Unit,
) {
    val input = remember { TextFieldState() }
    val inputFocus = remember { FocusRequester() }
    var query by remember { mutableStateOf("") }
    var maintainer by remember { mutableStateOf<String?>(null) }
    var confirmDebugOff by remember { mutableStateOf(false) }
    ObserveCommittedSearchInput(input) { query = it }
    val catalog = state.catalog.value
    if (catalog == null) {
        if (state.catalog.initialFailure) SettingsReadError()
        else
            SettingsPlaceholder(
                visible = rememberContentPresentationSkeleton(state.catalog.initialReadStartedAt),
            )
        return
    }
    val maintainers = catalog.items.map { it.maintainer }.distinct().sorted()
    val selectedMaintainer = maintainer.takeIf { it in maintainers }
    val all = stringResource(R.string.settings_feature_switches_all_maintainers)
    val maintainerTitle = stringResource(R.string.settings_feature_switches_maintainer)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        WorkspaceSearchInput(
            input,
            stringResource(R.string.settings_feature_switches_search),
            onClear = searchClearAction(inputFocus) { input.clearText() },
            modifier = Modifier.focusRequester(inputFocus),
        )
        SettingsTrigger(
            content = { dismiss ->
                SettingsChoicePanel(
                    maintainerTitle,
                    dismiss,
                    selectedMaintainer ?: "",
                    { it.isEmpty() || it in maintainers },
                ) { focus ->
                    Column(
                        Modifier.fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .selectableGroup(),
                    ) {
                        SettingsChoiceRow(
                            all,
                            selectedMaintainer == null,
                            true,
                            {
                                maintainer = null
                                dismiss()
                            },
                            focus(""),
                        )
                        maintainers.forEach { owner ->
                            SettingsChoiceRow(
                                owner,
                                selectedMaintainer == owner,
                                true,
                                {
                                    maintainer = owner
                                    dismiss()
                                },
                                focus(owner),
                            )
                        }
                    }
                }
            },
        ) { modifier, open ->
            OkouFilterChip(
                selected = selectedMaintainer != null,
                onClick = open,
                label = {
                    Text(
                        stringResource(
                            R.string.settings_feature_switches_maintainer_value,
                            selectedMaintainer ?: all,
                        ),
                    )
                },
                modifier = modifier,
            )
        }
    }
    val needle = query.trim()
    val filtered =
        catalog.items.filter { item ->
            (selectedMaintainer == null || item.maintainer == selectedMaintainer) &&
                (item.key.contains(needle, ignoreCase = true) ||
                    item.description.contains(needle, ignoreCase = true) ||
                    item.maintainer.contains(needle, ignoreCase = true))
        }
    if (filtered.isEmpty()) {
        ContentEmpty(
            R.string.settings_feature_switches_empty,
            viewportHeight,
            illustrationLayout = ai.okou.android.ContentIllustrationLayout.Section,
        )
    }
    val canChange = actionsEnabled && state.pending == null
    for (stage in FeatureSwitchRolloutStage.entries) {
        val items = filtered.filter { it.rolloutStage == stage }.sortedBy { it.key.lowercase() }
        if (items.isEmpty()) continue
        SettingsSection(stringResource(stage.label())) {
            SettingsGroup {
                items.forEachIndexed { index, item ->
                    key(item.key) {
                        if (index > 0) HorizontalDivider()
                        val pending = state.pending as? FeatureSwitchChange.Toggle
                        SettingsSwitchRow(
                            item.key,
                            leading = {},
                            checked =
                                if (pending?.key == item.key) pending.enabled else item.enabled,
                            onCheckedChange =
                                if (canChange)
                                    { enabled ->
                                        if (item.key == "_debug" && !enabled) confirmDebugOff = true
                                        else toggle(item.key, enabled)
                                    }
                                else null,
                            supportingText = item.description,
                        )
                    }
                }
            }
        }
    }
    if (confirmDebugOff) {
        OkouConfirmationDialog(
            stringResource(R.string.settings_feature_switches_debug_off_title),
            stringResource(R.string.settings_feature_switches_debug_off),
            onDismiss = { confirmDebugOff = false },
            onConfirm = {
                confirmDebugOff = false
                toggle("_debug", false)
            },
            confirmEnabled = canChange,
        ) {
            Text(stringResource(R.string.settings_feature_switches_debug_off_body))
        }
    }
}

private fun FeatureSwitchRolloutStage.label(): Int =
    when (this) {
        FeatureSwitchRolloutStage.RELEASED -> R.string.settings_feature_switches_released
        FeatureSwitchRolloutStage.BETA -> R.string.settings_feature_switches_beta
        FeatureSwitchRolloutStage.ALPHA -> R.string.settings_feature_switches_alpha
        FeatureSwitchRolloutStage.INTERNAL -> R.string.settings_feature_switches_internal
    }
