package ai.okou.android.settings

import ai.okou.android.FeedbackReceipt
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedWriteAttempt
import ai.okou.android.api.attemptCoalescedWrite
import ai.okou.android.api.generated.DefaultModelPreference
import ai.okou.android.api.generated.DefaultModelPreferenceModelSettingsValue
import ai.okou.android.api.generated.DefaultModelPreferenceModelSettingsValueEffort
import ai.okou.android.api.generated.DefaultModelPreferenceServiceTier
import ai.okou.android.api.generated.UpdateDefaultModelPreference
import ai.okou.android.api.generated.UpdateDefaultModelPreferenceModelSettingsPatch
import ai.okou.android.api.generated.UpdateDefaultModelPreferenceModelSettingsPatchEffort
import ai.okou.android.api.generated.UpdateDefaultModelPreferenceServiceTier
import ai.okou.android.api.generated.UserModels
import ai.okou.android.api.generated.UserModelsModelsItemAvailability
import ai.okou.android.api.generated.UserModelsModelsItemProvider
import ai.okou.android.api.generated.UserModelsModelsItemTiersItem
import ai.okou.android.api.generated.UserModelsPreference
import ai.okou.android.api.generated.UserModelsPreferenceServiceTier
import ai.okou.android.api.retryBoundedRead
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.markContentReadStart
import ai.okou.android.state.SettingsDestination
import kotlin.time.TimeMark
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val preferenceRefreshMillis = 10 * 60_000L

internal typealias ModelEffort = UpdateDefaultModelPreferenceModelSettingsPatchEffort

internal fun isAutoDefaultModel(id: String?): Boolean =
    id == null || id == "auto" || id == "okou-1.0"

internal data class DefaultModelChoice(
    val id: String,
    val label: String,
    val canSelect: Boolean,
    val efforts: List<ModelEffort>,
    val defaultEffort: ModelEffort?,
    val fastMultiplier: Double?,
    val supportsUltrafast: Boolean = false,
    val reconnectRequired: Boolean = false,
    val provider: UserModelsModelsItemProvider = UserModelsModelsItemProvider.BUILT_IN,
)

internal data class DefaultModelOptions(
    val choices: List<DefaultModelChoice>,
) {
    fun resolve(id: String?): String? = id?.takeUnless(::isAutoDefaultModel)
}

internal fun UserModelsPreference.toDefaultModelPreference(): DefaultModelPreference =
    DefaultModelPreference(
        selectedModel = selectedModel,
        serviceTier =
            when (serviceTier) {
                UserModelsPreferenceServiceTier.PRIORITY ->
                    DefaultModelPreferenceServiceTier.PRIORITY
                null -> null
            },
        modelSettings =
            modelSettings.mapValues { (_, setting) ->
                DefaultModelPreferenceModelSettingsValue(
                    effort =
                        setting.effort?.let { effort ->
                            DefaultModelPreferenceModelSettingsValueEffort.entries.find {
                                it.name == effort.name
                            }
                        },
                )
            },
        selectedImageModel = selectedImageModel,
    )

private fun modelOptions(response: UserModels): DefaultModelOptions {
    val choices =
        response.models.mapNotNull { model ->
            if (isAutoDefaultModel(model.id)) {
                return@mapNotNull null
            }
            val canSelect = model.availability != UserModelsModelsItemAvailability.PLAN_RESTRICTED
            val reconnectRequired =
                model.availability == UserModelsModelsItemAvailability.RECONNECT_REQUIRED
            val efforts =
                model.efforts.orEmpty().mapNotNull { wire ->
                    ModelEffort.entries.find { it.name == wire.name }
                }
            val defaultEffort =
                model.defaultEffort?.let { wire -> efforts.firstOrNull { it.name == wire.name } }
            val tiers = model.tiers.orEmpty()
            val fastMultiplier =
                model.fastMultiplier?.takeIf {
                    canSelect &&
                        it.isFinite() &&
                        it > 0 &&
                        UserModelsModelsItemTiersItem.PRIORITY in tiers
                }
            DefaultModelChoice(
                model.id,
                model.name,
                canSelect,
                efforts,
                defaultEffort,
                fastMultiplier,
                supportsUltrafast = UserModelsModelsItemTiersItem.ULTRAFAST in tiers,
                reconnectRequired = reconnectRequired,
                provider = model.provider,
            )
        }
    return DefaultModelOptions(choices)
}

