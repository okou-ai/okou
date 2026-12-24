package ai.okou.android.chat

import ai.okou.android.state.AttachmentPickerSelection
import ai.okou.android.state.PendingCameraCapture
import ai.okou.android.state.rememberAttachmentPickerSelection
import ai.okou.android.state.rememberPendingCameraCapture
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.TakePicture
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class ChatCameraCapture(
    val available: Boolean,
    private val pendingState: State<PendingCameraCapture?>,
    val launch:
        (
            workspaceKey: String,
            draftKey: String,
            targetKey: String,
            onUnavailable: () -> Unit,
        ) -> Unit,
) {
    val active: Boolean
        get() = pendingState.value != null
}

/**
 * Register unconditionally above conditional workspace composition so `TakePicture` results survive
 * process death while `SessionModel` restores workspace access.
 */
@Composable
internal fun rememberChatCameraCapture(
    activeWorkspaceKey: String?,
    composer: ChatComposerModel?,
    clearPending: Boolean,
): ChatCameraCapture {
    val context = LocalContext.current
    val hasCamera =
        remember(context) {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
        }
    val scope = rememberCoroutineScope()
    val pendingState = rememberPendingCameraCapture()
    var pending by pendingState
    fun deletePendingCapture(captureId: String) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable + Dispatchers.IO) {
                deleteCameraCapture(context.cacheDir, captureId)
            }
        }
    }
    val takePicture =
        rememberLauncherForActivityResult(TakePicture()) { saved ->
            val current = pending ?: return@rememberLauncherForActivityResult
            if (saved) {
                pending = current.copy(captured = true)
            } else {
                current.draft.close()
                pending = null
                deletePendingCapture(current.captureId)
            }
        }
    LaunchedEffect(pending, activeWorkspaceKey, composer, clearPending) {
        val current = pending ?: return@LaunchedEffect
        val shouldDiscard =
            clearPending ||
                (activeWorkspaceKey != null && activeWorkspaceKey != current.workspaceKey)
        if (shouldDiscard) {
            current.draft.close()
            pending = null
            withContext(NonCancellable + Dispatchers.IO) {
                deleteCameraCapture(context.cacheDir, current.captureId)
            }
            return@LaunchedEffect
        }
        if (!current.captured) return@LaunchedEffect
        val targetComposer = composer ?: return@LaunchedEffect
        if (activeWorkspaceKey != current.workspaceKey) return@LaunchedEffect
        val file = cameraCaptureFile(context.cacheDir, current.captureId, current.filename)
        if (file == null) {
            current.draft.close()
            pending = null
            withContext(NonCancellable + Dispatchers.IO) {
                deleteCameraCapture(context.cacheDir, current.captureId)
            }
            return@LaunchedEffect
        }
        if (
            targetComposer.addCapturedPhoto(
                selection = current.draft,
                file = file,
                filename = current.filename,
            )
        ) {
            pending = null
        }
    }
    return ChatCameraCapture(
        available = hasCamera,
        pendingState = pendingState,
    ) { workspaceKey, draftKey, targetKey, onUnavailable ->
        if (!hasCamera || pending != null) return@ChatCameraCapture
        val captureId = UUID.randomUUID().toString()
        val filename = cameraCaptureFilename()
        fun failLaunch() {
            pending?.draft?.close()
            pending = null
            deletePendingCapture(captureId)
            onUnavailable()
        }
        val file = cameraCaptureFile(context.cacheDir, captureId, filename)
        if (file == null) {
            onUnavailable()
            return@ChatCameraCapture
        }
        val uri =
            try {
                val directory = checkNotNull(file.parentFile)
                if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory)
                    throw IOException("Cannot create camera capture directory")
                if (!file.exists()) file.createNewFile()
                FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.chat-attachments",
                    file,
                )
            } catch (_: IOException) {
                failLaunch()
                return@ChatCameraCapture
            } catch (_: IllegalArgumentException) {
                failLaunch()
                return@ChatCameraCapture
            } catch (_: SecurityException) {
                failLaunch()
                return@ChatCameraCapture
            }
        val draft = composer?.draftInput(draftKey, targetKey) ?: DraftInput(draftKey, targetKey)
        pending = PendingCameraCapture(workspaceKey, draft, captureId, filename)
        try {
            takePicture.launch(uri)
        } catch (_: ActivityNotFoundException) {
            failLaunch()
        } catch (_: SecurityException) {
            failLaunch()
        }
    }
}

internal class ChatAttachmentPicker(
    private val isActive: () -> Boolean,
    val canTakePhoto: Boolean,
    val pick: (photos: Boolean, draftKey: String, source: String, replace: String?) -> Unit,
    val takePhoto: (draftKey: String, source: String, onUnavailable: () -> Unit) -> Unit,
) {
    // A second action can arrive before the activity pauses or the workspace recomposes.
    val active: Boolean
        get() = isActive()
}

/** Register above the route so a picker result still belongs to the draft that opened it. */
@Composable
internal fun rememberChatAttachmentPicker(
    model: ChatComposerModel,
    camera: ChatCameraCapture,
): ChatAttachmentPicker {
    var selection by rememberAttachmentPickerSelection()
    fun picked(uris: List<Uri>) {
        selection?.let { model.addAttachments(it.draft, uris, it.replacing) }
        selection = null
    }
    val photos = rememberLauncherForActivityResult(PickMultipleVisualMedia(), ::picked)
    val files = rememberLauncherForActivityResult(OpenMultipleDocuments(), ::picked)
    fun active() = selection != null || camera.active
    return ChatAttachmentPicker(
        isActive = ::active,
        canTakePhoto = camera.available,
        pick = { pickPhotos, key, target, replace ->
            if (!active()) {
                selection = AttachmentPickerSelection(model.draftInput(key, target), replace)
                try {
                    if (pickPhotos)
                        photos.launch(PickVisualMediaRequest(PickVisualMedia.ImageAndVideo))
                    else files.launch(arrayOf("*/*"))
                } catch (_: ActivityNotFoundException) {
                    picked(emptyList())
                } catch (_: SecurityException) {
                    picked(emptyList())
                }
            }
        },
        takePhoto = { key, target, onUnavailable ->
            if (!active() && camera.available) {
                camera.launch(model.workspaceStorageKey, key, target, onUnavailable)
            }
        },
    )
}
