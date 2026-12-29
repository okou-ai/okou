package ai.okou.android

import ai.okou.android.chat.FolderRead
import ai.okou.android.chat.ProjectComputer
import ai.okou.android.chat.ProjectComputers
import ai.okou.android.remotedevices.ComputerFolderResult
import ai.okou.android.remotedevices.RemoteDeviceDirectoryModel
import ai.okou.android.remotedevices.RemoteDeviceHostLiveState
import ai.okou.android.remotedevices.RemoteDeviceReadFailure
import ai.okou.android.remotedevices.folderHost
import ai.okou.android.remotedevices.picture
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun WorkspaceState.projectComputers(
    model: RemoteDeviceDirectoryModel?,
): ProjectComputers? {
    if (model == null) return null
    // The Inbox and first-send editors have separate owners. Both use this directory on demand.
    DisposableEffect(this, model) {
        projectFolderPickerOpen = true
        onDispose { projectFolderPickerOpen = false }
    }
    val state = model.uiState.collectAsStateWithLifecycle().value
    val context = LocalContext.current.applicationContext
    val devices =
        remember(state.devices, state.presenceByHostId) {
            state.devices?.mapNotNull { device ->
                val id = device.folderHost?.id ?: return@mapNotNull null
                ProjectComputer(
                    id,
                    device.displayName,
                    device.sharedWithMe,
                    !device.sharedWithMe &&
                        state.presenceByHostId[id]?.state == RemoteDeviceHostLiveState.Offline,
                    device.picture(),
                )
            }
        }
    return ProjectComputers(
        devices,
        failed = state.directoryFailure != null && !state.directoryRefreshing,
        retry = model::onExternalChange,
        removed = { id ->
            val current = model.uiState.value
            current.directoryFailure == RemoteDeviceReadFailure.Unavailable ||
                current.devices?.none { it.folderHost?.id == id } == true
        },
    ) { host, path ->
        when (val result = model.listFolders(context, host, path)) {
            is ComputerFolderResult.Listing ->
                FolderRead.Listing(
                    result.path,
                    result.parentPath,
                    result.homePath,
                    result.directories.map { it.path },
                    result.truncated,
                )
            ComputerFolderResult.Failure.Access -> FolderRead.Failure.Access
            ComputerFolderResult.Failure.Offline -> FolderRead.Failure.Offline
            ComputerFolderResult.Failure.Unsupported -> FolderRead.Failure.Unsupported
            ComputerFolderResult.Failure.Disconnected -> FolderRead.Failure.Disconnected
            ComputerFolderResult.Failure.InvalidPath -> FolderRead.Failure.InvalidPath
            ComputerFolderResult.Failure.Denied -> FolderRead.Failure.Denied
            ComputerFolderResult.Failure.Missing -> FolderRead.Failure.Missing
        }
    }
}
