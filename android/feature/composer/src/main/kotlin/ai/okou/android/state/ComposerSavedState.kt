package ai.okou.android.state

import ai.okou.android.chat.DraftInput
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.IntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange

internal data class UploadedAttachmentReturn(
    val selection: TextRange,
    val focused: Boolean,
    val keyboard: Boolean,
)

@Composable
internal fun rememberUploadedAttachmentReturn(
    targetKey: String,
): MutableState<UploadedAttachmentReturn?> =
    rememberSaveable(
        targetKey,
        stateSaver =
            listSaver<UploadedAttachmentReturn?, Any>(
                save = { value ->
                    value?.let {
                        listOf(it.selection.start, it.selection.end, it.focused, it.keyboard)
                    } ?: emptyList()
                },
                restore = {
                    if (it.isEmpty()) null
                    else
                        UploadedAttachmentReturn(
                            TextRange(it[0] as Int, it[1] as Int),
                            it[2] as Boolean,
                            it[3] as Boolean,
                        )
                },
            ),
    ) {
        mutableStateOf<UploadedAttachmentReturn?>(null)
    }

/** A first-send receipt can move the draft while the external activity is open. */
@Composable
private fun <T : Any> rememberPendingResult(fallback: Saver<T?, Any>): MutableState<T?> {
    // Across rotation the composer still owns the live DraftInput. Only process death needs
    // the saved keys, which may predate the receipt.
    val saver = retain {
        var live: T? = null
        Saver<T?, Any>(
            save = { value ->
                live = value
                with(fallback) { save(value) }
            },
            restore = { live ?: fallback.restore(it) },
        )
    }
    return rememberSaveable(stateSaver = saver) { mutableStateOf(null) }
}

internal data class AttachmentPickerSelection(val draft: DraftInput, val replacing: String?)

@Composable
internal fun rememberAttachmentPickerSelection(): MutableState<AttachmentPickerSelection?> =
    rememberPendingResult(
        fallback =
            listSaver<AttachmentPickerSelection?, String>(
                save = { selection ->
                    if (selection == null) emptyList()
                    else
                        listOf(
                            selection.draft.key,
                            selection.draft.source,
                            selection.replacing.orEmpty(),
                        )
                },
                restore = { values ->
                    values.firstOrNull()?.let {
                        AttachmentPickerSelection(
                            DraftInput(it, values[1]),
                            values[2].ifEmpty { null },
                        )
                    }
                },
            ),
    )

internal data class PendingCameraCapture(
    val workspaceKey: String,
    val draft: DraftInput,
    val captureId: String,
    val filename: String,
    val captured: Boolean = false,
)

@Composable
internal fun rememberPendingCameraCapture(): MutableState<PendingCameraCapture?> =
    rememberPendingResult(
        fallback =
            listSaver<PendingCameraCapture?, String>(
                save = { pending ->
                    if (pending == null) emptyList()
                    else
                        listOf(
                            pending.workspaceKey,
                            pending.draft.key,
                            pending.draft.source,
                            pending.captureId,
                            pending.filename,
                            pending.captured.toString(),
                        )
                },
                restore = { values ->
                    val captured = values.getOrNull(5)?.toBooleanStrictOrNull()
                    if (
                        values.size == 6 &&
                            captured != null &&
                            values.take(5).all { it.isNotEmpty() }
                    ) {
                        PendingCameraCapture(
                            workspaceKey = values[0],
                            draft = DraftInput(values[1], values[2]),
                            captureId = values[3],
                            filename = values[4],
                            captured = captured,
                        )
                    } else null
                },
            ),
    )

internal enum class ComposerOptionsPage {
    Closed,
    Options,
    Model,
    ModelList,
    Templates,
    TemplateSettings,
    ChromeProfiles,
    Visualization,
}

internal data class ComposerOptionsPresentation(
    val page: ComposerOptionsPage = ComposerOptionsPage.Closed,
    val restoreEditor: Boolean = false,
    val restoreKeyboard: Boolean = false,
    val direct: Boolean = false,
    val blockId: String? = null,
    val presentationId: String? = null,
    val pptx: Boolean = false,
    val theme: String? = null,
)

@Composable
internal fun rememberComposerOptions(targetKey: String): MutableState<ComposerOptionsPresentation> =
    rememberSaveable(
        targetKey,
        stateSaver =
            listSaver<ComposerOptionsPresentation, Any>(
                save = { value ->
                    listOf(
                        value.page.name,
                        value.restoreEditor,
                        value.restoreKeyboard,
                        value.direct,
                        value.blockId.orEmpty(),
                        value.presentationId.orEmpty(),
                        value.pptx,
                        value.theme.orEmpty(),
                    )
                },
                restore = { values ->
                    ComposerOptionsPresentation(
                        ComposerOptionsPage.entries.firstOrNull { it.name == values[0] }
                            ?: ComposerOptionsPage.Closed,
                        values[1] as Boolean,
                        values[2] as Boolean,
                        values.getOrNull(3) == true,
                        (values.getOrNull(4) as? String)?.ifEmpty { null },
                        (values.getOrNull(5) as? String)?.ifEmpty { null },
                        values.getOrNull(6) == true,
                        (values.getOrNull(7) as? String)?.ifEmpty { null },
                    )
                },
            ),
    ) {
        mutableStateOf(ComposerOptionsPresentation())
    }

