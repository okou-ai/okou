package ai.okou.android.updates.play

import ai.okou.android.UpdateProgress
import android.app.Activity
import android.content.ActivityNotFoundException
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.google.android.gms.tasks.Task
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.InstallException
import com.google.android.play.core.install.InstallState
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallErrorCode
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability
import com.google.android.play.core.install.model.UpdatePrecondition
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.tasks.await

internal enum class PlayRequest {
    Reconcile,
    Check,
    Download,
    Install,
}

// A lookup describes what Play offers. A delivery describes the user's ongoing or failed attempt.
internal sealed interface PlayStep

internal enum class PlayCheck : PlayStep {
    Checking,
    Current,
    Available,
    Failed,
    Store,
    Storage,
}

internal enum class PlayDelivery(val failed: Boolean = false) : PlayStep {
    Confirming,
    Waiting,
    Downloading,
    Downloaded,
    Installing,
    DownloadFailed(failed = true),
    InstallFailed(failed = true),
    StoreRequired(failed = true),
}

internal data class PlayUpdateStatus(
    val check: PlayCheck = PlayCheck.Checking,
    val versionCode: Int? = null,
    val delivery: PlayDelivery? = null,
    val progress: UpdateProgress? = null,
    val request: PlayRequest = PlayRequest.Reconcile,
) {
    val step: PlayStep
        get() = delivery ?: check

    val hasUpdate
        get() = versionCode != null || delivery != null || check == PlayCheck.Available

    val deliveryFailed
        get() =
            delivery?.failed
                ?: ((request == PlayRequest.Download || request == PlayRequest.Install) &&
                    (check == PlayCheck.Failed ||
                        check == PlayCheck.Store ||
                        check == PlayCheck.Storage))

    val checkOnOpen
        get() = delivery == null && check != PlayCheck.Checking && !deliveryFailed

    fun accepts(action: PlayRequest) =
        when (action) {
            PlayRequest.Reconcile -> true
            PlayRequest.Check -> checkOnOpen || deliveryFailed
            PlayRequest.Download ->
                step == PlayCheck.Available || delivery == PlayDelivery.DownloadFailed
            PlayRequest.Install -> delivery == PlayDelivery.Downloaded
        }
}

private fun needsStore(code: Int?) =
    code == InstallErrorCode.ERROR_PLAY_STORE_NOT_FOUND ||
        code == InstallErrorCode.ERROR_API_NOT_AVAILABLE ||
        code == InstallErrorCode.ERROR_APP_NOT_OWNED ||
        code == InstallErrorCode.ERROR_INSTALL_UNAVAILABLE

private fun AppUpdateInfo.offer(options: AppUpdateOptions): PlayCheck {
    if (isUpdateTypeAllowed(options)) return PlayCheck.Available
    val conditions = getFailedUpdatePreconditions(options)
    return when {
        UpdatePrecondition.INSUFFICIENT_STORAGE in conditions -> PlayCheck.Storage
        UpdatePrecondition.NEED_STORE_TO_PROCEED in conditions || conditions.isEmpty() ->
            PlayCheck.Store
        else -> PlayCheck.Failed
    }
}

// InstallState notifications and AppUpdateInfo snapshots describe the same transfer.
private fun transferStep(install: Int) =
    when (install) {
        InstallStatus.PENDING -> PlayDelivery.Waiting
        InstallStatus.DOWNLOADING -> PlayDelivery.Downloading
        InstallStatus.DOWNLOADED -> PlayDelivery.Downloaded
        InstallStatus.INSTALLING -> PlayDelivery.Installing
        else -> null
    }

// A lookup can establish a new offer. A notification can only advance an active attempt.
private fun PlayUpdateStatus.advance(
    step: PlayDelivery,
    progress: UpdateProgress?,
): PlayUpdateStatus {
    val advances =
        when (delivery) {
            PlayDelivery.Confirming,
            PlayDelivery.Waiting -> true
            PlayDelivery.Downloading ->
                step != PlayDelivery.Waiting &&
                    (progress == null || progress.downloaded >= (this.progress?.downloaded ?: 0))
            PlayDelivery.Downloaded -> step == PlayDelivery.Installing
            else -> false
        }
    return if (advances) copy(delivery = step, progress = progress) else this
}

private fun PlayUpdateStatus.advance(update: PlayUpdateStatus) =
    update.delivery?.let { advance(it, update.progress) } ?: this

