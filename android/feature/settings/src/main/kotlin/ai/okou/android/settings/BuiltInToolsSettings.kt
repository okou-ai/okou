package ai.okou.android.settings

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.TimedMemorySnapshot
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.CoalescedWriteAttempt
import ai.okou.android.api.attemptCoalescedWrite
import ai.okou.android.api.boundedApiRetryDelayMillis
import ai.okou.android.api.boundedTransportRetryDelayMillis
import ai.okou.android.api.generated.settings.ImageToolOption
import ai.okou.android.api.generated.settings.currentImageToolModel
import ai.okou.android.api.generated.settings.defaultImageToolModel
import ai.okou.android.api.generated.settings.imageToolOptions
import ai.okou.android.api.httpRejection
import ai.okou.android.api.isAccessDeniedFailure
import ai.okou.android.api.isUnauthenticatedFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.retryBoundedRead
import ai.okou.android.auth.WorkspaceIdentity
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

const val webSearchTool = "web-search"
const val imageGenerationTool = "image-generation"
private const val disabledToolsCache = "built-in-tools-disabled"
private const val imageModelCache = "image-generation-model"
private val disabledToolsSerializer = SetSerializer(String.serializer())

data class PendingToolChoice(val enabled: Boolean, val visit: Long)

data class PendingImageChoice(val id: String, val visit: Long)

data class BuiltInToolsState(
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
            val pending = pendingImage?.id
            if (pending != null) return pending
            val option = imageToolOptions.firstOrNull { it.id == confirmedImage }
            return if (paidImageModelsAvailable == false && option?.requiresPaidPlan == true)
                defaultImageToolModel
            else confirmedImage
        }

    internal fun canChooseImage(option: ImageToolOption): Boolean =
        !option.requiresPaidPlan || paidImageModelsAvailable == true && !imagePlanUnavailable

    fun enabled(id: String): Boolean? = savingTools[id]?.enabled ?: disabled?.let { id !in it }
}

