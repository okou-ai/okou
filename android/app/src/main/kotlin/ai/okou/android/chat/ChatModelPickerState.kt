package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.settings.DefaultModelSettings
import ai.okou.android.settings.DefaultModelState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** The composer selection can change while a running task keeps its original model. */
internal class ChatModelPickerState(
    val defaults: DefaultModelState,
    val conversation: ConversationModelControls?,
    draft: DraftModelSelection?,
    draftReady: Boolean,
    draftEditable: Boolean,
) {
    private val thread = conversation?.confirmed?.withModelEdits(conversation.edits)
    val tier = thread?.serviceTier
    val selection = thread?.modelSelection() ?: draft ?: defaults.draftDefaults()
    private val catalog = defaults.options
    val selectedId = catalog?.resolve(selection.model) ?: selection.model
    val choice = catalog?.choices?.firstOrNull { it.id == selectedId }
    val visible = catalog == null || selectedId != null || catalog.choices.any { it.canSelect }
    val choices =
        catalog?.choices?.takeIf { thread != null || defaults.record != null && draftReady }
    val enabled = visible && choices != null && (thread != null || draftEditable)
    val effort =
        choice?.takeIf { it.canSelect }?.let { selection.effortFor(it) ?: it.efforts.firstOrNull() }
    val fast = selection.fast && choice?.fastMultiplier != null
    val ultrafast =
        tier == ChatArchiveChatThreadsItemServiceTier.ULTRAFAST && choice?.supportsUltrafast == true

    // A cold preference store starts with an empty record. Don't announce Okou as a guess.
    val showInBar =
        visible &&
            (thread != null ||
                draft != null ||
                draftReady && (selectedId != null || defaults.record?.lastRefreshMillis != null))

    @Composable
    fun label(): String =
        choice?.label
            ?: selectedId?.let { id ->
                defaults.record
                    ?.takeIf { conversation == null && id == it.confirmed.selectedModel }
                    ?.confirmedLabel ?: id
            }
            ?: stringResource(R.string.settings_auto_model)
}

@Composable
internal fun rememberDraftModelSelection(
    composer: State<ComposerState>,
    target: ComposerTarget,
): State<DraftModelSelection?> =
    remember(composer, target) {
        derivedStateOf(structuralEqualityPolicy()) { composer.value.draftModel(target) }
    }

@Composable
internal fun rememberChatModelPicker(
    settings: DefaultModelSettings?,
    conversation: ConversationModelControls?,
    newTarget: ComposerTarget?,
    composer: State<ComposerState>?,
): ChatModelPickerState? {
    if (settings == null || composer == null || conversation == null && newTarget == null)
        return null
    val defaults by settings.state.collectAsStateWithLifecycle()
    val draft = newTarget?.let { rememberDraftModelSelection(composer, it).value }
    val ready by
        remember(composer) {
            derivedStateOf(structuralEqualityPolicy()) { composer.value.journal != null }
        }
    val editable by
        remember(composer, newTarget) {
            derivedStateOf(structuralEqualityPolicy()) {
                newTarget != null && composer.value.canEditDraftModel(newTarget)
            }
        }
    return remember(defaults, conversation, draft, ready, editable) {
        ChatModelPickerState(defaults, conversation, draft, ready, editable)
    }
}