private fun PlayUpdateStatus.advance(state: InstallState, step: PlayDelivery): PlayUpdateStatus {
    val progress =
        if (step == PlayDelivery.Downloading)
            UpdateProgress(state.bytesDownloaded(), state.totalBytesToDownload())
        else null
    return advance(step, progress)
}

// While a window is discovering a transfer, keep only its furthest progress and outcome.
// Notifications have no version, so apply them only to a transfer confirmed by Play.
private class PlayLookup {
    private var transfer: PlayUpdateStatus? = null
    private var superseded = false
    var outcome: InstallState? = null
        private set

    private var afterOutcome: PlayUpdateStatus? = null
    var result: AppUpdateInfo? = null
    var completed = false
    var stale = false
    var expectedVersion: Int? = null

    val sawTransfer
        get() = transfer != null && outcome == null

    val sawTransferAfterOutcome
        get() = afterOutcome != null

    fun matchesVersion(version: Int): Boolean {
        if (expectedVersion != null && expectedVersion != version) return false
        val confirmed = result?.takeIf { completed }?.offerVersion()
        return confirmed == null || confirmed == version
    }

    fun record(state: InstallState, step: PlayDelivery?) {
        if (state.installStatus() == InstallStatus.UNKNOWN) return
        if (outcome == null) {
            if (step == null) {
                outcome = state
            } else {
                val current = transfer ?: PlayUpdateStatus(delivery = PlayDelivery.Waiting)
                transfer = current.advance(state, step)
            }
            return
        }
        // Events after an outcome could be late progress or another attempt in a different window.
        if (step != null) {
            val current = afterOutcome ?: PlayUpdateStatus(delivery = PlayDelivery.Waiting)
            afterOutcome = current.advance(state, step)
        } else if (afterOutcome != null || state.installStatus() != outcome?.installStatus()) {
            transfer = afterOutcome
            superseded = true
            outcome = state
            afterOutcome = null
        }
    }

    fun advance(snapshot: PlayUpdateStatus): PlayUpdateStatus {
        val buffered = transfer ?: return snapshot
        return if (superseded && snapshot.delivery?.failed == false) {
            snapshot.copy(delivery = buffered.delivery, progress = buffered.progress)
        } else {
            snapshot.advance(buffered)
        }
    }

    fun advanceRetry(snapshot: PlayUpdateStatus): PlayUpdateStatus =
        afterOutcome?.let { snapshot.advance(it) } ?: snapshot
}

private val PlayCheck.blocksDownload
    get() = this == PlayCheck.Store || this == PlayCheck.Storage

private fun AppUpdateInfo.offerVersion(): Int? =
    when (updateAvailability()) {
        UpdateAvailability.UPDATE_AVAILABLE,
        UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS -> availableVersionCode()
        else -> null
    }

// Play only defines installStatus for an update in progress. A withdrawn offer
// can still carry the previous download's status.
private fun AppUpdateInfo.activeInstall(): Int? =
    if (updateAvailability() == UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS)
        installStatus()
    else null

// After recreation a result may arrive before we know which version it belongs to.
private fun PlayUpdateStatus.failureFor(version: Int) = delivery?.takeIf {
    it.failed && (versionCode == null || versionCode == version)
}

private fun PlayUpdateStatus.confirmedTransfer(
    info: AppUpdateInfo,
    preserveBlocker: Boolean = false,
): PlayUpdateStatus? {
    val step = transferStep(info.activeInstall() ?: return null) ?: return null
    val version = info.availableVersionCode()
    val offerCheck =
        if (preserveBlocker && versionCode == version && check.blocksDownload) check
        else PlayCheck.Available
    val delivery =
        if (step == PlayDelivery.Downloaded && failureFor(version) == PlayDelivery.InstallFailed)
            PlayDelivery.InstallFailed
        else step
    val progress =
        if (step == PlayDelivery.Downloading)
            UpdateProgress(info.bytesDownloaded(), info.totalBytesToDownload())
        else null
    return PlayUpdateStatus(offerCheck, version, delivery, progress)
}

private fun PlayUpdateStatus.passiveOffer(
    info: AppUpdateInfo,
    options: AppUpdateOptions,
): PlayUpdateStatus? =
    when (info.updateAvailability()) {
        UpdateAvailability.UPDATE_NOT_AVAILABLE ->
            if (hasUpdate) PlayUpdateStatus(PlayCheck.Current) else null
        UpdateAvailability.UPDATE_AVAILABLE,
        UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS -> {
            val version = info.availableVersionCode()
            if (versionCode != null && versionCode != version)
                PlayUpdateStatus(info.offer(options), version)
            else null
        }
        else -> null
    }

