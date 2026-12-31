package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouSkeletonLine
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsSection
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouValueRow
import ai.okou.android.designsystem.components.selectionandinput.OkouChoiceRow
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.composer.R
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.retainLivePageContent
import ai.okou.android.state.ComposerOptionsPresentation
import ai.okou.android.workflowLabel
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect

internal data class TemplateAnchor(val key: String, val offset: Int)

internal class TemplateScrollRestoration : NestedScrollConnection {
    var pending: TemplateAnchor? = null

    // Keyboard and accessibility scrolling move the list without starting a drag.
    override fun onPostScroll(
        consumed: Offset,
        available: Offset,
        source: NestedScrollSource,
    ): Offset {
        if (source == NestedScrollSource.UserInput && consumed.y != 0f) pending = null
        return Offset.Zero
    }
}

internal class TemplatePickerState(
    val search: ComposerSuggestionPickerState,
    val restoration: TemplateScrollRestoration,
)

@Composable
internal fun rememberTemplatePickerState(catalog: ComposerTemplateCatalog): TemplatePickerState {
    val search = rememberComposerSuggestionPickerState()
    // The list leaves composition during configuration. Its row key must live with the search.
    val restoration = retain(catalog, search.committedQuery) { TemplateScrollRestoration() }
    return remember(search, restoration) { TemplatePickerState(search, restoration) }
}

@Composable
internal fun ComposerTemplatePicker(
    catalog: ComposerTemplateCatalog,
    picker: TemplatePickerState,
    returnId: String?,
    onFocusRestored: () -> Unit,
    select: (ComposerTemplate) -> Unit,
) {
    val search = picker.search
    val state = retainLivePageContent(LocalDestinationInteractive.current, catalog.state)
    val query = search.committedQuery.trim()
    val choices = remember(state, query) { state.matching(query) }
    val skeleton = rememberPreparationSkeleton(!state.complete && choices.isEmpty())
    KeepTemplatePosition(picker, choices, state)
    ComposerSuggestionPickerLayout(
        search,
        stringResource(R.string.composer_template_search),
        "composer-template-search",
        minimumRowHeight = 72.dp,
    ) {
        SettingsGroup {
            LazyColumn(
                Modifier.fillMaxSize().nestedScroll(picker.restoration),
                state = search.position,
            ) {
                if (state.workspace.failed)
                    item("workspace-error") {
                        TemplateStatus(R.string.composer_template_workspace_failed)
                    }
                if (state.builtins.failed)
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
                if (choices.isEmpty() && state.complete && state.failureCount == 0) {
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
                            TemplateKind.Workflow ->
                                workflowLabel(
                                    UiR.string.chat_search_workflow_match,
                                    UiR.string.chat_search_skill_match,
                                )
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
                        enabled = !state.sourceFor(item).loading,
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

@Composable
private fun KeepTemplatePosition(
    picker: TemplatePickerState,
    choices: List<ComposerTemplate>,
    state: TemplateCatalogState,
) {
    val position = picker.search.position
    val restoration = picker.restoration
    LifecycleResumeEffect(position, restoration) {
        onPauseOrDispose {
            val first = position.layoutInfo.visibleItemsInfo.firstOrNull()
            val key = first?.key as? String
            if (key != null && position.canScrollBackward && restoration.pending == null) {
                restoration.pending = TemplateAnchor(key, position.firstVisibleItemScrollOffset)
            }
        }
    }
    // LazyColumn follows the old first key even at the top when workspace results arrive late.
    val atStart = !position.canScrollBackward
    LaunchedWhenInteractive(state, restoration) {
        if (position.isScrollInProgress) return@LaunchedWhenInteractive
        val anchor = restoration.pending
        if (anchor == null) {
            if (atStart) position.requestScrollToItem(0)
        } else {
            val index = choices.indexOfFirst { it.key == anchor.key }
            if (index >= 0) {
                position.requestScrollToItem(index + state.failureCount, anchor.offset)
            }
            // A partial result can put the anchor at index zero until earlier rows arrive.
            if (state.complete) restoration.pending = null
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
internal fun ColumnScope.ComposerTemplateSettings(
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
    val pptx = item.usePptx(selection.pptx)
    Text(item.title, Modifier.padding(OkouSpace.lg), style = MaterialTheme.typography.titleMedium)
    SettingsSection(stringResource(R.string.visualization_format)) {
        SettingsGroup {
            Column(Modifier.selectableGroup()) {
                OkouChoiceRow(
                    stringResource(R.string.composer_template_html),
                    selected = !pptx,
                    enabled = item.supportsPptx,
                    onClick = {
                        update(selection.copy(pptx = false))
                    },
                )
                SettingsDivider(startInset = OkouListDefaults.DividerInset)
                OkouChoiceRow(
                    stringResource(R.string.composer_template_pptx),
                    selected = pptx,
                    enabled = item.supportsPptx,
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
