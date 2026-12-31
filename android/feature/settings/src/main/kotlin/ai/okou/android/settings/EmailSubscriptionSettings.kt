package ai.okou.android.settings

import ai.okou.android.FeedbackReceipt
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.CoalescedWriteAttempt
import ai.okou.android.api.attemptCoalescedWrite
import ai.okou.android.auth.WorkspaceIdentity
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
import kotlinx.coroutines.launch

val EmailSubscription.canReceive: Boolean
    get() = deliveryStatus == EmailDeliveryStatus.AVAILABLE && !email.isNullOrBlank()

data class EmailSubscriptionState(
    val read: SettingsRead<EmailSubscription> = SettingsRead(),
    val desired: Boolean? = null,
    val saveFailure: FeedbackReceipt<SettingsNotice>? = null,
) {
    val checked: Boolean?
        get() = read.value?.let { desired ?: it.subscribed }

    val canChange: Boolean
        get() = read.value?.canReceive == true
}

/** The preference belongs to the account. Requests use the active authorized workspace. */
class EmailSubscriptionSettings(
    private val scope: CoroutineScope,
    private val service: EmailSubscriptionService,
    private val identity: WorkspaceIdentity,
    private val cache: WorkspaceSettingsCache?,
    private val authorized: () -> Boolean,
    private val onSessionFailure: (Exception) -> Unit,
    private val nowMillis: () -> Long,
    private val notice: (SettingsNotice) -> Unit,
) {
    private val mutable = MutableStateFlow(EmailSubscriptionState())
    val state = mutable.asStateFlow()

    private var panelOpen = false
    private var visible = false
    private var restored = false
    private var refreshAfterWrite = false
    private var saving: Job? = null
    private val subscriptionRead: CoalescedRead<EmailSubscription> =
        CoalescedRead(
            scope = scope,
            canRead = { visible && authorized() && saving == null },
            read = ::readVisible,
            onSuccess = { publishRead(it, nowMillis()) },
            onSessionFailure = onSessionFailure,
            onFailure = { error, _ ->
                if (error is ApiFailure.Http && error.status == 403) {
                    clearInaccessible(writeRejected = false)
                } else {
                    val current = mutable.value
                    mutable.value =
                        current.copy(
                            read =
                                current.read.failedRead(denied = false) {
                                    if (panelOpen) SettingsRefreshFailure() else null
                                },
                        )
                }
            },
            onFinish = {
                val current = mutable.value
                mutable.value = current.copy(read = current.read.withoutActiveRead())
            },
        )

    fun setPanelOpen(open: Boolean) {
        panelOpen = open
        if (!open) {
            visible(false)
            val current = mutable.value
            mutable.value =
                current.copy(saveFailure = null, read = current.read.copy(refreshFailure = null))
        }
    }

    fun dismissRefreshFailure(failure: SettingsRefreshFailure) {
        val current = mutable.value
        if (current.read.refreshFailure === failure)
            mutable.value = current.copy(read = current.read.copy(refreshFailure = null))
    }

    fun dismissSaveFailure(receipt: FeedbackReceipt<SettingsNotice>) {
        val current = mutable.value
        if (current.saveFailure === receipt) mutable.value = current.copy(saveFailure = null)
    }

    fun visible(active: Boolean) {
        if (visible && active) return
        visible = active
        if (active) refresh()
        else {
            refreshAfterWrite = false
            if (panelOpen) subscriptionRead.pause() else subscriptionRead.cancel()
        }
    }

    internal fun refresh() {
        if (!visible || !authorized()) return
        if (saving != null) refreshAfterWrite = true else subscriptionRead.refresh()
    }

    fun subscribe(subscribed: Boolean) {
        val current = mutable.value
        if (!authorized() || !current.canChange || current.checked == subscribed) return
        mutable.value = current.copy(desired = subscribed, saveFailure = null)
        if (saving != null) return
        if (subscriptionRead.running) {
            refreshAfterWrite = true
            subscriptionRead.pause()
        }
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    save()
                } finally {
                    if (saving === currentCoroutineContext()[Job]) {
                        saving = null
                        if (refreshAfterWrite) {
                            refreshAfterWrite = false
                            refresh()
                        }
                    }
                }
            }
        saving = job
        job.start()
    }

    private suspend fun readVisible(): EmailSubscription {
        if (!restored) {
            val stored = cache?.loadEmail(identity)
            requireOwner()
            val current = mutable.value
            mutable.value =
                current.copy(
                    read =
                        if (stored == null) SettingsRead()
                        else SettingsRead(stored.value, readAt = stored.readAt),
                )
            restored = true
            subscriptionRead.takePending()
        }
        val current = mutable.value
        mutable.value =
            current.copy(
                read =
                    current.read
                        .startingRead(
                            TimeSource.Monotonic,
                            stale = current.read.isStale(nowMillis()),
                            keepFailure = true,
                        )
                        .copy(refreshFailure = null),
            )
        return service.emailSubscription()
    }

    private suspend fun save() {
        var hasUnresolvedWrite = false
        while (true) {
            requireOwner()
            val current = mutable.value
            val attempted = current.desired ?: return
            val confirmed = current.read.value
            if (confirmed == null || !confirmed.canReceive) {
                mutable.value = current.copy(desired = null)
                return
            }
            if (!hasUnresolvedWrite && attempted == confirmed.subscribed) {
                mutable.value = current.copy(desired = null)
                return
            }
            val attemptOutcome =
                attemptCoalescedWrite(
                    canWrite = authorized,
                    isSuperseded = { mutable.value.desired != attempted },
                    awaitSuperseded = { state.first { it.desired != attempted } },
                    onError = onSessionFailure,
                ) {
                    service.updateEmailSubscription(attempted).subscribed
                }
            if (attemptOutcome == null || !authorized()) {
                clearPendingDesired()
                throw CancellationException("Settings owner retired")
            }
            when (val outcome = attemptOutcome) {
                is CoalescedWriteAttempt.Confirmed -> {
                    hasUnresolvedWrite = false
                    val latest = mutable.value
                    val latestConfirmed = latest.read.value ?: return
                    val updated = latestConfirmed.copy(subscribed = outcome.value)
                    val keepDesired =
                        latest.desired?.takeIf { it != attempted && it != updated.subscribed }
                    val mismatched = latest.desired == attempted && outcome.value != attempted
                    val nextState =
                        latest.copy(
                            read = latest.read.copy(value = updated),
                            desired = keepDesired,
                        )
                    if (mismatched) reportSaveFailure(nextState) else mutable.value = nextState
                    latest.read.readAt?.let {
                        cache?.saveEmail(identity, ConfirmedSetting(updated, it))
                    }
                }
                CoalescedWriteAttempt.Superseded -> Unit
                is CoalescedWriteAttempt.Rejected,
                is CoalescedWriteAttempt.Unresolved -> {
                    val error =
                        when (outcome) {
                            is CoalescedWriteAttempt.Rejected -> outcome.error
                            is CoalescedWriteAttempt.Unresolved -> outcome.error
                        }
                    if (error is ApiFailure.Http && error.status == 403) {
                        clearInaccessible(writeRejected = true)
                        return
                    }
                    if (outcome is CoalescedWriteAttempt.Unresolved) hasUnresolvedWrite = true
                    val latest = mutable.value
                    val latestConfirmed = latest.read.value
                    val followUp =
                        latest.desired?.takeIf {
                            it != attempted &&
                                (hasUnresolvedWrite || it != latestConfirmed?.subscribed)
                        }
                    if (followUp != null) continue
                    val settled = latest.copy(desired = null)
                    if (latest.desired == attempted) reportSaveFailure(settled)
                    else mutable.value = settled
                    return
                }
            }
        }
    }

    private fun publishRead(value: EmailSubscription, readAt: Long) {
        mutable.value = mutable.value.copy(read = SettingsRead(value, readAt = readAt))
        cache?.saveEmail(identity, ConfirmedSetting(value, readAt))
    }

    private fun clearInaccessible(writeRejected: Boolean) {
        refreshAfterWrite = false
        if (writeRejected) subscriptionRead.cancel()
        cache?.saveEmail(identity, null)
        val cleared =
            mutable.value.copy(
                read = SettingsRead(unavailable = true),
                desired = null,
                saveFailure = null,
            )
        if (writeRejected) reportSaveFailure(cleared) else mutable.value = cleared
    }

    private fun reportSaveFailure(state: EmailSubscriptionState) {
        if (panelOpen) {
            mutable.value =
                state.copy(saveFailure = FeedbackReceipt(SettingsNotice.EmailSubscriptionFailed))
        } else {
            mutable.value = state.copy(saveFailure = null)
            notice(SettingsNotice.EmailSubscriptionFailed)
        }
    }

    fun synchronizeAfterSessionFailure() {
        if (authorized()) return
        refreshAfterWrite = false
        subscriptionRead.cancel()
        saving?.cancel()
        saving = null
        clearPendingDesired()
    }

    private fun clearPendingDesired() {
        val current = mutable.value
        if (current.desired != null) mutable.value = current.copy(desired = null)
    }

    private suspend fun requireOwner() {
        currentCoroutineContext().ensureActive()
        if (!authorized()) throw CancellationException("Settings owner retired")
    }
}
