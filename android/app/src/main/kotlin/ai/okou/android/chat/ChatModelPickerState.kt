package ai.okou.android.chat

import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.api.generated.CreateThreadRequestReasoningEffort
import ai.okou.android.api.generated.SetThreadModelRequestReasoningEffort
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.settings.DefaultModelChoice
import ai.okou.android.settings.DefaultModelOptions
import ai.okou.android.settings.DefaultModelSettings
import ai.okou.android.settings.DefaultModelState
import ai.okou.android.settings.ModelEffort
import ai.okou.android.settings.ModelPickerContent
import ai.okou.android.settings.ModelPickerPage
import ai.okou.android.settings.ModelProvider
import ai.okou.android.settings.ModelSpeed
import ai.okou.android.settings.modelProviderIcon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.focus.FocusRequester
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
    val draftSelection = if (thread == null) draft ?: defaults.draftDefaults() else null
    val tier = thread?.serviceTier
    private val catalog = defaults.options
    private val rawSelectedId =
        if (thread != null) thread.selectedModel.takeUnless(::isAutoDefaultModel)
        else draftSelection?.model
    val selectedId = catalog?.resolve(rawSelectedId) ?: rawSelectedId
    val choice = catalog?.choices?.firstOrNull { it.id == selectedId }
    val effort = choice?.let { model ->
        if (thread != null) {
            val saved = thread.modelSettings?.get(model.id)?.effort?.name
            model.efforts.firstOrNull { it.name == saved } ?: model.defaultEffort
        } else {
            draftSelection?.effortFor(model)
        }
    }
    val speed =
        when {
            thread != null ->
                when (tier) {
                    ChatArchiveChatThreadsItemServiceTier.ULTRAFAST -> ModelSpeed.Ultrafast
                    ChatArchiveChatThreadsItemServiceTier.PRIORITY -> ModelSpeed.Fast
                    null -> ModelSpeed.Standard
                }
            draftSelection?.fast == true && choice?.fastMultiplier != null -> ModelSpeed.Fast
            else -> ModelSpeed.Standard
        }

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

internal fun composerModelMark(picker: ChatModelPickerState?): ComposerModelMark {
    val choice = picker?.choice
    return when {
        picker == null -> ComposerModelMark.Default
        picker.selectedId == null ->
            ComposerModelMark(
                modelProviderIcon(ModelProvider.BUILT_IN),
                company = false,
                brand = true,
            )
        choice == null -> ComposerModelMark.Default
        else ->
            ComposerModelMark(
                modelProviderIcon(choice.provider),
                company = choice.provider != ModelProvider.BUILT_IN,
                brand = choice.provider == ModelProvider.BUILT_IN,
            )
    }
}

@Composable
internal fun rememberWorkspaceComposerModelControls(
    defaultModel: DefaultModelSettings?,
    modelPicker: ChatModelPickerState?,
    composer: ChatComposerModel,
    target: ComposerTarget,
): ComposerModelControls? {
    if (defaultModel == null && modelPicker == null) return null
    val label = modelPicker?.label().orEmpty()
    val listPageTitle =
        if (modelPicker != null) stringResource(SettingsR.string.settings_model_list) else ""
    return remember(defaultModel, modelPicker, composer, target, label, listPageTitle) {
        WorkspaceComposerModelControls(
            defaultModel = defaultModel,
            picker = modelPicker,
            composer = composer,
            target = target,
            label = label,
            listPageTitle = listPageTitle,
        )
    }
}

