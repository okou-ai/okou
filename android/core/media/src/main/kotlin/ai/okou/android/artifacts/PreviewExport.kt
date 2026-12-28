package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.FeedbackReceipt
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.api.FALLBACK_BINARY_MIME_TYPE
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import java.io.File
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

fun createDocumentIntent(filename: String, contentType: String): Intent =
    Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = normalizeConcreteMimeType(contentType) ?: FALLBACK_BINARY_MIME_TYPE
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

/**
 * The picker can return before a restored preview finishes downloading. A null source means access
 * to the original file was lost.
 */
@Composable
fun rememberLocalFileSaveWriter(
    source: (key: String) -> LocalFileState?,
): suspend (String, Uri) -> ArtifactSaveResult {
    val resolver = LocalContext.current.contentResolver
    val currentSource by rememberUpdatedState(source)
    return { key, uri ->
        val state = snapshotFlow { currentSource(key) }.first { it != LocalFileState.Loading }
        when (state) {
            null -> ArtifactSaveResult.Denied
            is LocalFileState.Ready ->
                copyLocalFileToOutput(state.file) { resolver.openDocumentOutputStream(uri) }
            else -> ArtifactSaveResult.Failed
        }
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
    private val launchAction: (filename: String, contentType: String) -> Boolean,
) {
    val busy: Boolean
        get() = writingKey != null || picking

    fun launch(filename: String, contentType: String): Boolean = launchAction(filename, contentType)
}

@Composable
fun rememberLocalDocumentSave(
    activeKey: String,
    pickerTarget: MutableState<String?>,
    acceptDestination: (key: String) -> Boolean = { true },
    writeSave: suspend (key: String, uri: Uri) -> ArtifactSaveResult,
    onOutcome: (key: String, outcome: ArtifactSaveResult) -> Unit,
    onInvalidDestination: (key: String) -> Unit = { onOutcome(it, ArtifactSaveResult.Failed) },
    onWriteStarted: (key: String) -> Unit = {},
): LocalDocumentSave {
    // Keep the launcher registered to consume late results, but cancel work on a source change.
    val scope = key(activeKey) { rememberCoroutineScope() }
    var writing by remember(activeKey) { mutableStateOf(false) }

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
            if (key != activeKey || response.resultCode != Activity.RESULT_OK) {
                return@rememberLauncherForActivityResult
            }
            val uri = extractDocumentResultUri(response)
            if (uri == null) {
                currentOnInvalidDestination(key)
                return@rememberLauncherForActivityResult
            }
            if (!currentAcceptDestination(key)) return@rememberLauncherForActivityResult
            writing = true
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
                        writing = false
                    }
                currentOnOutcome(key, outcome)
            }
        }

    return LocalDocumentSave(
        writingKey = activeKey.takeIf { writing },
        picking = pickerTarget.value != null,
        launchAction = { filename, contentType ->
            pickerTarget.value = activeKey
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

private class PendingPackageOpen(
    val key: String,
    val displayName: String,
    val onConfirmed: () -> Unit,
)

@Stable
class PackageOpenConfirmation(
    private val isActive: () -> Boolean,
    private val requestAction:
        (
            filename: String,
            contentType: String,
            onOpen: (allowPackageInstall: Boolean) -> Unit,
        ) -> Unit,
    private val dismissAction: () -> Unit,
) {
    val active: Boolean
        get() = isActive()

    fun request(
        filename: String,
        contentType: String,
        onOpen: (allowPackageInstall: Boolean) -> Unit,
    ) = requestAction(filename, contentType, onOpen)

    fun dismiss() = dismissAction()
}

/**
 * Gates `Open with` handoff for Android package installer payloads behind an explicit
 * [OkouConfirmationDialog]. Non-package files proceed immediately without prompting, and any open
 * confirmation dismisses automatically when [activeKey], interactivity, or [enabled] changes.
 */
@Composable
fun rememberPackageOpenConfirmation(
    activeKey: String,
    enabled: Boolean = true,
    canConfirm: () -> Boolean = { true },
): PackageOpenConfirmation {
    val interactive = LocalDestinationInteractive.current
    val pendingState = remember { mutableStateOf<PendingPackageOpen?>(null) }

    val currentActiveKey by rememberUpdatedState(activeKey)
    val currentInteractive by rememberUpdatedState(interactive)
    val currentEnabled by rememberUpdatedState(enabled)
    val currentCanConfirm by rememberUpdatedState(canConfirm)

    fun dismiss() {
        pendingState.value = null
    }

    DisposableEffect(activeKey, interactive, enabled) {
        val current = pendingState.value
        if (current != null && (!interactive || !enabled || current.key != activeKey)) {
            pendingState.value = null
        }
        onDispose {}
    }

    val pending = pendingState.value
    if (pending != null && interactive && enabled && pending.key == activeKey) {
        OkouConfirmationDialog(
            title = stringResource(R.string.artifact_open_package_title),
            confirm = stringResource(R.string.artifact_open_package_confirm),
            onDismiss = ::dismiss,
            onConfirm = {
                val confirmed = pendingState.value
                pendingState.value = null
                if (
                    confirmed === pending &&
                        currentInteractive &&
                        currentEnabled &&
                        confirmed.key == currentActiveKey &&
                        currentCanConfirm()
                ) {
                    confirmed.onConfirmed()
                }
            },
            confirmEnabled = enabled && canConfirm(),
        ) {
            Text(stringResource(R.string.artifact_open_package_message, pending.displayName))
        }
    }

    return PackageOpenConfirmation(
        isActive = { pendingState.value != null },
        requestAction = { filename, contentType, onOpen ->
            if (
                currentInteractive &&
                    currentEnabled &&
                    pendingState.value == null &&
                    currentCanConfirm()
            ) {
                if (requiresPackageInstallConfirmation(contentType, filename)) {
                    pendingState.value =
                        PendingPackageOpen(
                            key = currentActiveKey,
                            displayName = sanitizeExternalOpenDisplayName(filename),
                            onConfirmed = { onOpen(true) },
                        )
                } else {
                    onOpen(false)
                }
            }
        },
        dismissAction = ::dismiss,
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
    private val openAction:
        (
            key: String,
            filename: String,
            contentType: String,
            performOpen: suspend (allowPackageInstall: Boolean) -> ArtifactOpenResult,
        ) -> Unit,
    private val cancelAction: () -> Unit,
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

    fun openWith(
        key: String,
        filename: String,
        contentType: String,
        performOpen: suspend (allowPackageInstall: Boolean) -> ArtifactOpenResult,
    ) = openAction(key, filename, contentType, performOpen)

    fun cancelHandoff() = cancelAction()

    fun reportFeedback(notice: CopyFeedbackNotice) = feedbackAction(notice)
}

@Stable
class PreviewExportFeedback
internal constructor(
    val snackbar: SnackbarHostState,
    private val reportFailureAction: (Int) -> Unit,
    private val reportNoticeAction: (CopyFeedbackNotice) -> Unit,
    private val clearTransientAction: () -> Unit,
) {
    fun reportFailure(@StringRes message: Int) = reportFailureAction(message)

    fun reportNotice(notice: CopyFeedbackNotice) = reportNoticeAction(notice)

    fun clearTransient() = clearTransientAction()
}

@Composable
fun rememberPreviewExportFeedback(
    saveResult: Pair<String, ArtifactSaveResult>?,
    dismissSaveResult: (Pair<String, ArtifactSaveResult>) -> Unit,
    feedbackKey: Any = Unit,
    onBeforeFailure: () -> Unit = {},
): PreviewExportFeedback {
    val snackbar = remember(feedbackKey) { SnackbarHostState() }
    val actionFailures = remember(feedbackKey) { mutableStateListOf<FeedbackReceipt<Int>>() }
    val copyResultState = remember(feedbackKey) { mutableStateOf<FeedbackReceipt<Int>?>(null) }

    val currentActionFailures by rememberUpdatedState(actionFailures)
    val currentCopyResult by rememberUpdatedState(copyResultState)
    val currentOnBeforeFailure by rememberUpdatedState(onBeforeFailure)

    LaunchedEffect(saveResult) {
        if (saveResult?.second?.toSaveFailureMessageRes() != null) {
            currentCopyResult.value = null
        }
    }

    ArtifactExportFeedback(
        snackbar = snackbar,
        failure = actionFailures.firstOrNull(),
        dismissFailure = { actionFailures.remove(it) },
        saveResult = saveResult,
        dismissSaveResult = dismissSaveResult,
        copyResult = copyResultState.value,
        dismissCopied = { if (copyResultState.value === it) copyResultState.value = null },
    )

    fun reportFailure(@StringRes message: Int) {
        currentCopyResult.value = null
        currentOnBeforeFailure()
        currentActionFailures.add(FeedbackReceipt(message))
    }

    return remember(snackbar) {
        PreviewExportFeedback(
            snackbar = snackbar,
            reportFailureAction = ::reportFailure,
            reportNoticeAction = { notice ->
                if (notice.isError) reportFailure(notice.message)
                else currentCopyResult.value = FeedbackReceipt(notice.message)
            },
            clearTransientAction = {
                currentCopyResult.value = null
                currentActionFailures.clear()
            },
        )
    }
}

@Composable
fun rememberLocalPreviewExport(
    activeKey: String,
    pickerTarget: MutableState<String?>,
    feedbackKey: Any = Unit,
    canStartExport: (String) -> Boolean = { true },
    openEnabled: Boolean = true,
    isCurrentDestination: () -> Boolean = { true },
    acceptSaveDestination: (key: String) -> Boolean = { true },
    writeSave: suspend (key: String, uri: Uri) -> ArtifactSaveResult,
    shouldPublishSaveResult: (key: String, outcome: ArtifactSaveResult) -> Boolean = { _, _ ->
        true
    },
    shouldReportShareFailure: (String) -> Boolean = { true },
): LocalPreviewExport {
    var saveResult by remember { mutableStateOf<Pair<String, ArtifactSaveResult>?>(null) }

    LaunchedEffect(feedbackKey) {
        if (saveResult?.second != ArtifactSaveResult.Saving) saveResult = null
    }

    val currentActiveKey by rememberUpdatedState(activeKey)
    val currentCanStartExport by rememberUpdatedState(canStartExport)
    val currentIsCurrentDestination by rememberUpdatedState(isCurrentDestination)
    val currentShouldPublishSaveResult by rememberUpdatedState(shouldPublishSaveResult)
    val currentShouldReportShareFailure by rememberUpdatedState(shouldReportShareFailure)

    val documentSave =
        rememberLocalDocumentSave(
            activeKey = activeKey,
            pickerTarget = pickerTarget,
            acceptDestination = acceptSaveDestination,
            writeSave = writeSave,
            onWriteStarted = { saveResult = null },
            onOutcome = { key, outcome ->
                if (currentShouldPublishSaveResult(key, outcome)) {
                    saveResult = key to outcome
                }
            },
        )

    val effectiveSaveResult =
        documentSave.writingKey?.let { it to ArtifactSaveResult.Saving } ?: saveResult

    val feedback =
        rememberPreviewExportFeedback(
            saveResult = effectiveSaveResult?.takeIf { it.first == activeKey },
            dismissSaveResult = { consumed -> if (saveResult === consumed) saveResult = null },
            feedbackKey = feedbackKey,
            onBeforeFailure = {
                if (saveResult?.second != ArtifactSaveResult.Saving) saveResult = null
            },
        )

    fun isSaveBusyNow(): Boolean = documentSave.busy || pickerTarget.value != null

    val handoff =
        rememberPreviewHandoff(
            activeKey = activeKey,
            canStart = { key -> !isSaveBusyNow() && currentCanStartExport(key) },
            isStillActive = { currentIsCurrentDestination() },
            onStarted = {
                saveResult = null
                feedback.clearTransient()
            },
            onFailure = { key, message ->
                if (currentShouldReportShareFailure(key)) feedback.reportFailure(message)
            },
        )

    val packageConfirmation =
        rememberPackageOpenConfirmation(
            activeKey = activeKey,
            enabled = openEnabled && !isSaveBusyNow() && !handoff.active,
            canConfirm = {
                currentIsCurrentDestination() && currentCanStartExport(currentActiveKey)
            },
        )

    return LocalPreviewExport(
        snackbar = feedback.snackbar,
        enabled = !isSaveBusyNow() && !handoff.active && !packageConfirmation.active,
        handoff = handoff,
        saveResult = effectiveSaveResult,
        saveAction = { key, filename, contentType ->
            if (
                key == currentActiveKey &&
                    !isSaveBusyNow() &&
                    !handoff.active &&
                    !packageConfirmation.active &&
                    currentIsCurrentDestination() &&
                    currentCanStartExport(key)
            ) {
                saveResult = null
                feedback.clearTransient()
                if (!documentSave.launch(filename, contentType)) {
                    if (currentShouldPublishSaveResult(key, ArtifactSaveResult.Failed)) {
                        saveResult = key to ArtifactSaveResult.Failed
                    }
                }
            }
        },
        shareAction = { key, performShare ->
            if (!packageConfirmation.active) {
                handoff.start(PreviewHandoffKind.Share, key) {
                    executeExportShare(performShare).toShareFailureMessageRes()
                }
            }
        },
        openAction = { key, filename, contentType, performOpen ->
            if (key == currentActiveKey) {
                packageConfirmation.request(filename, contentType) { allowPackageInstall ->
                    handoff.start(PreviewHandoffKind.Open, key) {
                        executeExportOpen { performOpen(allowPackageInstall) }
                            .toOpenFailureMessageRes()
                    }
                }
            }
        },
        cancelAction = {
            packageConfirmation.dismiss()
            handoff.cancel()
        },
        feedbackAction = feedback::reportNotice,
    )
}
