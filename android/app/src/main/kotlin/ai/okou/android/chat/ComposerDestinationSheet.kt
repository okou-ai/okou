package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.SettingsChoicePanel
import ai.okou.android.SettingsChoiceRow
import ai.okou.android.SettingsIcon
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouGroupedItem
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.feature.chatlist.R as ChatListR
import ai.okou.android.feature.composer.R as ComposerR
import ai.okou.android.state.ComposerDestinationPanel
import ai.okou.android.state.rememberComposerDestinationPanel
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

private const val OUTSIDE_DESTINATION_KEY = "outside"
private const val CREATE_DESTINATION_KEY = "create"

@Composable
internal fun rememberWorkspaceComposerDestination(
    targetKey: String,
    projects: State<List<ConfirmedProject>>,
    computers: @Composable () -> ProjectComputers?,
): ComposerDestinationPicker {
    val panel = rememberComposerDestinationPanel(targetKey)
    return remember(panel, projects, computers) {
        WorkspaceComposerDestinationPicker(panel, projects, computers)
    }
}

@Stable
private class WorkspaceComposerDestinationPicker(
    private val panel: MutableState<ComposerDestinationPanel?>,
    private val projects: State<List<ConfirmedProject>>,
    private val computers: @Composable () -> ProjectComputers?,
) : ComposerDestinationPicker {
    override val isOpen: Boolean
        get() = panel.value != null

    override fun open() {
        panel.value = ComposerDestinationPanel.Picker
    }

    override fun dismiss() {
        panel.value = null
    }

    @Composable
    override fun destination(
        selected: DraftSendDestination,
        selectionEnabled: Boolean,
        onSelect: () -> Unit,
    ): ComposerDestination {
        val projectId = selected.projectId
        val name =
            selected.projectName
                ?: if (projectId == null) {
                    stringResource(R.string.composer_no_project)
                } else {
                    projects.value.firstOrNull { it.id == projectId }?.name
                        ?: stringResource(ChatListR.string.chat_project_name)
                }
        return ComposerDestination(
            name,
            when {
                selected.projectName != null -> UiR.drawable.okou_ic_create_new_folder
                projectId != null -> UiR.drawable.okou_ic_folder
                else -> null
            },
            onSelect = onSelect,
            selectionEnabled = selectionEnabled,
            isProject = projectId != null || selected.projectName != null,
        )
    }

    @Composable
    override fun Overlay(
        selected: DraftSendDestination,
        unavailable: Boolean,
        visible: Boolean,
        onFolderAccessLost: (ProjectFolder) -> Unit,
        onSelect: (DraftSendDestination) -> Unit,
    ) {
        if (!visible) return
        when (val active = panel.value) {
            ComposerDestinationPanel.Picker ->
                FirstInputDestinationSheet(
                    projects.value,
                    selected,
                    dismiss = { panel.value = null },
                    select = {
                        onSelect(it)
                        panel.value = null
                    },
                    nameProject = {
                        panel.value =
                            ComposerDestinationPanel.NewProject(
                                ProjectCreationEditor(
                                    restoreFocus = false,
                                    initialName = selected.projectName.orEmpty(),
                                    initialFolder = selected.folder,
                                    initiallyRevoked = unavailable && selected.folder != null,
                                ),
                            )
                    },
                )
            is ComposerDestinationPanel.NewProject ->
                ProjectDestinationDialog(
                    active.editor,
                    computers = if (active.editor.needsComputers) computers() else null,
                    selectedName = selected.projectName,
                    selectedFolder = selected.folder,
                    isActive = { panel.value === active },
                    onFolderAccessLost = onFolderAccessLost,
                    select = { name, folder ->
                        onSelect(DraftSendDestination(projectName = name, folder = folder))
                        panel.value = null
                    },
                    dismiss = { panel.value = null },
                )
            null -> Unit
        }
    }
}

private data class DestinationOption(
    val key: String,
    val label: String,
    @DrawableRes val icon: Int,
    val selected: Boolean,
    val onSelect: () -> Unit,
)

@Composable
internal fun FirstInputDestinationSheet(
    projects: List<ConfirmedProject>,
    selected: DraftSendDestination,
    dismiss: () -> Unit,
    select: (DraftSendDestination) -> Unit,
    nameProject: () -> Unit,
) {
    val outsideLabel = stringResource(R.string.chat_project_outside)
    val createLabel = stringResource(ChatListR.string.chat_project_create)
    val options = buildList {
        add(
            DestinationOption(
                key = OUTSIDE_DESTINATION_KEY,
                label = outsideLabel,
                icon = UiR.drawable.okou_ic_folder_open,
                selected = selected.projectId == null && selected.projectName == null,
                onSelect = { select(DraftSendDestination()) },
            ),
        )
        add(
            DestinationOption(
                key = CREATE_DESTINATION_KEY,
                label = createLabel,
                icon = UiR.drawable.okou_ic_create_new_folder,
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
        title = stringResource(ComposerR.string.composer_send_to),
        dismiss = dismiss,
        initialKey = options.first().key,
        isAvailable = { key -> options.any { it.key == key } },
    ) { position ->
        LazyColumn(Modifier.fillMaxWidth().selectableGroup()) {
            itemsIndexed(options, key = { _, option -> option.key }) { index, option ->
                OkouGroupedItem(
                    index,
                    options.size,
                    dividerInset = OkouListDefaults.DividerInsetWithLeading,
                ) {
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
