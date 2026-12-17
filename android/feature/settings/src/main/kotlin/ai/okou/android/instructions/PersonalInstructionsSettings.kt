package ai.okou.android.instructions

import ai.okou.android.ContentIllustrationLayout
import ai.okou.android.ContentReadFailure
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouFormActions
import ai.okou.android.OkouFormFieldSupport
import ai.okou.android.OkouFormLayout
import ai.okou.android.OkouMotion
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.canAdoptConfirmedForm
import ai.okou.android.collectFocusedSelection
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R
import ai.okou.android.okouFormInputStyle
import ai.okou.android.okouFormSupportingLineHeight
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberPaneReadFeedback
import ai.okou.android.replaceTextPreservingSelection
import ai.okou.android.restoreFormSelection
import ai.okou.android.state.rememberJournalTextField
import ai.okou.android.state.rememberSettingsFlag
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withContext

/** The native field owns input and selection. The shared owner receives immutable text edits. */
private class InstructionsInput(val field: TextFieldState) {
    private var presented = field.text.toString()
    private val inputChanges = Channel<Unit>(Channel.CONFLATED)
    private var changed = false

    val inputTransformation = InputTransformation {
        // Signal even if multiple user edits return to the same text within a frame.
        if (changes.changeCount != 0 && !originalText.contentEquals(asCharSequence())) {
            changed = true
            inputChanges.trySend(Unit)
        }
    }

    suspend fun observe(model: PersonalInstructionsModel, onEdit: () -> Unit) {
        // Process native change signals after the input transaction commits.
        withContext(Dispatchers.Main) {
            merge(
                    inputChanges.receiveAsFlow(),
                    snapshotFlow { field.text.toString() to field.composition }.map { Unit },
                    model.uiState.map { it.content }.distinctUntilChanged().map { Unit },
                )
                .collect { synchronize(model, onEdit) }
        }
    }

    fun synchronize(model: PersonalInstructionsModel, onEdit: () -> Unit) {
        val text = field.text.toString()
        val edited = changed || text != presented
        changed = false
        if (edited && model.uiState.value.canEdit) {
            model.edit(text)
            onEdit()
        }
        val current = model.uiState.value
        // The owner has accepted any native edit and already resolved its draft against the read.
        if (text != current.content && current.canEdit && !canAdoptConfirmedForm(false, field))
            return
        presented = current.content
        field.replaceTextPreservingSelection(presented)
    }
}

private data class InstructionsDiscard(
    val revision: Long,
    val selection: TextRange?,
    val editorScroll: Int,
    val panelScroll: Int,
    val keyboardVisible: Boolean,
)

