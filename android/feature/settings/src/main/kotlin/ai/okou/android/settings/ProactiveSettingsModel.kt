package ai.okou.android.settings

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.CoalescedWriteAttempt
import ai.okou.android.api.attemptCoalescedWrite
import ai.okou.android.api.definitivelyRejectedWrite
import ai.okou.android.api.generated.settings.ForYouSources
import ai.okou.android.api.isAuthorizationLostOrNotFound
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.markContentReadStart
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

data class ProactiveChoice(val enabled: Boolean, val visit: Long)

data class ProactiveSettingState(
    val confirmed: ProactivePreference? = null,
    val choice: ProactiveChoice? = null,
    val readFailed: Boolean = false,
    val hidden: Boolean = false,
    val initialReadStartedAt: TimeMark? = null,
) {
    val pending: Boolean?
        get() = choice?.enabled

    val enabled: Boolean?
        get() = pending ?: confirmed?.enabled

    val canChoose: Boolean
        get() = confirmed != null

    // An in-flight choice may still be confirmed after access loss, but cannot be sent again.
    internal val writableChoice: ProactiveChoice?
        get() = if (canChoose) choice else null
}

private val ProactiveSetting.failureNotice: SettingsNotice
    get() =
        when (this) {
            ProactiveSetting.MorningBrief -> SettingsNotice.MorningBriefSaveFailed
            ProactiveSetting.Suggestions -> SettingsNotice.SuggestionsSaveFailed
            ProactiveSetting.WhatsNew -> SettingsNotice.WhatsNewSaveFailed
            ProactiveSetting.Offers -> SettingsNotice.OffersSaveFailed
            ProactiveSetting.SystemUpdates -> SettingsNotice.SystemUpdatesSaveFailed
        }

/** Independently writable preferences, owned by the authorized workspace. */
class ProactiveSettingsModel(
    scope: CoroutineScope,
    service: ProactivePreferencesService,
    identity: WorkspaceIdentity,
    cache: WorkspaceSettingsCache?,
    private val authorized: () -> Boolean,
    onSessionFailure: (Exception) -> Unit,
    notice: (SettingsNotice) -> Unit,
    nowMillis: () -> Long = System::currentTimeMillis,
    onFeedSourcesChanged: () -> Unit = {},
    clock: TimeSource = MemorySnapshotClock,
) {
    private val feedSources =
        ProactiveFeedSourcesRead(scope, authorized, service::readFeedSources) { saved, error ->
            val sessionLost = error.isWorkspaceSessionFailure()
            for (setting in ProactiveSetting.entries) {
                if (setting.usesFeedSources)
                    this[setting].revokeFeedAccess(
                        keepConfirmation = !sessionLost && setting in saved,
                    )
            }
            if (sessionLost) onSessionFailure(error)
        }
    private val settings =
        ProactiveSetting.entries.associateWith { setting ->
            ProactiveSettingOwner(
                setting,
                scope,
                readPreference = { service.read(setting) { feedSources.read(setting) } },
                writePreference = { enabled ->
                    try {
                        service.update(setting, enabled).also { feedSources.invalidate(setting) }
                    } catch (error: ApiFailure) {
                        feedSources.invalidate(setting, error)
                        throw error
                    }
                },
                identity,
                cache,
                authorized,
                onSessionFailure,
                nowMillis,
                onConfirmedWrite = onFeedSourcesChanged,
                clock = clock,
                refreshCovered = { feedSources.covers(setting) },
            ) {
                notice(setting.failureNotice)
            }
        }
    val morningBrief = settings.getValue(ProactiveSetting.MorningBrief)
    val suggestions = settings.getValue(ProactiveSetting.Suggestions)

    operator fun get(setting: ProactiveSetting): ProactiveSettingOwner = settings.getValue(setting)

    fun show() {
        settings.values.forEach { it.show() }
    }

    fun hidePage() {
        settings.values.forEach { it.hidePage() }
        feedSources.cancel()
    }

    fun leaveSettings() {
        settings.values.forEach { it.leaveSettings() }
        feedSources.cancel()
    }

    fun refresh() {
        feedSources.refresh()
        settings.values.forEach { it.refresh() }
    }

    fun synchronizeAfterSessionFailure() {
        settings.values.forEach { it.synchronizeAfterSessionFailure() }
        if (!authorized()) feedSources.cancel()
    }
}

