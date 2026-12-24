package ai.okou.android.chat

import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.api.generated.CreateThreadRequestReasoningEffort
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.settings.DefaultModelChoice
import ai.okou.android.settings.DefaultModelOptions
import ai.okou.android.settings.DefaultModelSettings
import ai.okou.android.settings.DefaultModelState
import ai.okou.android.settings.ModelEffort
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal data class ConversationModelControls(
    val chats: ChatListModel,
    val confirmed: ConfirmedChat,
    val edits: ConversationModelEdits?,
)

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

    // A confirmed "auto" and an unread preference both resolve to a null picker ID.
    val selectionKnown =
        thread != null || draft != null || draftReady && defaults.confirmedSelectionKnown
    val visible =
        !selectionKnown ||
            selectedId != null ||
            catalog == null ||
            catalog.choices.any { it.canSelect }

    val choices =
        catalog?.choices?.takeIf { thread != null || defaults.record != null && draftReady }

    /** The chosen model can no longer answer, so a send would fail until another is picked. */
    val needsAttention =
        selectionKnown && catalog != null && selectedId != null && choice?.canSelect != true

    val enabled = visible && choices != null && (thread != null || draftEditable)
    /** A failed catalog still opens the sheet, which says so; a submitted choice does not. */
    val opens =
        enabled ||
            visible &&
                catalog == null &&
                defaults.catalogUnavailable &&
                (thread != null || draftEditable)

    @Composable
    fun label(): String =
        choice?.label
            ?: selectedId?.let { id ->
                defaults.record
                    ?.takeIf { conversation == null && id == it.confirmed.selectedModel }
                    ?.confirmedLabel ?: id
            }
            ?: stringResource(SettingsR.string.settings_auto_model)
}

private fun ConfirmedChat.modelSelection() =
    DraftModelSelection(
        selectedModel.takeUnless(::isAutoDefaultModel),
        modelSettings
            .orEmpty()
            .mapNotNull { (id, settings) ->
                settings.effort?.let { id to CreateThreadRequestReasoningEffort.valueOf(it.name) }
            }
            .toMap(),
        fast = serviceTier == ChatArchiveChatThreadsItemServiceTier.PRIORITY,
    )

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
    // Keep the submitted selection visible (disabled) until the accepted chat reaches the list.
    val ready by
        remember(composer, newTarget) {
            derivedStateOf(structuralEqualityPolicy()) {
                newTarget != null && composer.value.displaysDraftModel(newTarget)
            }
        }
    val draft =
        if (ready && newTarget != null) rememberDraftModelSelection(composer, newTarget).value
        else null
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

internal fun DefaultModelState.draftDefaults(): DraftModelSelection {
    val confirmed = record?.confirmed
    val model = confirmed?.selectedModel?.takeUnless(::isAutoDefaultModel)
    return DraftModelSelection(
        options?.resolve(model) ?: model,
        confirmed
            ?.modelSettings
            .orEmpty()
            .mapNotNull { (id, settings) ->
                settings.effort?.let { id to CreateThreadRequestReasoningEffort.valueOf(it.name) }
            }
            .toMap(),
        confirmed?.serviceTier != null,
    )
}

internal fun DraftModelSelection.effortFor(choice: DefaultModelChoice): ModelEffort? =
    choice.efforts.firstOrNull { it.name == efforts[choice.id]?.name } ?: choice.defaultEffort

internal fun DraftModelSelection.withModel(
    choice: DefaultModelChoice,
    fast: Boolean,
    effort: ModelEffort? = effortFor(choice),
): DraftModelSelection =
    copy(
        model = choice.id,
        efforts =
            if (effort == null) efforts - choice.id
            else efforts + (choice.id to CreateThreadRequestReasoningEffort.valueOf(effort.name)),
        fast = fast && choice.fastMultiplier != null,
    )

internal fun DefaultModelOptions.asDraftModelPolicy(): DraftModelPolicy =
    DraftModelPolicy { selection ->
        val selected = resolve(selection.model) ?: selection.model
        val capability = choices.firstOrNull { it.id == selected && it.canSelect }
        val effort =
            capability
                ?.let { selection.effortFor(it) }
                ?.let { CreateThreadRequestReasoningEffort.valueOf(it.name) }
        ResolvedDraftModel(
            model = selected,
            reasoningEffort = effort,
            fast = selected != null && selection.fast && capability?.fastMultiplier != null,
        )
    }
