package ai.okou.android.updates.play

import android.app.Activity
import android.os.Looper
import androidx.activity.result.ActivityResult
import androidx.test.core.app.ApplicationProvider
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.testing.FakeAppUpdateManager
import com.google.android.play.core.install.InstallException
import com.google.android.play.core.install.InstallState
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.AppUpdateType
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
    protected var submissions = 0
        private set

    // Play produces the real snapshots and events. Control only when they reach the app.
    private val manager =
        object : AppUpdateManager by play {
            override fun registerListener(value: InstallStateUpdatedListener) {
                listener = value
                play.registerListener(buffer)
            }

            override fun unregisterListener(value: InstallStateUpdatedListener) =
                play.unregisterListener(buffer)

            override fun getAppUpdateInfo() = lookup?.task ?: play.appUpdateInfo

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
        refreshDuring {
            deliverProgressOutOfOrder()
        }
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

internal abstract class PlayUpdateVerificationFixture : PlayUpdateOrderingFixture() {
    protected val other = PlayUpdateFlow(play)
    private val reply = TaskCompletionSource<AppUpdateInfo>()
    protected lateinit var snapshot: AppUpdateInfo
        private set

    protected suspend fun startRetry() {
        other.refresh(false, PlayTestLauncher, PlayRequest.Download)
        assertTrue(play.isConfirmationDialogVisible)
        play.userAcceptsUpdate()
        play.downloadStarts()
    }

    @Before
    fun startOtherDownload() = runTest {
        play.userCancelsDownload()
        deliver()
        play.setUpdateNotAvailable()
        flow.refresh(false, PlayTestLauncher)
        assertEquals(PlayCheck.Current, flow.status.step)
        other.observe()
        play.setUpdateAvailable(43)
        other.refresh(false, PlayTestLauncher)
        startRetry()
        snapshot = play.appUpdateInfo.result
        lookup = reply
        deliver()
        assertEquals(PlayDelivery.Downloading, other.status.step)
        assertEquals(PlayCheck.Current, flow.status.step)
    }

    @After fun closeOtherWindow() = other.stopObserving()

    protected fun completeVerification(info: AppUpdateInfo = snapshot) {
        lookup = null
        reply.setResult(info)
        shadowOf(Looper.getMainLooper()).idle()
    }

    protected fun assertReadyToInstall() {
        for (window in listOf(other, flow)) {
            assertEquals(43, window.status.versionCode)
            assertEquals(PlayDelivery.Downloaded, window.status.step)
            assertTrue(window.status.accepts(PlayRequest.Install))
        }
        assertEquals(0, submissions)
    }

    protected suspend fun assertRecovery(failure: PlayDelivery, retry: PlayRequest) {
        for (window in listOf(other, flow)) {
            assertEquals(failure, window.status.step)
            assertEquals(43, window.status.versionCode)
            assertTrue(window.status.accepts(retry))
            window.refresh(false, PlayTestLauncher)
            assertEquals(failure, window.status.step)
        }
        assertFalse(play.isConfirmationDialogVisible)
        assertEquals(0, submissions)
    }

    protected suspend fun failInstall() {
        play.downloadCompletes()
        deliver()
        other.refresh(false, PlayTestLauncher, PlayRequest.Install)
        play.installFails()
        deliver()
    }
}

internal class PlayUpdateVerificationTest : PlayUpdateVerificationFixture() {
    @Test
    fun aConfirmedDownloadInAnotherWindowAppearsAfterWithdrawal() {
        play.downloadCompletes()
        deliver()
        completeVerification()
        assertReadyToInstall()
    }

    @Test
    fun aRetryCanFinishBeforeTheFirstDownloadIsVerified() = runTest {
        play.downloadFails()
        deliver()
        startRetry()
        play.downloadCompletes()
        deliver()
        completeVerification()
        assertReadyToInstall()
    }

    @Test
    fun aRetryAfterCancellationDuringVerificationAppearsInBothWindows() = runTest {
        play.userCancelsDownload()
        deliver()
        startRetry()
        play.downloadCompletes()
        deliver()
        completeVerification()
        assertReadyToInstall()
    }

    @Test
    fun aCanceledRetryDuringVerificationDoesNotReportFailure() = runTest {
        play.downloadFails()
        deliver()
        startRetry()
        play.userCancelsDownload()
        deliver()
        completeVerification()
        assertEquals(PlayCheck.Available, other.status.step)
        assertFalse(flow.status.deliveryFailed)
    }

    @Test
    fun aCanceledRetryAfterDownloadFailureClearsFailureInBothWindows() = runTest {
        completeVerification()
        play.downloadFails()
        deliver()
        assertRecovery(PlayDelivery.DownloadFailed, PlayRequest.Download)

        startRetry()
        val retrySnapshot = play.appUpdateInfo.result
        val retryReply = TaskCompletionSource<AppUpdateInfo>()
        lookup = retryReply
        deliver()
        play.userCancelsDownload()
        deliver()
        lookup = null
        retryReply.setResult(retrySnapshot)
        shadowOf(Looper.getMainLooper()).idle()

        for (window in listOf(other, flow)) {
            assertEquals(43, window.status.versionCode)
            assertEquals(PlayCheck.Available, window.status.step)
            assertFalse(window.status.deliveryFailed)
        }
    }

    @Test
    fun aRetryThatFailsInstallationAfterADownloadFailureOffersRetryCheck() = runTest {
        play.downloadFails()
        deliver()
        startRetry()
        failInstall()
        completeVerification()
        assertRecovery(PlayDelivery.InstallFailed, PlayRequest.Check)
    }

    @Test
    fun cancellationInAnotherWindowSupersedesPendingVerification() {
        play.userCancelsDownload()
        deliver()
        completeVerification()
        assertEquals(PlayCheck.Current, flow.status.step)
    }

    @Test
    fun failureWithoutAConfirmedTransferCannotReviveAnOffer() {
        play.downloadFails()
        deliver()
        completeVerification(play.appUpdateInfo.result)
        assertEquals(PlayCheck.Current, flow.status.step)
    }

    @Test
    fun downloadFailsDuringVerification() = runTest {
        play.downloadFails()
        deliver()
        completeVerification()
        assertRecovery(PlayDelivery.DownloadFailed, PlayRequest.Download)
    }

    @Test
    fun delayedProgressDuringVerificationCannotUndoTheFailure() = runTest {
        deliverFailureBeforeProgress()
        deliver()
        completeVerification()
        assertRecovery(PlayDelivery.DownloadFailed, PlayRequest.Download)
    }

    @Test
    fun withdrawalDuringAFollowUpCheckClearsTheBufferedFailure() {
        deliverFailureBeforeProgress()
        deliver()
        play.setUpdateNotAvailable()
        completeVerification()
        assertFalse(flow.status.hasUpdate)
        assertEquals(PlayCheck.Current, flow.status.step)
    }

    @Test
    fun aNewerOfferDuringAFollowUpCheckReplacesTheBufferedFailure() {
        deliverFailureBeforeProgress()
        deliver()
        play.setUpdateAvailable(44)
        completeVerification()
        assertEquals(44, flow.status.versionCode)
        assertEquals(PlayCheck.Available, flow.status.step)
        assertFalse(flow.status.deliveryFailed)
    }

    @Test
    fun downloadFailsAfterVerification() = runTest {
        completeVerification()
        play.downloadFails()
        deliver()
        assertRecovery(PlayDelivery.DownloadFailed, PlayRequest.Download)
    }

    @Test
    fun installationFailsDuringVerification() = runTest {
        failInstall()
        completeVerification()
        assertRecovery(PlayDelivery.InstallFailed, PlayRequest.Check)
    }

    @Test
    fun installationFailsAfterVerification() = runTest {
        completeVerification()
        failInstall()
        assertRecovery(PlayDelivery.InstallFailed, PlayRequest.Check)
    }

    @Test
    fun passiveCancelDoesNotClobberPriorRequiredStoreBlocker() = runTest {
        completeVerification()
        play.userCancelsDownload()
        deliver()
        play.setUpdateNotAvailable()
        flow.refresh(false, PlayTestLauncher)
        other.refresh(false, PlayTestLauncher)

        play.setUpdateAvailable(44, AppUpdateType.FLEXIBLE)
        flow.refresh(true, PlayTestLauncher)
        assertEquals(PlayCheck.Store, flow.status.step)
        other.refresh(false, PlayTestLauncher)

        startRetry()
        val flexSnapshot = play.appUpdateInfo.result
        val flexReply = TaskCompletionSource<AppUpdateInfo>()
        lookup = flexReply
        deliver()

        play.userCancelsDownload()
        deliver()
        lookup = null
        flexReply.setResult(flexSnapshot)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(PlayCheck.Store, flow.status.step)
        assertFalse(flow.status.deliveryFailed)
    }

    @Test
    fun passiveDownloadFailureDoesNotClobberPriorRequiredStoreBlocker() = runTest {
        completeVerification()
        play.userCancelsDownload()
        deliver()
        play.setUpdateNotAvailable()
        flow.refresh(false, PlayTestLauncher)
        other.refresh(false, PlayTestLauncher)

        play.setUpdateAvailable(44, AppUpdateType.FLEXIBLE)
        flow.refresh(true, PlayTestLauncher)
        assertEquals(PlayCheck.Store, flow.status.step)
        other.refresh(false, PlayTestLauncher)

        startRetry()
        val flexSnapshot = play.appUpdateInfo.result
        val flexReply = TaskCompletionSource<AppUpdateInfo>()
        lookup = flexReply
        deliver()

        play.downloadFails()
        deliver()
        lookup = null
        flexReply.setResult(flexSnapshot)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(PlayCheck.Store, flow.status.step)
        assertFalse(flow.status.deliveryFailed)
    }
}

internal class PlayUpdateReconciliationOverlapTest : PlayUpdateVerificationFixture() {
    @Test
    fun foregroundReconciliationBeforeVerificationReturnsKeepsTheBufferedFailure() = runTest {
        play.downloadFails()
        deliver()
        lookup = null
        flow.refresh(false, PlayTestLauncher)
        completeVerification()
        assertRecovery(PlayDelivery.DownloadFailed, PlayRequest.Download)
    }

    @Test
    fun foregroundWithdrawalBeforeVerificationReturnsDoesNotReviveTheFailure() = runTest {
        play.downloadFails()
        deliver()
        play.setUpdateNotAvailable()
        lookup = null
        flow.refresh(false, PlayTestLauncher)
        completeVerification()
        assertFalse(flow.status.hasUpdate)
        assertEquals(PlayCheck.Current, flow.status.step)
    }

    @Test
    fun foregroundNewOfferBeforeVerificationReturnsDoesNotInheritTheOldFailure() = runTest {
        play.downloadFails()
        deliver()
        play.setUpdateAvailable(44)
        lookup = null
        flow.refresh(false, PlayTestLauncher)
        completeVerification()
        assertEquals(44, flow.status.versionCode)
        assertEquals(PlayCheck.Available, flow.status.step)
        assertFalse(flow.status.deliveryFailed)
    }

    @Test
    fun explicitCheckBeforeVerificationReturnsSupersedesThePendingFailure() = runTest {
        play.downloadFails()
        deliver()
        lookup = null
        flow.refresh(false, PlayTestLauncher, PlayRequest.Check)
        completeVerification()
        assertEquals(43, flow.status.versionCode)
        assertEquals(PlayCheck.Available, flow.status.step)
        assertFalse(flow.status.deliveryFailed)
    }

    @Test
    fun failureDuringSuspendedReconciliationUsesTheEarlierPassiveSnapshot() = runTest {
        val reconcileReply = TaskCompletionSource<AppUpdateInfo>()
        lookup = reconcileReply
        val job =
            launch(start = CoroutineStart.UNDISPATCHED) { flow.refresh(false, PlayTestLauncher) }
        play.downloadFails()
        deliver()
        val afterFailure = play.appUpdateInfo.result
        lookup = null
        reconcileReply.setResult(afterFailure)
        job.join()
        completeVerification()
        assertRecovery(PlayDelivery.DownloadFailed, PlayRequest.Download)
    }

    @Test
    fun failureDuringSuspendedReconciliationUsesEarlierSnapshotCompletedFirst() = runTest {
        val reconcileReply = TaskCompletionSource<AppUpdateInfo>()
        lookup = reconcileReply
        val job =
            launch(start = CoroutineStart.UNDISPATCHED) { flow.refresh(false, PlayTestLauncher) }
        play.downloadFails()
        deliver()
        val afterFailure = play.appUpdateInfo.result
        completeVerification()
        reconcileReply.setResult(afterFailure)
        job.join()
        assertRecovery(PlayDelivery.DownloadFailed, PlayRequest.Download)
    }

    @Test
    fun passiveSnapshotCompletedBeforeFailureDuringSuspendedReconciliationKeepsFailure() = runTest {
        val reconcileReply = TaskCompletionSource<AppUpdateInfo>()
        lookup = reconcileReply
        val job =
            launch(start = CoroutineStart.UNDISPATCHED) { flow.refresh(false, PlayTestLauncher) }
        completeVerification()
        play.downloadFails()
        deliver()
        val afterFailure = play.appUpdateInfo.result
        reconcileReply.setResult(afterFailure)
        job.join()
        assertRecovery(PlayDelivery.DownloadFailed, PlayRequest.Download)
    }

    @Test
    fun retryAfterCancelSurvivesFailedReconciliationWhenPassiveCompletedDuringRefresh() = runTest {
        play.userCancelsDownload()
        deliver()
        startRetry()
        play.downloadCompletes()
        deliver()
        val reconcileReply = TaskCompletionSource<AppUpdateInfo>()
        lookup = reconcileReply
        val job =
            launch(start = CoroutineStart.UNDISPATCHED) { flow.refresh(false, PlayTestLauncher) }
        completeVerification()
        reconcileReply.setException(InstallException(InstallErrorCode.ERROR_INTERNAL_ERROR))
        job.join()
        shadowOf(Looper.getMainLooper()).idle()
        assertReadyToInstall()
    }

    @Test
    fun canceledRetryDuringSuspendedReconciliationSupersedesFailureWhenRefreshIsCancelled() =
        runTest {
            play.downloadFails()
            deliver()
            val reconcileReply = TaskCompletionSource<AppUpdateInfo>()
            lookup = reconcileReply
            val job =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    flow.refresh(false, PlayTestLauncher)
                }
            startRetry()
            play.userCancelsDownload()
            deliver()
            job.cancelAndJoin()
            completeVerification()
            assertEquals(PlayCheck.Available, other.status.step)
            assertFalse(flow.status.deliveryFailed)
        }

    @Test
    fun canceledRetryDuringSuspendedReconciliationClearsDownloadFailure() = runTest {
        completeVerification()
        play.downloadFails()
        deliver()
        assertRecovery(PlayDelivery.DownloadFailed, PlayRequest.Download)

        startRetry()
        val retrySnapshot = play.appUpdateInfo.result
        val retryReply = TaskCompletionSource<AppUpdateInfo>()
        lookup = retryReply
        deliver()

        val reconcileReply = TaskCompletionSource<AppUpdateInfo>()
        lookup = reconcileReply
        val job =
            launch(start = CoroutineStart.UNDISPATCHED) { flow.refresh(false, PlayTestLauncher) }
        play.userCancelsDownload()
        deliver()
        val afterCancel = play.appUpdateInfo.result
        lookup = null
        reconcileReply.setResult(afterCancel)
        job.join()
        retryReply.setResult(retrySnapshot)
        shadowOf(Looper.getMainLooper()).idle()

        for (window in listOf(other, flow)) {
            assertEquals(43, window.status.versionCode)
            assertEquals(PlayCheck.Available, window.status.step)
            assertFalse(window.status.deliveryFailed)
        }
    }

    @Test
    fun reconciliationBeforeFailedBroadcastStillRecordsTheFailure() = runTest {
        play.downloadFails()
        lookup = null
        flow.refresh(false, PlayTestLauncher)
        deliver()
        completeVerification()
        assertRecovery(PlayDelivery.DownloadFailed, PlayRequest.Download)
    }

    @Test
    fun reconciliationBeforeCanceledBroadcastStillClearsDownloadFailure() = runTest {
        completeVerification()
        play.downloadFails()
        deliver()
        assertRecovery(PlayDelivery.DownloadFailed, PlayRequest.Download)

        startRetry()
        val retrySnapshot = play.appUpdateInfo.result
        val retryReply = TaskCompletionSource<AppUpdateInfo>()
        lookup = retryReply
        deliver()

        play.userCancelsDownload()
        lookup = null
        flow.refresh(false, PlayTestLauncher)
        deliver()
        retryReply.setResult(retrySnapshot)
        shadowOf(Looper.getMainLooper()).idle()

        for (window in listOf(other, flow)) {
            assertEquals(43, window.status.versionCode)
            assertEquals(PlayCheck.Available, window.status.step)
            assertFalse(window.status.deliveryFailed)
        }
    }

    @Test
    fun reconciliationWithStalePostCancelOfferPreservesRetryAfterCancel() = runTest {
        play.userCancelsDownload()
        deliver()
        val afterCancel = play.appUpdateInfo.result
        startRetry()
        play.downloadCompletes()
        deliver()

        val reconcileReply = TaskCompletionSource<AppUpdateInfo>()
        lookup = reconcileReply
        val job =
            launch(start = CoroutineStart.UNDISPATCHED) { flow.refresh(false, PlayTestLauncher) }
        lookup = null
        reconcileReply.setResult(afterCancel)
        job.join()
        completeVerification()
        assertReadyToInstall()
    }

    @Test
    fun reconciliationWithStaleOfferPreservesPassiveInstalledOutcome() = runTest {
        completeVerification()
        failInstall()
        assertRecovery(PlayDelivery.InstallFailed, PlayRequest.Check)

        other.refresh(false, PlayTestLauncher, PlayRequest.Check)
        val preInstallOffer = play.appUpdateInfo.result
        startRetry()
        play.downloadCompletes()
        val retrySnapshot = play.appUpdateInfo.result
        val retryReply = TaskCompletionSource<AppUpdateInfo>()
        lookup = retryReply
        deliver()
        other.refresh(false, PlayTestLauncher, PlayRequest.Install)
        play.installCompletes()
        deliver()

        val reconcileReply = TaskCompletionSource<AppUpdateInfo>()
        lookup = reconcileReply
        val job =
            launch(start = CoroutineStart.UNDISPATCHED) { flow.refresh(false, PlayTestLauncher) }
        lookup = null
        reconcileReply.setResult(preInstallOffer)
        job.join()
        retryReply.setResult(retrySnapshot)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(PlayCheck.Current, other.status.step)
        assertEquals(PlayCheck.Current, flow.status.step)
    }

    @Test
    fun reconciliationWithStaleDownloadingSnapshotAppliesBufferedFailure() = runTest {
        play.downloadFails()
        deliver()
        val reconcileReply = TaskCompletionSource<AppUpdateInfo>()
        lookup = reconcileReply
        val job =
            launch(start = CoroutineStart.UNDISPATCHED) { flow.refresh(false, PlayTestLauncher) }
        lookup = null
        reconcileReply.setResult(snapshot)
        job.join()
        completeVerification()
        assertRecovery(PlayDelivery.DownloadFailed, PlayRequest.Download)
    }

    @Test
    fun requiredReconciliationWithStaleDownloadingSnapshotAppliesBufferedCancel() = runTest {
        play.userCancelsDownload()
        deliver()
        val reconcileReply = TaskCompletionSource<AppUpdateInfo>()
        lookup = reconcileReply
        val job =
            launch(start = CoroutineStart.UNDISPATCHED) { flow.refresh(true, PlayTestLauncher) }
        lookup = null
        reconcileReply.setResult(snapshot)
        job.join()
        completeVerification()
        assertFalse(play.isImmediateFlowVisible)
        assertEquals(PlayCheck.Available, other.status.step)
        assertEquals(PlayCheck.Available, flow.status.step)
        assertFalse(flow.status.deliveryFailed)
    }

    @Test
    fun requiredReconciliationOnFlexibleOnlyOfferKeepsPassiveInstallFailure() = runTest {
        completeVerification()
        play.userCancelsDownload()
        deliver()
        play.setUpdateNotAvailable()
        flow.refresh(false, PlayTestLauncher)
        other.refresh(false, PlayTestLauncher)

        play.setUpdateAvailable(44, AppUpdateType.FLEXIBLE)
        other.refresh(false, PlayTestLauncher)
        startRetry()
        val flexSnapshot = play.appUpdateInfo.result
        val flexReply = TaskCompletionSource<AppUpdateInfo>()
        lookup = flexReply
        deliver()

        play.downloadCompletes()
        deliver()
        other.refresh(false, PlayTestLauncher, PlayRequest.Install)
        play.installFails()
        deliver()

        lookup = null
        other.refresh(true, PlayTestLauncher)
        flow.refresh(true, PlayTestLauncher)
        flexReply.setResult(flexSnapshot)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(PlayDelivery.InstallFailed, other.status.step)
        assertEquals(PlayDelivery.InstallFailed, flow.status.step)
    }

    @Test
    fun requiredReconciliationOnFlexibleOnlyOfferShowsStoreAfterDownloadFailure() = runTest {
        completeVerification()
        play.userCancelsDownload()
        deliver()
        play.setUpdateNotAvailable()
        flow.refresh(false, PlayTestLauncher)
        other.refresh(false, PlayTestLauncher)

        play.setUpdateAvailable(44, AppUpdateType.FLEXIBLE)
        other.refresh(false, PlayTestLauncher)
        startRetry()
        val flexSnapshot = play.appUpdateInfo.result
        val flexReply = TaskCompletionSource<AppUpdateInfo>()
        lookup = flexReply
        deliver()

        play.downloadFails()
        deliver()

        lookup = null
        other.refresh(true, PlayTestLauncher)
        flow.refresh(true, PlayTestLauncher)
        flexReply.setResult(flexSnapshot)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(PlayCheck.Store, other.status.step)
        assertEquals(PlayCheck.Store, flow.status.step)
    }

    @Test
    fun reconciliationDuringRetryInstallFailureReplacesPriorDownloadFailure() = runTest {
        completeVerification()
        play.downloadFails()
        deliver()
        assertRecovery(PlayDelivery.DownloadFailed, PlayRequest.Download)

        startRetry()
        val retrySnapshot = play.appUpdateInfo.result
        val retryReply = TaskCompletionSource<AppUpdateInfo>()
        lookup = retryReply
        deliver()

        failInstall()
        lookup = null
        flow.refresh(false, PlayTestLauncher)
        retryReply.setResult(retrySnapshot)
        shadowOf(Looper.getMainLooper()).idle()

        assertRecovery(PlayDelivery.InstallFailed, PlayRequest.Check)
    }
}