/** The page owns one feed retry budget across independent row reads and writes. */
private class ProactiveFeedSourcesRead(
    scope: CoroutineScope,
    authorized: () -> Boolean,
    load: suspend () -> ForYouSources,
    onDenied: (Set<ProactiveSetting>, Exception) -> Unit,
) {
    // Only the shared reader retries feed failures. Row retries are for the schedule request.
    private class FeedReadFailed(cause: Exception) : Exception(cause)

    // A write retires the snapshot for new readers. Rows already waiting on this refresh
    // can still use the same result, including when Suggestions retries its schedule.
    private class Snapshot {
        val result = CompletableDeferred<ForYouSources>()
        val consumers = mutableSetOf<ProactiveSetting>()
        val independentSaves = mutableSetOf<ProactiveSetting>()
        var invalidated = false
    }

    private var current: Snapshot? = null
    private val reader =
        CoalescedRead(
            scope = scope,
            canRead = authorized,
            read = {
                // A retry dispatched after a write also satisfies readers arriving after the write.
                val snapshot = checkNotNull(current)
                snapshot.invalidated = false
                snapshot.independentSaves.clear()
                load()
            },
            onSuccess = ::publish,
            isAccessDenied = Throwable::isAuthorizationLostOrNotFound,
            onFailure = { error, denied ->
                // Access applies to the whole feed, even when a schedule or save is keeping
                // a row off this snapshot. Only newer confirmed writes supersede this read.
                val snapshot = checkNotNull(current)
                if (denied) onDenied(snapshot.independentSaves, error)
                snapshot.result.completeExceptionally(if (denied) error else FeedReadFailed(error))
            },
            onFinish = { current?.result?.cancel() },
        )

    private fun publish(sources: ForYouSources) {
        if (!reader.pending) current?.result?.complete(sources)
    }

    fun invalidate(setting: ProactiveSetting, error: ApiFailure? = null) {
        if (!setting.usesFeedSources) return
        val snapshot = current ?: return
        snapshot.invalidated = true
        snapshot.consumers.remove(setting)
        if (error == null) snapshot.independentSaves.add(setting)
        else if (error.isAuthorizationLostOrNotFound() && snapshot.consumers.isEmpty()) cancel()
    }

    fun covers(setting: ProactiveSetting) =
        !reader.pending && current?.consumers?.contains(setting) == true

    fun refresh() {
        if (reader.running) {
            // A new page refresh includes rows that have finished saving.
            current?.independentSaves?.clear()
            reader.refresh()
        } else current = null
    }

    suspend fun read(setting: ProactiveSetting): ForYouSources {
        val previous = current
        val needsRead = previous == null || previous.invalidated && setting !in previous.consumers
        val snapshot =
            if (previous == null || needsRead && previous.result.isCompleted)
                Snapshot().also { current = it }
            else previous
        snapshot.consumers.add(setting)
        if (needsRead) reader.refresh()
        return snapshot.result.await()
    }

    fun cancel() {
        reader.cancel()
        current = null
    }
}

