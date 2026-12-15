package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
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
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelChildren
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

internal fun extractDocumentResultUri(
    result: ActivityResult,
    requireContentScheme: Boolean = true,
): Uri? {
    if (result.resultCode != Activity.RESULT_OK) return null
    val uri = result.data?.data ?: return null
    return if (!requireContentScheme || uri.scheme == "content") uri else null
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
        } catch (_: IOException) {
            ArtifactSaveResult.Failed
        } catch (_: SecurityException) {
            ArtifactSaveResult.Denied
        }
    }

@StringRes
internal fun ArtifactSaveResult.toShareFailureMessageRes(
    distinguishDenied: Boolean = true,
): Int? =
    when (this) {
        ArtifactSaveResult.Denied ->
            if (distinguishDenied) R.string.artifact_share_denied
            else R.string.artifact_share_failed
        ArtifactSaveResult.Failed -> R.string.artifact_share_failed
        ArtifactSaveResult.Saving,
        ArtifactSaveResult.Saved -> null
    }

@Stable
internal interface PreviewPickerTarget {
    val activeKey: String?

    fun begin(key: String)

    fun consume(): String?

    fun clear()
}

internal fun MutableState<String?>.asPreviewPickerTarget(): PreviewPickerTarget =
    object : PreviewPickerTarget {
        override val activeKey: String?
            get() = value

        override fun begin(key: String) {
            value = key
        }

        override fun consume(): String? {
            val current = value
            value = null
            return current
        }

        override fun clear() {
            value = null
        }
    }

@Stable
internal class PreviewExportController(
    val snackbar: SnackbarHostState,
    val enabled: Boolean,
    val writing: Boolean,
    val sharingKey: String?,
    val saveResult: Pair<String, ArtifactSaveResult>?,
    private val saveAction: (key: String, filename: String, contentType: String) -> Unit,
    private val shareAction: (key: String, performShare: suspend () -> ArtifactSaveResult) -> Unit,
    private val reportFailureAction: (Int) -> Unit,
    private val reportCopyFeedbackAction: (CopyFeedbackNotice) -> Unit,
    private val cancelAndClearFeedbackAction: () -> Unit,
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

    fun reportFailure(@StringRes message: Int) = reportFailureAction(message)

    fun reportCopyFeedback(notice: CopyFeedbackNotice) = reportCopyFeedbackAction(notice)

    fun cancelAndClearFeedback() = cancelAndClearFeedbackAction()
}

