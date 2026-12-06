package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.SettingsChoicePanel
import ai.okou.android.SettingsChoiceRow
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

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

@Composable
internal fun projectMoveLabel(destination: ChatProjectDestination?): String =
    when {
        destination == null -> stringResource(R.string.chat_move_project)
        destination.name == null -> stringResource(R.string.chat_move_project_outside)
        else -> stringResource(R.string.chat_move_project_named, destination.name)
    }

@Composable
internal fun ProjectMovePicker(
    destinations: List<ChatProjectDestination>,
    dismiss: () -> Unit,
    move: (String?) -> Unit,
) {
    fun destinationKey(destination: ChatProjectDestination): String =
        destination.id?.let { "project:$it" } ?: OUTSIDE_DESTINATION_KEY
    val initialKey = destinations.firstOrNull()?.let(::destinationKey)
    SettingsChoicePanel(
        title = stringResource(R.string.chat_move_project),
        dismiss = dismiss,
        initialKey = initialKey,
        isAvailable = { key -> destinations.any { destinationKey(it) == key } },
    ) { position ->
        LazyColumn(Modifier.fillMaxWidth()) {
            items(destinations, key = ::destinationKey) { destination ->
                val key = destinationKey(destination)
                val icon =
                    if (destination.id == null) R.drawable.ic_folder_open else R.drawable.ic_folder
                SettingsChoiceRow(
                    label = destination.name ?: stringResource(R.string.chat_project_outside),
                    selected = false,
                    enabled = true,
                    onClick = { move(destination.id) },
                    modifier = position(key),
                    leading = {
                        Icon(painterResource(icon), contentDescription = null, Modifier.size(20.dp))
                    },
                    leadingGap = 12.dp,
                    selectable = false,
                )
            }
        }
    }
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
        for (project in projects) {
            if (project.archived == true) continue
            add(
                DestinationOption(
                    key = "project:${project.id}",
                    label = project.name,
                    icon = R.drawable.ic_folder,
                    selected = project.id == selected.projectId,
                    onSelect = { select(DraftSendDestination(project.id)) },
                ),
            )
        }
        add(
            DestinationOption(
                key = CREATE_DESTINATION_KEY,
                label = createLabel,
                icon = R.drawable.ic_create_new_folder,
                selected = selected.projectName != null,
                onSelect = nameProject,
            ),
        )
    }
    val selectedIndex = options.indexOfFirst { it.selected }
    val initialIndex = remember { if (selectedIndex in options.indices) selectedIndex else 0 }
    val scroll = rememberLazyListState(initialFirstVisibleItemIndex = initialIndex)
    SettingsChoicePanel(
        title = stringResource(R.string.composer_send_to),
        dismiss = dismiss,
        initialKey = options.getOrNull(initialIndex)?.key,
        isAvailable = { key -> options.any { it.key == key } },
        fullScreenInShortWindow = true,
    ) { position ->
        LazyColumn(Modifier.fillMaxWidth().selectableGroup(), state = scroll) {
            items(options, key = { it.key }) { option ->
                SettingsChoiceRow(
                    label = option.label,
                    selected = option.selected,
                    enabled = true,
                    onClick = option.onSelect,
                    modifier = position(option.key),
                    leading = {
                        Icon(
                            painterResource(option.icon),
                            contentDescription = null,
                            Modifier.size(20.dp),
                        )
                    },
                    leadingGap = 12.dp,
                )
            }
        }
    }
}
