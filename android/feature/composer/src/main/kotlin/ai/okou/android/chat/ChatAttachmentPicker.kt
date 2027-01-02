package ai.okou.android.chat

import ai.okou.android.state.AttachmentPickerSelection
import ai.okou.android.state.PendingCameraCapture
import ai.okou.android.state.rememberAttachmentPickerSelection
import ai.okou.android.state.rememberPendingCameraCapture
import ai.okou.android.state.rememberSavedInt
import android.content.ActivityNotFoundException
import android.content.Context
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
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class PreparedPhoto(val captureId: String, val filename: String, val uri: Uri)

private class CameraPreparation(val visit: State<Boolean>, val job: Job)

class ChatCameraCapture
internal constructor(
    private val context: Context,
    pendingState: MutableState<PendingCameraCapture?>,
    private val owner: ChatComposerModel?,
    private val openCamera: (Uri) -> Unit,
) {
    val available = context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
    private var pending by pendingState
    private var preparation by mutableStateOf<CameraPreparation?>(null)

    val active: Boolean
        get() = preparing || pending != null

    internal val preparing: Boolean
        get() = preparation != null

    internal fun preparingFor(visit: State<Boolean>) = preparation?.visit === visit

    internal fun cancel(visit: State<Boolean>) {
        if (preparingFor(visit)) {
            preparation?.job?.cancel()
            preparation = null
        }
    }

    internal fun takePhoto(
        scope: CoroutineScope,
        visit: State<Boolean>,
        model: ChatComposerModel,
        draftKey: String,
        targetKey: String,
        currentEditor: () -> Boolean,
        onUnavailable: () -> Unit,
    ) {
        if (owner !== model || active) return
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val request = CameraPreparation(visit, coroutineContext.job)
            preparation = request
            var unused: File? = null
            try {
                val photo =
                    withContext(Dispatchers.IO) {
                        preparePhoto(context) { unused = it }
                    }
                // The host's live destination check excludes an active picker. Release our
                // reservation and transfer to the saved result in the same Main turn.
                preparation = null
                if (!visit.value || !model.isWorkspaceAuthorized() || !currentEditor())
                    return@launch
                if (photo == null) {
                    onUnavailable()
                    return@launch
                }
                val draft = model.draftInput(draftKey, targetKey)
                pending =
                    PendingCameraCapture(
                        model.workspaceStorageKey,
                        draft,
                        photo.captureId,
                        photo.filename,
                    )
                val launched =
                    try {
                        openCamera(photo.uri)
                        true
                    } catch (_: ActivityNotFoundException) {
                        false
                    } catch (_: SecurityException) {
                        false
                    }
                if (launched) {
                    unused = null
                } else {
                    draft.close()
                    pending = null
                    onUnavailable()
                }
            } finally {
                if (preparation === request) preparation = null
                // A cancelled dispatcher return can lose the prepared value after file creation.
                unused?.let { directory ->
                    withContext(NonCancellable + Dispatchers.IO) { directory.deleteRecursively() }
                }
            }
        }
    }
}

private fun preparePhoto(context: Context, onDirectory: (File) -> Unit): PreparedPhoto? {
    val captureId = UUID.randomUUID().toString()
    val filename = cameraCaptureFilename()
    return try {
        val file = cameraCaptureFile(context.cacheDir, captureId, filename) ?: return null
        val directory = checkNotNull(file.parentFile)
        if (!directory.mkdirs()) return null
        onDirectory(directory)
        if (!file.createNewFile()) return null
        val uri =
            FileProvider.getUriForFile(context, "${context.packageName}.chat-attachments", file)
        PreparedPhoto(captureId, filename, uri)
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: SecurityException) {
        null
    }
}

/**
 * Register unconditionally above conditional workspace composition so `TakePicture` results survive
 * process death while `SessionModel` restores workspace access.
 */
@Composable
fun rememberChatCameraCapture(
    activeWorkspaceKey: String?,
    composer: ChatComposerModel?,
    clearPending: Boolean,
): ChatCameraCapture {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pendingState = rememberPendingCameraCapture()
    var pending by pendingState
    // TakePicture returns only a Boolean. Retire the registration when a result is
    // consumed or abandoned so an old callback cannot complete the next capture.
    var registration by rememberSavedInt()
    fun discard(current: PendingCameraCapture) {
        current.draft.close()
        pending = null
        registration++
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable + Dispatchers.IO) {
                deleteCameraCapture(context.cacheDir, current.captureId)
            }
        }
    }
    val takePicture by
        rememberUpdatedState(
            key(registration) {
                rememberLauncherForActivityResult(remember { TakePicture() }) { saved ->
                    val current = pending ?: return@rememberLauncherForActivityResult
                    if (current.captured) return@rememberLauncherForActivityResult
                    if (saved) {
                        pending = current.copy(captured = true)
                    } else {
                        discard(current)
                    }
                }
            },
        )
    LaunchedEffect(pending, activeWorkspaceKey, composer, clearPending) {
        val current = pending ?: return@LaunchedEffect
        val shouldDiscard =
            clearPending ||
                (activeWorkspaceKey != null && activeWorkspaceKey != current.workspaceKey)
        if (shouldDiscard) {
            discard(current)
            return@LaunchedEffect
        }
        if (!current.captured) return@LaunchedEffect
        val targetComposer = composer ?: return@LaunchedEffect
        if (activeWorkspaceKey != current.workspaceKey) return@LaunchedEffect
        val file =
            withContext(Dispatchers.IO) {
                cameraCaptureFile(context.cacheDir, current.captureId, current.filename)
            }
        if (file == null) {
            discard(current)
        } else if (targetComposer.addCapturedPhoto(current.draft, file, current.filename)) {
            pending = null
            registration++
        }
    }
    // A new workspace or loss of access retires the editor's preparation. Keep the
    // registration and saved result above this boundary for reauthorization.
    val owner = composer?.takeIf { !clearPending && activeWorkspaceKey == it.workspaceStorageKey }
    return remember(context, owner) {
        ChatCameraCapture(context, pendingState, owner) { takePicture.launch(it) }
    }
}

class ChatAttachmentPicker
internal constructor(
    private val isActive: () -> Boolean,
    internal val camera: ChatCameraCapture,
    val pick: (photos: Boolean, draftKey: String, source: String, replace: String?) -> Unit,
) {
    // A second action can arrive before the activity pauses or the workspace recomposes.
    val active: Boolean
        get() = isActive()
}

/** Register above the route so a picker result still belongs to the draft that opened it. */
@Composable
fun rememberChatAttachmentPicker(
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
        camera = camera,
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
    )
}
