package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.SettingsChoicePanel
import ai.okou.android.SettingsChoiceRow
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsSheetScroll
import ai.okou.android.WorkspaceSearchInput
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouGroupedItem
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.settingsChoicePanelContent
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics

internal data class ProjectMoveFocus(val threadId: String, val projectId: String)

private const val OUTSIDE_DESTINATION_KEY = "outside"
private const val CREATE_DESTINATION_KEY = "create"

private data class DestinationOption(
    val key: String,
    val label: String,
    @DrawableRes val icon: Int,
    val selected: Boolean,
    val onSelect: () -> Unit,
)

/**
 * iOS shows its search field at any length; a sheet of a few projects is read faster than typed.
 */
private const val SearchableProjectCount = 8

/**
 * iOS `ChatProjectPicker`: every active project with a check on the chat's own, then a card with
 * what is not a project: a new one, and taking the chat out of its project.
 */
@Composable
internal fun projectMovePage(
    projects: List<ConfirmedProject>,
    currentProjectId: String?,
    dismiss: () -> Unit,
    move: (String?) -> Unit,
    nameProject: () -> Unit,
): EditorPage {
    val query = rememberTextFieldState()
    val searchable = projects.size > SearchableProjectCount
    val matches =
        if (!searchable) projects
        else {
            val text = query.text.trim()
            projects.filter { text.isEmpty() || it.name.contains(text, ignoreCase = true) }
        }
    val initialIndex = remember {
        projects.indexOfFirst { it.id == currentProjectId }.coerceAtLeast(0)
    }
    val choices =
        settingsChoicePanelContent(
            initialKey = projects.getOrNull(initialIndex)?.id ?: CREATE_DESTINATION_KEY,
            isAvailable = { key ->
                key == CREATE_DESTINATION_KEY ||
                    key == OUTSIDE_DESTINATION_KEY && currentProjectId != null ||
                    matches.any { it.id == key }
            },
        ) { position ->
            Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.md)) {
                if (searchable) {
                    WorkspaceSearchInput(
                        state = query,
                        label = stringResource(R.string.chat_project_search),
                        onClear = { query.clearText() },
                        modifier = Modifier.fillMaxWidth().testTag("project_move_search"),
                    )
                }
                LazyColumn(
                    Modifier.fillMaxWidth().selectableGroup(),
                    state = rememberLazyListState(initialFirstVisibleItemIndex = initialIndex),
                ) {
                    itemsIndexed(matches, key = { _, project -> project.id }) { index, project ->
                        val current = project.id == currentProjectId
                        DestinationItem(index, matches.size) {
                            SettingsChoiceRow(
                                label = project.name,
                                selected = current,
                                enabled = true,
                                onClick = { if (current) dismiss() else move(project.id) },
                                modifier = position(project.id),
                                leading = { SettingsIcon(UiR.drawable.okou_ic_folder) },
                            )
                        }
                    }
                    if (matches.isEmpty() && projects.isNotEmpty()) {
                        item(key = "no_matches") {
                            Text(
                                stringResource(R.string.chat_project_search_empty),
                                Modifier.fillMaxWidth()
                                    .padding(horizontal = OkouListDefaults.RowEdge)
                                    .padding(vertical = OkouSpace.md)
                                    .semantics { liveRegion = LiveRegionMode.Polite },
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    if (projects.isNotEmpty()) {
                        item(key = "actions_gap") { Spacer(Modifier.height(OkouSpace.lg)) }
                    }
                    val actions = if (currentProjectId == null) 1 else 2
                    item(key = CREATE_DESTINATION_KEY) {
                        DestinationItem(0, actions) {
                            SettingsChoiceRow(
                                label = stringResource(R.string.chat_project_create),
                                selected = false,
                                enabled = true,
                                onClick = nameProject,
                                modifier = position(CREATE_DESTINATION_KEY),
                                leading = { SettingsIcon(R.drawable.ic_create_new_folder) },
                                selectable = false,
                            )
                        }
                    }
                    if (currentProjectId != null) {
                        item(key = OUTSIDE_DESTINATION_KEY) {
                            DestinationItem(1, actions) {
                                SettingsChoiceRow(
                                    label = stringResource(R.string.chat_project_remove),
                                    selected = false,
                                    enabled = true,
                                    onClick = { move(null) },
                                    modifier = position(OUTSIDE_DESTINATION_KEY),
                                    leading = { SettingsIcon(R.drawable.ic_folder_minus) },
                                    selectable = false,
                                )
                            }
                        }
                    }
                }
            }
        }
    return EditorPage(
        R.string.chat_move_project,
        scroll = SettingsSheetScroll.None,
        content = choices,
    )
}

/** A row of a card in a lazy destination list; every row leads with a glyph. */
@Composable
private fun DestinationItem(index: Int, count: Int, content: @Composable () -> Unit) {
    OkouGroupedItem(
        index,
        count,
        dividerInset = OkouListDefaults.DividerInsetWithLeading,
        content = content,
    )
}

@Composable
internal fun FirstInputDestinationSheet(
    projects: List<ConfirmedProject>,
    selected: DraftSendDestination,
    dismiss: () -> Unit,
    select: (DraftSendDestination) -> Unit,
    nameProject: () -> Unit,
) {
    val outsideLabel = stringResource(R.string.chat_project_outside)
    val createLabel = stringResource(R.string.chat_project_create)
    val options = buildList {
        add(
            DestinationOption(
                key = OUTSIDE_DESTINATION_KEY,
                label = outsideLabel,
                icon = R.drawable.ic_folder_open,
                selected = selected.projectId == null && selected.projectName == null,
                onSelect = { select(DraftSendDestination()) },
            ),
        )
        add(
            DestinationOption(
                key = CREATE_DESTINATION_KEY,
                label = createLabel,
                icon = R.drawable.ic_create_new_folder,
                selected = selected.projectName != null,
                onSelect = nameProject,
            ),
        )
        for (project in projects) {
            if (project.archived == true) continue
            add(
                DestinationOption(
                    key = "project:${project.id}",
                    label = project.name,
                    icon = UiR.drawable.okou_ic_folder,
                    selected = project.id == selected.projectId,
                    onSelect = { select(DraftSendDestination(project.id)) },
                ),
            )
        }
    }
    SettingsChoicePanel(
        title = stringResource(R.string.composer_send_to),
        dismiss = dismiss,
        initialKey = options.first().key,
        isAvailable = { key -> options.any { it.key == key } },
    ) { position ->
        LazyColumn(Modifier.fillMaxWidth().selectableGroup()) {
            itemsIndexed(options, key = { _, option -> option.key }) { index, option ->
                DestinationItem(index, options.size) {
                    SettingsChoiceRow(
                        label = option.label,
                        selected = option.selected,
                        enabled = true,
                        onClick = option.onSelect,
                        modifier = position(option.key),
                        leading = { SettingsIcon(option.icon) },
                    )
                }
            }
        }
    }
}
