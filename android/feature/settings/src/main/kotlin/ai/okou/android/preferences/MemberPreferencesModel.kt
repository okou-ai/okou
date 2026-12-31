package ai.okou.android.preferences

import ai.okou.android.ContentReadFreshnessMillis
import ai.okou.android.MemorySnapshotClock
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.boundedApiRetryDelayMillis
import ai.okou.android.api.boundedRetryDelayMillis
import ai.okou.android.api.canRetryUnexecutedWrite
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.nextPaneFeedbackOrder
import ai.okou.android.settings.SettingsRefreshFailure
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class PreferenceStatus {
    Ready,
    Saving,
    Refreshing,
    SaveFailed,
    RefreshFailed,
}

internal enum class PreferenceField(val retainsLocalValue: Boolean = false) {
    Theme(retainsLocalValue = true),
    ColorTheme(retainsLocalValue = true),
    Locale,
    Timezone,
    DebugRun,
}

internal class PreferenceSaveNotice(
    private val fields: Set<PreferenceField>,
    val order: Long = nextPaneFeedbackOrder(),
) {
    val timezoneOnly =
        PreferenceField.Timezone in fields && fields.count { !it.retainsLocalValue } == 1
    val debugRunUnconfirmed = PreferenceField.DebugRun in fields
    val rolledBack = fields.any { !it.retainsLocalValue && it != PreferenceField.DebugRun }
    val keptAppearance = fields.any { it.retainsLocalValue }

    fun without(field: PreferenceField): PreferenceSaveNotice? {
        if (field !in fields) return this
        val remaining = fields - field
        return if (remaining.isEmpty()) null else PreferenceSaveNotice(remaining, order)
    }
}

data class PreferenceChange(
    val colorTheme: MemberColorTheme? = null,
    val locale: MemberLocale? = null,
    val theme: MemberTheme? = null,
    val timezone: String? = null,
    val timezoneToReconcile: String? = null,
) {
    val timezoneToWrite: String?
        get() = timezone ?: timezoneToReconcile

    fun request() =
        MemberPreferencesUpdate(
            timezone = timezoneToWrite,
            colorTheme = colorTheme,
            locale = locale,
            theme = theme,
        )

    fun after(sent: PreferenceChange): PreferenceChange? {
        val writtenTimezone = sent.timezoneToWrite
        return PreferenceChange(
                colorTheme = colorTheme.takeUnless { it == sent.colorTheme },
                locale = locale.takeUnless { it == sent.locale },
                theme = theme.takeUnless { it == sent.theme },
                timezone = timezone.takeUnless { it == writtenTimezone },
                timezoneToReconcile = timezoneToReconcile.takeIf { writtenTimezone == null },
            )
            .takeUnless { it == PreferenceChange() }
    }

    internal fun withCurrentScheduleRepair(confirmedTimezone: String?): PreferenceChange? {
        // A repair refers to an acknowledged save of this timezone.
        val repair = timezoneToReconcile?.takeIf { it == confirmedTimezone }
        return copy(timezoneToReconcile = repair).takeUnless { it == PreferenceChange() }
    }

    internal fun includesAnyOf(sent: PreferenceChange): Boolean =
        (sent.theme != null && sent.theme == theme) ||
            (sent.colorTheme != null && sent.colorTheme == colorTheme) ||
            (sent.locale != null && sent.locale == locale) ||
            (sent.timezoneToWrite != null && sent.timezoneToWrite == timezoneToWrite)
}

private fun MemberPreferences.asChoice() =
    PreferenceChange(
        colorTheme = colorTheme,
        locale = locale,
        theme = theme,
        timezone = timezone,
    )

private fun MemberPreferences.withSavedFields(
    sent: PreferenceChange,
    response: MemberPreferences,
) =
    copy(
        colorTheme = if (sent.colorTheme != null) response.colorTheme else colorTheme,
        locale = if (sent.locale != null) response.locale else locale,
        theme = if (sent.theme != null) response.theme else theme,
        timezone = if (sent.timezoneToWrite != null) response.timezone else timezone,
    )

private val PreferenceChange.isScheduleRepairOnly: Boolean
    get() =
        timezoneToReconcile != null &&
            this == PreferenceChange(timezoneToReconcile = timezoneToReconcile)