@Composable
internal fun rememberPreviewExportController(
    activeKey: String,
    pickerTarget: PreviewPickerTarget,
    feedbackKey: Any = Unit,
    snackbar: SnackbarHostState = remember(feedbackKey) { SnackbarHostState() },
    externalSaveLauncher: ActivityResultLauncher<Intent>? = null,
    externalSaveResult: Pair<String, ArtifactSaveResult>? = null,
    dismissExternalSaved: ((Pair<String, ArtifactSaveResult>) -> Unit)? = null,
    dismissActiveExternalSaved: (() -> Unit)? = null,
    externalBusy: Boolean = false,
    isExternalBusyNow: () -> Boolean = { externalBusy },
    canStartExport: (String) -> Boolean = { true },
    clearFailuresOnStart: Boolean = false,
    onBeforeExport: () -> Unit = {},
    onPickerLaunchStarted: (String) -> Unit = {},
    onPickerLaunchFailed: (String) -> Unit = {},
    requireContentScheme: Boolean = true,
    acceptSaveDestination: (key: String, uri: Uri) -> Boolean = { _, _ -> true },
    writeSave: (suspend (key: String, uri: Uri) -> ArtifactSaveResult)? = null,
    showSavingStatus: Boolean = true,
    shouldPublishSaveResult: (key: String, outcome: ArtifactSaveResult) -> Boolean = { _, _ ->
        true
    },
    onSaveCompleted: ((key: String, outcome: ArtifactSaveResult) -> Unit)? = null,
    distinguishShareDenied: Boolean = true,
    shouldReportShareFailure: (String) -> Boolean = { true },
    manageFeedback: Boolean = true,
): PreviewExportController {
    val scope = rememberCoroutineScope()
    val actionFailures = remember(feedbackKey) { mutableStateListOf<FeedbackReceipt<Int>>() }
    val copyResultState = remember(feedbackKey) { mutableStateOf<FeedbackReceipt<Int>?>(null) }
    var writingKey by remember { mutableStateOf<String?>(null) }
    var sharingKey by remember { mutableStateOf<String?>(null) }
    var localSaveResult by remember { mutableStateOf<Pair<String, ArtifactSaveResult>?>(null) }

    val currentActiveKey by rememberUpdatedState(activeKey)
    val currentActionFailures by rememberUpdatedState(actionFailures)
    val currentCopyResultState by rememberUpdatedState(copyResultState)
    val currentDismissExternalSaved by rememberUpdatedState(dismissExternalSaved)
    val currentDismissActiveExternalSaved by rememberUpdatedState(dismissActiveExternalSaved)
    val currentIsExternalBusyNow by rememberUpdatedState(isExternalBusyNow)
    val currentCanStartExport by rememberUpdatedState(canStartExport)
    val currentOnBeforeExport by rememberUpdatedState(onBeforeExport)
    val currentOnPickerLaunchStarted by rememberUpdatedState(onPickerLaunchStarted)
    val currentOnPickerLaunchFailed by rememberUpdatedState(onPickerLaunchFailed)
    val currentAcceptSaveDestination by rememberUpdatedState(acceptSaveDestination)
    val currentWriteSave by rememberUpdatedState(writeSave)
    val currentShouldPublishSaveResult by rememberUpdatedState(shouldPublishSaveResult)
    val currentOnSaveCompleted by rememberUpdatedState(onSaveCompleted)
    val currentShouldReportShareFailure by rememberUpdatedState(shouldReportShareFailure)

    val saveLauncher =
        externalSaveLauncher
            ?: rememberLauncherForActivityResult(
                ActivityResultContracts.StartActivityForResult(),
            ) { response ->
                val key = pickerTarget.consume() ?: return@rememberLauncherForActivityResult
                val uri =
                    extractDocumentResultUri(response, requireContentScheme)
                        ?: return@rememberLauncherForActivityResult
                if (!currentAcceptSaveDestination(key, uri))
                    return@rememberLauncherForActivityResult
                val writer = currentWriteSave ?: return@rememberLauncherForActivityResult
                writingKey = key
                localSaveResult = null
                scope.launch {
                    val outcome =
                        try {
                            writer(key, uri)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            ArtifactSaveResult.Failed
                        } finally {
                            writingKey = null
                        }
                    if (currentShouldPublishSaveResult(key, outcome)) {
                        localSaveResult = key to outcome
                    }
                    currentOnSaveCompleted?.invoke(key, outcome)
                }
            }

    val activeWritingKey = writingKey
    val effectiveSaveResult: Pair<String, ArtifactSaveResult>? =
        when {
            showSavingStatus && activeWritingKey != null ->
                activeWritingKey to ArtifactSaveResult.Saving
            localSaveResult != null -> localSaveResult
            else -> externalSaveResult
        }

    if (manageFeedback) {
        ArtifactExportFeedback(
            snackbar = snackbar,
            failure = actionFailures.firstOrNull(),
            dismissFailure = { actionFailures.remove(it) },
            saveResult = effectiveSaveResult?.takeIf { it.first == activeKey },
            dismissSaved = { consumed ->
                if (localSaveResult === consumed) {
                    localSaveResult = null
                } else {
                    currentDismissExternalSaved?.invoke(consumed)
                }
            },
            copyResult = copyResultState.value,
            dismissCopied = { if (copyResultState.value === it) copyResultState.value = null },
        )
    }

    fun reportFailure(@StringRes message: Int) {
        currentCopyResultState.value = null
        val activeLocal = localSaveResult
        if (
            activeLocal != null &&
                activeLocal.first == currentActiveKey &&
                activeLocal.second == ArtifactSaveResult.Saved
        ) {
            localSaveResult = null
        }
        currentDismissActiveExternalSaved?.invoke()
        currentActionFailures.add(FeedbackReceipt(message))
    }

    fun isBusyNow(): Boolean =
        currentIsExternalBusyNow() ||
            writingKey != null ||
            sharingKey != null ||
            pickerTarget.activeKey != null

    val enabled =
        !externalBusy && writingKey == null && sharingKey == null && pickerTarget.activeKey == null

    return PreviewExportController(
        snackbar = snackbar,
        enabled = enabled,
        writing = writingKey != null,
        sharingKey = sharingKey,
        saveResult = effectiveSaveResult,
        saveAction = { key, filename, contentType ->
            if (!isBusyNow() && currentCanStartExport(key)) {
                currentOnBeforeExport()
                localSaveResult = null
                if (clearFailuresOnStart) currentActionFailures.clear()
                pickerTarget.begin(key)
                currentOnPickerLaunchStarted(key)
                if (!launchDocumentPicker(saveLauncher, filename, contentType)) {
                    pickerTarget.clear()
                    currentOnPickerLaunchFailed(key)
                    if (currentShouldPublishSaveResult(key, ArtifactSaveResult.Failed)) {
                        localSaveResult = key to ArtifactSaveResult.Failed
                    }
                    currentOnSaveCompleted?.invoke(key, ArtifactSaveResult.Failed)
                }
            }
        },
        shareAction = { key, performShare ->
            if (!isBusyNow() && currentCanStartExport(key)) {
                currentOnBeforeExport()
                localSaveResult = null
                if (clearFailuresOnStart) currentActionFailures.clear()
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
                    val message = outcome.toShareFailureMessageRes(distinguishShareDenied)
                    if (message != null && currentShouldReportShareFailure(key)) {
                        reportFailure(message)
                    }
                }
            }
        },
        reportFailureAction = ::reportFailure,
        reportCopyFeedbackAction = { notice ->
            if (notice.isError) reportFailure(notice.message)
            else currentCopyResultState.value = FeedbackReceipt(notice.message)
        },
        cancelAndClearFeedbackAction = {
            scope.coroutineContext.cancelChildren()
            currentActionFailures.clear()
            currentCopyResultState.value = null
        },
    )
}
