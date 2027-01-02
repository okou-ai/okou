package ai.okou.android.settings

import ai.okou.android.ContentEmpty
import ai.okou.android.ContentIllustrationLayout
import ai.okou.android.LazySettingsPage
import ai.okou.android.ObserveCommittedSearchInput
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouFilterChip
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.SettingsSection
import ai.okou.android.SettingsSwitchRow
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.WorkspaceSearchInput
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouGroupedItem
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouSectionHeader
import ai.okou.android.feature.settings.R
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.searchClearAction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

object SwitchProbe {
    var position: () -> String = { "" }
    lateinit var input: TextFieldState
    lateinit var choose: (String?) -> Unit
    @Volatile var drawn = ""

    fun mark(value: String) {
        android.os.Trace.beginSection("row:$value")
        drawn = value
        android.os.Trace.endSection()
    }
}

private inline fun <T> measured(label: String, block: () -> T): T {
    android.os.Trace.beginSection("projection:$label")
    return try {
        block()
    } finally {
        android.os.Trace.endSection()
    }
}

@Composable
fun FeatureSwitchToolbar(
    model: FeatureSwitchSettings,
    workspace: String,
    enabled: Boolean,
) {
    val state by model.state.collectAsStateWithLifecycle()
    var confirm by remember(model) { mutableStateOf(false) }
    val canChange = enabled && state.catalog.value != null && state.pending == null
    Box {
        key(model) {
            SettingsMenuTrigger(
                holdFocusReturn = confirm,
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
                                        destructive = true,
                                    ) {
                                        dismiss()
                                        confirm = true
                                    },
                                ),
                        close = dismiss,
                    )
                },
            ) { trigger, open ->
                IconButton(onClick = open, modifier = trigger) {
                    Icon(
                        painterResource(UiR.drawable.okou_ic_more_vert),
                        stringResource(UiR.string.chat_more_actions),
                    )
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
            // Clearing every override cannot be undone: a destructive verb, as iOS confirms it.
            destructive = true,
        ) {
            Text(stringResource(R.string.settings_feature_switches_reset_body, workspace))
        }
    }
}

@Composable
fun FeatureSwitchPage(
    model: FeatureSwitchSettings?,
    actionsEnabled: Boolean,
    progress: @Composable () -> Unit = {},
    startupReadFailed: Boolean = false,
) {
    val activated = rememberDestinationActivated(model)
    val active = rememberDestinationResumed()
    if (activated && model != null) {
        DisposableEffect(model) {
            model.show(foreground = active)
            onDispose { model.hide() }
        }
        DisposableEffect(model, active) {
            model.setForeground(active)
            onDispose { model.setForeground(false) }
        }
    }
    val state =
        model?.state?.collectAsStateWithLifecycle()?.value ?: remember { FeatureSwitchState() }
    FeatureSwitchContent(state, actionsEnabled, progress, startupReadFailed) { key, enabled ->
        model?.toggle(key, enabled)
    }
}

