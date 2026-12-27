package ai.okou.android.settings

import ai.okou.android.ContentReadFreshnessMillis
import ai.okou.android.FeedbackReceipt
import ai.okou.android.MemorySnapshotClock
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedWriteAttempt
import ai.okou.android.api.attemptCoalescedWrite
import ai.okou.android.api.isAccessDeniedFailure
import ai.okou.android.api.isUnauthenticatedFailure
import ai.okou.android.api.retryBoundedRead
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.isAutoDefaultModel
import ai.okou.android.markContentReadStart
import ai.okou.android.state.SettingsDestination
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

data class DefaultModelChoice(
    val id: String,
    val label: String,
    val canSelect: Boolean,
    val efforts: List<ModelEffort>,
    val defaultEffort: ModelEffort?,
    val fastMultiplier: Double?,
    val supportsUltrafast: Boolean = false,
    val reconnectRequired: Boolean = false,
    val provider: ModelProvider = ModelProvider.BUILT_IN,
    val providerLabel: String? = null,
)

data class DefaultModelOptions(
    val choices: List<DefaultModelChoice>,
) {
    fun resolve(id: String?): String? = id?.takeUnless(::isAutoDefaultModel)
}

private fun modelOptions(response: UserModelCatalog): DefaultModelOptions {
    val choices =
        response.models.mapNotNull { model ->
            if (isAutoDefaultModel(model.id)) {
                return@mapNotNull null
            }
            val canSelect = model.availability != ModelAvailability.PLAN_RESTRICTED
            val reconnectRequired = model.availability == ModelAvailability.RECONNECT_REQUIRED
            val efforts = model.efforts.orEmpty()
            val defaultEffort = model.defaultEffort?.takeIf { it in efforts }
            val tiers = model.tiers.orEmpty()
            val fastMultiplier =
                model.fastMultiplier?.takeIf {
                    canSelect && it.isFinite() && it > 0 && ModelTier.PRIORITY in tiers
                }
            DefaultModelChoice(
                model.id,
                model.name,
                canSelect,
                efforts,
                defaultEffort,
                fastMultiplier,
                supportsUltrafast = ModelTier.ULTRAFAST in tiers,
                reconnectRequired = reconnectRequired,
                provider = model.provider,
                providerLabel = response.providerLabels[model.provider.key],
            )
        }
    return DefaultModelOptions(choices)
}

enum class DefaultModelNotice {
    SaveRolledBack,
}

/** The current workspace owner keeps optimistic writes in memory until they are confirmed. */
class DefaultModelSave
internal constructor(
    val request: DefaultModelPreferenceUpdate,
    internal val pendingEfforts: Map<String, ModelEffort>,
) {
    constructor(request: DefaultModelPreferenceUpdate) : this(request, pendingEfforts(request))

    internal fun afterConfirmed(
        confirmedPatch: ModelSettingsPatch?,
        accepted: Boolean,
    ): DefaultModelSave {
        val remainingEfforts =
            if (
                accepted &&
                    confirmedPatch != null &&
                    pendingEfforts[confirmedPatch.model] == confirmedPatch.effort
            ) {
                pendingEfforts - confirmedPatch.model
            } else {
                pendingEfforts
            }
        val patch = request.modelSettingsPatch
        val nextRequest =
            if (patch != null && patch.model !in remainingEfforts) {
                request.copy(modelSettingsPatch = null)
            } else {
                request
            }
        return DefaultModelSave(nextRequest, remainingEfforts)
    }
}

private fun pendingEfforts(request: DefaultModelPreferenceUpdate): Map<String, ModelEffort> =
    request.modelSettingsPatch?.let { mapOf(it.model to it.effort) }.orEmpty()