private fun PreferenceChange?.withKnownRepair(timezone: String?): PreferenceChange? =
    if (timezone == null) this
    else (this ?: PreferenceChange()).copy(timezoneToReconcile = timezone)

sealed interface DebugRunRequest {
    data object Refresh : DebugRunRequest

    data class Enable(val duration: DebugRunDuration) : DebugRunRequest
}

data class MemberPreferencesState(
    val confirmed: MemberPreferences,
    val pending: PreferenceChange? = null,
    val status: PreferenceStatus = PreferenceStatus.Ready,
    val recovering: Boolean = false,
    val timezoneConfirmation: Long = 0,
    val localTheme: MemberTheme? = null,
    val localColorTheme: MemberColorTheme? = null,
    val debugRunRequest: DebugRunRequest? = null,
    val debugRunRefreshFailure: SettingsRefreshFailure? = null,
) {
    val savingDebugRun: DebugRunDuration?
        get() = (debugRunRequest as? DebugRunRequest.Enable)?.duration

    val busy: Boolean
        get() =
            debugRunRequest != null ||
                status == PreferenceStatus.Saving ||
                status == PreferenceStatus.Refreshing

    val colorTheme: MemberColorTheme
        get() =
            pending?.colorTheme
                ?: localColorTheme
                ?: confirmed.colorTheme
                ?: MemberColorTheme.DEFAULT

    val theme: MemberTheme
        get() = pending?.theme ?: localTheme ?: confirmed.theme ?: MemberTheme.SYSTEM

    val localSnapshot: CachedMemberPreferences
        get() =
            CachedMemberPreferences(
                theme,
                colorTheme,
                locale = confirmed.locale?.let(::supportedLocale),
                timezone = confirmed.timezone,
            )

    val timezone: String
        get() = pending?.timezone ?: checkNotNull(confirmed.timezone)

    val timezoneScheduleUpdatePending: Boolean
        get() =
            pending?.timezone == null &&
                pending?.timezoneToReconcile?.let { it == confirmed.timezone } == true

    val supportedLocales: List<MemberLocale>
        get() = confirmed.supportedLocales

    val locale: MemberLocale
        get() = supportedLocale(pending?.locale ?: checkNotNull(confirmed.locale))

    private fun supportedLocale(locale: MemberLocale): MemberLocale =
        locale.takeIf { it in supportedLocales } ?: MemberLocale.EN_US
}

private fun MemberPreferencesState.afterTimezoneConflict(
    sent: PreferenceChange,
): MemberPreferencesState {
    // The timezone endpoint returns this conflict after saving the fields and before finishing
    // Morning Brief reconciliation. Keep the schedule repair pending and acknowledge the values.
    val timezone = checkNotNull(sent.timezoneToWrite)
    val remaining = pending?.after(sent)
    return copy(
        confirmed =
            confirmed.copy(
                colorTheme = sent.colorTheme ?: confirmed.colorTheme,
                locale = sent.locale ?: confirmed.locale,
                theme = sent.theme ?: confirmed.theme,
                timezone = timezone,
            ),
        pending = (remaining ?: PreferenceChange()).copy(timezoneToReconcile = timezone),
        status = if (remaining == null) PreferenceStatus.SaveFailed else PreferenceStatus.Ready,
        recovering = false,
        timezoneConfirmation = timezoneConfirmation + 1,
        localTheme = localTheme.takeUnless { sent.theme != null },
        localColorTheme = localColorTheme.takeUnless { sent.colorTheme != null },
    )
}

