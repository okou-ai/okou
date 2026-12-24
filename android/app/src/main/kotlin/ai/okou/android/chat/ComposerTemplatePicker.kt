package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouSkeletonLine
import ai.okou.android.R
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsSection
import ai.okou.android.awaitUserDrag
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouValueRow
import ai.okou.android.designsystem.components.selectionandinput.OkouChoiceRow
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.retainLivePageContent
import ai.okou.android.state.ComposerOptionsPresentation
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect

@Composable
internal fun ComposerTemplatePicker(
    catalog: ComposerTemplateCatalog,
    search: ComposerSuggestionPickerState,
    returnId: String?,
    onFocusRestored: () -> Unit,
    select: (ComposerTemplate) -> Unit,
) {
    val active = LocalDestinationInteractive.current
    val builtins = retainLivePageContent(active, catalog.builtins)
    val workspace = retainLivePageContent(active, catalog.workspace)
    val query = search.committedQuery.trim()
    val choices =
        remember(builtins, workspace, query) {
            (workspace.items + builtins.items).filter {
                it.title.contains(query, ignoreCase = true) ||
                    it.owner?.contains(query, ignoreCase = true) == true
            }
        }
    val loading = builtins.loading || workspace.loading
    val skeleton = rememberPreparationSkeleton(loading && choices.isEmpty())
    KeepTemplatePosition(catalog, search, choices, workspace, builtins)
    ComposerSuggestionPickerLayout(
        search,
        stringResource(R.string.composer_template_search),
        "composer-template-search",
        minimumRowHeight = 72.dp,
    ) {
        SettingsGroup {
            LazyColumn(Modifier.fillMaxSize(), state = search.position) {
                if (workspace.failed)
                    item("workspace-error") {
                        TemplateStatus(R.string.composer_template_workspace_failed)
                    }
                if (builtins.failed)
                    item("builtin-error") {
                        TemplateStatus(R.string.composer_template_builtin_failed)
                    }
                if (skeleton)
                    items(3) {
                        OkouSkeletonLine(
                            72.dp,
                            Modifier.fillMaxWidth().padding(horizontal = OkouSpace.lg),
                        )
                    }
                if (choices.isEmpty() && !loading && !workspace.failed && !builtins.failed) {
                    item("empty") {
                        TemplateStatus(
                            if (query.isEmpty()) R.string.composer_template_empty
                            else R.string.composer_template_no_match,
                        )
                    }
                }
                itemsIndexed(choices, key = { _, item -> item.key }) { index, item ->
                    if (index > 0) SettingsDivider()
                    val kind =
                        when (item.kind) {
                            TemplateKind.Presentation -> R.string.visualization_presentation
                            TemplateKind.Website -> R.string.visualization_website
                            TemplateKind.Document -> R.string.composer_template_document
                            TemplateKind.Illustration -> R.string.composer_template_illustration
                            TemplateKind.Workflow -> R.string.chat_search_workflow_match
                        }
                    val source =
                        if (item.custom) R.string.composer_template_workspace
                        else R.string.composer_template_builtin
                    val modifier =
                        if (item.configurable && returnId == item.id) {
                            val input = LocalInputModeManager.current
                            val focus = remember { FocusRequester() }
                            LaunchedWhenInteractive(focus) {
                                focus.restoreFocusIfKeyboard(input)
                                onFocusRestored()
                            }
                            Modifier.focusRequester(focus)
                        } else Modifier
                    OkouValueRow(
                        title = item.title,
                        value = null,
                        onClick = { select(item) },
                        modifier = modifier,
                        enabled = !(if (item.custom) workspace else builtins).loading,
                        leading = {
                            SettingsIcon(
                                when (item.kind) {
                                    TemplateKind.Presentation -> UiR.drawable.okou_ic_slideshow
                                    TemplateKind.Document -> UiR.drawable.okou_ic_description
                                    TemplateKind.Website -> UiR.drawable.okou_ic_language
                                    TemplateKind.Illustration -> UiR.drawable.okou_ic_image
                                    TemplateKind.Workflow -> UiR.drawable.okou_ic_account_tree
                                },
                            )
                        },
                        detail =
                            listOfNotNull(stringResource(kind), stringResource(source), item.owner)
                                .joinToString(" · "),
                        showChevron = item.configurable,
                    )
                }
            }
        }
    }
}

