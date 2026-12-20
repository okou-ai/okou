package ai.okou.android.settings

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedWriteAttempt
import ai.okou.android.api.attemptCoalescedWrite
import ai.okou.android.api.definitivelyRejectedWrite
import ai.okou.android.api.generated.settings.ForYouSources
import ai.okou.android.api.isAccessDeniedFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.markContentReadStart
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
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
    authorized: () -> Boolean,
    onSessionFailure: (Exception) -> Unit,
    notice: (SettingsNotice) -> Unit,
    nowMillis: () -> Long = System::currentTimeMillis,
    onFeedSourcesChanged: () -> Unit = {},
    clock: TimeSource = MemorySnapshotClock,
) {
    private val feedSources =
        ProactiveFeedSourcesRead(scope) {
            readWithBoundedRetry(authorized, service::readFeedSources)
        }
    private val settings =
        ProactiveSetting.entries.associateWith { setting ->
            ProactiveSettingOwner(
                setting,
                scope,
                readPreference = { service.read(setting, authorized, feedSources::read) },
                writePreference = { enabled ->
                    try {
                        service.update(setting, enabled)
                    } finally {
                        if (setting.writesFeedSources) feedSources.invalidate()
                    }
                },
                identity,
                cache,
                authorized,
                onSessionFailure,
                nowMillis,
                onConfirmedWrite = onFeedSourcesChanged,
                clock = clock,
            ) {
                notice(setting.failureNotice)
            }
        }
    val morningBrief = settings.getValue(ProactiveSetting.MorningBrief)
    val suggestions = settings.getValue(ProactiveSetting.Suggestions)

    operator fun get(setting: ProactiveSetting) = settings.getValue(setting)

    fun show() {
        settings.values.forEach { it.show() }
    }

    fun hidePage() {
        settings.values.forEach { it.hidePage() }
        feedSources.invalidate()
    }

    fun leaveSettings() {
        settings.values.forEach { it.leaveSettings() }
        feedSources.invalidate()
    }

    fun refresh() {
        feedSources.invalidate()
        settings.values.forEach { it.refresh() }
    }

    fun synchronizeAfterSessionFailure() {
        settings.values.forEach { it.synchronizeAfterSessionFailure() }
    }
}

/** Shares one bounded snapshot across readers in the same settings refresh. */
private class ProactiveFeedSourcesRead(
    private val scope: CoroutineScope,
    private val load: suspend () -> ForYouSources,
) {
    private class Read(val result: Deferred<Result<ForYouSources>>, var readers: Int = 0)

    private var current: Read? = null

    suspend fun read(): ForYouSources {
        val read =
            current
                ?: Read(
                        scope.async(start = CoroutineStart.LAZY) {
                            try {
                                Result.success(load())
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                Result.failure(error)
                            }
                        },
                    )
                    .also { current = it }
        read.readers++
        try {
            return read.result.await().getOrThrow()
        } finally {
            read.readers--
            if (read.readers == 0 && !read.result.isCompleted) {
                if (current === read) invalidate()
                read.result.cancel()
            }
        }
    }

    // A later refresh must start after the write settles. Existing waiters still own their read.
    fun invalidate() {
        current = null
    }
}

