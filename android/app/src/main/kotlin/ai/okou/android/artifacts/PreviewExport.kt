package ai.okou.android.artifacts

import ai.okou.android.FeedbackReceipt
import ai.okou.android.R
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import java.io.File
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun createDocumentIntent(filename: String, contentType: String): Intent =
    Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type =
            contentType.substringBefore(';').trim().takeIf { '/' in it }
                ?: "application/octet-stream"
        putExtra(Intent.EXTRA_TITLE, filename)
    }

internal fun ContentResolver.openDocumentOutputStream(uri: Uri): OutputStream? =
    if (uri.scheme == "content") openOutputStream(uri, "wt") else null

internal fun extractDocumentResultUri(result: ActivityResult): Uri? {
    if (result.resultCode != Activity.RESULT_OK) return null
    val uri = result.data?.data ?: return null
    return uri.takeIf { it.scheme == "content" }
}

internal fun launchDocumentPicker(
    launcher: ActivityResultLauncher<Intent>,
    filename: String,
    contentType: String,
): Boolean =
    try {
        launcher.launch(createDocumentIntent(filename, contentType))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

internal suspend fun copyLocalFileToOutput(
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
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SecurityException) {
            ArtifactSaveResult.Denied
        } catch (_: Exception) {
            ArtifactSaveResult.Failed
        }
    }

@StringRes
internal fun ArtifactSaveResult.toShareFailureMessageRes(): Int? =
    when (this) {
        ArtifactSaveResult.Denied -> R.string.artifact_share_denied
        ArtifactSaveResult.Failed -> R.string.artifact_share_failed
        ArtifactSaveResult.Saving,
        ArtifactSaveResult.Saved -> null
    }

@Stable
internal class LocalPreviewExport(
    val snackbar: SnackbarHostState,
    val enabled: Boolean,
    val sharingKey: String?,
    val saveResult: Pair<String, ArtifactSaveResult>?,
    private val saveAction: (key: String, filename: String, contentType: String) -> Unit,
    private val shareAction: (key: String, performShare: suspend () -> ArtifactSaveResult) -> Unit,
) {
    val sharing: Boolean
        get() = sharingKey != null

    fun saveResultFor(key: String): ArtifactSaveResult? =
        saveResult?.second?.takeIf { saveResult.first == key }

    fun isSharing(key: String): Boolean = sharingKey == key

    fun save(key: String, filename: String, contentType: String) =
        saveAction(key, filename, contentType)

    fun share(key: String, performShare: suspend () -> ArtifactSaveResult) =
        shareAction(key, performShare)
}

@Composable
internal fun rememberLocalPreviewExport(
    activeKey: String,
    pickerTarget: MutableState<String?>,
    feedbackKey: Any = Unit,
    canStartExport: (String) -> Boolean = { true },
    acceptSaveDestination: (key: String, uri: Uri) -> Boolean = { _, _ -> true },
    writeSave: suspend (key: String, uri: Uri) -> ArtifactSaveResult,
    shouldPublishSaveResult: (key: String, outcome: ArtifactSaveResult) -> Boolean = { _, _ ->
        true
    },
    shouldReportShareFailure: (String) -> Boolean = { true },
): LocalPreviewExport {
    val scope = rememberCoroutineScope()
    val snackbar = remember(feedbackKey) { SnackbarHostState() }
    val actionFailures = remember(feedbackKey) { mutableStateListOf<FeedbackReceipt<Int>>() }
    var writingKey by remember { mutableStateOf<String?>(null) }
    var sharingKey by remember { mutableStateOf<String?>(null) }
    var saveResult by remember { mutableStateOf<Pair<String, ArtifactSaveResult>?>(null) }

    val currentActiveKey by rememberUpdatedState(activeKey)
    val currentActionFailures by rememberUpdatedState(actionFailures)
    val currentCanStartExport by rememberUpdatedState(canStartExport)
    val currentAcceptSaveDestination by rememberUpdatedState(acceptSaveDestination)
    val currentWriteSave by rememberUpdatedState(writeSave)
    val currentShouldPublishSaveResult by rememberUpdatedState(shouldPublishSaveResult)
    val currentShouldReportShareFailure by rememberUpdatedState(shouldReportShareFailure)

    val saveLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            response ->
            val key = pickerTarget.value ?: return@rememberLauncherForActivityResult
            pickerTarget.value = null
            if (response.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
            val uri = extractDocumentResultUri(response)
            if (uri == null) {
                if (currentShouldPublishSaveResult(key, ArtifactSaveResult.Failed)) {
                    saveResult = key to ArtifactSaveResult.Failed
                }
                return@rememberLauncherForActivityResult
            }
            if (!currentAcceptSaveDestination(key, uri)) return@rememberLauncherForActivityResult
            writingKey = key
            saveResult = null
            scope.launch {
                val outcome =
                    try {
                        currentWriteSave(key, uri)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        ArtifactSaveResult.Failed
                    } finally {
                        writingKey = null
                    }
                if (currentShouldPublishSaveResult(key, outcome)) {
                    saveResult = key to outcome
                }
            }
        }

    val effectiveSaveResult = writingKey?.let { it to ArtifactSaveResult.Saving } ?: saveResult

    ArtifactExportFeedback(
        snackbar = snackbar,
        failure = actionFailures.firstOrNull(),
        dismissFailure = { actionFailures.remove(it) },
        saveResult = effectiveSaveResult?.takeIf { it.first == activeKey },
        dismissSaved = { consumed -> if (saveResult === consumed) saveResult = null },
    )

    fun isBusyNow(): Boolean =
        writingKey != null || sharingKey != null || pickerTarget.value != null

    return LocalPreviewExport(
        snackbar = snackbar,
        enabled = !isBusyNow(),
        sharingKey = sharingKey,
        saveResult = effectiveSaveResult,
        saveAction = { key, filename, contentType ->
            if (!isBusyNow() && currentCanStartExport(key)) {
                saveResult = null
                currentActionFailures.clear()
                pickerTarget.value = key
                if (!launchDocumentPicker(saveLauncher, filename, contentType)) {
                    pickerTarget.value = null
                    if (currentShouldPublishSaveResult(key, ArtifactSaveResult.Failed)) {
                        saveResult = key to ArtifactSaveResult.Failed
                    }
                }
            }
        },
        shareAction = { key, performShare ->
            if (!isBusyNow() && currentCanStartExport(key)) {
                saveResult = null
                currentActionFailures.clear()
                sharingKey = key
                scope.launch {
                    val outcome =
                        try {
                            performShare()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            ArtifactSaveResult.Failed
                        } finally {
                            sharingKey = null
                        }
                    val message = outcome.toShareFailureMessageRes()
                    if (message != null && currentShouldReportShareFailure(key)) {
                        val active = saveResult
                        if (
                            active != null &&
                                active.first == currentActiveKey &&
                                active.second == ArtifactSaveResult.Saved
                        ) {
                            saveResult = null
                        }
                        currentActionFailures.add(FeedbackReceipt(message))
                    }
                }
            }
        },
    )
}
