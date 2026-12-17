package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.SettingsChoicePanel
import ai.okou.android.SettingsChoiceRow
import ai.okou.android.core.ui.R as UiR
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource

internal data class ProjectMoveFocus(val threadId: String, val projectId: String)

private const val OUTSIDE_DESTINATION_KEY = "outside"
private const val CREATE_DESTINATION_KEY = "create"

private data class DestinationOption(
    val key: String,
    val label: String,
    @DrawableRes val icon: Int,
    val selected: Boolean = false,
    val onSelect: () -> Unit,
)

@Composable
internal fun ProjectMovePicker(
    projects: List<ConfirmedProject>,
    canMoveOutside: Boolean,
    dismiss: () -> Unit,
    move: (String?) -> Unit,
    nameProject: () -> Unit,
) {
    val outsideLabel = stringResource(R.string.chat_project_outside)
    val createLabel = stringResource(R.string.chat_project_create)
    val options = buildList {
        if (canMoveOutside) {
            add(
                DestinationOption(
                    OUTSIDE_DESTINATION_KEY,
                    outsideLabel,
                    R.drawable.ic_folder_open,
                ) {
                    move(null)
                },
            )
        }
        add(
            DestinationOption(
                CREATE_DESTINATION_KEY,
                createLabel,
                R.drawable.ic_create_new_folder,
                onSelect = nameProject,
            ),
        )
        for (project in projects) {
            add(
                DestinationOption(
                    "project:${project.id}",
                    project.name,
                    UiR.drawable.okou_ic_folder,
                ) {
                    move(project.id)
                },
            )
        }
    }
    ProjectDestinationPanel(
        stringResource(R.string.chat_move_project),
        options,
        dismiss,
        selectable = false,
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
    ProjectDestinationPanel(
        stringResource(R.string.composer_send_to),
        options,
        dismiss,
        selectable = true,
    )
}

@Composable
private fun ProjectDestinationPanel(
    title: String,
    options: List<DestinationOption>,
    dismiss: () -> Unit,
    selectable: Boolean,
) {
    SettingsChoicePanel(
        title = title,
        dismiss = dismiss,
        initialKey = options.firstOrNull()?.key,
        isAvailable = { key -> options.any { it.key == key } },
    ) { position ->
        val list = Modifier.fillMaxWidth()
        LazyColumn(if (selectable) list.selectableGroup() else list) {
            items(options, key = { it.key }) { option ->
                SettingsChoiceRow(
                    label = option.label,
                    selected = option.selected,
                    enabled = true,
                    onClick = option.onSelect,
                    modifier = position(option.key),
                    leading = { Icon(painterResource(option.icon), contentDescription = null) },
                    selectable = selectable,
                )
            }
        }
    }
}