@Stable
private class WorkspaceComposerModelControls(
    private val defaultModel: DefaultModelSettings?,
    private val picker: ChatModelPickerState?,
    private val composer: ChatComposerModel,
    private val target: ComposerTarget,
    override val label: String,
    override val listPageTitle: String,
) : ComposerModelControls {
    override val mark: ComposerModelMark = composerModelMark(picker)
    override val selectionKnown: Boolean = picker?.selectionKnown == true
    override val visible: Boolean = picker?.visible == true
    override val enabled: Boolean = picker?.enabled == true
    override val opens: Boolean = picker?.opens == true
    override val needsAttention: Boolean = picker?.needsAttention == true
    override val catalogUnavailable: Boolean =
        picker?.defaults?.let { it.catalogUnavailable && it.options == null } == true
    override val hasPicker: Boolean = picker != null
    override val optionsOwner: Any? = defaultModel

    override fun setOptionsVisible(visible: Boolean) {
        defaultModel?.showComposerOptions(visible)
    }

    override fun resolveSendPolicy(): DraftModelPolicy? =
        defaultModel?.state?.value?.options?.asDraftModelPolicy()

    @Composable
    override fun PickerContent(
        listPage: Boolean,
        openList: (Boolean) -> Unit,
        focusedModel: MutableState<String?>,
        backFocus: FocusRequester,
    ) {
        ChatOptionsModelPage(
            page = if (listPage) ModelPickerPage.Models else ModelPickerPage.Settings,
            openPage = { next -> openList(next == ModelPickerPage.Models) },
            focusedModel = focusedModel,
            composer = composer,
            target = target,
            picker = picker,
            backFocus = backFocus,
        )
    }
}

@Composable
private fun ChatOptionsModelPage(
    page: ModelPickerPage,
    openPage: (ModelPickerPage) -> Unit,
    focusedModel: MutableState<String?>,
    composer: ChatComposerModel,
    target: ComposerTarget,
    picker: ChatModelPickerState?,
    backFocus: FocusRequester,
) {
    if (picker == null) return
    val modelState = picker.defaults
    val catalogUnavailable = modelState.catalogUnavailable && modelState.options == null
    val conversationModel = picker.conversation
    val selectedId = picker.selectedId
    val choice = picker.choice
    val modelChoices = picker.choices
    ModelPickerContent(
        page = page,
        openPage = openPage,
        choices = modelChoices,
        selectedId = selectedId,
        selectionKnown = picker.selectionKnown,
        effort = picker.effort,
        speed = picker.speed,
        select = { id ->
            val selectedChoice = modelChoices?.firstOrNull { it.id == id && it.canSelect }
            if (id == null || selectedChoice != null) {
                if (conversationModel != null) {
                    if (id != selectedId)
                        conversationModel.chats.saveConversationModel(
                            conversationModel.confirmed.id,
                            id,
                            null,
                            false,
                            selectingModel = true,
                        )
                } else {
                    val draft = checkNotNull(picker.draftSelection)
                    val next =
                        selectedChoice?.let {
                            draft.withModel(it, fast = id == selectedId && draft.fast)
                        } ?: draft.copy(model = null, fast = false)
                    composer.editDraftModel(target, next)
                }
            }
        },
        selectEffort = { effort ->
            if (choice != null && effort in choice.efforts) {
                if (conversationModel == null) {
                    val draft = checkNotNull(picker.draftSelection)
                    composer.editDraftModel(target, draft.withModel(choice, draft.fast, effort))
                } else if (effort != picker.effort) {
                    val preserveServerTier =
                        when (picker.tier) {
                            ChatArchiveChatThreadsItemServiceTier.ULTRAFAST ->
                                choice.supportsUltrafast
                            ChatArchiveChatThreadsItemServiceTier.PRIORITY ->
                                choice.fastMultiplier != null
                            // Another client may have selected a speed since we saw Standard.
                            null -> choice.fastMultiplier != null || choice.supportsUltrafast
                        }
                    conversationModel.chats.saveConversationModel(
                        conversationModel.confirmed.id,
                        choice.id,
                        SetThreadModelRequestReasoningEffort.valueOf(effort.name),
                        fast = if (preserveServerTier) null else false,
                    )
                }
            }
        },
        selectFast = { enabled ->
            if (choice?.fastMultiplier != null) {
                if (conversationModel == null) {
                    val draft = checkNotNull(picker.draftSelection)
                    composer.editDraftModel(target, draft.withModel(choice, fast = enabled))
                } else {
                    val nextTier =
                        if (enabled) ChatArchiveChatThreadsItemServiceTier.PRIORITY else null
                    if (nextTier != picker.tier)
                        conversationModel.chats.saveConversationModel(
                            conversationModel.confirmed.id,
                            choice.id,
                            null,
                            enabled,
                        )
                }
            }
        },
        focusedModel = focusedModel,
        backFocus = backFocus,
        catalogUnavailable = catalogUnavailable,
        catalogReadStartedAt = modelState.catalogReadStartedAt,
    )
}
