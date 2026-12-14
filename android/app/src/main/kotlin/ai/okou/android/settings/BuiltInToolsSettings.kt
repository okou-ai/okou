package ai.okou.android.settings

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.TimedMemorySnapshot
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedWriteAttempt
import ai.okou.android.api.attemptCoalescedWrite
import ai.okou.android.api.boundedApiRetryDelayMillis
import ai.okou.android.api.boundedTransportRetryDelayMillis
import ai.okou.android.api.generated.ImageToolOption
import ai.okou.android.api.generated.defaultImageToolModel
import ai.okou.android.api.generated.imageToolOptions
import ai.okou.android.api.httpRejection
import ai.okou.android.api.retryBoundedRead
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.markContentReadStart
import java.io.IOException
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer

internal const val webSearchTool = "web-search"
internal const val imageGenerationTool = "image-generation"
private const val disabledToolsCache = "built-in-tools-disabled"
private const val imageModelCache = "image-generation-model"
private val disabledToolsSerializer = SetSerializer(String.serializer())

internal data class PendingToolChoice(val enabled: Boolean, val visit: Long)

internal data class PendingImageChoice(val id: String, val visit: Long)

internal data class BuiltInToolsState(
    val catalog: SettingsRead<List<DataToolFamily>> = SettingsRead(),
    val disabled: Set<String>? = null,
    val preferencesUnavailable: Boolean = false,
    val confirmedImage: String? = null,
    val imageUnavailable: Boolean = false,
    val paidImageModelsAvailable: Boolean? = null,
    val imagePlanUnavailable: Boolean = false,
    val pendingImage: PendingImageChoice? = null,
    val savingTools: Map<String, PendingToolChoice> = emptyMap(),
) {
    val displayedImage: String?
        get() {
            val model = pendingImage?.id ?: confirmedImage
            val option = imageToolOptions.firstOrNull { it.id == model }
            return if (paidImageModelsAvailable == false && option?.requiresPaidPlan == true)
                defaultImageToolModel
            else model
        }

    fun canChooseImage(option: ImageToolOption): Boolean =
        !option.requiresPaidPlan || paidImageModelsAvailable == true && !imagePlanUnavailable

    fun enabled(id: String): Boolean? = savingTools[id]?.enabled ?: disabled?.let { id !in it }
}