/** Serializes one preference while siblings continue to read and write. */
class ProactiveSettingOwner(
    private val setting: ProactiveSetting,
    private val scope: CoroutineScope,
    private val readPreference: suspend () -> ProactivePreference,
    private val writePreference: suspend (Boolean) -> ProactivePreference,
    private val identity: WorkspaceIdentity,
    private val cache: WorkspaceSettingsCache?,
    private val authorized: () -> Boolean,
    private val onSessionFailure: (Exception) -> Unit,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val onConfirmedWrite: () -> Unit,
    private val clock: TimeSource = MemorySnapshotClock,
    private val refreshCovered: () -> Boolean = { false },
    private val reportSaveFailure: () -> Unit,
) {
    private enum class WriteOutcome {
        Observed,
        NotApplied,
        Unresolved,
    }

    private val mutable = MutableStateFlow(ProactiveSettingState())
    val state = mutable.asStateFlow()
    private var visit = 0L
    private var visible = false
    private var restored = false
    private var refreshAfterWrite = false
    private var writing: Job? = null
    private val reader =
        CoalescedRead(
            scope = scope,
            canRead = { visible && authorized() && writing == null },
            read = {
                restore()
                val current = mutable.value
                if (current.confirmed == null && current.initialReadStartedAt == null) {
                    mutable.value =
                        current.copy(
                            readFailed = false,
                            initialReadStartedAt = markContentReadStart(clock),
                        )
                }
                requireCurrent()
                readPreference()
            },
            onSuccess = ::publish,
            isAccessDenied = Throwable::isAuthorizationLostOrNotFound,
            onFailure = { error, denied ->
                if (denied) discardConfirmation()
                else
                    mutable.value =
                        mutable.value.copy(readFailed = true, initialReadStartedAt = null)
                if (error.isWorkspaceSessionFailure()) onSessionFailure(error)
            },
            onFinish = {
                val current = mutable.value
                if (current.initialReadStartedAt != null)
                    mutable.value = current.copy(initialReadStartedAt = null)
            },
        )

    fun show() {
        if (visible) return
        visible = true
        refresh()
    }

    fun hidePage() {
        if (!visible) return
        visible = false
        refreshAfterWrite = false
        reader.cancel()
    }

    fun leaveSettings() {
        hidePage()
        visit++
    }

    fun refresh() {
        if (!authorized() || !visible) return
        if (writing != null) refreshAfterWrite = true else reader.refresh()
    }

    fun choose(enabled: Boolean) {
        val state = mutable.value
        if (!authorized() || !visible || !state.canChoose || state.hidden) return
        if (setting == ProactiveSetting.MorningBrief && state.confirmed?.needsTimezone == true)
            return
        if (
            state.pending == enabled ||
                state.choice == null && state.confirmed?.matches(enabled) == true
        )
            return
        // A shared feed retry can already have consumed the row's queued refresh.
        if (reader.pending && !refreshCovered()) refreshAfterWrite = true
        reader.cancel()
        mutable.value = state.copy(choice = ProactiveChoice(enabled, visit))
        submitChanges()
    }

    private suspend fun restore() {
        if (restored) return
        val saved = cache?.load(identity, setting.cacheKey, ProactivePreference.serializer())
        requireCurrent()
        restored = true
        mutable.value = mutable.value.copy(confirmed = saved?.value)
    }

    private fun submitChanges() {
        if (writing?.isActive == true) return
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    var hasUnresolvedWrite = false
                    while (true) {
                        val current = mutable.value
                        val sent = current.writableChoice ?: break
                        requireCurrent()
                        if (
                            !hasUnresolvedWrite && current.confirmed?.matches(sent.enabled) == true
                        ) {
                            resolve(sent, current.confirmed)
                            continue
                        }
                        hasUnresolvedWrite =
                            when (write(sent)) {
                                WriteOutcome.Observed -> false
                                WriteOutcome.NotApplied -> hasUnresolvedWrite
                                WriteOutcome.Unresolved -> true
                            }
                    }
                } finally {
                    if (writing === currentCoroutineContext()[Job]) {
                        writing = null
                        clearPendingChoice()
                        if (refreshAfterWrite) {
                            refreshAfterWrite = false
                            refresh()
                        }
                    }
                }
            }
        writing = job
        job.start()
    }

    private suspend fun write(sent: ProactiveChoice): WriteOutcome {
        val attempt =
            attemptCoalescedWrite(
                canWrite = authorized,
                isSuperseded = { mutable.value.writableChoice != sent },
                awaitSuperseded = { state.first { it.writableChoice != sent } },
                onError = onSessionFailure,
                isDefinitivelyRejected = {
                    it.definitivelyRejectedWrite() || isMorningConflict(it)
                },
            ) {
                writePreference(sent.enabled)
            }
        if (attempt == null || !authorized())
            throw CancellationException("Proactive preferences owner retired")
        return when (attempt) {
            is CoalescedWriteAttempt.Confirmed -> {
                publish(attempt.value)
                resolve(sent, attempt.value)
                if (setting.usesFeedSources) onConfirmedWrite()
                WriteOutcome.Observed
            }
            CoalescedWriteAttempt.Superseded -> WriteOutcome.NotApplied
            is CoalescedWriteAttempt.Rejected -> {
                val http = attempt.error as? ApiFailure.Http
                if (attempt.error.isAuthorizationLostOrNotFound()) {
                    refreshAfterWrite = false
                    discardConfirmation()
                } else if (http?.code == "MORNING_BRIEF_MISSING_TIMEZONE") {
                    refreshAfterWrite = true
                }
                resolve(sent, mutable.value.confirmed, rejected = true)
                WriteOutcome.NotApplied
            }
            is CoalescedWriteAttempt.Unresolved -> {
                resolve(sent, mutable.value.confirmed, rejected = true)
                WriteOutcome.Unresolved
            }
        }
    }

    // This conflict is emitted when the server's timezone guard skips the upsert.
    private fun isMorningConflict(error: Exception): Boolean =
        setting == ProactiveSetting.MorningBrief &&
            error is ApiFailure.Http &&
            error.status == 409 &&
            error.code == "MORNING_BRIEF_STATE_CONFLICT"

    private fun publish(value: ProactivePreference) {
        mutable.value =
            mutable.value.copy(
                confirmed = value,
                readFailed = false,
                hidden = false,
                initialReadStartedAt = null,
            )
        cache?.save(
            identity,
            setting.cacheKey,
            ProactivePreference.serializer(),
            ConfirmedSetting(value, nowMillis()),
        )
    }

    private fun discardConfirmation(choice: ProactiveChoice? = null) {
        val hide = setting == ProactiveSetting.Suggestions
        mutable.value =
            mutable.value.copy(
                confirmed = null,
                choice = choice,
                readFailed = !hide,
                hidden = hide,
                initialReadStartedAt = null,
            )
        cache?.save(identity, setting.cacheKey, ProactivePreference.serializer(), null)
    }

    internal fun revokeFeedAccess(keepConfirmation: Boolean) {
        refreshAfterWrite = false
        reader.cancel()
        // Let an in-flight save settle without restoring revoked data if it fails.
        if (!keepConfirmation) discardConfirmation(mutable.value.choice)
    }

    private fun resolve(
        sent: ProactiveChoice,
        value: ProactivePreference?,
        rejected: Boolean = false,
    ) {
        val current = mutable.value.choice == sent
        val remaining = mutable.value.choice.takeUnless { current }
        mutable.value = mutable.value.copy(choice = remaining)
        if (
            remaining == null &&
                (rejected || current && value?.matches(sent.enabled) != true) &&
                sent.visit == visit
        ) {
            reportSaveFailure()
        }
    }

    fun synchronizeAfterSessionFailure() {
        if (authorized()) return
        refreshAfterWrite = false
        reader.cancel()
        val retiringWrite = writing
        writing = null
        clearPendingChoice()
        retiringWrite?.cancel()
    }

    private fun clearPendingChoice() {
        val current = mutable.value
        if (current.choice != null) mutable.value = current.copy(choice = null)
    }

    private suspend fun requireCurrent() {
        currentCoroutineContext().ensureActive()
        if (!authorized()) throw CancellationException("Proactive preferences owner retired")
    }
}