/** Serializes one preference while siblings continue to read and write. */
class ProactiveSettingOwner(
    private val setting: ProactiveSetting,
    private val scope: CoroutineScope,
    private val readPreference: suspend () -> ProactivePreference?,
    private val writePreference: suspend (Boolean) -> ProactivePreference,
    private val identity: WorkspaceIdentity,
    private val cache: WorkspaceSettingsCache?,
    private val authorized: () -> Boolean,
    private val onSessionFailure: (Exception) -> Unit,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val onConfirmedWrite: () -> Unit,
    private val clock: TimeSource = MemorySnapshotClock,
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
    private var readRequested = false
    private var reading: Job? = null
    private var writing: Job? = null

    fun show() {
        if (visible) return
        visible = true
        refresh()
    }

    fun hidePage() {
        if (!visible) return
        visible = false
        readRequested = false
        cancelRead()
    }

    fun leaveSettings() {
        hidePage()
        visit++
    }

    fun refresh() {
        if (!authorized() || !visible) return
        if (writing?.isActive == true || reading?.isActive == true) {
            readRequested = true
            return
        }
        readRequested = false
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                var startedAt: TimeMark? = null
                try {
                    restore()
                    if (mutable.value.confirmed == null) {
                        startedAt = markContentReadStart(clock)
                        mutable.value =
                            mutable.value.copy(
                                readFailed = false,
                                initialReadStartedAt = startedAt,
                            )
                    }
                    requireCurrent()
                    val value = readPreference()
                    requireCurrent()
                    publish(value)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    failedRead(error)
                } finally {
                    val latest = mutable.value
                    if (startedAt != null && latest.initialReadStartedAt === startedAt)
                        mutable.value = latest.copy(initialReadStartedAt = null)
                    if (reading === currentCoroutineContext()[Job]) {
                        reading = null
                        refreshIfRequested()
                    }
                }
            }
        reading = job
        job.start()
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
        cancelRead()
        mutable.value = state.copy(choice = ProactiveChoice(enabled, visit))
        submitChanges()
    }

    private fun cancelRead() {
        val retiring = reading
        // A cancellation can run the reader's cleanup on this dispatcher immediately.
        reading = null
        val current = mutable.value
        if (current.initialReadStartedAt != null)
            mutable.value = current.copy(initialReadStartedAt = null)
        retiring?.cancel()
    }

    private fun refreshIfRequested() {
        if (!readRequested) return
        readRequested = false
        refresh()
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
                        val sent = current.choice ?: break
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
                        refreshIfRequested()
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
                isSuperseded = { mutable.value.choice != sent },
                awaitSuperseded = { state.first { it.choice != sent } },
                onError = onSessionFailure,
                isDefinitivelyRejected = {
                    it.definitivelyRejectedWrite() || isMorningConflict(it)
                },
            ) {
                writePreference(sent.enabled)
            }
        if (attempt == null || !authorized()) {
            clearPendingChoice()
            throw CancellationException("Proactive preferences owner retired")
        }
        return when (attempt) {
            is CoalescedWriteAttempt.Confirmed -> {
                publish(attempt.value)
                resolve(sent, attempt.value)
                if (setting.writesFeedSources) onConfirmedWrite()
                WriteOutcome.Observed
            }
            CoalescedWriteAttempt.Superseded -> WriteOutcome.NotApplied
            is CoalescedWriteAttempt.Rejected -> {
                val http = attempt.error as? ApiFailure.Http
                if (attempt.error.isAccessDeniedFailure()) {
                    discardConfirmation()
                }
                resolve(sent, mutable.value.confirmed, rejected = true)
                if (http?.code == "MORNING_BRIEF_MISSING_TIMEZONE") {
                    readRequested = true
                }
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

    private fun publish(value: ProactivePreference?) {
        if (value == null) {
            discardConfirmation()
        } else {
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
    }

    private fun discardConfirmation() {
        val hide = setting == ProactiveSetting.Suggestions
        mutable.value =
            mutable.value.copy(
                confirmed = null,
                choice = null,
                readFailed = !hide,
                hidden = hide,
                initialReadStartedAt = null,
            )
        cache?.save(identity, setting.cacheKey, ProactivePreference.serializer(), null)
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

    private suspend fun failedRead(error: Exception) {
        requireCurrent()
        onSessionFailure(error)
        requireCurrent()
        if (error.isAccessDeniedFailure()) discardConfirmation()
        else mutable.value = mutable.value.copy(readFailed = true, initialReadStartedAt = null)
    }

    fun synchronizeAfterSessionFailure() {
        if (authorized()) return
        readRequested = false
        cancelRead()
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