internal class PlayUpdateActiveOverlapTest : PlayUpdateVerificationFixture() {
    @Test
    fun retryCompletedDuringSuspendedReconcileAfterActiveDownloadFailedIsNotLost() = runTest {
        completeVerification()
        assertEquals(PlayDelivery.Downloading, flow.status.step)

        val reconcileReply = TaskCompletionSource<AppUpdateInfo>()
        lookup = reconcileReply
        val job =
            launch(start = CoroutineStart.UNDISPATCHED) { flow.refresh(false, PlayTestLauncher) }
        play.downloadFails()
        deliver()
        assertEquals(PlayDelivery.DownloadFailed, flow.status.step)

        startRetry()
        play.downloadCompletes()
        deliver()
        lookup = null
        reconcileReply.setResult(snapshot)
        job.join()
        shadowOf(Looper.getMainLooper()).idle()

        assertReadyToInstall()
    }

    @Test
    fun retryCompletedDuringSuspendedReconcileAfterActiveDownloadCanceledIsNotLost() = runTest {
        completeVerification()
        assertEquals(PlayDelivery.Downloading, flow.status.step)

        val reconcileReply = TaskCompletionSource<AppUpdateInfo>()
        lookup = reconcileReply
        val job =
            launch(start = CoroutineStart.UNDISPATCHED) { flow.refresh(false, PlayTestLauncher) }
        play.userCancelsDownload()
        deliver()
        assertEquals(PlayCheck.Available, flow.status.step)

        startRetry()
        play.downloadCompletes()
        deliver()
        lookup = null
        reconcileReply.setResult(snapshot)
        job.join()
        shadowOf(Looper.getMainLooper()).idle()

        assertReadyToInstall()
    }

