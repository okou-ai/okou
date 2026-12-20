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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

fun isAutoDefaultModel(id: String?): Boolean = id == null || id == "auto" || id == "okou-1.0"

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
            )
        }
    return DefaultModelOptions(choices)
}

enum class DefaultModelNotice {
    SaveRolledBack,
}

/** The current workspace owner keeps optimistic writes in memory until they are confirmed. */
class DefaultModelSave(val request: DefaultModelPreferenceUpdate)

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

    // A settings write can confirm a selection before the first periodic sync.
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

    private data class ModelsRead(val revision: Long, val preference: DefaultModelPreference)

    // Reads and invalidations get a sequence number on arrival, saves on confirmation.
    private var sequence = 0L
    private var latestRead: ModelsRead? = null
    private var confirmedRevision = 0L
    private var requestedRefresh: Long? = null
    private var storeLoaded = false
    private var deniedSinceLoad = false
    private var presented = false
    private var foreground = false
    private var destination: SettingsDestination? = null
    private var composerOptionsVisible = false
    private var conversationVisible = false
    private var catalogControlsVisible = false
    private var lastCatalogDestination: SettingsDestination? = null
    private var preferenceRead: Job? = null
    private var catalogRead: Job? = null
    private var saving: Job? = null

    private val restore = scope.launch {
        if (!authorized()) return@launch
        val record = store.load(identity)
        currentCoroutineContext().ensureActive()
        if (!authorized()) return@launch
        storeLoaded = true
        if (!deniedSinceLoad) mutable.value = mutable.value.copy(record = record)
        synchronizeReads()
    }

    fun showSettings(page: SettingsDestination?) {
        if (presented && destination == page) {
            synchronizeReads()
            return
        }
        if ((destination == null) != (page == null)) {
            mutable.value = mutable.value.copy(saveFeedback = null)
        }
        presented = true
        destination = page
        synchronizeReads()
    }

    fun foreground(active: Boolean) {
        if (foreground == active) {
            if (active) synchronizeReads()
            return
        }
        foreground = active
        synchronizeReads()
    }

    fun showComposerOptions(visible: Boolean) {
        if (composerOptionsVisible == visible) {
            if (visible) synchronizeReads()
            return
        }
        composerOptionsVisible = visible
        synchronizeReads()
    }

    fun showConversation(visible: Boolean) {
        if (conversationVisible == visible) {
            if (visible) synchronizeReads()
            return
        }
        conversationVisible = visible
        synchronizeReads()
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
        val patch = choice?.let { model ->
            if (effort != null) {
                ModelSettingsPatch(model.id, effort)
            } else {
                current.pending?.modelSettingsPatch?.takeIf {
                    it.model == model.id && it.effort in model.efforts
                }
            }
        }
        val request =
            DefaultModelPreferenceUpdate(
                id,
                if (fast) ModelServiceTier.PRIORITY else null,
                patch,
            )
        mutable.value =
            current.copy(
                save = DefaultModelSave(request),
                saveFeedback = null,
            )
        synchronizeSaves()
    }

    private val settingsControlsDestination: SettingsDestination?
        get() = destination.takeIf {
            it == SettingsDestination.Overview || it == SettingsDestination.Instructions
        }

    /** A local receipt supersedes any read started before the change was confirmed. */
    internal fun accountsChanged() {
        requestedRefresh = ++sequence
        catalogRead?.cancel()
        catalogRead = null
        synchronizeReads()
    }

    fun invalidateRealtime() {
        if (!foreground || !authorized()) return
        val visible =
            composerOptionsVisible || settingsControlsDestination != null || conversationVisible
        if (visible || destination == SettingsDestination.ModelAccounts) {
            // An account notice can arrive before the server repairs the default. When the
            // picker is hidden, let the next visit consume it instead of reading too early.
            requestedRefresh = ++sequence
            if (visible && catalogRead?.isActive != true) launchCatalogRead()
        } else if (presented && destination == null && storeLoaded) {
            preferenceRead?.cancel()
            launchPreferenceRead(forceImmediate = true)
        }
    }

    private fun launchPreferenceRead(forceImmediate: Boolean = false) {
        val job = scope.launch(start = CoroutineStart.LAZY) { refreshPreferences(forceImmediate) }
        preferenceRead = job
        job.start()
    }

    private fun synchronizeReads() {
        val current = mutable.value
        val active = foreground && authorized()
        val refresh = active && presented && destination == null && storeLoaded
        if (!refresh) {
            preferenceRead?.cancel()
            preferenceRead = null
        } else if (preferenceRead?.isActive != true) {
            launchPreferenceRead()
        }

        val controlsVisible =
            active && (composerOptionsVisible || settingsControlsDestination != null)
        val enteringSettingsControls =
            active &&
                settingsControlsDestination != null &&
                settingsControlsDestination != lastCatalogDestination
        val openingControls =
            (controlsVisible && !catalogControlsVisible) || enteringSettingsControls
        catalogControlsVisible = controlsVisible
        lastCatalogDestination = if (active) settingsControlsDestination else null
        val catalogVisible =
            controlsVisible ||
                active &&
                    (requestedRefresh != null ||
                        conversationVisible &&
                            (current.options == null || catalogRead?.isActive == true))
        if (!catalogVisible || destination != SettingsDestination.Overview)
            clearSettingsCatalogRefreshFailure()
        if (!catalogVisible) {
            val retiring = catalogRead
            catalogRead = null
            val latest = mutable.value
            if (latest.catalogReadStartedAt != null)
                mutable.value = latest.copy(catalogReadStartedAt = null)
            retiring?.cancel()
        } else if (
            catalogRead == null ||
                (openingControls || requestedRefresh != null) && catalogRead?.isCompleted == true
        ) {
            launchCatalogRead()
        }
    }

    private fun launchCatalogRead() {
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                val startedAt =
                    if (mutable.value.options == null) markContentReadStart(clock) else null
                if (startedAt != null) {
                    mutable.value =
                        mutable.value.copy(
                            catalogUnavailable = false,
                            catalogReadStartedAt = startedAt,
                        )
                }
                try {
                    refreshCatalog()
                } finally {
                    val latest = mutable.value
                    if (startedAt != null && latest.catalogReadStartedAt === startedAt)
                        mutable.value = latest.copy(catalogReadStartedAt = null)
                }
            }
        catalogRead = job
        job.start()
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

    private suspend fun refreshPreferences(forceImmediate: Boolean) {
        var immediate = forceImmediate
        while (authorized()) {
            val last = state.first { it.save == null }.record?.lastRefreshMillis
            val age = last?.let { nowMillis() - it }
            if (!immediate && age != null && age in 0 until ContentReadFreshnessMillis) {
                delay(ContentReadFreshnessMillis - age)
            }
            immediate = false
            if (readModels(catalog = false, scheduledFrom = last) != null) {
                delay(ContentReadFreshnessMillis)
            }
        }
    }

    private suspend fun refreshCatalog() {
        do {
            val failure = readModels(catalog = true)
            currentCoroutineContext().ensureActive()
            if (failure != null) {
                val current = mutable.value
                mutable.value =
                    current.copy(
                        catalogUnavailable = true,
                        catalogReadStartedAt = null,
                        settingsCatalogRefreshFailure =
                            if (
                                destination == SettingsDestination.Overview &&
                                    current.options != null
                            )
                                SettingsRefreshFailure()
                            else null,
                    )
                return
            }
        } while (authorized() && requestedRefresh != null)
    }

    private suspend fun readModels(catalog: Boolean, scheduledFrom: Long? = null): Exception? {
        var request = 0L
        val failure =
            retryBoundedRead(canRead = authorized) {
                val current = mutable.value
                if (
                    !catalog &&
                        (current.save != null || current.record?.lastRefreshMillis != scheduledFrom)
                )
                    return@retryBoundedRead null
                request = ++sequence
                try {
                    val response = service.userModels()
                    // Start the network read independently, but decide whether the default is
                    // already known only after the authorized cache has loaded.
                    if (!storeLoaded) restore.join()
                    currentCoroutineContext().ensureActive()
                    if (authorized()) {
                        applyModels(response, request, catalog)
                    } else {
                        synchronizeAfterSessionFailure(currentCoroutineContext()[Job])
                    }
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    val job = currentCoroutineContext()[Job]
                    if (error.isAccessDeniedFailure()) {
                        evictCatalogOptions(
                            unavailable =
                                !catalog && error is ApiFailure.Http && error.status == 403,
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
        // A notice arriving after the final attempt started still needs its own read.
        return failure?.takeUnless { catalog && supersededByRefresh(request) }
    }

    private fun supersededByRefresh(request: Long) = request < (requestedRefresh ?: 0L)

    // A disconnect can reset the preference after a save commits but before its reply arrives.
    // Both endpoints report the same row's update time. Local order breaks ties and covers
    // preferences without a timestamp.
    private fun acceptPreference(preference: DefaultModelPreference, revision: Long): Boolean {
        val current = mutable.value.record?.confirmed?.updatedAt
        val incoming = preference.updatedAt
        val newer =
            if (current != null && incoming != null && current != incoming) incoming > current
            else revision > confirmedRevision
        if (newer) confirmedRevision = revision
        return newer
    }

    private fun applyModels(response: UserModelCatalog, request: Long, catalog: Boolean) {
        if (supersededByRefresh(request)) return
        val current = mutable.value
        val refresh = requestedRefresh
        if (catalog) requestedRefresh = null

        // Both reads have the same payload. A picker may show choices before the
        // first sync, which then confirms the newest response, even if it came
        // from the picker. A save confirms only the preference, never the choices.
        val read =
            latestRead?.takeIf { it.revision > request } ?: ModelsRead(request, response.preference)
        val existing = current.record
        val sync = !catalog || refresh != null
        val cold = !sync && existing != null && !current.confirmedSelectionKnown
        val preference =
            if (!cold && acceptPreference(read.preference, read.revision)) read.preference
            else existing?.confirmed ?: return
        latestRead = read

        // Only a scheduled or explicitly requested sync advances the timer. A slow
        // sync still completed its interval even if a save supplied the newer value.
        val lastRefresh = if (sync) nowMillis() else existing?.lastRefreshMillis
        val needsOptions = catalog || current.options != null || catalogRead?.isActive == true
        val next =
            if (read.revision == request && needsOptions)
                current.copy(
                    options = modelOptions(response),
                    catalogUnavailable = false,
                    catalogReadStartedAt = null,
                    settingsCatalogRefreshFailure = null,
                )
            else current
        publishConfirmed(DefaultModelRecord(preference, lastRefresh), next)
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
                        save = DefaultModelSave(save.request.copy(serviceTier = null))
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
        publishConfirmed(
            if (acceptPreference(response, ++sequence)) record.confirm(request, response)
            else record,
            current.copy(save = if (fulfilled) null else DefaultModelSave(latest.request)),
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
            deniedSinceLoad = true
            latestRead = null
            confirmedRevision = ++sequence
            requestedRefresh = null
        }
        val retiringCatalog = catalogRead?.takeIf { it !== callerJob }
        if (retiringCatalog != null) catalogRead = null
        val clearReadStart = retiringCatalog != null || catalogRead == null
        val current = mutable.value
        if (
            retiringCatalog != null ||
                current.options != null ||
                (evictRecord && (current.record != null || current.save != null)) ||
                (clearReadStart && current.catalogReadStartedAt != null) ||
                current.settingsCatalogRefreshFailure != null ||
                (unavailable && !current.catalogUnavailable)
        ) {
            mutable.value =
                current.copy(
                    record = if (evictRecord) null else current.record,
                    save = if (evictRecord) null else current.save,
                    options = null,
                    catalogUnavailable = unavailable || current.catalogUnavailable,
                    catalogReadStartedAt =
                        if (clearReadStart) null else current.catalogReadStartedAt,
                    settingsCatalogRefreshFailure = null,
                )
        }
        if (evictRecord) {
            saving?.cancel()
            store.clear(identity)
        }
        retiringCatalog?.cancel()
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