private fun PlayUpdateStatus.canFinish(outcome: InstallState?): Boolean =
    delivery?.failed == false ||
        (delivery != null && outcome?.installStatus() == InstallStatus.INSTALLED)

private fun PlayUpdateStatus.reconcile(
    info: AppUpdateInfo,
    options: AppUpdateOptions,
    request: PlayRequest,
    resume: Boolean,
): PlayUpdateStatus {
    when (info.updateAvailability()) {
        UpdateAvailability.UPDATE_NOT_AVAILABLE -> return PlayUpdateStatus(PlayCheck.Current)
        UpdateAvailability.UPDATE_AVAILABLE,
        UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS -> Unit
        else -> return copy(check = PlayCheck.Failed, request = request)
    }
    val version = info.availableVersionCode()
    if (resume && info.activeInstall() != InstallStatus.DOWNLOADED)
        return PlayUpdateStatus(PlayCheck.Available, version)
    val transfer = confirmedTransfer(info)
    if (transfer != null) return transfer
    val check = info.offer(options)
    val failure = failureFor(version)
    val attempt =
        when {
            failure == PlayDelivery.InstallFailed || failure == PlayDelivery.StoreRequired ->
                failure
            check != PlayCheck.Available || request == PlayRequest.Download -> null
            request == PlayRequest.Install || info.activeInstall() == InstallStatus.FAILED ->
                PlayDelivery.DownloadFailed
            else -> failure
        }
    return PlayUpdateStatus(check, version, attempt, request = request)
}

internal class PlayUpdateFlow(private val manager: AppUpdateManager) {
    var status by mutableStateOf(PlayUpdateStatus())
        private set

    private var required = false
    private var lookup: PlayLookup? = null
    private var recovery: PlayLookup? = null
    private var declined = false
    private var pendingInstall: Task<Void>? = null

    private fun offerOptions(required: Boolean = this.required) =
        AppUpdateOptions.newBuilder(
                if (required) AppUpdateType.IMMEDIATE else AppUpdateType.FLEXIBLE,
            )
            .build()

    private fun delivery(step: PlayDelivery) {
        status = status.copy(delivery = step, progress = null)
    }

    private fun failureDelivery(code: Int?, installing: Boolean) =
        when {
            needsStore(code) -> PlayDelivery.StoreRequired
            code == InstallErrorCode.ERROR_DOWNLOAD_NOT_PRESENT -> PlayDelivery.DownloadFailed
            installing -> PlayDelivery.InstallFailed
            else -> PlayDelivery.DownloadFailed
        }

    private fun failed(code: Int?, installing: Boolean) {
        delivery(failureDelivery(code, installing))
    }

    private val listener = InstallStateUpdatedListener(::onInstallState)

    private fun onInstallState(state: InstallState) {
        val current = status.delivery
        val step = transferStep(state.installStatus())
        if (current == null || current.failed) {
            val activeLookup = lookup?.takeUnless { it.stale }
            if (activeLookup != null || recovery != null) {
                activeLookup?.record(state, step)
                recovery?.record(state, step)
            } else if (step != null) {
                recoverTransfer()
            }
        } else if (step != null) {
            status = status.advance(state, step)
        } else {
            finish(state)
        }
    }

    private fun finish(state: InstallState) {
        val blocker = status.check.takeIf { it.blocksDownload }
        when (state.installStatus()) {
            InstallStatus.INSTALLED -> status = PlayUpdateStatus(PlayCheck.Current)
            InstallStatus.CANCELED ->
                status = PlayUpdateStatus(blocker ?: PlayCheck.Available, status.versionCode)
            InstallStatus.FAILED -> {
                val failure =
                    failureDelivery(
                        state.installErrorCode(),
                        installing = status.delivery == PlayDelivery.Installing,
                    )
                if (blocker != null && failure == PlayDelivery.DownloadFailed) {
                    status = PlayUpdateStatus(blocker, status.versionCode)
                } else {
                    delivery(failure)
                }
            }
            else -> return
        }
        lookup?.stale = true
        pendingInstall = null
    }

    private fun applyLookup(latest: PlayUpdateStatus?, query: PlayLookup) {
        if (latest != null) {
            status = latest
            val outcome = query.outcome
            if (outcome != null && latest.canFinish(outcome)) finish(outcome)
        }
        if (query.sawTransferAfterOutcome) recoverTransfer()
    }

