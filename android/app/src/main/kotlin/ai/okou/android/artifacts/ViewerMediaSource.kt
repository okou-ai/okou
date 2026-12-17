package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import android.graphics.Bitmap
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.CustomAccessibilityAction
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal sealed interface ViewerMediaSource {
    val preview: ArtifactPreviewState?
        get() = null

    val model: ArtifactCatalogModel?
        get() = null

    val thumbnail: Bitmap?
        get() = null

    data class Local(val file: LocalFileState) : ViewerMediaSource

    data class Artifact(
        override val preview: ArtifactPreviewState?,
        override val model: ArtifactCatalogModel?,
        val localFile: File? = null,
        override val thumbnail: Bitmap? = null,
        val sourceId: String? = preview?.id,
    ) : ViewerMediaSource
}

@Stable
internal data class ViewerPageChrome(
    val saveResult: ArtifactSaveResult? = null,
    val sharing: Boolean = false,
    val shareSnackbar: SnackbarHostState? = null,
    val startupLoading: Boolean? = null,
    val edgeOverlay: (@Composable BoxScope.() -> Unit)? = null,
    val onFeedback: ((CopyFeedbackNotice) -> Unit)? = null,
)

@Immutable
internal data class ViewerPagingFocus(
    val actions: List<CustomAccessibilityAction> = emptyList(),
    val focusForPaging: Boolean = actions.isNotEmpty(),
    val preserveEntryFocus: () -> Boolean = { false },
    val onViewportFocusRestored: (() -> Unit)? = null,
)

@Composable
internal fun ViewerMediaSource.rememberLocalFileState(): LocalFileState? =
    when (this) {
        is ViewerMediaSource.Local -> file
        is ViewerMediaSource.Artifact -> rememberReadableFileState(localFile)
    }

@Composable
internal fun rememberReadableFileState(file: File?): LocalFileState? {
    var state by
        remember(file) {
            mutableStateOf<LocalFileState?>(if (file == null) null else LocalFileState.Loading)
        }
    if (file != null) {
        LaunchedEffect(file) {
            state =
                if (withContext(Dispatchers.IO) { file.isFile && file.canRead() }) {
                    LocalFileState.Ready(file)
                } else {
                    LocalFileState.Unavailable
                }
        }
    }
    return state
}