private data class TemplateAnchor(val key: String, val offset: Int)

@Composable
private fun KeepTemplatePosition(
    catalog: ComposerTemplateCatalog,
    search: ComposerSuggestionPickerState,
    choices: List<ComposerTemplate>,
    workspace: TemplateList,
    builtins: TemplateList,
) {
    val position = search.position
    // The picker drops both catalogs on pause. A skeleton or the faster response can
    // clamp a saved index before the original template is available again.
    val pending = retain(catalog, search.committedQuery) { mutableStateOf<TemplateAnchor?>(null) }
    LifecycleResumeEffect(position, pending) {
        onPauseOrDispose {
            val first = position.layoutInfo.visibleItemsInfo.firstOrNull()
            val key = first?.key as? String
            if (key != null && position.canScrollBackward && pending.value == null) {
                pending.value = TemplateAnchor(key, position.firstVisibleItemScrollOffset)
            }
        }
    }
    val anchor = pending.value
    if (anchor != null) {
        LaunchedWhenInteractive(anchor) {
            position.awaitUserDrag()
            pending.value = null
        }
    }
    // LazyColumn follows the old first key even at the top when workspace results arrive late.
    val atStart = Snapshot.withoutReadObservation {
        position.firstVisibleItemIndex == 0 && position.firstVisibleItemScrollOffset == 0
    }
    LaunchedWhenInteractive(workspace, builtins, anchor) {
        if (position.isScrollInProgress) return@LaunchedWhenInteractive
        if (anchor == null) {
            if (atStart) position.requestScrollToItem(0)
        } else {
            val index = choices.indexOfFirst { it.key == anchor.key }
            if (index >= 0) {
                val notices = listOf(workspace, builtins).count { it.failed }
                position.requestScrollToItem(index + notices, anchor.offset)
            }
            if (index >= 0 || (!workspace.loading && !builtins.loading)) pending.value = null
        }
    }
}

@Composable
private fun TemplateStatus(label: Int) {
    Text(
        stringResource(label),
        modifier =
            Modifier.fillMaxWidth().padding(OkouSpace.lg).semantics {
                liveRegion = LiveRegionMode.Polite
            },
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
internal fun ComposerTemplateSettings(
    item: ComposerTemplate?,
    loading: Boolean,
    selection: ComposerOptionsPresentation,
    update: (ComposerOptionsPresentation) -> Unit,
) {
    if (item == null) {
        if (!loading) TemplateStatus(R.string.composer_template_unavailable)
        else if (rememberPreparationSkeleton(true)) OkouSkeletonLine(72.dp)
        return
    }
    Text(item.title, Modifier.padding(OkouSpace.lg), style = MaterialTheme.typography.titleMedium)
    SettingsSection(stringResource(R.string.visualization_format)) {
        SettingsGroup {
            Column(Modifier.selectableGroup()) {
                OkouChoiceRow(
                    stringResource(R.string.composer_template_html),
                    selected = !selection.pptx,
                    enabled = true,
                    onClick = {
                        update(selection.copy(pptx = false))
                    },
                )
                SettingsDivider(startInset = OkouListDefaults.DividerInset)
                OkouChoiceRow(
                    stringResource(R.string.composer_template_pptx),
                    selected = selection.pptx,
                    enabled = true,
                    onClick = {
                        update(selection.copy(pptx = true))
                    },
                )
            }
        }
    }
    if (item.themes.isNotEmpty()) {
        SettingsSection(stringResource(R.string.composer_template_theme)) {
            SettingsGroup {
                Column(Modifier.selectableGroup()) {
                    item.themes.forEachIndexed { index, theme ->
                        if (index > 0) SettingsDivider(startInset = OkouListDefaults.DividerInset)
                        val title =
                            theme.split('-').joinToString(" ") {
                                it.replaceFirstChar(Char::titlecase)
                            }
                        OkouChoiceRow(
                            title,
                            selected = (selection.theme ?: item.themes.first()) == theme,
                            enabled = true,
                            onClick = { update(selection.copy(theme = theme)) },
                        )
                    }
                }
            }
        }
    }
}