    private fun applyPassive(
        transfer: PlayUpdateStatus?,
        offer: PlayUpdateStatus?,
        query: PlayLookup,
    ) {
        val outcome = query.outcome
        val latest =
            when {
                transfer == null -> offer
                outcome == null ||
                    outcome.installStatus() == InstallStatus.FAILED ||
                    outcome.installStatus() == InstallStatus.INSTALLED ||
                    (outcome.installStatus() == InstallStatus.CANCELED && status.hasUpdate) ->
                    query.advance(transfer)
                else -> null
            }
        applyLookup(latest, query)
    }

    private fun finishRecovery(query: PlayLookup, info: AppUpdateInfo?) {
        val transfer =
            info
                ?.let { status.confirmedTransfer(it, preserveBlocker = true) }
                ?.takeIf {
                    query.expectedVersion == null || query.expectedVersion == it.versionCode
                }
        val offer =
            if (query.expectedVersion == null) {
                info?.let { status.passiveOffer(it, offerOptions()) }
            } else {
                null
            }
        applyPassive(transfer, offer, query)
    }

    private fun settleRecovery() {
        val pending = recovery ?: return
        if (!pending.completed) return
        recovery = null
        finishRecovery(pending, pending.result)
    }

    private fun reconcileRecovery(request: PlayRequest, next: PlayUpdateStatus) {
        val passive = recovery ?: return
        if (
            request == PlayRequest.Reconcile &&
                next.check != PlayCheck.Current &&
                next.delivery?.failed != false
        ) {
            next.versionCode?.let { passive.expectedVersion = it }
            settleRecovery()
        } else {
            recovery = null
        }
    }

    // InstallState has no version. Verify a transfer started in another window before
    // showing it here. A delayed notification alone cannot revive a withdrawn offer.
    private fun recoverTransfer() {
        val query = PlayLookup()
        recovery = query
        manager.appUpdateInfo.addOnCompleteListener { task ->
            if (recovery !== query) return@addOnCompleteListener
            val info = if (task.isSuccessful) task.result else null
            if (lookup != null) {
                query.result = info
                query.completed = true
                return@addOnCompleteListener
            }
            recovery = null
            finishRecovery(query, info)
        }
    }

    fun observe() = manager.registerListener(listener)

    fun stopObserving() {
        lookup = null
        recovery = null
        manager.unregisterListener(listener)
    }

    fun confirmationResult(result: ActivityResult) {
        // A recreated window can receive consent before its first lookup. Later checks
        // and restart requests do not belong to the old consent activity.
        val restoring = status.step == PlayCheck.Checking && status.request == PlayRequest.Reconcile
        if (status.step != PlayDelivery.Confirming && !restoring) return
        declined = result.resultCode != Activity.RESULT_OK
        when {
            result.resultCode == Activity.RESULT_OK -> delivery(PlayDelivery.Waiting)
            // AndroidX also reports RESULT_CANCELED when the intent sender could not start.
            result.data?.hasExtra(StartIntentSenderForResult.EXTRA_SEND_INTENT_EXCEPTION) == true ->
                delivery(PlayDelivery.StoreRequired)
            result.resultCode == Activity.RESULT_CANCELED ->
                status = PlayUpdateStatus(PlayCheck.Available, status.versionCode)
            else -> delivery(PlayDelivery.DownloadFailed)
        }
    }

