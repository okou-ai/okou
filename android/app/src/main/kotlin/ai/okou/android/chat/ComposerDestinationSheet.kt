package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.SettingsChoicePanel
import ai.okou.android.SettingsChoiceRow
import ai.okou.android.SettingsIcon
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouGroupedItem
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.feature.chatlist.R as ChatListR
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

private const val OUTSIDE_DESTINATION_KEY = "outside"
private const val CREATE_DESTINATION_KEY = "create"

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
        title = stringResource(R.string.composer_send_to),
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