@Composable
fun PersonalInstructionsSettings(
    model: PersonalInstructionsModel?,
    dismiss: () -> Unit,
    actionsEnabled: Boolean = true,
    startupReadFailed: Boolean = false,
) {
    val activated = rememberDestinationActivated(model)
    if (!LocalDestinationInteractive.current || !activated) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val modelState = model?.uiState?.collectAsStateWithLifecycle()
    val state = modelState?.value ?: remember { PersonalInstructionsState() }
    var opened by rememberSettingsFlag()
    if (model != null) {
        DisposableEffect(model) {
            val read = model.uiState.value.read
            val restoring = opened && read != InstructionsRead.Idle
            model.open(restoring)
            opened = true
            onDispose { model.closePanel() }
        }
        var firstResume by remember(model) { mutableStateOf(true) }
        LifecycleResumeEffect(model) {
            if (!firstResume) model.refreshFromForeground()
            firstResume = false
            onPauseOrDispose {}
        }
    }
    var closeAfterSave by rememberSettingsFlag()
    var discard by remember(model) { mutableStateOf<InstructionsDiscard?>(null) }
    var restoreDiscard by remember(model) { mutableStateOf<InstructionsDiscard?>(null) }
    val editorScroll = rememberScrollState()
    val panelScroll = rememberScrollState()
    var editorFocused by rememberSettingsFlag()
    var editorKeyboardVisible by rememberSettingsFlag()
    fun closeSheet() {
        model?.closePanel(clearFeedback = true)
        dismiss()
    }
    LaunchedEffect(closeAfterSave, state.phase, state.saveConfirmed) {
        if (closeAfterSave && state.phase == InstructionsPhase.Ready && state.saveConfirmed) {
            closeAfterSave = false
            closeSheet()
        }
    }
    val title = stringResource(R.string.instructions_title)
    val announcements = model?.refreshFailureAnnouncement ?: remember { PaneReadAnnouncements() }
    val snackbar =
        rememberPaneReadFeedback(
            announcements,
            state.refreshFailure,
            R.string.instructions_refresh_failed,
        )
    val editing =
        if (
            model != null &&
                state.read != InstructionsRead.Unavailable &&
                (state.saved != null || state.draft != null)
        ) {
            val field = rememberJournalTextField(state.content)
            val input = remember(field, model) { InstructionsInput(field) }
            LaunchedEffect(input) { input.observe(model) { closeAfterSave = false } }
            input
        } else null
    var retainedSelection by remember(editing) { mutableStateOf<TextRange?>(null) }
    val fieldError =
        if (state.content.contains('\u0000')) stringResource(R.string.instructions_invalid)
        else null
    val saveFailed = state.localFailure || state.saveRejected
    val requestFeedback =
        when {
            state.localFailure && state.draft == null -> R.string.instructions_draft_clear_failed
            saveFailed -> R.string.instructions_save_rejected
            state.read == InstructionsRead.Failed && editing != null ->
                R.string.instructions_load_failed
            else -> null
        }?.let { stringResource(it) }
    val supportLineHeight =
        okouFormSupportingLineHeight(stringResource(R.string.instructions_save_rejected))
    val supportHeight = supportLineHeight + OkouFormLayout.SupportingTextGap
    val inputStyle = okouFormInputStyle()
    val editorPadding = OutlinedTextFieldDefaults.contentPaddingWithoutLabel()
    val editorShape = OutlinedTextFieldDefaults.shape
    val editorMinHeight =
        with(LocalDensity.current) {
            maxOf(
                112.dp,
                inputStyle.lineHeight.toDp() * 2 +
                    editorPadding.calculateTopPadding() +
                    editorPadding.calculateBottomPadding() +
                    2.dp,
            )
        }
    fun acceptNativeInput() {
        if (model != null) editing?.synchronize(model) { closeAfterSave = false }
    }
    fun confirmDismiss(): Boolean {
        acceptNativeInput()
        val current = model?.uiState?.value ?: return true
        if (current.saveInProgress) return false
        if (current.draft != null) {
            if (discard == null) {
                discard =
                    InstructionsDiscard(
                        current.draftRevision,
                        if (editorFocused) editing?.field?.selection else retainedSelection,
                        editorScroll.value,
                        panelScroll.value,
                        editorKeyboardVisible,
                    )
            }
            return false
        }
        return true
    }
    fun requestDismiss() {
        if (confirmDismiss()) closeSheet()
    }
    fun cancelDiscard() {
        restoreDiscard = discard.takeIf { editing != null }
        discard = null
    }
    LiveDestinationBackHandler {
        if (discard != null) cancelDiscard() else requestDismiss()
    }
    fun save() {
        acceptNativeInput()
        val current = model?.uiState?.value ?: return
        if (!actionsEnabled || !current.canSave) return
        closeAfterSave = true
        model.save()
    }
    SettingsSheet(
        title,
        ::requestDismiss,
        dismissible = !state.saveInProgress,
        confirmDismiss =
            if (state.saveInProgress || state.draft != null) ::confirmDismiss else null,
        fullScreenInShortWindow = true,
        actionSpacing = OkouFormLayout.GroupGap,
        retainedScroll = panelScroll,
        feedback = SettingsSheetFeedback(snackbar, manageTimeout = false),
        actions = { InstructionsActions(state, ::requestDismiss, ::save, actionsEnabled) },
    ) {
        Column(
            Modifier.fillMaxWidth().testTag("personal_instructions"),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (editing != null) {
                val focus = remember { FocusRequester() }
                val restoreFocus = remember { editorFocused }
                val restoreKeyboard = remember { editorKeyboardVisible }
                val keyboard = LocalSoftwareKeyboardController.current
                val keyboardVisible = WindowInsets.isImeVisible
                SideEffect {
                    if (
                        discard == null &&
                            restoreDiscard == null &&
                            lifecycle.currentState == Lifecycle.State.RESUMED
                    ) {
                        editorKeyboardVisible = keyboardVisible
                    }
                }
                LaunchedEffect(focus) {
                    if (restoreFocus) focus.requestFocus()
                }
                LaunchedEffect(editing) {
                    editing.field.collectFocusedSelection({ editorFocused && discard == null }) {
                        retainedSelection = it
                    }
                }
                LaunchedEffect(editing, restoreDiscard) {
                    val previous = restoreDiscard ?: return@LaunchedEffect
                    try {
                        if (focus.requestFocus()) {
                            previous.selection?.let(editing.field::restoreFormSelection)
                            if (previous.keyboardVisible) keyboard?.show() else keyboard?.hide()
                        }
                        editorScroll.scrollTo(previous.editorScroll)
                        panelScroll.scrollTo(previous.panelScroll)
                    } finally {
                        if (restoreDiscard === previous) restoreDiscard = null
                    }
                }
                val colors = MaterialTheme.colorScheme
                val message = fieldError ?: requestFeedback
                val hasError = fieldError != null || saveFailed
                OutlinedTextField(
                    state = editing.field,
                    inputTransformation = editing.inputTransformation,
                    outputTransformation =
                        rememberInstructionsMarkdown(editing.field.text.toString()),
                    modifier =
                        Modifier.fillMaxWidth()
                            .heightIn(min = editorMinHeight + supportHeight)
                            .focusRequester(focus)
                            .onFocusChanged {
                                // Window teardown should not clear the saved focus intent.
                                if (
                                    it.isFocused ||
                                        lifecycle.currentState == Lifecycle.State.RESUMED
                                ) {
                                    editorFocused = it.isFocused
                                }
                            }
                            .testTag("instructions_editor")
                            .semantics {
                                contentDescription = title
                                if (hasError && message != null) error(message)
                            },
                    textStyle = inputStyle,
                    placeholder = {
                        Text(stringResource(R.string.instructions_placeholder), style = inputStyle)
                    },
                    supportingText = {
                        OkouFormFieldSupport(
                            message,
                            if (hasError) colors.error else colors.onSurfaceVariant,
                            Modifier.animateContentSize(OkouMotion.ContentSize)
                                .heightIn(min = supportLineHeight),
                        )
                    },
                    isError = hasError,
                    lineLimits =
                        TextFieldLineLimits.MultiLine(minHeightInLines = 2, maxHeightInLines = 8),
                    keyboardOptions =
                        KeyboardOptions(
                            showKeyboardOnFocus =
                                restoreDiscard?.keyboardVisible
                                    ?: (!restoreFocus || restoreKeyboard),
                        ),
                    scrollState = editorScroll,
                    shape = editorShape,
                    contentPadding = editorPadding,
                    readOnly = !state.canEdit,
                )
            }
            val loading =
                editing == null &&
                    state.phase in setOf(InstructionsPhase.Idle, InstructionsPhase.Loading)
            if (editing == null && restoreDiscard != null) {
                SideEffect { restoreDiscard = null }
            }
            if (loading && !startupReadFailed) {
                val showSkeleton =
                    rememberContentPresentationSkeleton(
                        state.initialReadStartedAt,
                        preparing = model == null,
                    )
                val label = stringResource(R.string.instructions_loading)
                Column {
                    Box(
                        Modifier.fillMaxWidth()
                            .height(editorMinHeight)
                            .then(
                                if (showSkeleton)
                                    Modifier.background(
                                            MaterialTheme.colorScheme.surfaceContainerHigh,
                                            editorShape,
                                        )
                                        .semantics { contentDescription = label }
                                else Modifier,
                            ),
                    )
                    Spacer(Modifier.height(supportHeight))
                }
            }
            if (
                editing == null &&
                    (state.phase == InstructionsPhase.Failed || loading && startupReadFailed)
            ) {
                ContentReadFailure(
                    R.string.instructions_load_failed,
                    Modifier.fillMaxWidth().height(editorMinHeight + supportHeight),
                    failureLayout = ContentIllustrationLayout.Panel,
                )
            }
            if (state.phase == InstructionsPhase.Unavailable) {
                Text(
                    stringResource(R.string.instructions_unavailable),
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
    discard?.let { pending ->
        OkouConfirmationDialog(
            onDismiss = ::cancelDiscard,
            title = stringResource(R.string.instructions_discard),
            confirm = stringResource(R.string.instructions_discard),
            dismissLabel = stringResource(UiR.string.workflow_keep_editing),
            onConfirm = {
                discard = null
                if (model?.discardEdits(pending.revision) == true) {
                    closeAfterSave = false
                    closeSheet()
                }
            },
        ) {
            Text(stringResource(R.string.instructions_unsaved))
        }
    }
}

@Composable
private fun InstructionsActions(
    state: PersonalInstructionsState,
    cancel: () -> Unit,
    save: () -> Unit,
    actionsEnabled: Boolean,
) {
    val saving = state.phase == InstructionsPhase.Saving
    val saveLabel = stringResource(UiR.string.instructions_save)
    val savingLabel = stringResource(UiR.string.settings_saving)
    OkouFormActions(
        cancelLabel = stringResource(UiR.string.settings_cancel),
        confirmLabel = if (saving) savingLabel else saveLabel,
        cancel = cancel,
        confirm = save,
        cancelEnabled = !state.saveInProgress,
        confirmEnabled = actionsEnabled && state.canSave,
        confirmLayoutLabels = listOf(saveLabel, savingLabel),
        keepConfirmFocusWhilePending = saving,
    )
}
