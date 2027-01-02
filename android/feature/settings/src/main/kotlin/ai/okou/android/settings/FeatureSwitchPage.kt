package ai.okou.android.settings

import ai.okou.android.ContentEmpty
import ai.okou.android.ContentIllustrationLayout
import ai.okou.android.LazySettingsPage
import ai.okou.android.ObserveCommittedSearchInput
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouFilterChip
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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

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
    ObserveCommittedSearchInput(input) { query = it }
    val catalog = state.catalog.value
    val maintainers =
        remember(catalog) {
            catalog?.items.orEmpty().map { it.maintainer }.distinct().sorted()
        }
    val selectedMaintainer = maintainer.takeIf { it in maintainers }
    val needle = query.trim()
    val sections =
        remember(catalog, needle, selectedMaintainer) {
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
                .toSortedMap()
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
    val list = rememberLazyListState()
    SideEffect(catalog) { list.keepVisibleSwitch(sections) }
    LazySettingsPage(list, progress = progress) { viewportHeight ->
        item {
            FeatureSwitchFilters(input, catalog != null, maintainers, selectedMaintainer) {
                maintainer = it
            }
        }
        if (sections.isEmpty()) {
            item {
                Box(Modifier.padding(top = 24.dp)) {
                    when {
                        catalog != null ->
                            ContentEmpty(
                                R.string.settings_feature_switches_empty,
                                viewportHeight(),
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
        for ((stage, rows) in sections) {
            item(key = stage, contentType = "stage") {
                OkouSectionHeader(
                    stringResource(stage.label()),
                    Modifier.padding(top = 24.dp, bottom = OkouListDefaults.HeaderSpacing),
                )
            }
            itemsIndexed(
                rows,
                key = { _, item -> item.key },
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

// A lazy list anchors the first item, which may be the stage heading. An insertion just
// below that heading should keep the first switch at its old offset.
private fun LazyListState.keepVisibleSwitch(
    sections: Map<FeatureSwitchRolloutStage, List<LabFeatureSwitch>>,
) {
    val first = firstVisibleItemIndex
    if (first == 0 || isScrollInProgress) return
    val anchor =
        layoutInfo.visibleItemsInfo.firstOrNull { it.index >= first && it.contentType == "switch" }
            ?: return
    var start = 2 // Controls and the first heading.
    for (rows in sections.values) {
        val row = rows.indexOfFirst { it.key == anchor.key }
        if (row >= 0) {
            if (start + row != anchor.index) requestScrollToItem(start + row, -anchor.offset)
            return
        }
        start += rows.size + 1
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