data class DefaultModelState(
    val record: DefaultModelRecord? = null,
    val save: DefaultModelSave? = null,
    val options: DefaultModelOptions? = null,
    val catalogUnavailable: Boolean = false,
    val catalogReadStartedAt: TimeMark? = null,
    val settingsCatalogRefreshFailure: SettingsRefreshFailure? = null,
    val saveFeedback: FeedbackReceipt<DefaultModelNotice>? = null,
) {
    val pending: DefaultModelPreferenceUpdate?
        get() = save?.request

    val selectedModel: String?
        get() = if (save == null) record?.confirmed?.selectedModel else save.request.selectedModel

    val confirmedSelectionKnown: Boolean
        get() = record?.confirmed?.selectedModel != null || record?.lastRefreshMillis != null

    val selected: DefaultModelChoice?
        get() {
            val id = options?.resolve(selectedModel)
            return options?.choices?.firstOrNull { it.id == id }
        }

    val fast: Boolean
        get() =
            selected?.fastMultiplier != null &&
                if (save != null) save.request.serviceTier != null
                else record?.confirmed?.serviceTier != null

    val effort: ModelEffort?
        get() {
            val choice = selected ?: return null
            val current =
                pending?.modelSettingsPatch?.takeIf { it.model == choice.id }?.effort
                    ?: record?.confirmed?.modelSettings?.get(choice.id)?.effort
            return current?.takeIf { it in choice.efforts } ?: choice.defaultEffort
        }
}