    @Test
    fun canceledRetryDuringSuspendedReconcileAfterActiveDownloadFailedClearsFailure() = runTest {
        completeVerification()
        assertEquals(PlayDelivery.Downloading, flow.status.step)

        val reconcileReply = TaskCompletionSource<AppUpdateInfo>()
        lookup = reconcileReply
        val job =
            launch(start = CoroutineStart.UNDISPATCHED) { flow.refresh(false, PlayTestLauncher) }
        play.downloadFails()
        deliver()
        assertEquals(PlayDelivery.DownloadFailed, flow.status.step)

        startRetry()
        val retrySnapshot = play.appUpdateInfo.result
        val retryReply = TaskCompletionSource<AppUpdateInfo>()
        lookup = retryReply
        deliver()
        play.userCancelsDownload()
        deliver()
        val afterCancel = play.appUpdateInfo.result
        lookup = null
        reconcileReply.setResult(afterCancel)
        job.join()
        retryReply.setResult(retrySnapshot)
        shadowOf(Looper.getMainLooper()).idle()

        for (window in listOf(other, flow)) {
            assertEquals(43, window.status.versionCode)
            assertEquals(PlayCheck.Available, window.status.step)
            assertFalse(window.status.deliveryFailed)
        }
    }

    @Test
    fun retryInstallFailureDuringSuspendedReconcileAfterActiveDownloadFailedOffersRetryCheck() =
        runTest {
            completeVerification()
            assertEquals(PlayDelivery.Downloading, flow.status.step)

            val reconcileReply = TaskCompletionSource<AppUpdateInfo>()
            lookup = reconcileReply
            val job =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    flow.refresh(false, PlayTestLauncher)
                }
            play.downloadFails()
            deliver()
            assertEquals(PlayDelivery.DownloadFailed, flow.status.step)

