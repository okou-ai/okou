package ai.okou.android.state

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue

enum class ComputersDirectoryScope {
    All,
    Mine,
    SharedWithMe,
}

class ComputersDirectoryState(
    deviceId: String? = null,
    scope: ComputersDirectoryScope = ComputersDirectoryScope.All,
) {
    var deviceId by mutableStateOf(deviceId)
    var scope by mutableStateOf(scope)

    fun reset() {
        deviceId = null
        scope = ComputersDirectoryScope.All
    }
}

@Composable
fun rememberComputersDirectory(initialDeviceId: String? = null): ComputersDirectoryState =
    rememberSaveable(
        initialDeviceId,
        saver =
            listSaver<ComputersDirectoryState, String>(
                save = { listOf(it.deviceId.orEmpty(), it.scope.name) },
                restore = { saved ->
                    ComputersDirectoryState(
                        deviceId = saved.getOrNull(0)?.ifEmpty { null },
                        scope =
                            ComputersDirectoryScope.entries.firstOrNull { entry ->
                                entry.name == saved.getOrNull(1)
                            } ?: ComputersDirectoryScope.All,
                    )
                },
            ),
    ) {
        ComputersDirectoryState(deviceId = initialDeviceId)
    }
