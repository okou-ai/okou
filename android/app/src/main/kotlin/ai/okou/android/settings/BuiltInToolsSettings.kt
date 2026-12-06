package ai.okou.android.settings

import ai.okou.android.api.CoalescedWriteAttempt
import ai.okou.android.api.attemptCoalescedWrite
import ai.okou.android.api.boundedApiRetryDelayMillis
import ai.okou.android.api.boundedTransportRetryDelayMillis
import ai.okou.android.api.generated.defaultImageToolModel
import ai.okou.android.api.retryBoundedRead
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.markContentReadStart
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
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
    val pendingImage: PendingImageChoice? = null,
    val savingTools: Map<String, PendingToolChoice> = emptyMap(),
) {
    val displayedImage: String?
        get() = pendingImage?.id ?: confirmedImage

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
    private val notice: (SettingsNotice) -> Unit,
) {
    private val mutable = MutableStateFlow(BuiltInToolsState())
    val state = mutable.asStateFlow()
    private var visit = 0L
    private var visible = false
    private var read: Job? = null
    private var toolRevision = 0L
    private var imageRevision = 0L

    fun show() {
        visible = true
        refresh()
    }

    fun hidePage() {
        visible = false
        read?.cancel()
        read = null
        clearCatalogFeedback()
    }

    fun leaveSettings() {
        hidePage()
        visit++
    }

    fun refresh() {
        if (!visible || !authorized()) return
        // Reconnecting starts fresh reads even if a request on the old link is still pending.
        read?.cancel()
        clearCatalogFeedback()
        read = scope.launch {
            launch { refreshCatalog() }
            launch { refreshToolPreferences() }
            launch { refreshImagePreference() }
        }
    }

    private suspend fun refreshCatalog() {
        val current = state.value.catalog
        if (current.value != null && !current.isStale(nowMillis())) return
        val startedAt = if (current.value == null) markContentReadStart() else null
        mutable.update {
            it.copy(
                catalog =
                    it.catalog.copy(
                        unavailable = false,
                        refreshing = current.value != null,
                        initialReadStartedAt = startedAt,
                    ),
            )
        }
        try {
            val families =
                readResource(reportFailure = false, retryIo = true, load = service::catalog)
            currentCoroutineContext().ensureActive()
            if (!authorized()) return
            mutable.update {
                it.copy(
                    catalog =
                        if (families == null)
                            it.catalog.copy(
                                unavailable = true,
                                refreshing = false,
                                initialReadStartedAt = null,
                                refreshFailure = current.value?.let { SettingsRefreshFailure() },
                            )
                        else SettingsRead(value = families, readAt = nowMillis()),
                )
            }
        } finally {
            if (startedAt != null) {
                mutable.update {
                    if (it.catalog.initialReadStartedAt === startedAt)
                        it.copy(catalog = it.catalog.copy(initialReadStartedAt = null))
                    else it
                }
            }
        }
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
        if (id !in current.savingTools) scope.launch { saveTool(id, enabled) }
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
                    onError = onSessionFailure,
                ) {
                    service.setEnabled(id, attempted)
                } ?: return
            val confirmed = (write as? CoalescedWriteAttempt.Confirmed)?.value
            hasUnresolvedWrite =
                confirmed == null &&
                    (hasUnresolvedWrite || write is CoalescedWriteAttempt.Unresolved)
            currentCoroutineContext().ensureActive()
            if (!authorized()) return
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
    }

    fun chooseImage(id: String) {
        val current = state.value
        if (
            !visible ||
                !authorized() ||
                current.enabled(imageGenerationTool) != true ||
                current.confirmedImage == null ||
                current.displayedImage == id
        )
            return
        val choice = PendingImageChoice(id, visit)
        imageRevision++
        mutable.update { it.copy(pendingImage = choice) }
        if (current.pendingImage == null) scope.launch { saveImage(id) }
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
                    onError = onSessionFailure,
                ) {
                    service.selectImageModel(attempted) ?: defaultImageToolModel
                } ?: return
            val confirmed = (write as? CoalescedWriteAttempt.Confirmed)?.value
            hasUnresolvedWrite =
                confirmed == null &&
                    (hasUnresolvedWrite || write is CoalescedWriteAttempt.Unresolved)
            currentCoroutineContext().ensureActive()
            if (!authorized()) return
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
    }

    private suspend fun <T : Any> readResource(
        reportFailure: Boolean = true,
        retryIo: Boolean = false,
        load: suspend () -> T,
    ): T? {
        var value: T? = null
        retryBoundedRead(
            canRead = authorized,
            retryDelay = { error, retries ->
                if (retryIo && error is IOException) error.boundedTransportRetryDelayMillis(retries)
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
                if (reportFailure && authorized()) onSessionFailure(error)
                error.takeIf { authorized() }
            }
        }
        return value
    }

    private fun cacheDisabled(value: Set<String>) {
        cache?.save(
            identity,
            disabledToolsCache,
            disabledToolsSerializer,
            ConfirmedSetting(value, System.currentTimeMillis()),
        )
    }

    private fun cacheImage(value: String) {
        cache?.save(
            identity,
            imageModelCache,
            String.serializer(),
            ConfirmedSetting(value, System.currentTimeMillis()),
        )
    }
}
