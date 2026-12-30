package ai.okou.android.updates.play

import android.app.Activity
import android.content.Intent
import android.content.IntentSender
import android.os.Looper
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult
import androidx.test.core.app.ApplicationProvider
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.testing.FakeAppUpdateManager
import com.google.android.play.core.install.InstallException
import com.google.android.play.core.install.InstallState
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.InstallErrorCode
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal abstract class PlayUpdateOrderingFixture {
    protected val play = FakeAppUpdateManager(ApplicationProvider.getApplicationContext())
    protected val events = ArrayDeque<InstallState>()
    private val buffer = InstallStateUpdatedListener { events.add(it) }
    protected lateinit var listener: InstallStateUpdatedListener
        private set

    protected var lookup: TaskCompletionSource<AppUpdateInfo>? = null
    protected val restart = TaskCompletionSource<Void>()
    protected var lookups = 0
        private set

    protected var registrations = 0
        private set

    protected var unregistrations = 0
        private set

    protected var submissions = 0
        private set

    // Play produces the real snapshots and events. Control only when they reach the app.
    private val manager =
        object : AppUpdateManager by play {
            override fun registerListener(value: InstallStateUpdatedListener) {
                registrations++
                listener = value
                play.registerListener(buffer)
            }

            override fun unregisterListener(value: InstallStateUpdatedListener) {
                unregistrations++
                play.unregisterListener(buffer)
            }

            override fun getAppUpdateInfo(): Task<AppUpdateInfo> {
                lookups++
                return lookup?.task ?: play.appUpdateInfo
            }

            override fun completeUpdate(): Task<Void> {
                submissions++
                return restart.task
            }
        }
    protected var flow = PlayUpdateFlow(manager)
        private set

    protected fun deliver() {
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(events.isNotEmpty())
        while (events.isNotEmpty()) listener.onStateUpdate(events.removeFirst())
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Before
    fun download() = runTest {
        flow.observe()
        play.setUpdateAvailable(42)
        flow.refresh(false, PlayTestLauncher)
        flow.refresh(false, PlayTestLauncher, PlayRequest.Download)
        play.userAcceptsUpdate()
        play.downloadStarts()
        play.setTotalBytesToDownload(200)
        play.setBytesDownloaded(100)
        deliver()
        assertEquals(50, flow.status.progress?.percent)
    }

    @After fun close() = flow.stopObserving()

    protected suspend fun CoroutineScope.refreshDuring(
        request: PlayRequest = PlayRequest.Reconcile,
        action: suspend () -> Unit,
    ) {
        val snapshot = play.appUpdateInfo.result
        val reply = TaskCompletionSource<AppUpdateInfo>()
        lookup = reply
        val query =
            launch(start = CoroutineStart.UNDISPATCHED) {
                flow.refresh(false, PlayTestLauncher, request)
            }
        assertFalse(query.isCompleted)
        action()
        lookup = null
        reply.setResult(snapshot)
        query.join()
    }

    // A new window has no local transfer when it requests the initial Play snapshot.
    protected fun openWindow() {
        flow.stopObserving()
        flow = PlayUpdateFlow(manager)
        flow.observe()
    }

    protected fun deliverProgressOutOfOrder() {
        play.setBytesDownloaded(125)
        play.setBytesDownloaded(150)
        shadowOf(Looper.getMainLooper()).idle()
        listener.onStateUpdate(events.removeLast())
        deliver()
    }

    protected fun deliverFailureBeforeProgress() {
        play.setTotalBytesToDownload(200)
        play.setBytesDownloaded(150)
        play.downloadFails()
        shadowOf(Looper.getMainLooper()).idle()
        listener.onStateUpdate(events.removeLast())
    }

    protected fun withdraw() {
        play.setBytesDownloaded(150)
        play.downloadCompletes()
        play.setUpdateNotAvailable()
    }
}

internal class PlayUpdateDiscoveryTest : PlayUpdateOrderingFixture() {
    private suspend fun CoroutineScope.duringFirstCheck(change: () -> Unit) {
        openWindow()
        refreshDuring {
            change()
            deliver()
        }
    }

    @Test
    fun completionDuringTheFirstCheckOffersRestart() = runTest {
        duringFirstCheck { play.downloadCompletes() }
        assertEquals(PlayDelivery.Downloaded, flow.status.step)
        assertTrue(flow.status.accepts(PlayRequest.Install))
        assertEquals(0, submissions)
    }

    @Test
    fun failureDuringTheFirstCheckOffersAnotherDownload() = runTest {
        duringFirstCheck { play.downloadFails() }
        assertEquals(PlayDelivery.DownloadFailed, flow.status.step)
        assertTrue(flow.status.accepts(PlayRequest.Download))
    }

    @Test
    fun cancellationDuringTheFirstCheckReturnsToTheOffer() = runTest {
        duringFirstCheck { play.userCancelsDownload() }
        assertEquals(PlayCheck.Available, flow.status.step)
        assertFalse(flow.status.deliveryFailed)
    }

    @Test
    fun theFirstCheckKeepsTheFurthestProgress() = runTest {
        openWindow()
        refreshDuring { deliverProgressOutOfOrder() }
        assertEquals(75, flow.status.progress?.percent)
    }

    private suspend fun CoroutineScope.peerDownloadDuringCheck(
        request: PlayRequest,
        finish: () -> Unit,
    ) {
        play.userCancelsDownload()
        deliver()
        if (request == PlayRequest.Reconcile) openWindow()
        val other = PlayUpdateFlow(play)
        other.refresh(false, PlayTestLauncher)
        refreshDuring(request) {
            other.refresh(false, PlayTestLauncher, PlayRequest.Download)
            play.userAcceptsUpdate()
            play.downloadStarts()
            finish()
            deliver()
            assertFalse(flow.status.accepts(PlayRequest.Install))
        }
        assertFalse(play.isConfirmationDialogVisible)
        assertEquals(0, submissions)
    }

    @Test
    fun downloadStartedAfterTheFirstSnapshotIsVerifiedBeforeOfferingRestart() = runTest {
        peerDownloadDuringCheck(PlayRequest.Reconcile) { play.downloadCompletes() }
        assertEquals(PlayDelivery.Downloaded, flow.status.step)
    }

    @Test
    fun peerCompletionDuringADownloadTapDoesNotReopenConsent() = runTest {
        peerDownloadDuringCheck(PlayRequest.Download) { play.downloadCompletes() }
        assertEquals(PlayDelivery.Downloaded, flow.status.step)
    }

    @Test
    fun peerCancellationDuringADownloadTapDoesNotReopenConsent() = runTest {
        peerDownloadDuringCheck(PlayRequest.Download) { play.userCancelsDownload() }
        assertEquals(PlayCheck.Available, flow.status.step)
        assertFalse(flow.status.deliveryFailed)
    }

    @Test
    fun lateProgressFromAFailedDownloadCannotSwallowRetry() = runTest {
        deliverFailureBeforeProgress()
        assertEquals(PlayDelivery.DownloadFailed, flow.status.step)
        refreshDuring(PlayRequest.Download) { deliver() }
        assertTrue(play.isConfirmationDialogVisible)
    }

    @Test
    fun aWithdrawnDownloadCannotReappearDuringTheFirstCheck() = runTest {
        openWindow()
        withdraw()
        refreshDuring { deliver() }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(PlayCheck.Current, flow.status.step)
        assertFalse(flow.status.hasUpdate)
    }
}

internal class PlayUpdateOrderingTest : PlayUpdateOrderingFixture() {
    @Test
    fun withdrawalBeforeLateProgressAndCompletion() = runTest {
        withdraw()
        flow.refresh(false, PlayTestLauncher)
        assertEquals(PlayCheck.Current, flow.status.step)
        deliver()
        assertFalse(flow.status.hasUpdate)
        assertEquals(PlayCheck.Current, flow.status.step)
    }

    @Test
    fun withdrawalDuringProgressAndCompletion() = runTest {
        withdraw()
        refreshDuring { deliver() }
        assertFalse(flow.status.hasUpdate)
        assertEquals(PlayCheck.Current, flow.status.step)
    }

    @Test
    fun withdrawalAfterProgressAndCompletion() = runTest {
        withdraw()
        deliver()
        assertEquals(PlayDelivery.Downloaded, flow.status.step)
        flow.refresh(false, PlayTestLauncher)
        assertEquals(PlayCheck.Current, flow.status.step)
    }

    @Test
    fun anOlderDownloadSnapshotCannotUndoCompletion() = runTest {
        refreshDuring {
            play.downloadCompletes()
            deliver()
        }
        assertEquals(PlayDelivery.Downloaded, flow.status.step)
    }

    private fun deliverProgress() {
        shadowOf(Looper.getMainLooper()).idle()
        listener.onStateUpdate(events.removeFirst())
        assertEquals(75, flow.status.progress?.percent)
    }

    @Test
    fun progressForTheOldVersionCannotHideANewOffer() = runTest {
        play.setBytesDownloaded(150)
        play.userCancelsDownload()
        play.setUpdateAvailable(43)
        refreshDuring { deliverProgress() }
        assertEquals(43, flow.status.versionCode)
        assertEquals(PlayCheck.Available, flow.status.step)
    }

    @Test
    fun aProgressNotificationCannotUndoANewerDownloadSnapshot() = runTest {
        play.setBytesDownloaded(150)
        play.downloadCompletes()
        refreshDuring { deliverProgress() }
        assertEquals(PlayDelivery.Downloaded, flow.status.step)
    }

    @Test
    fun lateProgressCannotMoveTheDownloadBackwards() = runTest {
        deliverProgressOutOfOrder()
        assertEquals(75, flow.status.progress?.percent)
    }

    @Test
    fun lateCompletionCannotResubmitOrHideTheRestartFailure() = runTest {
        play.downloadCompletes()
        flow.refresh(false, PlayTestLauncher)
        assertEquals(PlayDelivery.Downloaded, flow.status.step)
        fun install() =
            launch(start = CoroutineStart.UNDISPATCHED) {
                flow.refresh(false, PlayTestLauncher, PlayRequest.Install)
            }
        val first = install()
        deliver()
        val pending = flow.status
        val second = install()
        restart.setException(InstallException(InstallErrorCode.ERROR_INTERNAL_ERROR))
        first.join()
        second.join()
        assertEquals(1, submissions)
        assertEquals(PlayDelivery.Installing, pending.step)
        assertEquals(PlayDelivery.InstallFailed, flow.status.step)
    }

    @Test
    fun lateCompletionAfterTheRestartFailedDoesNotRemoveRetry() = runTest {
        play.downloadCompletes()
        flow.refresh(false, PlayTestLauncher)
        restart.setException(InstallException(InstallErrorCode.ERROR_INTERNAL_ERROR))
        flow.refresh(false, PlayTestLauncher, PlayRequest.Install)
        assertEquals(PlayDelivery.InstallFailed, flow.status.step)
        deliver()
        assertEquals(PlayDelivery.InstallFailed, flow.status.step)
        assertFalse(flow.status.accepts(PlayRequest.Install))
    }

    @Test
    fun lateConsentCannotCancelAnExplicitRestart() = runTest {
        play.downloadCompletes()
        deliver()
        restart.setResult(null)
        refreshDuring(PlayRequest.Install) {
            flow.confirmationResult(ActivityResult(Activity.RESULT_OK, null))
        }
        assertEquals(1, submissions)
        assertEquals(PlayDelivery.Installing, flow.status.step)
    }
}

internal class PlayUpdateSharedFlowTest : PlayUpdateOrderingFixture() {
    private val firstWindow = Any()
    private val secondWindow = Any()

    @Before
    fun attachWindows() {
        flow.stopObserving()
        flow.observe(firstWindow)
        flow.observe(secondWindow)
    }

    @After
    fun detachWindows() {
        flow.stopObserving(secondWindow)
        flow.stopObserving(firstWindow)
    }

    private fun failedIntentSender(): ActivityResult {
        val data =
            Intent(StartIntentSenderForResult.ACTION_INTENT_SENDER_REQUEST)
                .putExtra(
                    StartIntentSenderForResult.EXTRA_SEND_INTENT_EXCEPTION,
                    IntentSender.SendIntentException(),
                )
        return ActivityResult(Activity.RESULT_CANCELED, data)
    }

    @Test
    fun downloadFailureRetryCancelAndInstallFailureShareStateWithoutPassiveLookup() = runTest {
        val lookupsBefore = lookups
        play.downloadFails()
        deliver()
        assertEquals(PlayDelivery.DownloadFailed, flow.status.step)
        assertTrue(flow.status.accepts(PlayRequest.Download))
        assertEquals(lookupsBefore, lookups)

        // Second window foreground reconciliation keeps the failure without passive verification.
        flow.refresh(false, PlayTestLauncher, PlayRequest.Reconcile, secondWindow)
        assertEquals(PlayDelivery.DownloadFailed, flow.status.step)

        // First window retries and cancels; both windows return to Available without passive
        // lookup.
        flow.refresh(false, PlayTestLauncher, PlayRequest.Download, firstWindow)
        play.userAcceptsUpdate()
        play.downloadStarts()
        play.userCancelsDownload()
        deliver()
        assertEquals(PlayCheck.Available, flow.status.step)

        // Second retry completes; restart fails and both windows offer Retry check.
        flow.refresh(false, PlayTestLauncher, PlayRequest.Download, firstWindow)
        play.userAcceptsUpdate()
        play.downloadStarts()
        play.downloadCompletes()
        deliver()
        assertEquals(PlayDelivery.Downloaded, flow.status.step)

        restart.setResult(null)
        flow.refresh(false, PlayTestLauncher, PlayRequest.Install, firstWindow)
        play.completeUpdate()
        play.installFails()
        deliver()
        assertEquals(PlayDelivery.InstallFailed, flow.status.step)
        assertTrue(flow.status.accepts(PlayRequest.Check))
    }

    @Test
    fun closingSecondWindowKeepsFirstWindowObservingFailures() {
        val registrationsBefore = registrations
        val unregistrationsBefore = unregistrations
        flow.stopObserving(secondWindow)
        assertEquals(registrationsBefore, registrations)
        assertEquals(unregistrationsBefore, unregistrations)

        play.downloadFails()
        deliver()
        assertEquals(PlayDelivery.DownloadFailed, flow.status.step)

        flow.stopObserving(firstWindow)
        assertEquals(unregistrationsBefore + 1, unregistrations)
    }

    @Test
    fun secondWindowReconcileDoesNotClobberConfirmingWindowOrConsentResult() = runTest {
        play.userCancelsDownload()
        deliver()
        flow.refresh(false, PlayTestLauncher, PlayRequest.Download, firstWindow)
        assertEquals(PlayDelivery.Confirming, flow.status.step)

        flow.refresh(false, PlayTestLauncher, PlayRequest.Reconcile, secondWindow)
        assertEquals(PlayDelivery.Confirming, flow.status.step)

        flow.confirmationResult(failedIntentSender(), firstWindow)
        assertEquals(PlayDelivery.StoreRequired, flow.status.step)
        assertTrue(flow.status.deliveryFailed)
    }

    @Test
    fun retiringConfirmingWindowReleasesConfirmingForRemainingWindow() = runTest {
        play.userCancelsDownload()
        deliver()
        flow.refresh(false, PlayTestLauncher, PlayRequest.Download, firstWindow)
        assertEquals(PlayDelivery.Confirming, flow.status.step)

        flow.stopObserving(firstWindow)
        assertEquals(PlayCheck.Available, flow.status.step)
        assertTrue(flow.status.accepts(PlayRequest.Download))
    }

    @Test
    fun secondWindowReconcileDoesNotCancelFirstWindowExplicitDownload() = runTest {
        play.userCancelsDownload()
        deliver()
        val snapshot = play.appUpdateInfo.result
        val downloadReply = TaskCompletionSource<AppUpdateInfo>()
        lookup = downloadReply
        val download =
            launch(start = CoroutineStart.UNDISPATCHED) {
                flow.refresh(false, PlayTestLauncher, PlayRequest.Download, firstWindow)
            }
        assertFalse(download.isCompleted)

        flow.refresh(false, PlayTestLauncher, PlayRequest.Reconcile, secondWindow)
        lookup = null
        downloadReply.setResult(snapshot)
        download.join()

        assertTrue(play.isConfirmationDialogVisible)
        assertEquals(PlayDelivery.Confirming, flow.status.step)
    }

    @Test
    fun staleConsentResultFromNonConfirmingWindowIsIgnored() = runTest {
        play.userCancelsDownload()
        deliver()
        flow.refresh(false, PlayTestLauncher, PlayRequest.Download, firstWindow)
        assertEquals(PlayDelivery.Confirming, flow.status.step)

        flow.confirmationResult(ActivityResult(Activity.RESULT_CANCELED, null), secondWindow)
        assertEquals(PlayDelivery.Confirming, flow.status.step)
    }

    @Test
    fun sameWindowReconcileCanRecoverConfirmingWithoutActivityResult() = runTest {
        play.userCancelsDownload()
        deliver()
        flow.refresh(false, PlayTestLauncher, PlayRequest.Download, firstWindow)
        assertEquals(PlayDelivery.Confirming, flow.status.step)

        flow.refresh(false, PlayTestLauncher, PlayRequest.Reconcile, firstWindow)
        assertEquals(PlayCheck.Available, flow.status.step)
    }

    @Test
    fun cancellingExplicitDownloadRestoresOfferForRemainingWindow() = runTest {
        play.userCancelsDownload()
        deliver()
        val downloadReply = TaskCompletionSource<AppUpdateInfo>()
        lookup = downloadReply
        val download =
            launch(start = CoroutineStart.UNDISPATCHED) {
                flow.refresh(false, PlayTestLauncher, PlayRequest.Download, firstWindow)
            }
        assertEquals(PlayCheck.Checking, flow.status.step)

        download.cancelAndJoin()
        lookup = null
        assertEquals(PlayCheck.Available, flow.status.step)
        assertTrue(flow.status.accepts(PlayRequest.Download))
    }

    @Test
    fun singleWindowRecreationDuringConsentPreservesConsentResult() = runTest {
        flow.stopObserving(secondWindow)
        play.userCancelsDownload()
        deliver()
        flow.refresh(false, PlayTestLauncher, PlayRequest.Download, firstWindow)
        assertEquals(PlayDelivery.Confirming, flow.status.step)

        flow.stopObserving(firstWindow)
        val recreatedWindow = Any()
        flow.observe(recreatedWindow)
        flow.confirmationResult(failedIntentSender(), recreatedWindow)
        assertEquals(PlayDelivery.StoreRequired, flow.status.step)
        assertTrue(flow.status.deliveryFailed)
        flow.stopObserving(recreatedWindow)
    }
}

internal class PlayUpdateVerificationTest : PlayUpdateOrderingFixture() {
    private val external = PlayUpdateFlow(play)
    private val reply = TaskCompletionSource<AppUpdateInfo>()
    private lateinit var snapshot: AppUpdateInfo

    @Before
    fun startExternalDownload() = runTest {
        play.userCancelsDownload()
        deliver()
        play.setUpdateNotAvailable()
        flow.refresh(false, PlayTestLauncher)
        assertEquals(PlayCheck.Current, flow.status.step)
        external.observe()
        play.setUpdateAvailable(43)
        external.refresh(false, PlayTestLauncher)
        external.refresh(false, PlayTestLauncher, PlayRequest.Download)
        assertTrue(play.isConfirmationDialogVisible)
        play.userAcceptsUpdate()
        play.downloadStarts()
        snapshot = play.appUpdateInfo.result
        lookup = reply
        deliver()
        assertEquals(PlayDelivery.Downloading, external.status.step)
        assertEquals(PlayCheck.Current, flow.status.step)
    }

    @After fun closeExternal() = external.stopObserving()

    private fun completeVerification(info: AppUpdateInfo = snapshot) {
        lookup = null
        reply.setResult(info)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private suspend fun assertRecovery(failure: PlayDelivery, retry: PlayRequest) {
        assertEquals(failure, flow.status.step)
        assertEquals(43, flow.status.versionCode)
        assertTrue(flow.status.accepts(retry))
        flow.refresh(false, PlayTestLauncher)
        assertEquals(failure, flow.status.step)
        assertFalse(play.isConfirmationDialogVisible)
        assertEquals(0, submissions)
    }

    private suspend fun failInstall() {
        play.downloadCompletes()
        deliver()
        external.refresh(false, PlayTestLauncher, PlayRequest.Install)
        play.installFails()
        deliver()
    }

    @Test
    fun aConfirmedExternalDownloadAppearsAfterWithdrawal() {
        play.downloadCompletes()
        deliver()
        completeVerification()
        assertEquals(43, flow.status.versionCode)
        assertEquals(PlayDelivery.Downloaded, flow.status.step)
        assertTrue(flow.status.accepts(PlayRequest.Install))
        assertEquals(0, submissions)
    }

    @Test
    fun externalCancellationSupersedesPendingVerification() {
        play.userCancelsDownload()
        deliver()
        completeVerification()
        assertEquals(PlayCheck.Current, flow.status.step)
    }

    @Test
    fun externalFailureWithoutAConfirmedTransferCannotReviveAnOffer() {
        play.downloadFails()
        deliver()
        completeVerification(play.appUpdateInfo.result)
        assertEquals(PlayCheck.Current, flow.status.step)
    }

    @Test
    fun externalDownloadFailsDuringVerification() = runTest {
        play.downloadFails()
        deliver()
        completeVerification()
        assertRecovery(PlayDelivery.DownloadFailed, PlayRequest.Download)
    }

    @Test
    fun externalDownloadFailsAfterVerification() = runTest {
        completeVerification()
        play.downloadFails()
        deliver()
        assertRecovery(PlayDelivery.DownloadFailed, PlayRequest.Download)
    }

    @Test
    fun externalInstallationFailsDuringVerification() = runTest {
        failInstall()
        completeVerification()
        assertRecovery(PlayDelivery.InstallFailed, PlayRequest.Check)
    }

    @Test
    fun externalInstallationFailsAfterVerification() = runTest {
        completeVerification()
        failInstall()
        assertRecovery(PlayDelivery.InstallFailed, PlayRequest.Check)
    }
}
