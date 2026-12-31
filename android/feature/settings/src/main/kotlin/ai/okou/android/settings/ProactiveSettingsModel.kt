package ai.okou.android.settings

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.CoalescedWriteAttempt
import ai.okou.android.api.attemptCoalescedWrite
import ai.okou.android.api.definitivelyRejectedWrite
import ai.okou.android.api.generated.settings.ForYouSources
import ai.okou.android.api.generated.settings.ProactiveSuggestionsPreference
import ai.okou.android.api.isAuthorizationLostOrNotFound
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.rerunWhileRetriesRemain
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.markContentReadStart
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.TimeMark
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
import kotlinx.coroutines.job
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
    private val scope: CoroutineScope,
    service: ProactivePreferencesService,
    private val identity: WorkspaceIdentity,
    private val cache: WorkspaceSettingsCache?,
    private val authorized: () -> Boolean,
    private val onSessionFailure: (Exception) -> Unit,
    notice: (SettingsNotice) -> Unit,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    onFeedSourcesChanged: () -> Unit = {},
    clock: TimeSource = MemorySnapshotClock,
) {
    private val settings =
        ProactiveSetting.entries.associateWith { setting ->
            ProactiveSettingOwner(
                setting,
                scope,
                startRead = { read(setting) },
                cancelRead = { cancelRead(setting) },
                writePreference = { enabled, onDispatch ->
                    try {
                        service.update(setting, enabled, onDispatch).also {
                            invalidateFeed(setting)
                        }
                    } catch (error: ApiFailure) {
                        invalidateFeed(setting, error)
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
            ) {
                notice(setting.failureNotice)
            }
        }
    val morningBrief = settings.getValue(ProactiveSetting.MorningBrief)
    val suggestions = settings.getValue(ProactiveSetting.Suggestions)

    operator fun get(setting: ProactiveSetting): ProactiveSettingOwner = settings.getValue(setting)

    // One retry budget per endpoint. All three retire session failures after clearing the row
    // state.
    private fun <T : Any> reader(
        read: suspend () -> T,
        onSuccess: (T) -> Unit,
        rerunPendingOnFailure: (Int) -> Boolean = ::rerunWhileRetriesRemain,
        onFailure: (Exception, Boolean) -> Unit,
    ) =
        CoalescedRead(
            scope = scope,
            canRead = authorized,
            read = read,
            onSuccess = onSuccess,
            rerunPendingOnFailure = rerunPendingOnFailure,
            isAccessDenied = Throwable::isAuthorizationLostOrNotFound,
            onFailure = { error, denied ->
                onFailure(error, denied)
                if (error.isWorkspaceSessionFailure()) onSessionFailure(error)
            },
        )

    private val morningRead =
        reader(service::readMorningBrief, morningBrief::publishAndSave) { _, denied ->
            morningBrief.failRead(denied)
        }

    private var schedule: ProactiveSuggestionsPreference? = null
    private var cardsEnabled: Boolean? = null
    private val scheduleRead =
        reader(service::readSuggestionsSchedule, ::receiveSchedule) { _, denied ->
            waitingForFeed.remove(ProactiveSetting.Suggestions)
            cardsEnabled = null
            suggestions.failRead(denied)
        }

    // A late cache restore joins the same request or consumes its settled result.
    private val waitingForFeed = mutableSetOf<ProactiveSetting>()
    private var savedSinceDispatch = mutableSetOf<ProactiveSetting>()
    private var feedResult: Result<ForYouSources>? = null
    private var feedInvalidated = false
    private val feed =
        reader(
            read = {
                feedInvalidated = false
                // Dispatch runs on the transport dispatcher. A retired read can only clear its
                // own set, even if a new read has already started.
                val saves = Collections.synchronizedSet(mutableSetOf<ProactiveSetting>())
                savedSinceDispatch = saves
                service.readFeedSources(saves::clear)
            },
            onSuccess = ::receiveFeed,
            // A queued read after a write needs a newer snapshot than the in-flight feed.
            rerunPendingOnFailure = { remaining ->
                feedInvalidated || rerunWhileRetriesRemain(remaining)
            },
            onFailure = { error, denied ->
                if (denied) revokeFeed(error) else finishFeed(Result.failure(error))
            },
        )

    fun show() {
        settings.values.forEach { it.show() }
    }

    fun hidePage() {
        settings.values.forEach { it.hidePage() }
        clearFeed()
    }

    fun leaveSettings() {
        settings.values.forEach { it.leaveSettings() }
        clearFeed()
    }

    fun refresh() {
        feedResult = null
        if (feed.running) feed.refresh()
        settings.values.forEach { it.refresh() }
    }

    fun synchronizeAfterSessionFailure() {
        settings.values.forEach { it.synchronizeAfterSessionFailure() }
        if (!authorized()) clearFeed()
    }

    private fun read(setting: ProactiveSetting) {
        if (setting == ProactiveSetting.MorningBrief) {
            morningRead.refresh()
            return
        }
        val result = feedResult
        result?.exceptionOrNull()?.let { error ->
            this[setting].failRead(error.isAuthorizationLostOrNotFound())
            return
        }

        // A post-write join can move existing readers onto a later feed dispatch.
        // Start both halves of Suggestions together whenever its target feed changes.
        val needsRefresh = feedInvalidated && !feed.pending
        val moveSuggestions = needsRefresh && ProactiveSetting.Suggestions in waitingForFeed
        if (result == null) waitingForFeed.add(setting)
        if (setting == ProactiveSetting.Suggestions || moveSuggestions) {
            schedule = null
            cardsEnabled = null
            scheduleRead.refresh()
        }
        when {
            result != null -> deliver(listOf(setting), result)
            needsRefresh -> feed.refresh()
            else -> feed.join()
        }
    }

    private fun receiveSchedule(value: ProactiveSuggestionsPreference) {
        if (scheduleRead.pending) return
        schedule = value
        takeSuggestions()?.let(suggestions::publishAndSave)
    }

    private fun takeSuggestions(): ProactivePreference? {
        val current = schedule ?: return null
        val cards = cardsEnabled ?: return null
        schedule = null
        cardsEnabled = null
        return current.toPreference(cards)
    }

    private fun receiveFeed(sources: ForYouSources) {
        if (!feed.pending) finishFeed(Result.success(sources))
    }

    private fun finishFeed(result: Result<ForYouSources>) {
        if (!feedInvalidated) feedResult = result
        deliver(waitingForFeed, result)
        waitingForFeed.clear()
    }

    private fun deliver(recipients: Collection<ProactiveSetting>, result: Result<ForYouSources>) {
        val sources = result.getOrNull()
        if (sources == null) {
            // The schedule may still report that this account is no longer eligible.
            for (setting in recipients) this[setting].failRead(denied = false)
            return
        }
        val confirmed = buildMap {
            for (setting in recipients) {
                val preference = feedPreference(setting, sources) ?: continue
                put(setting, preference)
            }
        }
        if (confirmed.isEmpty()) return
        cache?.saveProactive(identity, confirmed, nowMillis())
        for ((setting, value) in confirmed) this[setting].publish(value)
    }

    private fun feedPreference(
        setting: ProactiveSetting,
        sources: ForYouSources,
    ): ProactivePreference? =
        when (setting) {
            ProactiveSetting.Suggestions -> {
                cardsEnabled = sources.suggestions
                takeSuggestions()
            }
            ProactiveSetting.WhatsNew -> sources.whatsNew.toSourcePreference()
            ProactiveSetting.Offers -> sources.offers.toSourcePreference()
            ProactiveSetting.SystemUpdates -> sources.systemUpdates.toSourcePreference()
            ProactiveSetting.MorningBrief -> error("Morning Brief does not use the feed")
        }

    private fun revokeFeed(error: Exception) {
        feedResult = Result.failure(error)
        val sessionLost = error.isWorkspaceSessionFailure()
        // This also reaches rows waiting for their schedule or save. Only a newer
        // independent confirmation can supersede access loss on an older request.
        for (setting in ProactiveSetting.entries) {
            if (setting.usesFeedSources)
                this[setting].revokeFeedAccess(!sessionLost && setting in savedSinceDispatch)
        }
    }

    private fun cancelRead(setting: ProactiveSetting): Boolean {
        if (setting == ProactiveSetting.MorningBrief) {
            val pending = morningRead.pending
            morningRead.cancel()
            return pending
        }
        val pending = waitingForFeed.remove(setting) && feed.pending
        if (setting != ProactiveSetting.Suggestions) return pending
        val schedulePending = scheduleRead.pending
        scheduleRead.cancel()
        schedule = null
        cardsEnabled = null
        return pending || schedulePending
    }

    private fun invalidateFeed(setting: ProactiveSetting, error: ApiFailure? = null) {
        if (!setting.usesFeedSources) return
        feedResult = null
        if (!feed.running) return
        feedInvalidated = true
        if (error == null) savedSinceDispatch.add(setting)
        else if (error.isAuthorizationLostOrNotFound() && waitingForFeed.isEmpty()) clearFeed()
    }

    private fun clearFeed() {
        feed.cancel()
        feedResult = null
        waitingForFeed.clear()
        savedSinceDispatch.clear()
        feedInvalidated = false
    }
}

/** Serializes one preference while siblings continue to read and write. */
class ProactiveSettingOwner
internal constructor(
    private val setting: ProactiveSetting,
    private val scope: CoroutineScope,
    private val startRead: () -> Unit,
    private val cancelRead: () -> Boolean,
    private val writePreference: suspend (Boolean, () -> Unit) -> ProactivePreference,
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
    private var refreshAfterWrite = false
    private var writing: Job? = null
    private val awaitingDispatch = AtomicReference<Job?>()
    private var restoring: Job? = null

    fun show() {
        if (visible) return
        visible = true
        refresh()
    }

    fun hidePage() {
        if (!visible) return
        visible = false
        refreshAfterWrite = false
        stopRead()
    }

    fun leaveSettings() {
        hidePage()
        visit++
    }

    fun refresh() {
        if (!authorized() || !visible) return
        if (writing != null) {
            refreshAfterWrite = true
            return
        }
        if (!restored && cache != null) {
            if (restoring?.isActive == true) return
            restoring = scope.launch {
                val saved = cache.load(identity, setting.cacheKey, ProactivePreference.serializer())
                requireCurrent()
                restored = true
                mutable.value = mutable.value.copy(confirmed = saved?.value)
                refresh()
            }
            return
        }
        val current = mutable.value
        if (current.confirmed == null && current.initialReadStartedAt == null) {
            mutable.value =
                current.copy(
                    readFailed = false,
                    initialReadStartedAt = markContentReadStart(clock),
                )
        }
        startRead()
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
        if (stopRead()) refreshAfterWrite = true
        mutable.value = state.copy(choice = ProactiveChoice(enabled, visit))
        submitChanges()
    }

    private fun stopRead(): Boolean {
        restoring?.cancel()
        restoring = null
        val current = mutable.value
        if (current.initialReadStartedAt != null)
            mutable.value = current.copy(initialReadStartedAt = null)
        return cancelRead()
    }

    internal fun failRead(denied: Boolean) {
        if (denied) discardConfirmation()
        else mutable.value = mutable.value.copy(readFailed = true, initialReadStartedAt = null)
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

    private suspend fun send(enabled: Boolean): ProactivePreference {
        // Revocation on the owner and dispatch on the transport race for this attempt.
        val owner = currentCoroutineContext().job
        awaitingDispatch.set(owner)
        try {
            return writePreference(enabled) {
                if (!awaitingDispatch.compareAndSet(owner, null))
                    throw CancellationException("Feed access revoked before dispatch")
            }
        } finally {
            // Token lookup can fail before dispatch.
            awaitingDispatch.compareAndSet(owner, null)
        }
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
                send(sent.enabled)
            }
        if (attempt == null || !authorized()) {
            clearPendingChoice()
            throw CancellationException("Proactive preferences owner retired")
        }
        return when (attempt) {
            is CoalescedWriteAttempt.Confirmed -> {
                publishAndSave(attempt.value)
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

    internal fun publishAndSave(value: ProactivePreference) {
        cache?.saveProactive(identity, mapOf(setting to value), nowMillis())
        publish(value)
    }

    internal fun publish(value: ProactivePreference) {
        mutable.value =
            mutable.value.copy(
                confirmed = value,
                readFailed = false,
                hidden = false,
                initialReadStartedAt = null,
            )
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

    internal fun revokeFeedAccess(keepConfirmation: Boolean) {
        refreshAfterWrite = false
        stopRead()
        // Discard queued choices and retries. A dispatched save can still confirm its own value.
        awaitingDispatch.getAndSet(null)?.cancel()
        if (keepConfirmation) clearPendingChoice() else discardConfirmation()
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
        stopRead()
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
