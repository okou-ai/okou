package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.FeedbackReceipt
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.core.media.R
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

fun createDocumentIntent(filename: String, contentType: String): Intent =
    Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type =
            contentType.substringBefore(';').trim().takeIf { '/' in it }
                ?: "application/octet-stream"
        putExtra(Intent.EXTRA_TITLE, filename)
    }

fun ContentResolver.openDocumentOutputStream(uri: Uri): OutputStream? =
    if (uri.scheme == "content") openOutputStream(uri, "wt") else null

fun extractDocumentResultUri(result: ActivityResult): Uri? {
    if (result.resultCode != Activity.RESULT_OK) return null
    val uri = result.data?.data ?: return null
    return uri.takeIf { it.scheme == "content" }
}

fun launchDocumentPicker(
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

suspend fun copyLocalFileToOutput(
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

suspend fun executeExportShare(
    performShare: suspend () -> ArtifactSaveResult,
): ArtifactSaveResult =
    try {
        performShare()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        ArtifactSaveResult.Failed
    }

suspend fun executeExportOpen(
    performOpen: suspend () -> ArtifactOpenResult,
): ArtifactOpenResult =
    try {
        performOpen()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        ArtifactOpenResult.Failed
    }

@StringRes
fun ArtifactSaveResult.toShareFailureMessageRes(): Int? =
    when (this) {
        ArtifactSaveResult.Denied -> R.string.artifact_share_denied
        ArtifactSaveResult.Failed -> R.string.artifact_share_failed
        ArtifactSaveResult.Saving,
        ArtifactSaveResult.Saved -> null
    }

@StringRes
fun ArtifactOpenResult.toOpenFailureMessageRes(): Int? =
    when (this) {
        ArtifactOpenResult.NoApp -> R.string.artifact_open_no_app
        ArtifactOpenResult.Denied -> R.string.artifact_open_denied
        ArtifactOpenResult.Failed -> R.string.artifact_open_failed
        ArtifactOpenResult.Opened -> null
    }

@Stable
class LocalDocumentSave(
    val writingKey: String?,
    val picking: Boolean,
    private val launchAction: (key: String, filename: String, contentType: String) -> Boolean,
) {
    val busy: Boolean
        get() = writingKey != null || picking

    fun launch(key: String, filename: String, contentType: String): Boolean =
        launchAction(key, filename, contentType)
}

@Composable
fun rememberLocalDocumentSave(
    pickerTarget: MutableState<String?>,
    acceptDestination: (key: String) -> Boolean = { true },
    writeSave: suspend (key: String, uri: Uri) -> ArtifactSaveResult,
    onOutcome: (key: String, outcome: ArtifactSaveResult) -> Unit,
    onInvalidDestination: (key: String) -> Unit = { onOutcome(it, ArtifactSaveResult.Failed) },
    onWriteStarted: (key: String) -> Unit = {},
): LocalDocumentSave {
    val scope = rememberCoroutineScope()
    var writingKey by remember { mutableStateOf<String?>(null) }

    val currentAcceptDestination by rememberUpdatedState(acceptDestination)
    val currentWriteSave by rememberUpdatedState(writeSave)
    val currentOnOutcome by rememberUpdatedState(onOutcome)
    val currentOnInvalidDestination by rememberUpdatedState(onInvalidDestination)
    val currentOnWriteStarted by rememberUpdatedState(onWriteStarted)

    val saveLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            response ->
            val key = pickerTarget.value ?: return@rememberLauncherForActivityResult
            pickerTarget.value = null
            if (response.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
            val uri = extractDocumentResultUri(response)
            if (uri == null) {
                currentOnInvalidDestination(key)
                return@rememberLauncherForActivityResult
            }
            if (!currentAcceptDestination(key)) return@rememberLauncherForActivityResult
            writingKey = key
            currentOnWriteStarted(key)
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
                currentOnOutcome(key, outcome)
            }
        }

    return LocalDocumentSave(
        writingKey = writingKey,
        picking = pickerTarget.value != null,
        launchAction = { key, filename, contentType ->
            pickerTarget.value = key
            if (launchDocumentPicker(saveLauncher, filename, contentType)) {
                true
            } else {
                pickerTarget.value = null
                false
            }
        },
    )
}

enum class PreviewHandoffKind {
    Share,
    Open,
}

@Stable
class PreviewHandoff(
    private val activeKindState: State<PreviewHandoffKind?>,
    private val activeKeyState: State<String?>,
    private val startAction:
        (
            kind: PreviewHandoffKind,
            key: String,
            run: suspend () -> Int?,
        ) -> Unit,
    private val cancelAction: () -> Unit,
) {
    val active: Boolean
        get() = activeKindState.value != null

    fun isActive(kind: PreviewHandoffKind): Boolean = activeKindState.value == kind

    fun isActive(kind: PreviewHandoffKind, key: String): Boolean =
        activeKindState.value == kind && activeKeyState.value == key

    fun start(kind: PreviewHandoffKind, key: String, run: suspend () -> Int?) =
        startAction(kind, key, run)

    fun cancel() = cancelAction()
}

/**
 * Coordinates one mutually exclusive foreground export handoff ([PreviewHandoffKind.Share] or
 * [PreviewHandoffKind.Open]) for a preview destination, cancelling synchronously when the active
 * item changes, interactivity is lost, or navigation calls [PreviewHandoff.cancel].
 */
@Composable
fun rememberPreviewHandoff(
    activeKey: String,
    canStart: (key: String) -> Boolean,
    isStillActive: () -> Boolean = { true },
    onStarted: () -> Unit = {},
    onFailure: (key: String, message: Int) -> Unit,
): PreviewHandoff {
    val scope = rememberCoroutineScope()
    val interactive = LocalDestinationInteractive.current
    val activeKindState = remember { mutableStateOf<PreviewHandoffKind?>(null) }
    val activeKeyState = remember { mutableStateOf<String?>(null) }
    var activeJob by remember { mutableStateOf<Job?>(null) }

    val currentActiveKey by rememberUpdatedState(activeKey)
    val currentInteractive by rememberUpdatedState(interactive)
    val currentCanStart by rememberUpdatedState(canStart)
    val currentIsStillActive by rememberUpdatedState(isStillActive)
    val currentOnStarted by rememberUpdatedState(onStarted)
    val currentOnFailure by rememberUpdatedState(onFailure)

    fun cancelActive() {
        val job = activeJob
        if (job != null || activeKindState.value != null || activeKeyState.value != null) {
            activeJob = null
            activeKindState.value = null
            activeKeyState.value = null
            job?.cancel()
        }
    }

    DisposableEffect(activeKey, interactive) {
        if (activeKindState.value != null && (!interactive || activeKeyState.value != activeKey)) {
            cancelActive()
        }
        onDispose {}
    }

    return PreviewHandoff(
        activeKindState = activeKindState,
        activeKeyState = activeKeyState,
        startAction = { kind, key, run ->
            if (
                currentInteractive &&
                    key == currentActiveKey &&
                    activeKindState.value == null &&
                    currentIsStillActive() &&
                    currentCanStart(key)
            ) {
                currentOnStarted()
                activeKindState.value = kind
                activeKeyState.value = key
                lateinit var launchedJob: Job
                launchedJob =
                    scope.launch(start = CoroutineStart.LAZY) {
                        var currentAttempt = false
                        val failureMessage =
                            try {
                                run()
                            } finally {
                                currentAttempt = activeJob === launchedJob
                                if (currentAttempt) {
                                    activeJob = null
                                    activeKindState.value = null
                                    activeKeyState.value = null
                                }
                            }
                        if (
                            currentAttempt &&
                                failureMessage != null &&
                                currentInteractive &&
                                key == currentActiveKey &&
                                currentIsStillActive()
                        ) {
                            currentOnFailure(key, failureMessage)
                        }
                    }
                activeJob = launchedJob
                launchedJob.start()
            }
        },
        cancelAction = ::cancelActive,
    )
}

@Stable
class LocalPreviewExport(
    val snackbar: SnackbarHostState,
    val enabled: Boolean,
    private val handoff: PreviewHandoff,
    private val saveResult: Pair<String, ArtifactSaveResult>?,
    private val saveAction: (key: String, filename: String, contentType: String) -> Unit,
    private val shareAction: (key: String, performShare: suspend () -> ArtifactSaveResult) -> Unit,
    private val openAction: (key: String, performOpen: suspend () -> ArtifactOpenResult) -> Unit,
    private val feedbackAction: (CopyFeedbackNotice) -> Unit,
) {
    fun saveResultFor(key: String): ArtifactSaveResult? =
        saveResult?.second?.takeIf { saveResult.first == key }

    fun isSharing(key: String): Boolean = handoff.isActive(PreviewHandoffKind.Share, key)

    fun isOpening(key: String): Boolean = handoff.isActive(PreviewHandoffKind.Open, key)

    fun save(key: String, filename: String, contentType: String) =
        saveAction(key, filename, contentType)

    fun share(key: String, performShare: suspend () -> ArtifactSaveResult) =
        shareAction(key, performShare)

    fun openWith(key: String, performOpen: suspend () -> ArtifactOpenResult) =
        openAction(key, performOpen)

    fun cancelHandoff() = handoff.cancel()

    fun reportFeedback(notice: CopyFeedbackNotice) = feedbackAction(notice)
}

@Composable
fun rememberLocalPreviewExport(
    activeKey: String,
    pickerTarget: MutableState<String?>,
    feedbackKey: Any = Unit,
    canStartExport: (String) -> Boolean = { true },
    isCurrentDestination: () -> Boolean = { true },
    acceptSaveDestination: (key: String) -> Boolean = { true },
    writeSave: suspend (key: String, uri: Uri) -> ArtifactSaveResult,
    shouldPublishSaveResult: (key: String, outcome: ArtifactSaveResult) -> Boolean = { _, _ ->
        true
    },
    shouldReportShareFailure: (String) -> Boolean = { true },
): LocalPreviewExport {
    val snackbar = remember(feedbackKey) { SnackbarHostState() }
    val actionFailures = remember(feedbackKey) { mutableStateListOf<FeedbackReceipt<Int>>() }
    val copyResultState = remember(feedbackKey) { mutableStateOf<FeedbackReceipt<Int>?>(null) }
    var saveResult by remember { mutableStateOf<Pair<String, ArtifactSaveResult>?>(null) }

    LaunchedEffect(feedbackKey) {
        if (saveResult?.second != ArtifactSaveResult.Saving) saveResult = null
    }

    val currentActionFailures by rememberUpdatedState(actionFailures)
    val currentCopyResult by rememberUpdatedState(copyResultState)
    val currentCanStartExport by rememberUpdatedState(canStartExport)
    val currentIsCurrentDestination by rememberUpdatedState(isCurrentDestination)
    val currentShouldPublishSaveResult by rememberUpdatedState(shouldPublishSaveResult)
    val currentShouldReportShareFailure by rememberUpdatedState(shouldReportShareFailure)

    fun reportFailure(@StringRes message: Int) {
        currentCopyResult.value = null
        if (saveResult?.second != ArtifactSaveResult.Saving) saveResult = null
        currentActionFailures.add(FeedbackReceipt(message))
    }

    val documentSave =
        rememberLocalDocumentSave(
            pickerTarget = pickerTarget,
            acceptDestination = acceptSaveDestination,
            writeSave = writeSave,
            onWriteStarted = { saveResult = null },
            onOutcome = { key, outcome ->
                if (currentShouldPublishSaveResult(key, outcome)) {
                    if (outcome.toSaveFailureMessageRes() != null) currentCopyResult.value = null
                    saveResult = key to outcome
                }
            },
        )

    val effectiveSaveResult =
        documentSave.writingKey?.let { it to ArtifactSaveResult.Saving } ?: saveResult

    ArtifactExportFeedback(
        snackbar = snackbar,
        failure = actionFailures.firstOrNull(),
        dismissFailure = { actionFailures.remove(it) },
        saveResult = effectiveSaveResult?.takeIf { it.first == activeKey },
        dismissSaveResult = { consumed -> if (saveResult === consumed) saveResult = null },
        copyResult = copyResultState.value,
        dismissCopied = { if (copyResultState.value === it) copyResultState.value = null },
    )

    fun isSaveBusyNow(): Boolean = documentSave.busy || pickerTarget.value != null

    val handoff =
        rememberPreviewHandoff(
            activeKey = activeKey,
            canStart = { key -> !isSaveBusyNow() && currentCanStartExport(key) },
            isStillActive = { currentIsCurrentDestination() },
            onStarted = {
                saveResult = null
                currentCopyResult.value = null
                currentActionFailures.clear()
            },
            onFailure = { key, message ->
                if (currentShouldReportShareFailure(key)) reportFailure(message)
            },
        )

    return LocalPreviewExport(
        snackbar = snackbar,
        enabled = !isSaveBusyNow() && !handoff.active,
        handoff = handoff,
        saveResult = effectiveSaveResult,
        saveAction = { key, filename, contentType ->
            if (
                !isSaveBusyNow() &&
                    !handoff.active &&
                    currentIsCurrentDestination() &&
                    currentCanStartExport(key)
            ) {
                saveResult = null
                currentCopyResult.value = null
                currentActionFailures.clear()
                if (!documentSave.launch(key, filename, contentType)) {
                    if (currentShouldPublishSaveResult(key, ArtifactSaveResult.Failed)) {
                        saveResult = key to ArtifactSaveResult.Failed
                    }
                }
            }
        },
        shareAction = { key, performShare ->
            handoff.start(PreviewHandoffKind.Share, key) {
                executeExportShare(performShare).toShareFailureMessageRes()
            }
        },
        openAction = { key, performOpen ->
            handoff.start(PreviewHandoffKind.Open, key) {
                executeExportOpen(performOpen).toOpenFailureMessageRes()
            }
        },
        feedbackAction = { notice ->
            if (notice.isError) reportFailure(notice.message)
            else currentCopyResult.value = FeedbackReceipt(notice.message)
        },
    )
}
