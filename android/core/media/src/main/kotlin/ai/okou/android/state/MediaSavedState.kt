package ai.okou.android.state

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue

@Composable
fun rememberArtifactImageViewerState(
    currentViewpoint: () -> ArtifactImageViewpoint?,
): ArtifactImageViewerState =
    rememberSaveable(
        saver =
            listSaver<ArtifactImageViewerState, Any>(
                save = { view ->
                    val point = view.pendingViewpoint ?: currentViewpoint()
                    if (point == null) emptyList()
                    else listOf(point.scale, point.centerX, point.centerY)
                },
                restore = { values ->
                    val point =
                        if (
                            values.size == 3 &&
                                values[0] is Float &&
                                values[1] is Float &&
                                values[2] is Float
                        ) {
                            ArtifactImageViewpoint(
                                values[0] as Float,
                                values[1] as Float,
                                values[2] as Float,
                            )
                        } else {
                            null
                        }
                    ArtifactImageViewerState(point)
                },
            ),
    ) {
        ArtifactImageViewerState()
    }

data class ArtifactImageViewpoint(val scale: Float, val centerX: Float, val centerY: Float)

class ArtifactImageViewerState(pendingViewpoint: ArtifactImageViewpoint? = null) {
    var pendingViewpoint by mutableStateOf(pendingViewpoint)
}