/** Owns one authorized workspace's cached default, writes, and foreground refresh. */
class DefaultModelSettings(
    private val scope: CoroutineScope,
    private val service: DefaultModelService,
    private val identity: WorkspaceIdentity,
    private val store: DefaultModelStore,
    private val authorized: () -> Boolean,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val clock: TimeSource = MemorySnapshotClock,
    private val onFailure: (Exception) -> Unit,
) {
    private val mutable = MutableStateFlow(DefaultModelState())
    val state = mutable.asStateFlow()

    private enum class ReadSource {
        Scheduled,
        Page,
        AccountChange,
    }

    private var readJob: Job? = null
    private var readSource = ReadSource.Scheduled
    private var refreshPending = false
    private var pendingPreference: Any? = null
    private var confirmedSaves = 0L
    private var presented = false
    private var foreground = false
    private var destination: SettingsDestination? = null
    private var composerOptionsVisible = false
    private var conversationVisible = false
    private var saving: Job? = null

    private val restore = scope.launch {
        if (!authorized()) return@launch
        val record = store.load(identity)
        currentCoroutineContext().ensureActive()
        if (authorized()) mutable.value = mutable.value.copy(record = record)
    }

    fun showSettings(page: SettingsDestination?) {
        val changed = destination != page
        // Recovery returns directly to Chat. Either exit can miss a change on another device.
        if (changed && destination == SettingsDestination.ModelAccounts) refreshPending = true
        if ((destination == null) != (page == null)) {
            mutable.value = mutable.value.copy(saveFeedback = null)
        }
        presented = true
        destination = page
        synchronizeReads(refreshPage = changed && settingsControlsVisible)
    }

    fun foreground(active: Boolean) {
        val resumed = active && !foreground
        foreground = active
        synchronizeReads(refreshPage = resumed && (controlsVisible || conversationNeedsModels))
    }

    fun showComposerOptions(visible: Boolean) {
        val opening = visible && !composerOptionsVisible
        composerOptionsVisible = visible
        synchronizeReads(refreshPage = opening)
    }

    fun showConversation(visible: Boolean) {
        val opening = visible && !conversationVisible
        conversationVisible = visible
        synchronizeReads(refreshPage = opening && conversationNeedsModels)
    }

    fun select(id: String?) {
        val value = mutable.value
        val options = value.options ?: return
        val choice = options.choices.firstOrNull { it.id == id }
        if (id == null) {
            if (isAutoDefaultModel(value.selectedModel)) return
        } else if (value.selected?.id == id || choice?.canSelect != true) {
            return
        }
        submit(id, fast = false, choice = choice)
    }

    fun effort(effort: ModelEffort) {
        val value = mutable.value
        val choice = value.selected ?: return
        if (!choice.canSelect || effort !in choice.efforts || effort == value.effort) return
        submit(choice.id, value.fast, choice, effort)
    }

    fun fast(enabled: Boolean) {
        val value = mutable.value
        val choice = value.selected ?: return
        if (!choice.canSelect || choice.fastMultiplier == null || enabled == value.fast) return
        submit(choice.id, enabled, choice)
    }

    private fun submit(
        id: String?,
        fast: Boolean,
        choice: DefaultModelChoice?,
        effort: ModelEffort? = null,
    ) {
        val current = mutable.value
        if (current.record == null || !authorized()) return
        val existingEfforts = current.save?.pendingEfforts.orEmpty()
        val nextEfforts =
            when {
                choice == null -> existingEfforts
                effort != null -> existingEfforts + (choice.id to effort)
                else -> {
                    val queued = existingEfforts[choice.id]
                    if (queued != null && queued !in choice.efforts) existingEfforts - choice.id
                    else existingEfforts
                }
            }
        val patch = choice?.let { model ->
            nextEfforts[model.id]?.let { ModelSettingsPatch(model.id, it) }
        }
        val request =
            DefaultModelPreferenceUpdate(
                id,
                if (fast) ModelServiceTier.PRIORITY else null,
                patch,
            )
        mutable.value =
            current.copy(
                save = DefaultModelSave(request, nextEfforts),
                saveFeedback = null,
            )
        synchronizeSaves()
    }

    private val settingsControlsVisible: Boolean
        get() =
            destination == SettingsDestination.Overview ||
                destination == SettingsDestination.Instructions

    private val controlsVisible: Boolean
        get() = composerOptionsVisible || settingsControlsVisible

    private val conversationNeedsModels: Boolean
        get() =
            conversationVisible &&
                (mutable.value.options == null || mutable.value.catalogUnavailable)

    private val periodicEnabled: Boolean
        get() = presented && destination == null

    /** A confirmed change requires a response from a request started after it. */
    internal fun accountsChanged() {
        refreshPending = true
        if (foreground && authorized()) replaceRead(ReadSource.AccountChange)
    }

    fun invalidateRealtime(preferenceChanged: Boolean = false) {
        // A combined notice may arrive while another settings page hides the default.
        if (preferenceChanged) pendingPreference = Any()
        if (!foreground || !authorized()) return
        when {
            controlsVisible || conversationVisible || (presented && destination == null) ->
                accountsChanged()
            // Discard the stale response. Leaving Model accounts will request a fresh one.
            destination == SettingsDestination.ModelAccounts -> replaceRead(null)
        }
    }

    internal fun invalidatePreference() {
        pendingPreference = Any()
        if (controlsVisible || conversationVisible) synchronizeReads()
    }

    private fun synchronizeReads(refreshPage: Boolean = false) {
        val active = foreground && authorized()
        if (!active || destination != SettingsDestination.Overview)
            clearSettingsCatalogRefreshFailure()
        val running = readSource.takeIf { readJob?.isActive == true }
        val page = controlsVisible || conversationVisible
        val current = mutable.value
        val next =
            when {
                !active -> null
                running == ReadSource.AccountChange -> return
                refreshPending -> ReadSource.AccountChange
                running == ReadSource.Page && (page || periodicEnabled) -> return
                // Chat can report visibility before navigation reports the account page exit.
                destination == SettingsDestination.ModelAccounts -> null
                refreshPage ||
                    (page &&
                        (pendingPreference != null ||
                            current.options == null && !current.catalogUnavailable)) ->
                    ReadSource.Page
                periodicEnabled -> ReadSource.Scheduled
                else -> null
            }
        if (running != next) replaceRead(next)
    }

    // One job owns both the active request and the next deadline. A page can take over
    // a slow scheduled read. Other visible consumers share the page's request.
    private fun replaceRead(source: ReadSource?) {
        readJob?.cancel()
        readJob = null
        if (mutable.value.catalogReadStartedAt != null) {
            mutable.value = mutable.value.copy(catalogReadStartedAt = null)
        }
        if (source == null) return
        readSource = source
        val job = scope.launch(start = CoroutineStart.LAZY) { runReads() }
        readJob = job
        job.start()
    }

    private suspend fun runReads() {
        if (readSource == ReadSource.Scheduled) {
            // Only the initial timer needs the cached age. Restore must not restart a failed read.
            restore.join()
            val age = mutable.value.record?.lastRefreshMillis?.let { nowMillis() - it }
            if (age != null && age in 0 until ContentReadFreshnessMillis) {
                delay(ContentReadFreshnessMillis - age)
            }
        } else if (mutable.value.options == null) {
            mutable.value =
                mutable.value.copy(
                    catalogUnavailable = false,
                    catalogReadStartedAt = markContentReadStart(clock),
                )
        }

        while (authorized()) {
            readModels()
            currentCoroutineContext().ensureActive()
            if (readSource == ReadSource.AccountChange) refreshPending = false
            if (pendingPreference != null && (controlsVisible || conversationVisible)) continue
            if (!periodicEnabled) return
            readSource = ReadSource.Scheduled
            delay(ContentReadFreshnessMillis)
        }
    }

    private fun clearSettingsCatalogRefreshFailure() {
        val current = mutable.value
        current.settingsCatalogRefreshFailure?.let(::dismissCatalogFailure)
    }

    fun dismissCatalogFailure(failure: SettingsRefreshFailure) {
        val current = mutable.value
        if (current.settingsCatalogRefreshFailure === failure)
            mutable.value = current.copy(settingsCatalogRefreshFailure = null)
    }

    private suspend fun readModels() {
        var requestedPreference: Any? = null
        val failure =
            retryBoundedRead(canRead = authorized) {
                if (readSource == ReadSource.Scheduled) state.first { it.save == null }
                val savesAtStart = confirmedSaves
                requestedPreference = pendingPreference
                try {
                    val response = service.userModels()
                    // Let the network start alongside cache restore, but only publish after it.
                    restore.join()
                    currentCoroutineContext().ensureActive()
                    if (authorized()) applyModels(response, savesAtStart)
                    else synchronizeAfterSessionFailure(currentCoroutineContext()[Job])
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    val job = currentCoroutineContext()[Job]
                    if (error.isAccessDeniedFailure()) {
                        evictCatalogOptions(
                            unavailable = error is ApiFailure.Http && error.status == 403,
                            callerJob = job,
                            evictRecord = true,
                        )
                    }
                    onFailure(error)
                    if (!authorized()) {
                        synchronizeAfterSessionFailure(job)
                        return@retryBoundedRead null
                    }
                    error
                }
            }
        currentCoroutineContext().ensureActive()
        // Navigating away can cancel the read. Only settle notices covered by the last attempt.
        if (pendingPreference === requestedPreference) pendingPreference = null
        if (failure == null) return
        val current = mutable.value
        mutable.value =
            current.copy(
                catalogUnavailable = true,
                catalogReadStartedAt = null,
                settingsCatalogRefreshFailure =
                    if (destination == SettingsDestination.Overview && current.options != null)
                        SettingsRefreshFailure()
                    else null,
            )
    }

    // The timestamp orders preferences, not subscription availability. With no distinct
    // timestamps, a confirmed save wins over a read that began before its receipt.
    private fun acceptPreference(
        preference: DefaultModelPreference,
        saveSinceRead: Boolean,
    ): Boolean {
        val current = mutable.value.record?.confirmed?.updatedAt
        val incoming = preference.updatedAt
        return if (current != null && incoming != null && current != incoming) incoming > current
        else !saveSinceRead
    }

    private fun applyModels(response: UserModelCatalog, savesAtStart: Long) {
        val current = mutable.value
        val preference =
            if (acceptPreference(response.preference, confirmedSaves != savesAtStart))
                response.preference
            else checkNotNull(current.record).confirmed
        publishConfirmed(
            DefaultModelRecord(preference, nowMillis()),
            current.copy(
                options = modelOptions(response),
                catalogUnavailable = false,
                catalogReadStartedAt = null,
                settingsCatalogRefreshFailure = null,
            ),
        )
    }

    private fun synchronizeSaves() {
        if (!canSave() || saving != null) return
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    savePreferences()
                } finally {
                    if (saving === currentCoroutineContext()[Job]) saving = null
                    synchronizeSaves()
                }
            }
        saving = job
        job.start()
    }

    private fun canSave(): Boolean = authorized() && mutable.value.pending != null

    private suspend fun savePreferences() {
        val callerJob = currentCoroutineContext()[Job]
        while (canSave()) {
            var save = mutable.value.save ?: break
            val outcome =
                attemptCoalescedWrite<Unit>(
                    canWrite = authorized,
                    isSuperseded = { mutable.value.save !== save },
                    awaitSuperseded = { state.first { it.save !== save } },
                    onError = { error ->
                        if (error.isUnauthenticatedFailure()) {
                            evictCatalogOptions(callerJob = callerJob)
                        }
                        onFailure(error)
                    },
                ) {
                    val current = mutable.value
                    if (!authorized() || current.save !== save) return@attemptCoalescedWrite
                    if (
                        save.request.serviceTier != null && current.selected?.fastMultiplier == null
                    ) {
                        // Capability can change while a save waits for its turn or retries.
                        save =
                            DefaultModelSave(
                                save.request.copy(serviceTier = null),
                                save.pendingEfforts,
                            )
                        mutable.value = current.copy(save = save)
                    }
                    val request = save.request
                    val remote = service.updateDefaultModelPreference(request)
                    currentCoroutineContext().ensureActive()
                    if (authorized()) applySaveResponse(request, remote)
                }
            if (
                outcome is CoalescedWriteAttempt.Rejected ||
                    outcome is CoalescedWriteAttempt.Unresolved
            ) {
                val current = mutable.value
                if (current.save === save) {
                    mutable.value =
                        current.copy(
                            save = null,
                            saveFeedback = FeedbackReceipt(DefaultModelNotice.SaveRolledBack),
                        )
                }
            }
        }
        synchronizeAfterSessionFailure(callerJob)
    }

    private fun applySaveResponse(
        request: DefaultModelPreferenceUpdate,
        response: DefaultModelPreference,
    ) {
        val current = mutable.value
        val latest = checkNotNull(current.save)
        val fulfilled = latest.request == request
        val record = checkNotNull(current.record)
        val accepted = acceptPreference(response, saveSinceRead = false)
        if (accepted) confirmedSaves++
        val nextSave =
            if (fulfilled) null else latest.afterConfirmed(request.modelSettingsPatch, accepted)
        publishConfirmed(
            if (accepted) record.confirm(request, response) else record,
            current.copy(save = nextSave),
        )
    }

    fun dismissSaveFailure(receipt: FeedbackReceipt<DefaultModelNotice>) {
        val current = mutable.value
        if (current.saveFeedback === receipt) mutable.value = current.copy(saveFeedback = null)
    }

    private fun publishConfirmed(
        record: DefaultModelRecord,
        state: DefaultModelState,
    ) {
        val selectedModel = record.confirmed.selectedModel
        val label =
            state.options?.let { options ->
                val model = options.resolve(selectedModel)
                options.choices.firstOrNull { it.id == model }?.label
            }
                ?: state.record
                    ?.takeIf { it.confirmed.selectedModel == selectedModel }
                    ?.confirmedLabel
        val updated = record.copy(confirmedLabel = label)
        mutable.value = state.copy(record = updated)
        if (updated != state.record) store.save(identity, updated)
    }

    fun evictCatalogOptions(
        unavailable: Boolean = false,
        callerJob: Job? = null,
        evictRecord: Boolean = false,
    ) {
        if (evictRecord) {
            restore.cancel()
            refreshPending = false
            pendingPreference = null
            saving?.cancel()
            store.clear(identity)
        }
        if (readJob !== callerJob) replaceRead(null)
        val current = mutable.value
        mutable.value =
            current.copy(
                record = if (evictRecord) null else current.record,
                save = if (evictRecord) null else current.save,
                options = null,
                catalogUnavailable = unavailable || current.catalogUnavailable,
                catalogReadStartedAt = null,
                settingsCatalogRefreshFailure = null,
            )
    }

    fun synchronizeAfterSessionFailure(callerJob: Job? = null) {
        if (authorized()) return
        val retiringSave = saving?.takeIf { it !== callerJob }
        if (retiringSave != null) saving = null
        val current = mutable.value
        if (current.save != null) mutable.value = current.copy(save = null)
        synchronizeReads()
        retiringSave?.cancel()
    }
}

private fun DefaultModelRecord.confirm(
    request: DefaultModelPreferenceUpdate,
    response: DefaultModelPreference,
): DefaultModelRecord {
    val model = request.modelSettingsPatch?.model
    val modelSettings =
        if (model != null) {
            val setting = response.modelSettings[model]
            if (setting == null) confirmed.modelSettings - model
            else confirmed.modelSettings + (model to setting)
        } else confirmed.modelSettings
    return copy(confirmed = response.copy(modelSettings = modelSettings))
}
