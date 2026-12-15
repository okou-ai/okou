package ai.okou.android.artifacts

import ai.okou.android.LaunchedWhenInteractive
import android.graphics.Bitmap
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.CustomAccessibilityAction
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl

internal sealed interface ViewerMediaSource {
    data class Remote(
        val preview: ArtifactPreviewState?,
        val model: ArtifactCatalogModel?,
        val thumbnail: Bitmap? = null,
        val onRenewMediaAccess: (suspend () -> HttpUrl?)? = null,
    ) : ViewerMediaSource

    data class Local(val file: LocalFileState) : ViewerMediaSource

    data class Hybrid(
        val preview: ArtifactPreviewState?,
        val model: ArtifactCatalogModel?,
        val localFile: File,
        val thumbnail: Bitmap? = null,
        val onRenewMediaAccess: (suspend () -> HttpUrl?)? = null,
        val onLocalFileFailed: (() -> Unit)? = null,
    ) : ViewerMediaSource

    val preview: ArtifactPreviewState?
        get() =
            when (this) {
                is Remote -> preview
                is Hybrid -> preview
                is Local -> null
            }

    val model: ArtifactCatalogModel?
        get() =
            when (this) {
                is Remote -> model
                is Hybrid -> model
                is Local -> null
            }

    val localState: LocalFileState?
        get() = (this as? Local)?.file

    val thumbnail: Bitmap?
        get() =
            when (this) {
                is Remote -> thumbnail
                is Hybrid -> thumbnail
                is Local -> null
            }

    val onRenewMediaAccess: (suspend () -> HttpUrl?)?
        get() =
            when (this) {
                is Remote -> onRenewMediaAccess
                is Hybrid -> onRenewMediaAccess
                is Local -> null
            }

    val onLocalFileFailed: (() -> Unit)?
        get() = (this as? Hybrid)?.onLocalFileFailed
}

@Stable
internal data class ViewerPageChrome(
    val saveResult: ArtifactSaveResult? = null,
    val sharing: Boolean = false,
    val shareSnackbar: SnackbarHostState? = null,
    val startupLoading: Boolean? = null,
)

@Immutable
internal data class ViewerPagingFocus(
    val actions: List<CustomAccessibilityAction> = emptyList(),
    val focusForPaging: Boolean = actions.isNotEmpty(),
    val preserveEntryFocus: () -> Boolean = { false },
    val onViewportFocusRestored: (() -> Unit)? = null,
)

internal enum class LocalFileReadability {
    Checking,
    Readable,
    Unreadable,
}

@Composable
internal fun rememberLocalFileReadability(file: File?): LocalFileReadability {
    var state by
        remember(file) {
            mutableStateOf(
                if (file == null) LocalFileReadability.Unreadable
                else LocalFileReadability.Checking,
            )
        }
    if (file != null) {
        LaunchedWhenInteractive(file) {
            state =
                if (withContext(Dispatchers.IO) { file.isFile && file.canRead() }) {
                    LocalFileReadability.Readable
                } else {
                    LocalFileReadability.Unreadable
                }
        }
    }
    return state
}
