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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
    private val preferenceRequests = Mutex()
    private var storeLoaded = false
    private var deniedSinceLoad = false
    private var presented = false
    private var foreground = false
    private var destination: SettingsDestination? = null
    private var composerOptionsVisible = false
    private var conversationVisible = false
    private var catalogControlsVisible = false
    private var lastCatalogDestination: SettingsDestination? = null
    private var pendingCatalogRefresh = false
    private var realtimePreferenceRefresh = false
    private var accountRefreshPending = false
    private var preferenceRead: Job? = null
    private var catalogRead: Job? = null
    private var saving: Job? = null

    init {
        scope.launch {
            if (!authorized()) return@launch
            val record = store.load(identity)
            currentCoroutineContext().ensureActive()
            if (!authorized()) return@launch
            storeLoaded = true
            if (!deniedSinceLoad && mutable.value.record == null) {
                mutable.value = mutable.value.copy(record = record)
                if (mutable.value.options != null) publishConfirmed(record)
            }
            synchronizeReads()
        }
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

    /** Account changes can also reset the server preference while the model picker is hidden. */
    internal fun accountsChanged() {
        accountRefreshPending = true
        catalogRead?.cancel()
        catalogRead = null
        synchronizeReads()
    }

    fun invalidateRealtime() {
        val active = foreground && authorized()
        if (!active) return
        val settingsControlsDestination = destination.takeIf {
            it == SettingsDestination.Overview || it == SettingsDestination.Instructions
        }
        val controlsVisible = composerOptionsVisible || settingsControlsDestination != null
        if (controlsVisible || conversationVisible) {
            realtimePreferenceRefresh = true
            if (catalogRead?.isActive == true) {
                pendingCatalogRefresh = true
            } else {
                launchCatalogRead()
            }
        } else if (presented && destination == null && storeLoaded) {
            preferenceRead?.cancel()
            val job =
                scope.launch(start = CoroutineStart.LAZY) {
                    refreshPreferences(forceImmediate = true)
                }
            preferenceRead = job
            job.start()
        }
    }

    private fun synchronizeReads() {
        val current = mutable.value
        val active = foreground && authorized()
        val refresh = active && presented && destination == null && storeLoaded
        if (!refresh) {
            preferenceRead?.cancel()
            preferenceRead = null
        } else if (preferenceRead?.isActive != true) {
            val job = scope.launch(start = CoroutineStart.LAZY) { refreshPreferences() }
            preferenceRead = job
            job.start()
        }

        val settingsControlsDestination = destination.takeIf {
            it == SettingsDestination.Overview || it == SettingsDestination.Instructions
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
                    (accountRefreshPending ||
                        conversationVisible &&
                            (current.options == null || catalogRead?.isActive == true))
        if (!catalogVisible || destination != SettingsDestination.Overview)
            clearSettingsCatalogRefreshFailure()
        if (!catalogVisible) {
            pendingCatalogRefresh = false
            realtimePreferenceRefresh = false
            val retiring = catalogRead
            catalogRead = null
            val latest = mutable.value
            if (latest.catalogReadStartedAt != null)
                mutable.value = latest.copy(catalogReadStartedAt = null)
            retiring?.cancel()
        } else if (catalogRead == null || openingControls && catalogRead?.isCompleted == true) {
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

    private suspend fun refreshPreferences(forceImmediate: Boolean = false) {
        val callerJob = currentCoroutineContext()[Job]
        var immediate = forceImmediate
        while (authorized()) {
            val last = state.first { it.save == null }.record?.lastRefreshMillis
            val age = last?.let { nowMillis() - it }
            if (!immediate && age != null && age in 0 until ContentReadFreshnessMillis) {
                delay(ContentReadFreshnessMillis - age)
            }
            immediate = false
            val failure =
                retryBoundedRead(canRead = authorized) {
                    try {
                        preferenceRequests.withLock {
                            val current = mutable.value
                            if (current.save != null || current.record?.lastRefreshMillis != last)
                                return@withLock
                            val remote = service.userModels().preference
                            currentCoroutineContext().ensureActive()
                            if (!authorized()) {
                                synchronizeAfterSessionFailure(callerJob)
                                return@withLock
                            }
                            if (mutable.value.save == null) {
                                publishConfirmed(
                                    DefaultModelRecord(remote, lastRefreshMillis = nowMillis()),
                                )
                            }
                        }
                        null
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        currentCoroutineContext().ensureActive()
                        if (error.isAccessDeniedFailure()) {
                            evictCatalogOptions(
                                unavailable = error is ApiFailure.Http && error.status == 403,
                                callerJob = callerJob,
                                evictRecord = true,
                            )
                        }
                        onFailure(error)
                        if (!authorized()) {
                            synchronizeAfterSessionFailure(callerJob)
                            return@retryBoundedRead null
                        }
                        error
                    }
                }
            if (failure != null) delay(ContentReadFreshnessMillis)
        }
    }

    private suspend fun refreshCatalog() {
        do {
            pendingCatalogRefresh = false
            val syncPreference = realtimePreferenceRefresh || accountRefreshPending
            realtimePreferenceRefresh = false
            val failure =
                retryBoundedRead(canRead = authorized) {
                    try {
                        if (syncPreference) {
                            preferenceRequests.withLock {
                                val response = service.userModels()
                                currentCoroutineContext().ensureActive()
                                if (!authorized()) {
                                    synchronizeAfterSessionFailure(currentCoroutineContext()[Job])
                                    return@withLock
                                }
                                publishCatalogOptions(modelOptions(response))
                                if (mutable.value.save == null) {
                                    publishConfirmed(
                                        DefaultModelRecord(
                                            response.preference,
                                            lastRefreshMillis = nowMillis(),
                                        ),
                                    )
                                } else {
                                    mutable.value.record?.let { publishConfirmed(it) }
                                }
                            }
                        } else {
                            val response = service.userModels()
                            currentCoroutineContext().ensureActive()
                            if (!authorized()) {
                                synchronizeAfterSessionFailure(currentCoroutineContext()[Job])
                                return@retryBoundedRead null
                            }
                            publishCatalogOptions(modelOptions(response))
                            val existing = mutable.value.record
                            if (existing != null) {
                                publishConfirmed(existing)
                            } else if (storeLoaded && mutable.value.save == null) {
                                preferenceRequests.withLock {
                                    if (
                                        authorized() &&
                                            mutable.value.record == null &&
                                            mutable.value.save == null
                                    ) {
                                        publishConfirmed(
                                            DefaultModelRecord(
                                                response.preference,
                                                lastRefreshMillis = null,
                                            ),
                                        )
                                    }
                                }
                            }
                        }
                        null
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        currentCoroutineContext().ensureActive()
                        if (error.isAccessDeniedFailure()) {
                            pendingCatalogRefresh = false
                            evictCatalogOptions(
                                callerJob = currentCoroutineContext()[Job],
                                evictRecord = true,
                            )
                        }
                        onFailure(error)
                        if (!authorized()) {
                            synchronizeAfterSessionFailure(currentCoroutineContext()[Job])
                            return@retryBoundedRead null
                        }
                        error
                    }
                }
            currentCoroutineContext().ensureActive()
            if (failure != null) {
                val denied = failure.isAccessDeniedFailure()
                if (denied) {
                    pendingCatalogRefresh = false
                    realtimePreferenceRefresh = false
                }
                val latest = mutable.value
                val retainedOptions = if (denied) null else latest.options
                mutable.value =
                    latest.copy(
                        options = retainedOptions,
                        record = if (denied) null else latest.record,
                        catalogUnavailable = true,
                        catalogReadStartedAt = null,
                        settingsCatalogRefreshFailure =
                            if (
                                !denied &&
                                    destination == SettingsDestination.Overview &&
                                    retainedOptions != null
                            )
                                SettingsRefreshFailure()
                            else null,
                    )
                return
            }
            // After a failed refresh the next catalog read still needs the server's selection.
            accountRefreshPending = false
        } while (currentCoroutineContext().isActive && authorized() && pendingCatalogRefresh)
    }

    private fun publishCatalogOptions(options: DefaultModelOptions) {
        mutable.value =
            mutable.value.copy(
                options = options,
                catalogUnavailable = false,
                catalogReadStartedAt = null,
                settingsCatalogRefreshFailure = null,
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
                    preferenceRequests.withLock {
                        val current = mutable.value
                        if (!authorized() || current.save !== save) return@withLock
                        if (
                            save.request.serviceTier != null &&
                                current.selected?.fastMultiplier == null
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
        publishConfirmed(
            checkNotNull(current.record).confirm(request, response),
            save = if (fulfilled) null else DefaultModelSave(latest.request),
        )
    }

    fun dismissSaveFailure(receipt: FeedbackReceipt<DefaultModelNotice>) {
        val current = mutable.value
        if (current.saveFeedback === receipt) mutable.value = current.copy(saveFeedback = null)
    }

    private fun publishConfirmed(
        record: DefaultModelRecord,
        save: DefaultModelSave? = mutable.value.save,
    ) {
        val state = mutable.value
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
        mutable.value = state.copy(record = updated, save = save)
        if (updated != state.record) store.save(identity, updated)
    }

    fun evictCatalogOptions(
        unavailable: Boolean = false,
        callerJob: Job? = null,
        evictRecord: Boolean = false,
    ) {
        if (evictRecord) {
            deniedSinceLoad = true
            pendingCatalogRefresh = false
            realtimePreferenceRefresh = false
            accountRefreshPending = false
        }
        val retiringCatalog = catalogRead?.takeIf { it !== callerJob }
        if (retiringCatalog != null) catalogRead = null
        val clearReadStart = retiringCatalog != null || catalogRead == null
        val current = mutable.value
        if (
            retiringCatalog != null ||
                current.options != null ||
                (evictRecord && current.record != null) ||
                (clearReadStart && current.catalogReadStartedAt != null) ||
                current.settingsCatalogRefreshFailure != null ||
                (unavailable && !current.catalogUnavailable)
        ) {
            mutable.value =
                current.copy(
                    record = if (evictRecord) null else current.record,
                    options = null,
                    catalogUnavailable = unavailable || current.catalogUnavailable,
                    catalogReadStartedAt =
                        if (clearReadStart) null else current.catalogReadStartedAt,
                    settingsCatalogRefreshFailure = null,
                )
        }
        if (evictRecord) store.clear(identity)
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