@Composable
fun FeatureSwitchContent(
    state: FeatureSwitchState,
    actionsEnabled: Boolean,
    progress: @Composable () -> Unit = {},
    startupReadFailed: Boolean = false,
    toggle: (String, Boolean) -> Unit,
) {
    val input = remember { TextFieldState() }
    var query by remember { mutableStateOf("") }
    var maintainer by remember { mutableStateOf<String?>(null) }
    var confirmDebugOff by remember { mutableStateOf(false) }
    SwitchProbe.input = input
    SwitchProbe.choose = { maintainer = it }
    ObserveCommittedSearchInput(input) { query = it }
    val catalog = state.catalog.value
    val maintainers =
        remember(catalog) {
            measured("maintainers") {
                catalog?.items.orEmpty().map { it.maintainer }.distinct().sorted()
            }
        }
    val selectedMaintainer = maintainer.takeIf { it in maintainers }
    val needle = query.trim()
    val sections =
        remember(catalog, needle, selectedMaintainer) {
            measured("sections") {
                catalog
                    ?.items
                    .orEmpty()
                    .filter { item ->
                        (selectedMaintainer == null || item.maintainer == selectedMaintainer) &&
                            (item.key.contains(needle, ignoreCase = true) ||
                                item.description.contains(needle, ignoreCase = true) ||
                                item.maintainer.contains(needle, ignoreCase = true))
                    }
                    .groupBy { it.rolloutStage }
                    .mapValues { (_, rows) -> rows.sortedBy { it.key.lowercase() } }
            }
        }
    val failed = startupReadFailed || state.catalog.initialFailure
    val skeleton =
        catalog == null &&
            !failed &&
            rememberContentPresentationSkeleton(
                state.catalog.initialReadStartedAt,
                preparing = true,
                readScope = Unit,
            )
    val canChange = actionsEnabled && state.pending == null
    val pending = state.pending as? FeatureSwitchChange.Toggle
    val scroll = rememberLazyListState()
    SwitchProbe.position = {
        scroll.firstVisibleItemIndex.toString() + "/" + scroll.firstVisibleItemScrollOffset
    }
    LazySettingsPage(scroll, progress = progress) { viewportHeight ->
        item(key = "controls") {
            FeatureSwitchFilters(input, catalog != null, maintainers, selectedMaintainer) {
                maintainer = it
            }
        }
        if (sections.isEmpty()) {
            item(key = "status") {
                Box(Modifier.padding(top = 24.dp)) {
                    when {
                        catalog != null ->
                            ContentEmpty(
                                R.string.settings_feature_switches_empty,
                                viewportHeight,
                                illustrationLayout = ContentIllustrationLayout.Section,
                            )
                        failed -> SettingsReadError()
                        skeleton ->
                            Box(Modifier.testTag("feature-switches-skeleton")) {
                                SettingsSection(title = null) {
                                    SettingsSwitchGroupPlaceholder(leading = false)
                                }
                            }
                    }
                }
            }
        }
        for (stage in FeatureSwitchRolloutStage.entries) {
            val rows = sections[stage] ?: continue
            item(key = stage, contentType = "stage") {
                OkouSectionHeader(
                    stringResource(stage.label()),
                    Modifier.padding(top = 24.dp, bottom = OkouListDefaults.HeaderSpacing),
                )
            }
            itemsIndexed(
                rows,
                key = { _, item -> "switch:${item.key}" },
                contentType = { _, _ -> "switch" },
            ) { index, item ->
                OkouGroupedItem(index, rows.size) {
                    SettingsSwitchRow(
                        item.key,
                        leading = null,
                        checked = if (pending?.key == item.key) pending.enabled else item.enabled,
                        onCheckedChange =
                            if (canChange)
                                { enabled ->
                                    if (item.key == "_debug" && !enabled) confirmDebugOff = true
                                    else toggle(item.key, enabled)
                                }
                            else null,
                        modifier =
                            if (item.key == "sample_000") {
                                val label =
                                    "$query/${selectedMaintainer ?: "any"}/${state.pending != null}"
                                Modifier.drawWithContent {
                                    drawContent()
                                    SwitchProbe.mark(label)
                                }
                            } else Modifier,
                        supportingText = item.description,
                    )
                }
            }
        }
    }
    if (confirmDebugOff && catalog != null) {
        OkouConfirmationDialog(
            stringResource(R.string.settings_feature_switches_debug_off_title),
            stringResource(R.string.settings_feature_switches_debug_off),
            destructive = true,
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

@Composable
private fun FeatureSwitchFilters(
    input: TextFieldState,
    enabled: Boolean,
    maintainers: List<String>,
    selectedMaintainer: String?,
    onSelect: (String?) -> Unit,
) {
    val inputFocus = remember { FocusRequester() }
    val all = stringResource(R.string.settings_feature_switches_all_maintainers)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        WorkspaceSearchInput(
            input,
            stringResource(R.string.settings_feature_switches_search),
            onClear = searchClearAction(inputFocus) { input.clearText() },
            modifier = Modifier.focusRequester(inputFocus),
            enabled = enabled,
        )
        // A filter chip opening a themed menu of maintainers, the selected one checked.
        Box {
            SettingsMenuTrigger(
                enabled = enabled,
                menu = { expanded, dismiss ->
                    WorkspaceMenu(
                        expanded = expanded,
                        items =
                            if (!expanded) emptyList()
                            else
                                listOf(
                                    WorkspaceMenuItem(
                                        all,
                                        selected = selectedMaintainer == null,
                                        key = "",
                                    ) {
                                        onSelect(null)
                                        dismiss()
                                    },
                                ) +
                                    maintainers.map { owner ->
                                        WorkspaceMenuItem(
                                            owner,
                                            selected = selectedMaintainer == owner,
                                            key = owner,
                                        ) {
                                            onSelect(owner)
                                            dismiss()
                                        }
                                    },
                        close = dismiss,
                        showSelectedOnOpen = true,
                    )
                },
            ) { modifier, open ->
                OkouFilterChip(
                    selected = selectedMaintainer != null,
                    enabled = enabled,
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
                    grouped = true,
                )
            }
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

@Composable
fun EagerFeatureSwitchContent(
    state: FeatureSwitchState,
    actionsEnabled: Boolean,
    viewportHeight: Dp,
    startupReadFailed: Boolean = false,
    toggle: (String, Boolean) -> Unit,
) {
    val input = remember { TextFieldState() }
    val inputFocus = remember { FocusRequester() }
    var query by remember { mutableStateOf("") }
    var maintainer by remember { mutableStateOf<String?>(null) }
    var confirmDebugOff by remember { mutableStateOf(false) }
    SwitchProbe.input = input
    SwitchProbe.choose = { maintainer = it }
    ObserveCommittedSearchInput(input) { query = it }
    val catalog = state.catalog.value
    val maintainers =
        measured("maintainers") {
            catalog?.items.orEmpty().map { it.maintainer }.distinct().sorted()
        }
    val selectedMaintainer = maintainer.takeIf { it in maintainers }
    val all = stringResource(R.string.settings_feature_switches_all_maintainers)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        WorkspaceSearchInput(
            input,
            stringResource(R.string.settings_feature_switches_search),
            onClear = searchClearAction(inputFocus) { input.clearText() },
            modifier = Modifier.focusRequester(inputFocus),
            enabled = catalog != null,
        )
        // A filter chip opening a themed menu of maintainers, the selected one checked.
        Box {
            SettingsMenuTrigger(
                enabled = catalog != null,
                menu = { expanded, dismiss ->
                    WorkspaceMenu(
                        expanded = expanded,
                        items =
                            listOf(
                                WorkspaceMenuItem(
                                    all,
                                    selected = selectedMaintainer == null,
                                    key = "",
                                ) {
                                    maintainer = null
                                    dismiss()
                                },
                            ) +
                                maintainers.map { owner ->
                                    WorkspaceMenuItem(
                                        owner,
                                        selected = selectedMaintainer == owner,
                                        key = owner,
                                    ) {
                                        maintainer = owner
                                        dismiss()
                                    }
                                },
                        close = dismiss,
                        showSelectedOnOpen = true,
                    )
                },
            ) { modifier, open ->
                OkouFilterChip(
                    selected = selectedMaintainer != null,
                    enabled = catalog != null,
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
                    grouped = true,
                )
            }
        }
    }
    if (catalog == null) {
        if (startupReadFailed || state.catalog.initialFailure) SettingsReadError()
        else if (
            rememberContentPresentationSkeleton(
                state.catalog.initialReadStartedAt,
                preparing = true,
                readScope = Unit,
            )
        ) {
            Box(Modifier.testTag("feature-switches-skeleton")) {
                SettingsSection(title = null) {
                    SettingsSwitchGroupPlaceholder(leading = false)
                }
            }
        }
        return
    }
    val needle = query.trim()
    val filtered =
        measured("filter") {
            catalog.items.filter { item ->
                (selectedMaintainer == null || item.maintainer == selectedMaintainer) &&
                    (item.key.contains(needle, ignoreCase = true) ||
                        item.description.contains(needle, ignoreCase = true) ||
                        item.maintainer.contains(needle, ignoreCase = true))
            }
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
        val items =
            measured("order") {
                filtered.filter { it.rolloutStage == stage }.sortedBy { it.key.lowercase() }
            }
        if (items.isEmpty()) continue
        SettingsSection(stringResource(stage.label())) {
            SettingsGroup {
                items.forEachIndexed { index, item ->
                    key(item.key) {
                        if (index > 0) SettingsDivider(startInset = OkouListDefaults.DividerInset)
                        val pending = state.pending as? FeatureSwitchChange.Toggle
                        SettingsSwitchRow(
                            item.key,
                            leading = null,
                            checked =
                                if (pending?.key == item.key) pending.enabled else item.enabled,
                            onCheckedChange =
                                if (canChange)
                                    { enabled ->
                                        if (item.key == "_debug" && !enabled) confirmDebugOff = true
                                        else toggle(item.key, enabled)
                                    }
                                else null,
                            modifier =
                                if (item.key == "sample_000") {
                                    val label =
                                        "$query/${selectedMaintainer ?: "any"}/${state.pending != null}"
                                    Modifier.drawWithContent {
                                        drawContent()
                                        SwitchProbe.mark(label)
                                    }
                                } else Modifier,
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
            destructive = true,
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