/** Workspace-owned confirmed data and explicit user intent; native locale state is presentation. */
class MemberPreferencesModel(
    initial: MemberPreferences,
    private val service: MemberPreferencesService,
    private val authorized: () -> Boolean,
    private val onFailure: (Exception) -> Unit,
    initialPending: PreferenceChange? = null,
    private val monotonicMillis: () -> Long = MemorySnapshotClock::nowMillis,
) : ViewModel() {
    private class Recovery(val job: Job, val write: PreferenceChange?)

    private val mutable =
        MutableStateFlow(
            MemberPreferencesState(
                initial,
                initialPending
                    ?.copy(timezoneToReconcile = null)
                    ?.after(initial.asChoice())
                    .withKnownRepair(
                        initialPending?.timezoneToReconcile?.takeIf { it == initial.timezone },
                    ),
            ),
        )
    val uiState = mutable.asStateFlow()
    private val saveNotices = MutableStateFlow<List<PreferenceSaveNotice>>(emptyList())
    internal val notices = saveNotices.asStateFlow()
    private var retired = false
    private var request: Job? = null
    private var recovery: Recovery? = null
    private var saveFailures = 0
    private var readFailures = 0
    private var readRequested = false
    private var debugRunReadRequested = false
    private var repairRequested = false
    private var inFlightWrite: PreferenceChange? = null
    private var foreground = false
    private var settingsOpen = false
    private var nextRefreshAt = monotonicMillis() + ContentReadFreshnessMillis
    private var refreshTimer: Job? = null

    init {
        if (mutable.value.pending?.isScheduleRepairOnly == true) {
            mutable.value = mutable.value.copy(status = PreferenceStatus.SaveFailed)
        } else {
            synchronize()
        }
    }

    private fun current() = !retired && authorized()

    private fun MemberPreferencesState.canRefresh() =
        pending == null || pending.isScheduleRepairOnly

    internal fun dismissNotice(order: Long) {
        saveNotices.value = saveNotices.value.filterNot { it.order == order }
    }

    fun selectTheme(value: MemberTheme) {
        val state = mutable.value
        if (state.theme != value)
            select((state.pending ?: PreferenceChange()).copy(theme = value), PreferenceField.Theme)
    }

    fun selectColorTheme(value: MemberColorTheme) {
        val state = mutable.value
        if (state.colorTheme != value)
            select(
                (state.pending ?: PreferenceChange()).copy(colorTheme = value),
                PreferenceField.ColorTheme,
            )
    }

    fun selectLocale(value: MemberLocale) {
        val state = mutable.value
        if (value in state.supportedLocales && state.locale != value)
            select(
                (state.pending ?: PreferenceChange()).copy(locale = value),
                PreferenceField.Locale,
            )
    }

    fun selectTimezone(value: String, missingOnServer: Boolean = false) {
        if (!current()) return
        val state = mutable.value
        if (value == state.timezone && state.timezoneScheduleUpdatePending) {
            reconcileTimezoneSchedule()
        } else if (
            state.pending?.timezoneToWrite != value && (state.timezone != value || missingOnServer)
        ) {
            select(
                (state.pending ?: PreferenceChange()).copy(timezone = value),
                PreferenceField.Timezone,
            )
        }
    }

    internal fun refreshDebugRun() {
        if (!current()) return
        debugRunReadRequested = true
        synchronize()
    }

    internal fun stopDebugRunRefresh() {
        debugRunReadRequested = false
        // Leaving the page cancels only the automatic read, never a tap or its readback.
        if (mutable.value.debugRunRequest == DebugRunRequest.Refresh) request?.cancel()
        mutable.value.debugRunRefreshFailure?.let(::dismissDebugRunRefreshFailure)
    }

    internal fun dismissDebugRunRefreshFailure(failure: SettingsRefreshFailure) {
        val state = mutable.value
        if (state.debugRunRefreshFailure === failure) {
            mutable.value = state.copy(debugRunRefreshFailure = null)
        }
    }

    // Each POST starts a new window. Only reads may wait for the shared request slot.
    fun enableDebugRun(duration: DebugRunDuration) {
        if (!current() || request != null || recovery != null) return
        saveNotices.value = saveNotices.value.filterNot { it.debugRunUnconfirmed }
        requestDebugRun(DebugRunRequest.Enable(duration))
    }

    // Serialize access to preferences without changing the outcome of an unrelated preference edit.
    private fun requestDebugRun(action: DebugRunRequest) {
        mutable.value = mutable.value.copy(debugRunRequest = action, debugRunRefreshFailure = null)
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                if (!current()) return@launch
                when (action) {
                    DebugRunRequest.Refresh -> {
                        if (!syncDebugRun(action) && current()) {
                            mutable.value =
                                mutable.value.copy(
                                    debugRunRefreshFailure = SettingsRefreshFailure(),
                                )
                        }
                    }
                    is DebugRunRequest.Enable -> {
                        if (syncDebugRun(action) || !current()) return@launch
                        saveNotices.value += PreferenceSaveNotice(setOf(PreferenceField.DebugRun))
                        // The single readback is part of this tap and also serves any queued
                        // refresh.
                        debugRunReadRequested = false
                        syncDebugRun(null)
                    }
                }
            }
        request = job
        // A page can leave before a scheduled automatic read starts.
        job.invokeOnCompletion {
            viewModelScope.launch {
                mutable.value = mutable.value.copy(debugRunRequest = null)
                finishRequest(job, continueSync = true)
            }
        }
        job.start()
    }

    private suspend fun syncDebugRun(action: DebugRunRequest?): Boolean {
        try {
            val response =
                when (action) {
                    DebugRunRequest.Refresh ->
                        readWithBoundedRetry(::current) { service.preferences() }
                    is DebugRunRequest.Enable ->
                        service.updatePreferences(
                            MemberPreferencesUpdate(debugRunDuration = action.duration),
                        )
                    null -> service.preferences()
                }
            currentCoroutineContext().ensureActive()
            if (!current()) return false
            val until = response.debugRunUntil
            if (action is DebugRunRequest.Enable && until == null)
                throw ApiFailure.IncompatibleResponse()
            // A full refresh during Settings could discard device-only appearance choices.
            val state = mutable.value
            mutable.value = state.copy(confirmed = state.confirmed.copy(debugRunUntil = until))
            return true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (current() && error.isWorkspaceSessionFailure()) onFailure(error)
            return false
        }
    }

    private fun select(change: PreferenceChange, field: PreferenceField) {
        if (!current()) return
        saveNotices.value = saveNotices.value.mapNotNull { it.without(field) }
        val activeWrite = recovery?.write ?: inFlightWrite
        val continuesSave =
            activeWrite != null &&
                !activeWrite.isScheduleRepairOnly &&
                change.includesAnyOf(activeWrite)
        // Unrelated edits can join a requested schedule repair once the server confirms the zone.
        val checkingTimezone = repairRequested && inFlightWrite == null && recovery == null
        if (
            (continuesSave && recovery != null) ||
                (checkingTimezone && field != PreferenceField.Timezone)
        ) {
            mutable.value = mutable.value.copy(pending = change)
            return
        }
        if (!continuesSave) saveFailures = 0
        repairRequested = false
        mutable.value = mutable.value.copy(pending = change, recovering = false)
        readRequested = false
        clearRecovery()
        synchronize()
    }

    fun refresh() {
        if (!current() || request != null || recovery != null) return
        val state = mutable.value
        if (!state.canRefresh()) return
        readRequested = true
        synchronize()
    }

    fun foreground(active: Boolean) {
        if (foreground == active) return
        foreground = active
        if (active) {
            scheduleRefresh()
        } else {
            pauseRefresh()
        }
    }

    fun showSettings(visible: Boolean) {
        if (settingsOpen == visible) return
        settingsOpen = visible
        saveNotices.value = emptyList()
        if (visible) {
            pauseRefresh()
        } else {
            scheduleRefresh()
        }
    }

    private fun scheduleRefresh() {
        refreshTimer?.cancel()
        refreshTimer = null
        if (
            !current() ||
                !foreground ||
                settingsOpen ||
                request != null ||
                recovery != null ||
                !mutable.value.canRefresh()
        )
            return
        val timer =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                delay((nextRefreshAt - monotonicMillis()).coerceAtLeast(0))
                refreshTimer = null
                refresh()
            }
        refreshTimer = timer
        timer.start()
    }

    private fun pauseRefresh() {
        refreshTimer?.cancel()
        refreshTimer = null
        val state = mutable.value
        if (state.status != PreferenceStatus.Refreshing || repairRequested) return
        readRequested = false
        clearRecovery()
        val status =
            if (state.pending?.isScheduleRepairOnly == true) PreferenceStatus.SaveFailed
            else PreferenceStatus.Ready
        mutable.value = state.copy(status = status, recovering = false)
        request?.let { read ->
            // Release the slot even if cancellation happens before the request starts.
            read.invokeOnCompletion {
                viewModelScope.launch { finishCancelledRead(read) }
            }
            read.cancel()
        }
    }

    private fun finishRequest(job: Job, continueSync: Boolean) {
        if (request !== job) return
        request = null
        if (continueSync || debugRunReadRequested) synchronize()
        scheduleRefresh()
    }

    private fun finishCancelledRead(job: Job) {
        val state = mutable.value
        val waitingForRepair =
            state.status == PreferenceStatus.SaveFailed &&
                state.pending?.isScheduleRepairOnly == true
        finishRequest(job, continueSync = readRequested || !waitingForRepair)
    }

    private fun reconcileTimezoneSchedule() {
        if (mutable.value.status != PreferenceStatus.SaveFailed) return
        clearRecovery()
        readFailures = 0
        repairRequested = true
        readRequested = true
        synchronize()
    }

    fun pendingForWorkspaceRestore(): PreferenceChange? {
        val pending = mutable.value.pending
        val sent = inFlightWrite ?: return pending
        return pending
            ?.after(sent.copy(timezoneToReconcile = null))
            .withKnownRepair(pending?.timezoneToReconcile)
    }

    private fun synchronize() {
        if (!current() || request != null || recovery != null) return
        val initial = mutable.value
        val readingRepairTimezone = readRequested && repairRequested
        val change =
            if (readRequested) null
            else if (repairRequested) initial.pending
            else
                initial.pending?.copy(timezoneToReconcile = null)?.takeUnless {
                    it == PreferenceChange()
                }
        if (change == null && !readRequested) {
            if (debugRunReadRequested) {
                debugRunReadRequested = false
                requestDebugRun(DebugRunRequest.Refresh)
            }
            return
        }
        refreshTimer?.cancel()
        refreshTimer = null
        readRequested = false
        val saving = change != null
        mutable.value =
            initial.copy(
                status = if (saving) PreferenceStatus.Saving else PreferenceStatus.Refreshing,
                recovering = false,
            )
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                var continueSync = false
                try {
                    if (!current()) return@launch
                    val response =
                        if (change == null) service.preferences()
                        else {
                            inFlightWrite = change
                            service.updatePreferences(change.request())
                        }
                    currentCoroutineContext().ensureActive()
                    if (current()) {
                        val state = mutable.value
                        val confirmed =
                            when {
                                change != null -> state.confirmed.withSavedFields(change, response)
                                readingRepairTimezone ->
                                    state.confirmed.copy(timezone = response.timezone)
                                else -> response
                            }
                        val pending =
                            if (change == null)
                                state.pending?.withCurrentScheduleRepair(confirmed.timezone)
                            else state.pending?.after(change)
                        if (change == null) {
                            readFailures = 0
                            if (!readingRepairTimezone)
                                nextRefreshAt = monotonicMillis() + ContentReadFreshnessMillis
                            if (pending?.timezoneToReconcile == null) repairRequested = false
                        } else {
                            saveFailures = 0
                            repairRequested = false
                        }
                        val timezoneSaved =
                            change?.timezoneToWrite?.let { it == confirmed.timezone } == true
                        mutable.value =
                            state.copy(
                                confirmed = confirmed,
                                pending = pending,
                                status =
                                    if (pending?.isScheduleRepairOnly == true && !repairRequested)
                                        PreferenceStatus.SaveFailed
                                    else PreferenceStatus.Ready,
                                timezoneConfirmation =
                                    if (timezoneSaved) state.timezoneConfirmation + 1
                                    else state.timezoneConfirmation,
                                localTheme =
                                    state.localTheme.takeIf {
                                        readingRepairTimezone || saving && change.theme == null
                                    },
                                localColorTheme =
                                    state.localColorTheme.takeIf {
                                        readingRepairTimezone || saving && change.colorTheme == null
                                    },
                            )
                        continueSync = true
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    continueSync = fail(error, change, readingRepairTimezone)
                } finally {
                    inFlightWrite = null
                    val job = checkNotNull(currentCoroutineContext()[Job])
                    if (change == null && job.isCancelled) finishCancelledRead(job)
                    else finishRequest(job, continueSync)
                }
            }
        request = job
        job.start()
    }

    private fun clearRecovery() {
        recovery?.job?.cancel()
        recovery = null
    }

    private fun fail(
        error: Exception,
        sent: PreferenceChange?,
        readingRepairTimezone: Boolean,
    ): Boolean {
        if (!current()) return false
        if (error.isWorkspaceSessionFailure()) onFailure(error)
        if (!current()) return false
        val state = mutable.value
        if (sent == null) return failRead(state, error, readingRepairTimezone)

        // This response acknowledges the preference fields and reports a failed schedule repair.
        if (
            error is ApiFailure.Http &&
                error.status == 409 &&
                error.code == "CONFLICT" &&
                sent.timezoneToWrite != null
        ) {
            saveFailures = 0
            repairRequested = false
            mutable.value = state.afterTimezoneConflict(sent)
            return true
        }

        val wait =
            if (
                (!sent.isScheduleRepairOnly || repairRequested) &&
                    state.pending?.includesAnyOf(sent) == true &&
                    error.canRetryUnexecutedWrite()
            )
                boundedRetryDelayMillis(saveFailures, error)
            else null
        if (wait != null) {
            saveFailures++
            mutable.value = state.copy(status = PreferenceStatus.Saving, recovering = true)
            scheduleRecovery(wait, sent)
            return false
        }

        saveFailures = 0
        repairRequested = false
        mutable.value = finishRejected(state, sent)
        return true
    }

    private fun failRead(
        state: MemberPreferencesState,
        error: Exception,
        readingRepairTimezone: Boolean,
    ): Boolean {
        val waitingForRepair = state.pending?.isScheduleRepairOnly == true
        if (state.pending != null && !waitingForRepair) {
            repairRequested = false
            return true
        }
        val wait = error.boundedApiRetryDelayMillis(readFailures)
        readFailures = if (wait == null) 0 else readFailures + 1
        if (!readingRepairTimezone) {
            val now = monotonicMillis()
            nextRefreshAt =
                now + (wait ?: ContentReadFreshnessMillis).coerceAtMost(Long.MAX_VALUE - now)
        }
        if (wait == null) repairRequested = false
        mutable.value =
            state.copy(
                status =
                    when {
                        wait != null -> PreferenceStatus.Refreshing
                        waitingForRepair -> PreferenceStatus.SaveFailed
                        else -> PreferenceStatus.RefreshFailed
                    },
                recovering = wait != null,
            )
        readRequested = wait != null
        if (wait != null) scheduleRecovery(wait)
        return false
    }

    private fun finishRejected(
        state: MemberPreferencesState,
        sent: PreferenceChange,
    ): MemberPreferencesState {
        val latest = state.pending
        val theme = sent.theme?.takeIf { it == latest?.theme }
        val palette = sent.colorTheme?.takeIf { it == latest?.colorTheme }
        val fields = buildSet {
            if (theme != null) add(PreferenceField.Theme)
            if (palette != null) add(PreferenceField.ColorTheme)
            if (sent.timezone != null && sent.timezone == latest?.timezone)
                add(PreferenceField.Timezone)
            if (sent.locale != null && sent.locale == latest?.locale) add(PreferenceField.Locale)
        }
        if (fields.isNotEmpty()) saveNotices.value += PreferenceSaveNotice(fields)
        val remaining =
            latest?.copy(timezoneToReconcile = null)?.after(sent.copy(timezoneToReconcile = null))
        val repair = latest?.timezoneToReconcile?.takeIf { it == state.confirmed.timezone }
        return state.copy(
            pending =
                if (repair == null) remaining
                else (remaining ?: PreferenceChange()).copy(timezoneToReconcile = repair),
            status =
                if (repair != null && remaining == null) PreferenceStatus.SaveFailed
                else PreferenceStatus.Ready,
            recovering = false,
            localTheme = theme ?: state.localTheme,
            localColorTheme = palette ?: state.localColorTheme,
        )
    }

    private fun scheduleRecovery(wait: Long, write: PreferenceChange? = null) {
        val failedRequest = checkNotNull(request)
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                delay(wait)
                // A zero-second delay can finish before the failed request releases its slot.
                failedRequest.join()
                recovery = null
                synchronize()
            }
        recovery = Recovery(job, write)
        job.start()
    }

    override fun onCleared() {
        retired = true
    }
}