    // Fetch a new, single-use AppUpdateInfo before every user-initiated attempt.
    suspend fun refresh(
        required: Boolean,
        launcher: ActivityResultLauncher<IntentSenderRequest>,
        request: PlayRequest = PlayRequest.Reconcile,
    ) {
        this.required = required
        if (!status.accepts(request)) return
        // A foreground return can rejoin a submitted restart. After acceptance, read back
        // the latest install state in case Play finished while the app was paused.
        val pending = pendingInstall
        if (pending != null && !awaitInstall(pending)) return
        if (request != PlayRequest.Reconcile) {
            recovery = null
            status = PlayUpdateStatus(versionCode = status.versionCode, request = request)
        }
        val before = status
        var query = PlayLookup()
        var info = readOffer(query, request) ?: return
        // If another window started a transfer after the snapshot, verify it once before
        // launching consent. A stale notification alone cannot prove an update is active.
        if (query.sawTransfer && info.activeInstall() == null) {
            query = PlayLookup()
            info = readOffer(query, request) ?: return
        }

        val options = offerOptions(required)
        val passive = recovery?.takeIf {
            request == PlayRequest.Reconcile && info.offerVersion()?.let(it::matchesVersion) == true
        }
        val usePassive =
            passive != null &&
                (query.outcome != null ||
                    passive.outcome == null ||
                    !passive.sawTransferAfterOutcome)
        val activeOutcome = if (usePassive) passive.outcome else query.outcome
        // A required gate can appear while Play is still delivering a flexible update.
        val resume =
            required &&
                !declined &&
                activeOutcome == null &&
                info.activeInstall() != null &&
                info.isUpdateTypeAllowed(options)
        val next = status.reconcile(info, options, request, resume)
        // A concurrent notification and a snapshot of the same version can arrive
        // in either order. Keep the more advanced transfer. A new offer or withdrawal wins.
        if (
            status != before &&
                next.versionCode == before.versionCode &&
                next.check != PlayCheck.Current
        ) {
            status = status.advance(next)
            if (status.delivery?.failed != false) settleRecovery() else recovery = null
            return
        }
        val effective = if (usePassive && next.canFinish(passive.outcome)) passive else query
        val latest =
            if (next.delivery?.failed == false && passive != null && !usePassive) {
                passive.advanceRetry(next)
            } else {
                effective.advance(next)
            }
        // A finished transfer supersedes an earlier tap, including a cancellation in a
        // different window. Apply its outcome only when Play confirmed an active transfer.
        if (effective.outcome != null || latest != next) {
            if (latest.canFinish(effective.outcome)) {
                recovery = null
                applyLookup(latest, effective)
            } else {
                status = latest
                reconcileRecovery(request, latest)
                if (effective.sawTransferAfterOutcome && recovery == null) recoverTransfer()
            }
            return
        }
        // A stale download tap must never authorize installation, or vice versa.
        when {
            next.delivery == PlayDelivery.Downloaded && request == PlayRequest.Install -> {
                recovery = null
                status = next.copy(delivery = PlayDelivery.Installing)
                submitInstall()
            }
            next.step == PlayCheck.Available && (request == PlayRequest.Download || resume) -> {
                recovery = null
                status = next.copy(delivery = PlayDelivery.Confirming)
                confirm(info, launcher, options)
            }
            else -> {
                status = next
                reconcileRecovery(request, next)
            }
        }
    }

    private suspend fun readOffer(query: PlayLookup, request: PlayRequest): AppUpdateInfo? {
        lookup = query
        var info: AppUpdateInfo? = null
        try {
            info = manager.appUpdateInfo.await().takeIf { lookup === query }
            return info
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (lookup === query) lookupFailed(request, (error as? InstallException)?.errorCode)
            return null
        } finally {
            if (lookup === query) {
                lookup = null
                if (info == null) settleRecovery()
            }
        }
    }

    private fun lookupFailed(request: PlayRequest, code: Int?) {
        if (code == InstallErrorCode.ERROR_DOWNLOAD_NOT_PRESENT && request == PlayRequest.Install) {
            delivery(PlayDelivery.DownloadFailed)
            return
        }
        val check = if (needsStore(code)) PlayCheck.Store else PlayCheck.Failed
        status = status.copy(check = check, request = request)
    }

    private fun confirm(
        info: AppUpdateInfo,
        launcher: ActivityResultLauncher<IntentSenderRequest>,
        options: AppUpdateOptions,
    ) {
        declined = false
        val started =
            try {
                manager.startUpdateFlowForResult(info, launcher, options)
            } catch (_: ActivityNotFoundException) {
                false
            } catch (_: SecurityException) {
                false
            }
        if (!started) {
            declined = true
            delivery(PlayDelivery.StoreRequired)
        }
    }

    private suspend fun submitInstall() {
        val task =
            try {
                manager.completeUpdate()
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                failed((error as? InstallException)?.errorCode, installing = true)
                return
            }
        // Play can notify the listener synchronously inside completeUpdate().
        if (status.delivery != PlayDelivery.Installing) return
        pendingInstall = task
        awaitInstall(task)
    }

    private suspend fun awaitInstall(task: Task<Void>): Boolean {
        try {
            task.await()
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (pendingInstall === task) {
                pendingInstall = null
                failed((error as? InstallException)?.errorCode, installing = true)
            }
            return false
        }
        if (pendingInstall === task) pendingInstall = null
        return status.delivery == PlayDelivery.Installing
    }
}