/** Owns tool and image model preferences for one authorized workspace. */
class BuiltInToolsSettings(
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
    private var catalogSnapshot: TimedMemorySnapshot<List<DataToolFamily>>? = null
    private val toolSaveJobs = mutableMapOf<String, Job>()
    private var imageSaveJob: Job? = null
    private var toolRevision = 0L
    private var imageRevision = 0L

    private fun canRead() = visible && foreground && authorized()

    private val catalogRead =
        CoalescedRead(
            scope = scope,
            canRead = ::canRead,
            onStart = {
                val current = state.value.catalog
                val expiredWhileOpen = current.value != null && catalogSnapshot?.isFresh() != true
                mutable.update {
                    it.copy(
                        catalog =
                            it.catalog.startingRead(
                                clock = catalogClock,
                                stale = expiredWhileOpen,
                            ),
                    )
                }
            },
            read = service::catalog,
            onSuccess = { families ->
                catalogSnapshot = TimedMemorySnapshot(families, catalogClock.markNow())
                mutable.update { it.copy(catalog = SettingsRead(value = families)) }
            },
            onFailure = { _, denied ->
                if (denied) {
                    evictCatalog(unavailable = true)
                } else {
                    mutable.update { it.copy(catalog = it.catalog.failedRead(denied = false)) }
                }
            },
            onFinish = {
                mutable.update { it.copy(catalog = it.catalog.withoutActiveRead()) }
            },
            isAccessDenied = Exception::isCatalogAccessDenied,
            retryDelay = { error, retries ->
                if (error is IOException) error.boundedTransportRetryDelayMillis(retries)
                else error.boundedApiRetryDelayMillis(retries)
            },
        )

    private val toolPreferencesRead =
        CoalescedRead(
            scope = scope,
            canRead = ::canRead,
            read = {
                if (state.value.disabled == null) {
                    val saved = cache?.load(identity, disabledToolsCache, disabledToolsSerializer)
                    if (saved != null && canRead()) {
                        mutable.update { it.copy(disabled = saved.value) }
                    }
                }
                readPreferenceAfterWrites(
                    writing = { it.savingTools.isNotEmpty() },
                    revision = { toolRevision },
                ) {
                    service.disabledTools()
                }
            },
            onSuccess = { disabled ->
                mutable.update { it.copy(disabled = disabled, preferencesUnavailable = false) }
                cacheDisabled(disabled)
            },
            onFailure = { _, denied ->
                if (denied) {
                    mutable.update {
                        it.copy(
                            disabled = null,
                            preferencesUnavailable = true,
                            savingTools = emptyMap(),
                        )
                    }
                    clearDisabledCache()
                } else {
                    mutable.update { it.copy(preferencesUnavailable = true) }
                }
            },
            onSessionFailure = ::reportSessionFailure,
            retryDelay = { _, _ -> null },
        )

    private val imagePreferenceRead =
        CoalescedRead(
            scope = scope,
            canRead = ::canRead,
            read = {
                if (state.value.confirmedImage == null) {
                    val saved = cache?.load(identity, imageModelCache, String.serializer())
                    if (saved != null && canRead()) {
                        mutable.update {
                            it.copy(
                                confirmedImage = currentImageToolModel(saved.value),
                                imageUnavailable = false,
                            )
                        }
                    }
                }
                readPreferenceAfterWrites(
                    writing = { it.pendingImage != null },
                    revision = { imageRevision },
                ) {
                    currentImageToolModel(service.imageModel()) ?: defaultImageToolModel
                }
            },
            onSuccess = { model ->
                mutable.update { it.copy(confirmedImage = model, imageUnavailable = false) }
                cacheImage(model)
            },
            onFailure = { _, denied ->
                if (denied) {
                    mutable.update {
                        it.copy(confirmedImage = null, pendingImage = null, imageUnavailable = true)
                    }
                    clearImageCache()
                } else {
                    mutable.update { it.copy(imageUnavailable = it.confirmedImage == null) }
                }
            },
            onSessionFailure = ::reportSessionFailure,
            retryDelay = { _, _ -> null },
        )

    private val imagePlanRead =
        CoalescedRead(
            scope = scope,
            canRead = ::canRead,
            read = service::paidImageModelsAvailable,
            onSuccess = { allowed ->
                mutable.update {
                    it.copy(paidImageModelsAvailable = allowed, imagePlanUnavailable = false)
                }
            },
            onFailure = { _, denied ->
                mutable.update {
                    it.copy(
                        paidImageModelsAvailable =
                            if (denied) null else it.paidImageModelsAvailable,
                        imagePlanUnavailable = true,
                    )
                }
            },
            onSessionFailure = ::reportSessionFailure,
        )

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
            cancelReads()
        }
    }

    fun hidePage() {
        visible = false
        cancelReads()
    }

    fun leaveSettings() {
        hidePage()
        visit++
    }

    fun refresh() {
        if (!canRead()) return
        // Reconnecting starts fresh reads even if a request on the old link is still pending.
        clearCatalogFeedback()
        catalogRead.replace()
        toolPreferencesRead.replace()
        imagePreferenceRead.replace()
        imagePlanRead.replace()
    }

    fun invalidateBilling() {
        imagePlanRead.refresh()
    }

    internal fun invalidateImagePreference() {
        imagePreferenceRead.refresh()
    }

    private fun cancelReads() {
        catalogRead.cancel()
        toolPreferencesRead.cancel()
        imagePreferenceRead.cancel()
        imagePlanRead.cancel()
        clearCatalogFeedback()
    }

    private fun clearCatalogFeedback() {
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

    private suspend fun <T : Any> readPreferenceAfterWrites(
        writing: (BuiltInToolsState) -> Boolean,
        revision: () -> Long,
        load: suspend () -> T,
    ): T? {
        while (canRead()) {
            state.first { !writing(it) }
            if (!canRead()) return null
            val before = revision()
            var value: T? = null
            val failure =
                retryBoundedRead(canRead = ::canRead) {
                    try {
                        value = load()
                        null
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        currentCoroutineContext().ensureActive()
                        error
                    }
                }
            currentCoroutineContext().ensureActive()
            if (!canRead()) return null
            if (failure != null && failure.isWorkspaceSessionFailure()) throw failure
            if (before == revision()) {
                if (failure != null) throw failure
                return value
            }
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
        while (authorized()) {
            val write =
                attemptCoalescedWrite(
                    canWrite = authorized,
                    isSuperseded = { state.value.savingTools[id]?.enabled != attempted },
                    awaitSuperseded = { state.first { it.savingTools[id]?.enabled != attempted } },
                    onError = ::reportSessionFailure,
                ) {
                    service.setEnabled(id, attempted)
                }
            if (write == null || !authorized()) {
                clearPendingTool(id)
                return
            }
            if (write is CoalescedWriteAttempt.Rejected && write.error.isAccessDeniedFailure()) {
                val latest = state.value.savingTools[id]
                toolRevision++
                mutable.update { value ->
                    value.copy(
                        disabled = null,
                        preferencesUnavailable = true,
                        savingTools = value.savingTools - id,
                    )
                }
                clearDisabledCache()
                if (latest != null && latest.visit == visit) {
                    notice(SettingsNotice.ToolSaveFailed)
                }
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
        while (authorized()) {
            val write =
                attemptCoalescedWrite(
                    canWrite = authorized,
                    isSuperseded = { state.value.pendingImage?.id != attempted },
                    awaitSuperseded = { state.first { it.pendingImage?.id != attempted } },
                    onError = ::reportSessionFailure,
                ) {
                    currentImageToolModel(service.selectImageModel(attempted))
                        ?: defaultImageToolModel
                }
            if (write == null || !authorized()) {
                clearPendingImage()
                return
            }
            if (write is CoalescedWriteAttempt.Rejected && write.error.isAccessDeniedFailure()) {
                val latest = state.value.pendingImage
                imageRevision++
                mutable.update {
                    it.copy(confirmedImage = null, pendingImage = null, imageUnavailable = true)
                }
                clearImageCache()
                if (latest != null && latest.visit == visit) {
                    notice(SettingsNotice.ImageModelSaveFailed)
                }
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

    fun evictCatalog(unavailable: Boolean = false) {
        catalogRead.cancel()
        catalogSnapshot = null
        mutable.update {
            val next =
                SettingsRead<List<DataToolFamily>>(
                    unavailable = unavailable || it.catalog.unavailable && it.catalog.value == null,
                )
            if (it.catalog == next) it else it.copy(catalog = next)
        }
    }

    fun synchronizeAfterSessionFailure() {
        if (authorized()) return
        cancelReads()
        val retiringTools = toolSaveJobs.values.toList()
        toolSaveJobs.clear()
        val retiringImage = imageSaveJob
        imageSaveJob = null
        mutable.update {
            if (it.savingTools.isEmpty() && it.pendingImage == null) it
            else it.copy(savingTools = emptyMap(), pendingImage = null)
        }
        retiringTools.forEach(Job::cancel)
        retiringImage?.cancel()
    }

    private fun reportSessionFailure(error: Exception) {
        if (error.isUnauthenticatedFailure()) evictCatalog()
        if (error.isWorkspaceSessionFailure()) onSessionFailure(error)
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

    private fun clearDisabledCache() {
        cache?.save(identity, disabledToolsCache, disabledToolsSerializer, null)
    }

    private fun cacheImage(value: String) {
        cache?.save(
            identity,
            imageModelCache,
            String.serializer(),
            ConfirmedSetting(value, nowMillis()),
        )
    }

    private fun clearImageCache() {
        cache?.save(identity, imageModelCache, String.serializer(), null)
    }
}

private fun Exception.isCatalogAccessDenied(): Boolean =
    isAccessDeniedFailure() ||
        this is IOException && httpRejection()?.status.let { it == 401 || it == 403 }