internal enum class DefaultModelNotice {
    SaveRolledBack,
}

/** The current workspace owner keeps optimistic writes in memory until they are confirmed. */
internal class DefaultModelSave(val request: UpdateDefaultModelPreference)

internal data class DefaultModelState(
    val record: DefaultModelRecord? = null,
    val save: DefaultModelSave? = null,
    val options: DefaultModelOptions? = null,
    val catalogUnavailable: Boolean = false,
    val catalogReadStartedAt: TimeMark? = null,
    val settingsCatalogRefreshFailure: SettingsRefreshFailure? = null,
    val saveFeedback: FeedbackReceipt<DefaultModelNotice>? = null,
) {
    val pending: UpdateDefaultModelPreference?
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
            val name =
                pending?.modelSettingsPatch?.takeIf { it.model == choice.id }?.effort?.name
                    ?: record?.confirmed?.modelSettings?.get(choice.id)?.effort?.name
            return choice.efforts.firstOrNull { it.name == name } ?: choice.defaultEffort
        }
}

/** Owns one authorized workspace's cached default, writes, and foreground refresh. */
internal class DefaultModelSettings(
    private val scope: CoroutineScope,
    private val service: WorkspaceSession,
    private val identity: WorkspaceIdentity,
    private val store: DefaultModelStore,
    private val authorized: () -> Boolean,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val onFailure: (Exception) -> Unit,
) {
    private val mutable = MutableStateFlow(DefaultModelState())
    val state = mutable.asStateFlow()
    private val preferenceRequests = Mutex()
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

    init {
        scope.launch {
            if (!authorized()) return@launch
            val record = store.load(identity)
            currentCoroutineContext().ensureActive()
            if (!authorized()) return@launch
            mutable.value = mutable.value.copy(record = record)
            if (mutable.value.options != null) publishConfirmed(record)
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
                UpdateDefaultModelPreferenceModelSettingsPatch(model.id, effort)
            } else {
                current.pending?.modelSettingsPatch?.takeIf {
                    it.model == model.id && it.effort in model.efforts
                }
            }
        }
        val request =
            UpdateDefaultModelPreference(
                id,
                if (fast) UpdateDefaultModelPreferenceServiceTier.PRIORITY else null,
                patch,
            )
        mutable.value =
            current.copy(
                save = DefaultModelSave(request),
                saveFeedback = null,
            )
        synchronizeSaves()
    }

    private fun synchronizeReads() {
        val current = mutable.value
        val active = foreground && authorized()
        val refresh = active && presented && destination == null && current.record != null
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
            controlsVisible || active && conversationVisible && current.options == null
        if (!catalogVisible || destination != SettingsDestination.Overview)
            clearSettingsCatalogRefreshFailure()
        if (!catalogVisible) {
            val retiring = catalogRead
            catalogRead = null
            val latest = mutable.value
            if (latest.catalogReadStartedAt != null)
                mutable.value = latest.copy(catalogReadStartedAt = null)
            retiring?.cancel()
        } else if (catalogRead == null || openingControls && catalogRead?.isCompleted == true) {
            val job =
                scope.launch(start = CoroutineStart.LAZY) {
                    val startedAt =
                        if (mutable.value.options == null) markContentReadStart() else null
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

    private suspend fun refreshPreferences() {
        val callerJob = currentCoroutineContext()[Job]
        while (authorized()) {
            val last = state.first { it.save == null }.record?.lastRefreshMillis
            val age = last?.let { nowMillis() - it }
            if (age != null && age in 0 until preferenceRefreshMillis) {
                delay(preferenceRefreshMillis - age)
            }
            val failure =
                retryBoundedRead(canRead = authorized) {
                    try {
                        preferenceRequests.withLock {
                            val current = mutable.value
                            if (current.save != null || current.record?.lastRefreshMillis != last)
                                return@withLock
                            val remote = service.userModels().preference.toDefaultModelPreference()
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
                        if (error.isModelCatalogAccessDenied()) {
                            evictCatalogOptions(
                                unavailable = error is ApiFailure.Http && error.status == 403,
                                callerJob = callerJob,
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
            if (failure != null) delay(preferenceRefreshMillis)
        }
    }

    private suspend fun refreshCatalog() {
        val failure =
            retryBoundedRead(canRead = authorized) {
                val options =
                    try {
                        loadOptions()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        currentCoroutineContext().ensureActive()
                        if (error.isModelCatalogAccessDenied()) {
                            evictCatalogOptions(callerJob = currentCoroutineContext()[Job])
                        }
                        onFailure(error)
                        if (!authorized()) {
                            synchronizeAfterSessionFailure(currentCoroutineContext()[Job])
                            return@retryBoundedRead null
                        }
                        return@retryBoundedRead error
                    }
                currentCoroutineContext().ensureActive()
                if (!authorized()) {
                    synchronizeAfterSessionFailure(currentCoroutineContext()[Job])
                    return@retryBoundedRead null
                }
                mutable.value =
                    mutable.value.copy(
                        options = options,
                        catalogUnavailable = false,
                        catalogReadStartedAt = null,
                        settingsCatalogRefreshFailure = null,
                    )
                mutable.value.record?.let { publishConfirmed(it) }
                null
            } ?: return
        val denied = failure.isModelCatalogAccessDenied()
        val latest = mutable.value
        val retainedOptions = if (denied) null else latest.options
        mutable.value =
            latest.copy(
                options = retainedOptions,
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
                        if (error.isUnauthenticatedModelFailure()) {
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
        request: UpdateDefaultModelPreference,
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

    internal fun evictCatalogOptions(unavailable: Boolean = false, callerJob: Job? = null) {
        val retiringCatalog = catalogRead?.takeIf { it !== callerJob }
        if (retiringCatalog != null) catalogRead = null
        val clearReadStart = retiringCatalog != null || catalogRead == null
        val current = mutable.value
        if (
            retiringCatalog != null ||
                current.options != null ||
                (clearReadStart && current.catalogReadStartedAt != null) ||
                current.settingsCatalogRefreshFailure != null ||
                (unavailable && !current.catalogUnavailable)
        ) {
            mutable.value =
                current.copy(
                    options = null,
                    catalogUnavailable = unavailable || current.catalogUnavailable,
                    catalogReadStartedAt =
                        if (clearReadStart) null else current.catalogReadStartedAt,
                    settingsCatalogRefreshFailure = null,
                )
        }
        retiringCatalog?.cancel()
    }

    internal fun synchronizeAfterSessionFailure(callerJob: Job? = null) {
        if (authorized()) return
        val retiringSave = saving?.takeIf { it !== callerJob }
        if (retiringSave != null) saving = null
        val current = mutable.value
        if (current.save != null) mutable.value = current.copy(save = null)
        synchronizeReads()
        retiringSave?.cancel()
    }

    private suspend fun loadOptions(): DefaultModelOptions = modelOptions(service.userModels())
}

private fun Exception.isUnauthenticatedModelFailure(): Boolean =
    this is ApiFailure.Unauthenticated || this is ApiFailure.Http && status == 401

private fun Exception.isModelCatalogAccessDenied(): Boolean =
    isUnauthenticatedModelFailure() || this is ApiFailure.Http && status == 403

private fun DefaultModelRecord.confirm(
    request: UpdateDefaultModelPreference,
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