/** Owns tool and image model preferences for one authorized workspace. */
internal class BuiltInToolsSettings(
    private val scope: CoroutineScope,
    private val service: BuiltInToolsService,
    private val identity: WorkspaceIdentity,
    private val cache: WorkspaceSettingsCache?,
    private val authorized: () -> Boolean,
    private val onSessionFailure: (Exception) -> Unit,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val catalogClock: TimeSource = MemorySnapshotClock,
    private val notice: (SettingsNotice) -> Unit,
) {
    private val mutable = MutableStateFlow(BuiltInToolsState())
    val state = mutable.asStateFlow()
    private var visit = 0L
    private var visible = false
    private var foreground = true
    private var read: Job? = null
    private var catalogRead: Job? = null
    private var catalogRefreshToken: Any? = null
    private var catalogSnapshot: TimedMemorySnapshot<List<DataToolFamily>>? = null
    private val toolSaveJobs = mutableMapOf<String, Job>()
    private var imageSaveJob: Job? = null
    private var toolRevision = 0L
    private var imageRevision = 0L

    fun show(foreground: Boolean = true) {
        if (visible) {
            if (this.foreground != foreground) setForeground(foreground)
            else if (foreground) refresh()
            return
        }
        this.foreground = foreground
        visible = true
        val retained = catalogSnapshot?.forEntry()
        if (retained == null) {
            catalogSnapshot = null
            mutable.update {
                if (it.catalog == SettingsRead<List<DataToolFamily>>()) it
                else it.copy(catalog = SettingsRead())
            }
        } else {
            clearCatalogFeedback()
        }
        if (foreground) refresh()
    }

    fun setForeground(active: Boolean) {
        if (foreground == active) return
        foreground = active
        if (!visible) return
        if (active) {
            refresh()
        } else {
            read?.cancel()
            read = null
            catalogRead = null
            clearCatalogFeedback()
        }
    }

    fun hidePage() {
        visible = false
        read?.cancel()
        read = null
        catalogRead = null
        clearCatalogFeedback()
    }

    fun leaveSettings() {
        hidePage()
        visit++
    }

    fun refresh() {
        if (!visible || !foreground || !authorized()) return
        // Reconnecting starts fresh reads even if a request on the old link is still pending.
        read?.cancel()
        catalogRead = null
        clearCatalogFeedback()
        val parent =
            scope.launch(start = CoroutineStart.LAZY) {
                val catalogJob =
                    launch(start = CoroutineStart.LAZY) {
                        try {
                            refreshCatalog()
                        } finally {
                            if (catalogRead === currentCoroutineContext()[Job]) catalogRead = null
                        }
                    }
                catalogRead = catalogJob
                catalogJob.start()
                launch { refreshToolPreferences() }
                launch { refreshImagePreference() }
                launch { refreshImagePlan() }
            }
        read = parent
        parent.start()
    }

    private suspend fun refreshCatalog() {
        val token = Any()
        catalogRefreshToken = token
        val current = state.value.catalog
        val hasVisibleCatalog = current.value != null
        val expiredWhileOpen = hasVisibleCatalog && catalogSnapshot?.isFresh() != true
        val startedAt = if (!hasVisibleCatalog) markContentReadStart(catalogClock) else null
        mutable.update {
            it.copy(
                catalog =
                    it.catalog.copy(
                        unavailable = false,
                        refreshing = expiredWhileOpen,
                        initialReadStartedAt = startedAt,
                    ),
            )
        }
        try {
            var terminalError: Exception? = null
            val families =
                readResource(
                    reportFailure = false,
                    retryIo = true,
                    onTerminalError = { terminalError = it },
                    load = service::catalog,
                )
            currentCoroutineContext().ensureActive()
            if (terminalError.isCatalogAccessDenied()) {
                evictCatalog(unavailable = true, callerJob = currentCoroutineContext()[Job])
                return
            }
            if (!authorized()) return
            if (families == null) {
                val failure =
                    if (state.value.catalog.value != null) SettingsRefreshFailure() else null
                mutable.update {
                    val retainedValue = it.catalog.value
                    it.copy(
                        catalog =
                            it.catalog.copy(
                                value = retainedValue,
                                unavailable = true,
                                refreshing = false,
                                initialReadStartedAt = null,
                                refreshFailure = failure.takeIf { retainedValue != null },
                            ),
                    )
                }
            } else {
                catalogSnapshot = TimedMemorySnapshot(families, catalogClock.markNow())
                mutable.update { it.copy(catalog = SettingsRead(value = families)) }
            }
        } finally {
            if (catalogRefreshToken === token) {
                catalogRefreshToken = null
                mutable.update {
                    val catalog = it.catalog
                    if (catalog.refreshing || catalog.initialReadStartedAt != null)
                        it.copy(
                            catalog = catalog.copy(refreshing = false, initialReadStartedAt = null),
                        )
                    else it
                }
            }
        }
    }

    private fun clearCatalogFeedback() {
        catalogRefreshToken = null
        mutable.update {
            val catalog = it.catalog
            if (
                catalog.refreshing ||
                    catalog.refreshFailure != null ||
                    catalog.initialReadStartedAt != null
            )
                it.copy(
                    catalog =
                        catalog.copy(
                            refreshing = false,
                            refreshFailure = null,
                            initialReadStartedAt = null,
                        ),
                )
            else it
        }
    }

    fun dismissCatalogFailure(failure: SettingsRefreshFailure) {
        mutable.update {
            if (it.catalog.refreshFailure === failure)
                it.copy(catalog = it.catalog.copy(refreshFailure = null))
            else it
        }
    }

    private suspend fun refreshToolPreferences() {
        if (state.value.disabled == null) {
            val saved = cache?.load(identity, disabledToolsCache, disabledToolsSerializer)
            if (saved != null && authorized()) mutable.update { it.copy(disabled = saved.value) }
        }
        val disabled =
            readPreferenceAfterWrites({ it.savingTools.isNotEmpty() }, { toolRevision }) {
                service.disabledTools()
            }
        if (!authorized()) return
        mutable.update {
            it.copy(disabled = disabled ?: it.disabled, preferencesUnavailable = disabled == null)
        }
        if (disabled != null) cacheDisabled(disabled)
    }

    private suspend fun refreshImagePreference() {
        if (state.value.confirmedImage == null) {
            val saved = cache?.load(identity, imageModelCache, String.serializer())
            if (saved != null && authorized()) {
                mutable.update { it.copy(confirmedImage = saved.value, imageUnavailable = false) }
            }
        }
        val model =
            readPreferenceAfterWrites({ it.pendingImage != null }, { imageRevision }) {
                service.imageModel() ?: defaultImageToolModel
            }
        if (!authorized()) return
        mutable.update {
            it.copy(
                confirmedImage = model ?: it.confirmedImage,
                imageUnavailable = model == null && it.confirmedImage == null,
            )
        }
        if (model != null) cacheImage(model)
    }

    private suspend fun refreshImagePlan() {
        val allowed = readResource(load = service::paidImageModelsAvailable)
        currentCoroutineContext().ensureActive()
        if (!authorized()) return
        mutable.update {
            it.copy(
                paidImageModelsAvailable = allowed ?: it.paidImageModelsAvailable,
                imagePlanUnavailable = allowed == null,
            )
        }
    }

    private suspend fun <T : Any> readPreferenceAfterWrites(
        writing: (BuiltInToolsState) -> Boolean,
        revision: () -> Long,
        load: suspend () -> T,
    ): T? {
        while (authorized()) {
            state.first { !writing(it) }
            val before = revision()
            val value = readResource(load = load)
            if (before == revision()) return value
        }
        return null
    }

    fun toggle(id: String, enabled: Boolean) {
        val current = state.value
        val displayed = current.enabled(id)
        if (!visible || !authorized() || displayed == null || displayed == enabled) return
        val choice = PendingToolChoice(enabled, visit)
        toolRevision++
        mutable.update { it.copy(savingTools = it.savingTools + (id to choice)) }
        if (id !in current.savingTools) {
            val job =
                scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        saveTool(id, enabled)
                    } finally {
                        if (toolSaveJobs[id] === currentCoroutineContext()[Job]) {
                            toolSaveJobs.remove(id)
                        }
                    }
                }
            toolSaveJobs[id] = job
            job.start()
        }
    }

    private suspend fun saveTool(id: String, first: Boolean) {
        var attempted = first
        var hasUnresolvedWrite = false
        val callerJob = currentCoroutineContext()[Job]
        while (authorized()) {
            val write =
                attemptCoalescedWrite(
                    canWrite = authorized,
                    isSuperseded = { state.value.savingTools[id]?.enabled != attempted },
                    awaitSuperseded = { state.first { it.savingTools[id]?.enabled != attempted } },
                    onError = { reportSessionFailure(it, callerJob) },
                ) {
                    service.setEnabled(id, attempted)
                }
            if (write == null || !authorized()) {
                clearPendingTool(id)
                return
            }
            val confirmed = (write as? CoalescedWriteAttempt.Confirmed)?.value
            hasUnresolvedWrite =
                confirmed == null &&
                    (hasUnresolvedWrite || write is CoalescedWriteAttempt.Unresolved)
            currentCoroutineContext().ensureActive()
            if (!authorized()) {
                clearPendingTool(id)
                return
            }
            val current = state.value
            val latest = current.savingTools.getValue(id)
            val confirmedEnabled = confirmed ?: current.disabled?.let { id !in it }
            val followUp =
                latest.enabled != attempted &&
                    (hasUnresolvedWrite ||
                        confirmedEnabled != null && latest.enabled != confirmedEnabled)
            toolRevision++
            mutable.update { value ->
                value.copy(
                    disabled =
                        value.disabled?.let { disabled ->
                            when (confirmed) {
                                true -> disabled - id
                                false -> disabled + id
                                null -> disabled
                            }
                        },
                    savingTools = if (followUp) value.savingTools else value.savingTools - id,
                )
            }
            if (confirmed != null) state.value.disabled?.let(::cacheDisabled)
            if (!followUp) {
                if (latest.visit == visit) {
                    when {
                        write is CoalescedWriteAttempt.Unresolved ->
                            notice(SettingsNotice.ToolSaveUnconfirmed)
                        write is CoalescedWriteAttempt.Rejected && latest.enabled == attempted ||
                            state.value.enabled(id) != latest.enabled ->
                            notice(SettingsNotice.ToolSaveFailed)
                    }
                }
                return
            }
            attempted = latest.enabled
        }
        clearPendingTool(id)
    }

    private fun clearPendingTool(id: String) {
        mutable.update {
            if (id in it.savingTools) it.copy(savingTools = it.savingTools - id) else it
        }
    }

    fun chooseImage(id: String) {
        val current = state.value
        val option = imageToolOptions.firstOrNull { it.id == id } ?: return
        if (
            !visible ||
                !authorized() ||
                current.enabled(imageGenerationTool) != true ||
                current.confirmedImage == null ||
                current.displayedImage == id ||
                !current.canChooseImage(option)
        )
            return
        val choice = PendingImageChoice(id, visit)
        imageRevision++
        mutable.update { it.copy(pendingImage = choice) }
        if (current.pendingImage == null) {
            val job =
                scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        saveImage(id)
                    } finally {
                        if (imageSaveJob === currentCoroutineContext()[Job]) imageSaveJob = null
                    }
                }
            imageSaveJob = job
            job.start()
        }
    }

    private suspend fun saveImage(first: String) {
        var attempted = first
        var hasUnresolvedWrite = false
        val callerJob = currentCoroutineContext()[Job]
        while (authorized()) {
            val write =
                attemptCoalescedWrite(
                    canWrite = authorized,
                    isSuperseded = { state.value.pendingImage?.id != attempted },
                    awaitSuperseded = { state.first { it.pendingImage?.id != attempted } },
                    onError = { reportSessionFailure(it, callerJob) },
                ) {
                    service.selectImageModel(attempted) ?: defaultImageToolModel
                }
            if (write == null || !authorized()) {
                clearPendingImage()
                return
            }
            val confirmed = (write as? CoalescedWriteAttempt.Confirmed)?.value
            hasUnresolvedWrite =
                confirmed == null &&
                    (hasUnresolvedWrite || write is CoalescedWriteAttempt.Unresolved)
            currentCoroutineContext().ensureActive()
            if (!authorized()) {
                clearPendingImage()
                return
            }
            val current = state.value
            val latest = checkNotNull(current.pendingImage)
            val saved = confirmed ?: current.confirmedImage
            val followUp = latest.id != attempted && (hasUnresolvedWrite || latest.id != saved)
            imageRevision++
            mutable.update {
                it.copy(
                    confirmedImage = saved,
                    pendingImage = latest.takeIf { followUp },
                )
            }
            if (confirmed != null) cacheImage(confirmed)
            if (!followUp) {
                val failed =
                    (write is CoalescedWriteAttempt.Rejected ||
                        write is CoalescedWriteAttempt.Unresolved) && latest.id == attempted
                if (latest.visit == visit && (failed || latest.id != saved)) {
                    notice(SettingsNotice.ImageModelSaveFailed)
                }
                return
            }
            attempted = latest.id
        }
        clearPendingImage()
    }

    private fun clearPendingImage() {
        mutable.update { if (it.pendingImage != null) it.copy(pendingImage = null) else it }
    }

    private suspend fun <T : Any> readResource(
        reportFailure: Boolean = true,
        retryIo: Boolean = false,
        onTerminalError: (Exception) -> Unit = {},
        load: suspend () -> T,
    ): T? {
        var value: T? = null
        val failure =
            retryBoundedRead(
                canRead = authorized,
                retryDelay = { error, retries ->
                    if (retryIo && error is IOException)
                        error.boundedTransportRetryDelayMillis(retries)
                    else error.boundedApiRetryDelayMillis(retries)
                },
            ) {
                try {
                    value = load()
                    null
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (reportFailure && authorized()) {
                        reportSessionFailure(error, currentCoroutineContext()[Job])
                    }
                    error
                }
            }
        if (failure != null) onTerminalError(failure)
        return value
    }

    internal fun evictCatalog(unavailable: Boolean = false, callerJob: Job? = null) {
        val retiringCatalog = catalogRead?.takeIf { it !== callerJob }
        if (retiringCatalog != null) {
            catalogRead = null
            catalogRefreshToken = null
        }
        catalogSnapshot = null
        mutable.update {
            val keepTiming = callerJob != null && catalogRead === callerJob
            val next =
                SettingsRead<List<DataToolFamily>>(
                    unavailable = unavailable || it.catalog.unavailable && it.catalog.value == null,
                    refreshing = it.catalog.refreshing && keepTiming,
                    initialReadStartedAt = it.catalog.initialReadStartedAt.takeIf { keepTiming },
                )
            if (it.catalog == next) it else it.copy(catalog = next)
        }
        retiringCatalog?.cancel()
    }

    internal fun synchronizeAfterSessionFailure() {
        if (authorized()) return
        val retiringRead = read
        read = null
        catalogRead = null
        clearCatalogFeedback()
        val retiringTools = toolSaveJobs.values.toList()
        toolSaveJobs.clear()
        val retiringImage = imageSaveJob
        imageSaveJob = null
        mutable.update {
            if (it.savingTools.isEmpty() && it.pendingImage == null) it
            else it.copy(savingTools = emptyMap(), pendingImage = null)
        }
        retiringRead?.cancel()
        retiringTools.forEach(Job::cancel)
        retiringImage?.cancel()
    }

    private fun reportSessionFailure(error: Exception, callerJob: Job? = null) {
        if (error is ApiFailure.Unauthenticated || error is ApiFailure.Http && error.status == 401)
            evictCatalog(callerJob = callerJob)
        onSessionFailure(error)
        synchronizeAfterSessionFailure()
    }

    private fun cacheDisabled(value: Set<String>) {
        cache?.save(
            identity,
            disabledToolsCache,
            disabledToolsSerializer,
            ConfirmedSetting(value, nowMillis()),
        )
    }

    private fun cacheImage(value: String) {
        cache?.save(
            identity,
            imageModelCache,
            String.serializer(),
            ConfirmedSetting(value, nowMillis()),
        )
    }
}

private fun Exception?.isCatalogAccessDenied(): Boolean {
    val status =
        when (this) {
            is ApiFailure.Http -> status
            is IOException -> httpRejection()?.status
            else -> null
        }
    return this is ApiFailure.Unauthenticated || status == 401 || status == 403
}
