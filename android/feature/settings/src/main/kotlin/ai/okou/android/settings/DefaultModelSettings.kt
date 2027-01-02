package ai.okou.android.settings

import ai.okou.android.ContentReadFreshnessMillis
import ai.okou.android.FeedbackReceipt
import ai.okou.android.MemorySnapshotClock
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.CoalescedWriteAttempt
import ai.okou.android.api.attemptCoalescedWrite
import ai.okou.android.api.isAccessDeniedFailure
import ai.okou.android.api.rerunWhileRetriesRemain
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.isAutoDefaultModel
import ai.okou.android.markContentReadStart
import ai.okou.android.state.SettingsDestination
import kotlin.time.TimeMark
import kotlin.time.TimeSource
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

enum class DefaultModelNotice {
    SaveRolledBack,
}

/** The current workspace owner keeps optimistic writes in memory until they are confirmed. */
class DefaultModelSave
internal constructor(
    selectedModel: String?,
    serviceTier: ModelServiceTier?,
    internal val pendingEfforts: Map<String, ModelEffort>,
) {
    val request =
        DefaultModelPreferenceUpdate(
            selectedModel,
            serviceTier,
            selectedModel?.let { id -> pendingEfforts[id]?.let { ModelSettingsPatch(id, it) } },
        )

    internal fun withSupportedOptions(
        supportsFast: Boolean,
        supportsEffort: Boolean,
    ): DefaultModelSave {
        val tier = request.serviceTier?.takeIf { supportsFast }
        val unsupported = request.modelSettingsPatch?.takeUnless { supportsEffort }
        if (tier == request.serviceTier && unsupported == null) return this
        return DefaultModelSave(
            request.selectedModel,
            tier,
            if (unsupported == null) pendingEfforts else pendingEfforts - unsupported.model,
        )
    }

    internal fun afterConfirmed(
        sent: DefaultModelPreferenceUpdate,
        accepted: Boolean,
    ): DefaultModelSave? {
        if (request === sent) return null
        // Only a current receipt can also satisfy a later edit with the same payload.
        if (!accepted) return this
        if (request == sent) return null
        val confirmedPatch = sent.modelSettingsPatch ?: return this
        if (pendingEfforts[confirmedPatch.model] != confirmedPatch.effort) return this
        return DefaultModelSave(
            request.selectedModel,
            request.serviceTier,
            pendingEfforts - confirmedPatch.model,
        )
    }
}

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
        get() = options?.choice(selectedModel)

    val fast: Boolean
        get() =
            selected.resolveFast(
                if (save != null) save.request.serviceTier != null
                else record?.confirmed?.serviceTier != null,
            )

    val effort: ModelEffort?
        get() {
            val choice = selected ?: return null
            val current =
                pending?.modelSettingsPatch?.takeIf { it.model == choice.id }?.effort
                    ?: record?.confirmed?.modelSettings?.get(choice.id)?.effort
            return choice.resolveEffort(current)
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

    private class CatalogResult(val response: UserModelCatalog, val savesAtStart: Long)

    private val catalogRead =
        CoalescedRead(
            scope = scope,
            canRead = { foreground && authorized() },
            read = ::readModels,
            onSuccess = ::catalogLoaded,
            onFailure = ::catalogFailed,
            rerunPendingOnFailure = { hasCatalogConsumer && rerunWhileRetriesRemain(it) },
            onFinish = {
                // An authorization change can retire the read before either result callback runs.
                if (!authorized()) synchronizeAfterSessionFailure()
                val current = mutable.value
                if (current.catalogReadStartedAt != null)
                    mutable.value = current.copy(catalogReadStartedAt = null)
            },
        )
    private var periodicTimer: Job? = null
    private var readSource = ReadSource.Scheduled
    private var accountRefreshPending = false
    // A cancelled read can leave a preference notice for the next visible consumer.
    private var pendingNotice = false
    private var confirmedSaves = 0L
    private var presented = false
    private var foreground = false
    private var destination: SettingsDestination? = null
    private var composerOptionsVisible = false
    private var conversationVisible = false
    private var saving: Job? = null
    private var inFlight: DefaultModelPreferenceUpdate? = null
    private var exclusionAtEviction: Exclusion? = null

    private val restore = scope.launch {
        if (!authorized()) return@launch
        val record = store.load(identity)
        currentCoroutineContext().ensureActive()
        if (authorized()) mutable.value = mutable.value.copy(record = record)
    }

    fun showSettings(page: SettingsDestination?) {
        val changed = destination != page
        // Recovery returns directly to Chat. Either exit can miss a change on another device.
        if (changed && destination == SettingsDestination.ModelAccounts)
            accountRefreshPending = true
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
        val choice = options.selectableChoice(id)
        if (id == null) {
            if (isAutoDefaultModel(value.selectedModel)) return
        } else if (value.selectedModel == id || choice == null) {
            return
        }
        submit(choice, fast = false)
    }

    fun effort(effort: ModelEffort) {
        val value = mutable.value
        val choice = value.selected ?: return
        if (!choice.canSelectEffort(effort) || effort == value.effort) return
        submit(choice, value.fast, effort)
    }

    fun fast(enabled: Boolean) {
        val value = mutable.value
        val choice = value.selected ?: return
        if (!choice.supportsFast || enabled == value.fast) return
        submit(choice, enabled)
    }

    private fun submit(
        choice: DefaultModelChoice?,
        fast: Boolean,
        effort: ModelEffort? = null,
    ) {
        val current = mutable.value
        if (current.record == null || !authorized()) return
        val existingEfforts = current.save?.pendingEfforts.orEmpty()
        val nextEfforts =
            if (choice != null && effort != null) existingEfforts + (choice.id to effort)
            else existingEfforts
        val tier = if (fast) ModelServiceTier.PRIORITY else null
        val edit = DefaultModelSave(choice?.id, tier, nextEfforts)
        val save = edit.validated(current.options) ?: return
        mutable.value = current.copy(save = save, saveFeedback = null)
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

    private val pageVisible: Boolean
        get() = controlsVisible || conversationVisible

    private val hasCatalogConsumer: Boolean
        get() = pageVisible || periodicEnabled

    /** A confirmed change requires a response from a request started after it. */
    internal fun accountsChanged() {
        accountRefreshPending = true
        if (foreground && authorized()) replaceRead(ReadSource.AccountChange)
    }

    fun invalidateRealtime(preferenceChanged: Boolean = false) {
        // A combined notice may arrive while another settings page hides the default.
        if (preferenceChanged) pendingNotice = true
        if (!foreground || !authorized()) return
        when {
            hasCatalogConsumer -> {
                // Wake an idle timer, but let the next active attempt cover this notice.
                if (catalogRead.running) invalidatePreference() else accountsChanged()
            }
            // Discard the stale response. Leaving Model accounts will request a fresh one.
            destination == SettingsDestination.ModelAccounts ->
                catalogRead.cancel(keepScheduledRetry = true)
            preferenceChanged && catalogRead.running -> catalogRead.refresh()
        }
    }

    internal fun invalidatePreference() {
        pendingNotice = true
        if (catalogRead.running) catalogRead.refresh() else if (pageVisible) synchronizeReads()
    }

    private fun synchronizeReads(refreshPage: Boolean = false) {
        val allowed = authorized()
        if (!foreground || !allowed || destination != SettingsDestination.Overview)
            clearSettingsCatalogRefreshFailure()
        val running = readSource.takeIf { catalogRead.running }
        val current = mutable.value
        val next =
            when {
                !allowed -> null
                accountRefreshPending -> ReadSource.AccountChange
                running == ReadSource.Page && hasCatalogConsumer -> running
                // Chat can report visibility before navigation reports the account page exit.
                destination == SettingsDestination.ModelAccounts -> null
                refreshPage ||
                    (pageVisible &&
                        (pendingNotice ||
                            current.options == null && !current.catalogUnavailable)) ->
                    ReadSource.Page
                periodicEnabled -> ReadSource.Scheduled
                else -> null
            }
        when {
            next == null -> cancelReads()
            !foreground -> {
                periodicTimer?.cancel()
                catalogRead.pause()
            }
            running == next -> catalogRead.join()
            next == ReadSource.Scheduled -> {
                if (periodicTimer?.isActive != true) schedulePeriodicRead(initial = true)
            }
            else -> replaceRead(next)
        }
    }

    private fun cancelReads() {
        periodicTimer?.cancel()
        catalogRead.cancel()
    }

    private fun replaceRead(source: ReadSource) {
        periodicTimer?.cancel()
        readSource = source
        val current = mutable.value
        if (current.options == null && current.catalogReadStartedAt == null) {
            mutable.value =
                current.copy(
                    catalogUnavailable = false,
                    catalogReadStartedAt = markContentReadStart(clock),
                )
        }
        catalogRead.replace(keepScheduledRetry = true)
    }

    private fun schedulePeriodicRead(initial: Boolean) {
        val timer =
            scope.launch(start = CoroutineStart.LAZY) {
                if (initial) {
                    // Restore determines the first deadline only. Failures get a full interval.
                    restore.join()
                    val age = mutable.value.record?.lastRefreshMillis?.let { nowMillis() - it }
                    if (age != null && age in 0 until ContentReadFreshnessMillis) {
                        delay(ContentReadFreshnessMillis - age)
                    }
                } else delay(ContentReadFreshnessMillis)
                periodicTimer = null
                readSource = ReadSource.Scheduled
                catalogRead.join()
            }
        periodicTimer = timer
        timer.start()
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

    private suspend fun readModels(): CatalogResult? {
        if (readSource == ReadSource.Scheduled) {
            state.first { it.save == null }
            if (!authorized()) return null
            // Notices received while waiting for a save are covered by this dispatch.
            catalogRead.takePending()
        }
        val savesAtStart = confirmedSaves
        val response = service.userModels()
        // Let the network start alongside cache restore, but only publish after it.
        restore.join()
        return CatalogResult(response, savesAtStart)
    }

    private fun catalogLoaded(result: CatalogResult) {
        if (catalogRead.pending) {
            if (!hasCatalogConsumer) {
                // Keep the notice for reentry, without a trailing read on a hidden page.
                catalogRead.takePending()
                accountRefreshPending = false
            }
            return
        }
        applyModels(result.response, result.savesAtStart)
        catalogSettled()
    }

    private fun catalogFailed(error: Exception, denied: Boolean) {
        reportCatalogError(error, callerJob = null)
        if (!authorized()) return synchronizeAfterSessionFailure()
        if (!denied) {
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
        catalogSettled()
    }

    private fun catalogSettled() {
        accountRefreshPending = false
        pendingNotice = false
        if (periodicEnabled) schedulePeriodicRead(initial = false)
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
                options = response.modelOptions(),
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
                    if (saving === currentCoroutineContext()[Job]) {
                        saving = null
                        synchronizeAfterSessionFailure()
                    }
                    synchronizeSaves()
                }
            }
        saving = job
        job.start()
    }

    private fun canSave(): Boolean = authorized() && mutable.value.pending != null

    private enum class Exclusion {
        Model,
        Effort,
    }

    private fun DefaultModelState.rollBackSave() =
        copy(save = null, saveFeedback = FeedbackReceipt(DefaultModelNotice.SaveRolledBack))

    private fun DefaultModelSave.exclusion(choice: DefaultModelChoice?): Exclusion? {
        if (request.selectedModel == null) return null
        if (choice == null) return Exclusion.Model
        val patch = request.modelSettingsPatch ?: return null
        return if (patch.effort in choice.efforts) null else Exclusion.Effort
    }

    private fun DefaultModelState.exclusion(): Exclusion? {
        val edit = save ?: return null
        val catalog = options ?: return exclusionAtEviction
        return edit.exclusion(catalog.selectableChoice(selectedModel))
    }

    private fun DefaultModelSave.validated(options: DefaultModelOptions?): DefaultModelSave? {
        val choice = options?.selectableChoice(request.selectedModel)
        val excluded = if (options == null) exclusionAtEviction else exclusion(choice)
        if (excluded == Exclusion.Model) return null
        return withSupportedOptions(
            supportsFast = choice?.supportsFast == true,
            supportsEffort = excluded != Exclusion.Effort,
        )
    }

    private fun DefaultModelState.reconcileSave(): DefaultModelState =
        if (pending !== inFlight && exclusion() == Exclusion.Model) rollBackSave() else this

    private fun prepareSave(save: DefaultModelSave): DefaultModelSave? {
        val current = mutable.value
        if (!authorized() || current.save !== save) return null
        val supported = save.validated(current.options)
        if (supported == null) {
            mutable.value = current.rollBackSave()
            return null
        }
        if (supported !== save) mutable.value = current.copy(save = supported)
        inFlight = supported.request
        return supported
    }

    private fun finishDispatch(save: DefaultModelSave) {
        if (inFlight !== save.request) return
        inFlight = null
        mutable.value = mutable.value.reconcileSave()
    }

    private suspend fun savePreferences() {
        val callerJob = currentCoroutineContext()[Job]
        while (canSave()) {
            var save = mutable.value.save ?: break
            val outcome =
                attemptCoalescedWrite<Unit>(
                    canWrite = authorized,
                    isSuperseded = { mutable.value.save !== save },
                    awaitSuperseded = { state.first { it.save !== save } },
                    onError = { error -> reportCatalogError(error, callerJob) },
                ) {
                    try {
                        val response =
                            service.updateDefaultModelPreference(
                                onAttemptFailed = { finishDispatch(save) },
                            ) {
                                prepareSave(save)?.also { save = it }?.request
                            }
                        currentCoroutineContext().ensureActive()
                        if (authorized()) applySaveResponse(save.request, response)
                    } finally {
                        finishDispatch(save)
                    }
                }
            if (
                outcome is CoalescedWriteAttempt.Rejected ||
                    outcome is CoalescedWriteAttempt.Unresolved
            ) {
                val current = mutable.value
                if (current.save === save) mutable.value = current.rollBackSave()
            }
        }
    }

    private fun applySaveResponse(
        request: DefaultModelPreferenceUpdate,
        response: DefaultModelPreference,
    ) {
        val current = mutable.value
        val record = checkNotNull(current.record)
        val accepted = acceptPreference(response, saveSinceRead = false)
        if (accepted) confirmedSaves++
        publishConfirmed(
            if (accepted) record.confirm(request, response) else record,
            current.copy(save = current.save?.afterConfirmed(request, accepted)),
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
            state.options?.choice(selectedModel)?.label
                ?: state.record
                    ?.takeIf { it.confirmed.selectedModel == selectedModel }
                    ?.confirmedLabel
        val updated = record.copy(confirmedLabel = label)
        mutable.value = state.copy(record = updated).reconcileSave()
        if (updated != state.record) store.save(identity, updated)
    }

    private fun reportCatalogError(error: Exception, callerJob: Job?) {
        if (error.isAccessDeniedFailure()) {
            evictCatalogOptions(
                unavailable = error is ApiFailure.Http && error.status == 403,
                callerJob = callerJob,
                evictRecord = true,
            )
        }
        onFailure(error)
    }

    fun evictCatalogOptions(
        unavailable: Boolean = false,
        callerJob: Job? = null,
        evictRecord: Boolean = false,
    ) {
        if (evictRecord) {
            restore.cancel()
            accountRefreshPending = false
            pendingNotice = false
            if (saving !== callerJob) saving?.cancel()
            store.clear(identity)
        }
        cancelReads()
        val current = mutable.value
        // Preserve only the confirmed restriction for this edit, never the evicted catalog.
        exclusionAtEviction = if (evictRecord) null else current.exclusion()
        mutable.value =
            current.copy(
                record = if (evictRecord) null else current.record,
                save = if (evictRecord) null else current.save,
                saveFeedback =
                    if (unavailable && callerJob != null && callerJob === saving)
                        FeedbackReceipt(DefaultModelNotice.SaveRolledBack)
                    else current.saveFeedback,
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