@Composable
fun rememberDismissedComposerOptions(): MutableState<List<String>> =
    rememberSaveable(
        stateSaver =
            listSaver<List<String>, String>(
                save = { it.takeLast(SavedStatePolicy.CONVERSATION_STATES) },
                restore = { it.takeLast(SavedStatePolicy.CONVERSATION_STATES) },
            ),
    ) {
        mutableStateOf(emptyList())
    }

internal class JournalEditor(val state: TextFieldState) {
    // A first-send receipt can rename the draft while this editor is waiting for focus.
    var keyboardRequested by mutableStateOf(false)
    internal var attached = false
    internal var hydrated = false
    private val revision = mutableIntStateOf(0)
    val externalRevision: IntState
        get() = revision

    private var lastSyncedText: String? = null
    val text: String
        get() = state.text.toString()

    val selection: TextRange
        get() = state.selection

    val composition: TextRange?
        get() = state.composition

    fun recordCommittedText(text: String) {
        lastSyncedText = text
    }

    fun replace(text: String, selection: TextRange = TextRange(text.length)) {
        val clamped = clampSelection(selection, text.length)
        state.edit {
            replace(0, length, text)
            this.selection = clamped
        }
        lastSyncedText = text
    }

    fun select(selection: TextRange) {
        val clamped = clampSelection(selection, state.text.length)
        if (state.selection == clamped) return
        state.edit { this.selection = clamped }
    }

    internal fun hydrate(text: String, saved: IntArray?, replacementSelection: TextRange) {
        if (hydrated) return
        hydrated = true
        lastSyncedText = text
        val current = state.text.toString()
        if (current == text && text.isNotEmpty()) return
        val restored =
            if (
                saved != null &&
                    saved.size == 4 &&
                    saved[2] == text.length &&
                    saved[3] == text.hashCode()
            ) {
                TextRange(saved[0].coerceIn(0, text.length), saved[1].coerceIn(0, text.length))
            } else {
                clampSelection(replacementSelection, text.length)
            }
        if (current != text || state.selection != restored) {
            if (current != text) revision.intValue++
            state.edit {
                replace(0, length, text)
                selection = restored
            }
        }
    }

    internal fun adoptExternal(text: String, replacementSelection: TextRange) {
        if (text == lastSyncedText) return
        lastSyncedText = text
        revision.intValue++
        if (state.text.toString() == text) return
        val clamped = clampSelection(replacementSelection, text.length)
        state.edit {
            replace(0, length, text)
            selection = clamped
        }
    }

    private fun clampSelection(selection: TextRange, length: Int): TextRange =
        TextRange(selection.start.coerceIn(0, length), selection.end.coerceIn(0, length))
}

private class SavedJournalSelection(
    val state: TextFieldState,
    var text: String,
    var replacementSelection: TextRange,
    val restored: IntArray?,
)

/** Wait for journal hydration before consuming the restored native selection. */
@Composable
internal fun rememberJournalEditor(
    text: String?,
    target: Any = Unit,
    replacementSelection: TextRange = TextRange(text?.length ?: 0),
): JournalEditor {
    val editor = remember(target) { JournalEditor(TextFieldState()) }
    if (text == null) {
        SideEffect { editor.attached = true }
        return editor
    }
    val saved =
        rememberSaveable(
            target,
            saver =
                listSaver(
                    save = { holder ->
                        val current = holder.text
                        val selection =
                            if (holder.state.text.toString() == current) holder.state.selection
                            else holder.replacementSelection
                        listOf(selection.start, selection.end, current.length, current.hashCode())
                    },
                    restore = { ints ->
                        SavedJournalSelection(
                            editor.state,
                            text,
                            replacementSelection,
                            ints.takeIf { it.size == 4 }?.toIntArray(),
                        )
                    },
                ),
        ) {
            SavedJournalSelection(editor.state, text, replacementSelection, null)
        }
    saved.text = text
    saved.replacementSelection = replacementSelection
    if (!editor.attached && !editor.hydrated) {
        editor.hydrate(text, saved.restored, replacementSelection)
    }
    SideEffect {
        editor.attached = true
        if (!editor.hydrated) editor.hydrate(text, saved.restored, replacementSelection)
        else editor.adoptExternal(text, replacementSelection)
    }
    return editor
}
