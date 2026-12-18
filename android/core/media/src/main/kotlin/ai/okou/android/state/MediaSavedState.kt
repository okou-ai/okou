package ai.okou.android.state

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue

@Composable
fun rememberArtifactBrowserFocusReturn(): MutableState<Boolean> = rememberSaveable {
    mutableStateOf(false)
}

@Composable
fun rememberArtifactMediaOpened(): MutableState<Boolean> = rememberSaveable {
    mutableStateOf(false)
}

@Composable
fun rememberArtifactMediaPosition(): MutableLongState = rememberSaveable { mutableLongStateOf(0L) }

@Composable
fun rememberArtifactMediaSpeed(): MutableFloatState = rememberSaveable { mutableFloatStateOf(1f) }

@Composable
fun rememberArtifactMediaMuted(): MutableState<Boolean> = rememberSaveable { mutableStateOf(false) }

@Composable
fun rememberImageViewerExpanded(initiallyExpanded: Boolean = false): MutableState<Boolean> =
    rememberSaveable {
        mutableStateOf(initiallyExpanded)
    }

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
                        when {
                            values.size == 3 &&
                                values[0] is Float &&
                                values[1] is Float &&
                                values[2] is Float ->
                                ArtifactImageViewpoint(
                                    values[0] as Float,
                                    values[1] as Float,
                                    values[2] as Float,
                                )
                            // Earlier builds prefixed the saved viewpoint with an expanded flag.
                            values.size == 4 &&
                                values[0] is Boolean &&
                                values[1] is Float &&
                                values[2] is Float &&
                                values[3] is Float ->
                                ArtifactImageViewpoint(
                                    values[1] as Float,
                                    values[2] as Float,
                                    values[3] as Float,
                                )
                            else -> null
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

@Composable
fun rememberArtifactWebScroll(): MutableIntState = rememberSaveable { mutableIntStateOf(0) }