            startRetry()
            val retrySnapshot = play.appUpdateInfo.result
            val retryReply = TaskCompletionSource<AppUpdateInfo>()
            lookup = retryReply
            deliver()
            failInstall()
            val afterInstallFailure = play.appUpdateInfo.result
            lookup = null
            reconcileReply.setResult(afterInstallFailure)
            job.join()
            retryReply.setResult(retrySnapshot)
            shadowOf(Looper.getMainLooper()).idle()

            assertRecovery(PlayDelivery.InstallFailed, PlayRequest.Check)
        }

    @Test
    fun delayedProgressAfterFailureDuringSuspendedReconcileDoesNotReviveDownload() = runTest {
        completeVerification()
        assertEquals(PlayDelivery.Downloading, flow.status.step)

        val reconcileReply = TaskCompletionSource<AppUpdateInfo>()
        lookup = reconcileReply
        val job =
            launch(start = CoroutineStart.UNDISPATCHED) { flow.refresh(false, PlayTestLauncher) }
        deliverFailureBeforeProgress()
        assertEquals(PlayDelivery.DownloadFailed, flow.status.step)
        lookup = null
        deliver()
        reconcileReply.setResult(snapshot)
        job.join()
        shadowOf(Looper.getMainLooper()).idle()

        assertRecovery(PlayDelivery.DownloadFailed, PlayRequest.Download)
    }
}
