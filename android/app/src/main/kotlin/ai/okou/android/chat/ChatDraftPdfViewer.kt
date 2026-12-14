package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.R
import ai.okou.android.artifacts.ArtifactSaveResult
import ai.okou.android.artifacts.ArtifactSavedFeedback
import ai.okou.android.artifacts.ImageViewerSurface
import ai.okou.android.artifacts.ImageViewerToolbar
import ai.okou.android.artifacts.PdfViewerPage
import ai.okou.android.artifacts.shareOriginalFile
import ai.okou.android.state.rememberDraftPdfSaveTarget
import ai.okou.android.state.rememberImageViewerExpanded
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ChatDraftPdfVisit(
    val targetKey: String,
    val draftKey: String,
    val key: String,
    val restoreKeyboard: Boolean,
)

@Composable
internal fun ChatDraftPdfViewer(
    model: ChatComposerModel,
    target: ComposerTarget,
    visit: ChatDraftPdfVisit,
    attachments: List<DraftChatAttachment>,
    listPaneWidth: Dp?,
    onBack: () -> Unit,
) {
    val byKey = remember(attachments) { attachments.filter { it.staged }.associateBy { it.key } }
    val active = byKey[visit.key]
    val file = remember(model, active?.key) { active?.let { model.attachmentFile(it.key) } }
    var localReadable by remember(file) { mutableStateOf(file != null) }
    LaunchedWhenInteractive(file) {
        localReadable =
            file != null && withContext(Dispatchers.IO) { file.isFile && file.canRead() }
    }
    val activeReadable = active?.takeIf { localReadable }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var expanded by rememberImageViewerExpanded()
    var writing by remember { mutableStateOf(false) }
    var sharing by remember { mutableStateOf(false) }
    var pickerKey by rememberDraftPdfSaveTarget()
    var result by remember { mutableStateOf<Pair<String, ArtifactSaveResult>?>(null) }
    val snackbar = remember(visit.key) { SnackbarHostState() }
    ArtifactSavedFeedback(snackbar, result?.takeIf { it.first == visit.key }) {
        if (result === it) result = null
    }
    fun current(key: String): Boolean =
        model.draftPdfVisit === visit &&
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
                        if (outcome != ArtifactSaveResult.Saved || current(key)) {
                            result = key to outcome
                        }
                    } finally {
                        writing = false
                    }
                }
            }
        }
    val wide = listPaneWidth != null
    ImageViewerSurface(
        wide = wide,
        expanded = expanded,
        setExpanded = { expanded = it },
        onBack = onBack,
        overlayStart = listPaneWidth ?: 0.dp,
        toolbar = { fullWindow, toggle ->
            ImageViewerToolbar(
                backLabel = R.string.back,
                onBack = onBack,
                wide = wide,
                expanded = fullWindow,
                onExpand = toggle,
                saveEnabled = !sharing && !writing && pickerKey == null,
                onSave =
                    activeReadable?.let { pdf ->
                        {
                            if (!sharing && !writing && pickerKey == null && current(pdf.key)) {
                                pickerKey = pdf.key
                                result = null
                                try {
                                    save.launch(
                                        Intent(Intent.ACTION_CREATE_DOCUMENT)
                                            .addCategory(Intent.CATEGORY_OPENABLE)
                                            .setType(pdf.resolvedContentType())
                                            .putExtra(Intent.EXTRA_TITLE, pdf.filename),
                                    )
                                } catch (_: ActivityNotFoundException) {
                                    pickerKey = null
                                    result = pdf.key to ArtifactSaveResult.Failed
                                }
                            }
                        }
                    },
                onShare =
                    activeReadable?.let { pdf ->
                        {
                            if (!sharing && !writing && pickerKey == null && current(pdf.key)) {
                                sharing = true
                                result = null
                                scope.launch {
                                    try {
                                        val shared =
                                            shareOriginalFile(
                                                context,
                                                pdf.filename,
                                                pdf.resolvedContentType(),
                                            ) { copy ->
                                                val copied =
                                                    copyDraftFile(model.attachmentFile(pdf.key)) {
                                                        copy.outputStream()
                                                    }
                                                if (current(pdf.key)) copied
                                                else ArtifactSaveResult.Denied
                                            }
                                        if (shared != ArtifactSaveResult.Saved) {
                                            result = pdf.key to shared
                                        }
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        result = pdf.key to ArtifactSaveResult.Failed
                                    } finally {
                                        sharing = false
                                    }
                                }
                            }
                        }
                    },
                onSource = null,
                links = null,
                imageActions = false,
                wideDetailInset = false,
            )
        },
    ) { modifier ->
        PdfViewerPage(
            preview = null,
            model = null,
            description = active?.filename,
            modifier = modifier,
            active = true,
            localFile = file,
            unavailableLocal = active == null || !localReadable,
            saveResult = result?.second?.takeIf { active?.key == result?.first },
            shareSnackbar = snackbar,
            sharing = sharing,
        )
    }
}
