package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.R
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetDescription
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.SettingsSheetFeedbackPlacement
import ai.okou.android.artifacts.ArtifactSaveResult
import ai.okou.android.artifacts.LocalFileState
import ai.okou.android.artifacts.PreviewHandoffKind
import ai.okou.android.artifacts.copyLocalFileToOutput
import ai.okou.android.artifacts.executeExportOpen
import ai.okou.android.artifacts.normalizeExportMediaType
import ai.okou.android.artifacts.openDocumentOutputStream
import ai.okou.android.artifacts.openOriginalFile
import ai.okou.android.artifacts.rememberLocalDocumentSave
import ai.okou.android.artifacts.rememberPackageOpenConfirmation
import ai.okou.android.artifacts.rememberPreviewHandoff
import ai.okou.android.artifacts.sanitizeAttachmentFilename
import ai.okou.android.artifacts.toOpenFailureMessageRes
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.OkouResultCard
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.isShortWindowHeight
import ai.okou.android.showFeedbackFailure
import ai.okou.android.showFeedbackResult
import ai.okou.android.state.rememberLocalFileSaveTarget
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.launch

private const val AttachmentExportKey = "attachment"

/** A file Okou cannot show: the result card names it, and one main button opens it elsewhere. */
@Composable
internal fun ChatAttachmentFilePreview(
    filename: String,
    contentType: String,
    size: Long?,
    file: LocalFileState,
    tooLarge: Boolean = false,
    loadingKey: String? = null,
    close: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val savedMessage = stringResource(MediaR.string.artifact_saved)
    val saveDeniedMessage = stringResource(MediaR.string.artifact_save_denied)
    val saveFailedMessage = stringResource(MediaR.string.artifact_save_failed)
    val mediaType = normalizeExportMediaType(contentType, filename)
    val safeFilename = sanitizeAttachmentFilename(filename)
    val readyFile = (file as? LocalFileState.Ready)?.file?.takeUnless { tooLarge }
    val currentReadyFile by rememberUpdatedState(readyFile)
    val loading = !tooLarge && file is LocalFileState.Loading
    val unavailable = !tooLarge && file is LocalFileState.Unavailable
    val openKey = "$safeFilename:$contentType:${readyFile?.path.orEmpty()}"
    val pickerTargetState = rememberLocalFileSaveTarget()
    val documentSave =
        rememberLocalDocumentSave(
            pickerTarget = pickerTargetState,
            writeSave = { _, uri ->
                val targetFile =
                    currentReadyFile ?: return@rememberLocalDocumentSave ArtifactSaveResult.Failed
                copyLocalFileToOutput(targetFile) {
                    context.contentResolver.openDocumentOutputStream(uri)
                }
            },
            onOutcome = { _, outcome ->
                when (outcome) {
                    ArtifactSaveResult.Saved ->
                        scope.launch { snackbar.showFeedbackResult(savedMessage) }
                    ArtifactSaveResult.Denied ->
                        scope.launch { snackbar.showFeedbackFailure(saveDeniedMessage) }
                    ArtifactSaveResult.Failed ->
                        scope.launch { snackbar.showFeedbackFailure(saveFailedMessage) }
                    ArtifactSaveResult.Saving -> Unit
                }
            },
        )
    val currentSaveBusy by rememberUpdatedState(documentSave.busy)
    val isSaveBusyNow: () -> Boolean = { currentSaveBusy || pickerTargetState.value != null }
    val handoff =
        rememberPreviewHandoff(
            activeKey = openKey,
            canStart = { !isSaveBusyNow() && currentReadyFile != null },
            onStarted = { snackbar.currentSnackbarData?.dismiss() },
            onFailure = { _, messageRes ->
                scope.launch { snackbar.showFeedbackFailure(resources.getString(messageRes)) }
            },
        )
    val packageConfirmation =
        rememberPackageOpenConfirmation(
            activeKey = openKey,
            enabled = readyFile != null && !isSaveBusyNow() && !handoff.active,
            canConfirm = { currentReadyFile != null && !isSaveBusyNow() && !handoff.active },
        )
    val actionsEnabled = !isSaveBusyNow() && !handoff.active && !packageConfirmation.active
    fun save() {
        if (!actionsEnabled || isSaveBusyNow() || handoff.active || currentReadyFile == null) return
        snackbar.currentSnackbarData?.dismiss()
        if (!documentSave.launch(AttachmentExportKey, safeFilename, mediaType)) {
            scope.launch { snackbar.showFeedbackFailure(saveFailedMessage) }
        }
    }
    fun openWith() {
        packageConfirmation.request(safeFilename, contentType) { allowPackageInstall ->
            val targetFile = currentReadyFile ?: return@request
            handoff.start(PreviewHandoffKind.Open, openKey) {
                executeExportOpen {
                    openOriginalFile(
                        context = context,
                        filename = safeFilename,
                        contentType = contentType,
                        canCommit = { currentReadyFile == targetFile && !isSaveBusyNow() },
                        allowPackageInstall = allowPackageInstall,
                    ) { copy ->
                        val copied = copyLocalFileToOutput(targetFile) { copy.outputStream() }
                        if (currentReadyFile == targetFile) copied else ArtifactSaveResult.Failed
                    }
                }
                    .toOpenFailureMessageRes()
            }
        }
    }
    val handleClose: () -> Unit = {
        packageConfirmation.dismiss()
        handoff.cancel()
        close()
    }
    // Feedback covers a short window's body, so the file's name goes in the header there.
    val short = isShortWindowHeight()
    SettingsSheet(
        title = if (short) filename else stringResource(ArtifactsR.string.artifact_file),
        titleMaxLines = if (short) 1 else Int.MAX_VALUE,
        onDismiss = handleClose,
        pinActions = true,
        animateSize = true,
        fullScreenInShortWindow = true,
        feedback =
            SettingsSheetFeedback(
                snackbar,
                if (short) SettingsSheetFeedbackPlacement.BodyOverlay
                else SettingsSheetFeedbackPlacement.OutsidePanel,
            ),
        actions =
            if (readyFile == null) null
            else {
                {
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(OkouSpace.sm),
                    ) {
                        OkouActionButton(
                            label = stringResource(UiR.string.instructions_save),
                            onClick = ::save,
                            enabled = actionsEnabled,
                            treatment = OkouActionTreatment.Outline,
                        )
                        OkouActionButton(
                            label = stringResource(MediaR.string.artifact_open_with),
                            onClick = ::openWith,
                            enabled = actionsEnabled,
                        )
                    }
                }
            },
    ) {
        val summary = attachmentSummary(mediaType, size, filename)
        if (short) {
            SettingsSheetDescription(summary)
        } else {
            OkouResultCard(
                title = filename,
                detail = summary,
                icon = attachmentIcon(mediaType, filename),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        when {
            tooLarge -> SettingsSheetDescription(stringResource(R.string.chat_attachment_too_large))
            unavailable ->
                SettingsSheetDescription(
                    stringResource(R.string.chat_attachment_preview_unavailable),
                )
            loading -> ConversationActionSkeleton(loadingKey ?: filename, "mail-part-skeleton")
            else ->
                SettingsSheetDescription(stringResource(MediaR.string.artifact_preview_unsupported))
        }
    }
}
