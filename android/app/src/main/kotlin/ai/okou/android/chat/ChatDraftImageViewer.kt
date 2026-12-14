package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.artifacts.ArtifactSaveResult
import ai.okou.android.artifacts.ArtifactSavedFeedback
import ai.okou.android.artifacts.ImageViewerGroup
import ai.okou.android.artifacts.ImageViewerPage
import ai.okou.android.artifacts.ImageViewerToolbar
import ai.okou.android.artifacts.shareOriginalFile
import ai.okou.android.state.rememberDraftImageSaveTarget
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ChatDraftImageVisit(
    val targetKey: String,
    val draftKey: String,
    val keys: List<String>,
    val start: Int,
    val restoreKeyboard: Boolean,
)

@Composable
internal fun ChatDraftImageViewer(
    model: ChatComposerModel,
    target: ComposerTarget,
    visit: ChatDraftImageVisit,
    attachments: List<DraftChatAttachment>,
    listPaneWidth: Dp?,
    onBack: () -> Unit,
) {
    val pager = rememberPagerState(visit.start) { visit.keys.size }
    val selected = visit.keys[pager.settledPage]
    val byKey = remember(attachments) { attachments.filter { it.staged }.associateBy { it.key } }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var writing by remember { mutableStateOf(false) }
    var sharingKey by remember { mutableStateOf<String?>(null) }
    var pickerKey by rememberDraftImageSaveTarget()
    var result by remember { mutableStateOf<Pair<String, ArtifactSaveResult>?>(null) }
    val snackbar = remember(selected) { SnackbarHostState() }
    ArtifactSavedFeedback(snackbar, result?.takeIf { it.first == selected }) {
        if (result === it) result = null
    }
    fun current(key: String): Boolean =
        model.draftImageVisit === visit &&
            model.uiState.value.draftKey(target) == visit.draftKey &&
            model.uiState.value.attachments(target).any { it.key == key && it.staged }

    val save =
        rememberLauncherForActivityResult(StartActivityForResult()) { response ->
            val key = pickerKey
            pickerKey = null
            val uri = response.data?.data
            if (
                key != null && response.resultCode == Activity.RESULT_OK && uri?.scheme == "content"
            ) {
                writing = true
                scope.launch {
                    try {
                        val outcome =
                            if (current(key)) {
                                copyDraftFile(model.attachmentFile(key)) {
                                    context.contentResolver.openOutputStream(uri, "wt")
                                }
                            } else ArtifactSaveResult.Denied
                        if (
                            outcome != ArtifactSaveResult.Saved ||
                                key == visit.keys[pager.settledPage] && current(key)
                        ) {
                            result = key to outcome
                        }
                    } finally {
                        writing = false
                    }
                }
            }
        }
    val active = byKey[selected]
    val wide = listPaneWidth != null
    ImageViewerGroup(
        pager,
        wide,
        onBack,
        activeUnavailable = active == null,
        overlayStart = listPaneWidth ?: 0.dp,
        toolbar = { expanded, toggle ->
            ImageViewerToolbar(
                R.string.back,
                onBack,
                wide,
                expanded,
                toggle,
                saveEnabled = sharingKey == null && !writing && pickerKey == null,
                onSave =
                    active?.let { image ->
                        {
                            if (
                                sharingKey == null &&
                                    !writing &&
                                    pickerKey == null &&
                                    current(image.key)
                            ) {
                                pickerKey = image.key
                                result = null
                                try {
                                    save.launch(
                                        Intent(Intent.ACTION_CREATE_DOCUMENT)
                                            .addCategory(Intent.CATEGORY_OPENABLE)
                                            .setType(image.contentType)
                                            .putExtra(Intent.EXTRA_TITLE, image.filename),
                                    )
                                } catch (_: ActivityNotFoundException) {
                                    pickerKey = null
                                    result = image.key to ArtifactSaveResult.Failed
                                }
                            }
                        }
                    },
                onShare =
                    active?.let { image ->
                        {
                            if (
                                sharingKey == null &&
                                    !writing &&
                                    pickerKey == null &&
                                    current(image.key)
                            ) {
                                sharingKey = image.key
                                result = null
                                scope.launch {
                                    try {
                                        val shared =
                                            shareOriginalFile(
                                                context,
                                                image.filename,
                                                image.contentType,
                                            ) { copy ->
                                                val copied =
                                                    copyDraftFile(
                                                        model.attachmentFile(image.key),
                                                    ) {
                                                        copy.outputStream()
                                                    }
                                                if (current(image.key)) copied
                                                else ArtifactSaveResult.Denied
                                            }
                                        if (shared != ArtifactSaveResult.Saved)
                                            result = image.key to shared
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        result = image.key to ArtifactSaveResult.Failed
                                    } finally {
                                        sharingKey = null
                                    }
                                }
                            }
                        }
                    },
                onSource = null,
                links = null,
                scopeTitle = stringResource(R.string.artifact_scope_unsent_images),
            )
        },
    ) { index, zoom, viewer, pagingActions, modifier, animationScale ->
        val image = byKey[visit.keys[index]]
        val file = remember(model, image?.key) { image?.let { model.attachmentFile(it.key) } }
        ImageViewerPage(
            preview = null,
            model = null,
            description = image?.filename,
            zoom,
            viewer,
            modifier,
            animationScale,
            localFile = file,
            unavailableLocal = image == null,
            pagingActions = pagingActions,
            saveResult = result?.second?.takeIf { image?.key == result?.first },
            shareSnackbar = snackbar.takeIf { index == pager.settledPage },
            sharing = sharingKey != null && image?.key == sharingKey && index == pager.settledPage,
        )
    }
}

internal suspend fun copyDraftFile(
    file: File,
    destination: () -> OutputStream?,
): ArtifactSaveResult =
    withContext(Dispatchers.IO) {
        try {
            file.inputStream().use { source ->
                val sink = destination() ?: return@withContext ArtifactSaveResult.Failed
                sink.use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val bytes = source.read(buffer)
                        if (bytes < 0) break
                        output.write(buffer, 0, bytes)
                    }
                }
            }
            ArtifactSaveResult.Saved
        } catch (_: IOException) {
            ArtifactSaveResult.Failed
        } catch (_: SecurityException) {
            ArtifactSaveResult.Denied
        }
    }
