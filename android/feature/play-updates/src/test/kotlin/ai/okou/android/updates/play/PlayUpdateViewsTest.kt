package ai.okou.android.updates.play

import ai.okou.android.UpdateProgress
import android.content.*
import android.os.Bundle
import android.provider.Settings
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.LocalRetainedValuesStoreProvider
import androidx.compose.runtime.retain.retainManagedRetainedValuesStore
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.testing.FakeAppUpdateManager
import com.google.android.play.core.install.InstallException
import com.google.android.play.core.install.model.InstallErrorCode
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlayUpdateViewsTest {
    @get:Rule val compose = createComposeRule()

    private val listing = "https://play.google.com/store/apps/details?id=ai.okou.android"
    private val launches = mutableListOf<Intent>()
    private var storeAvailable = true
    private var browserAvailable = true
    private val context =
        object : ContextWrapper(ApplicationProvider.getApplicationContext()) {
            override fun startActivity(intent: Intent) = startActivity(intent, null)

            override fun startActivity(intent: Intent, options: Bundle?) {
                if (intent.`package` != null && !storeAvailable) throw ActivityNotFoundException()
                if (intent.`package` == null && !browserAvailable) throw SecurityException()
                launches += intent
            }
        }

    private val status = mutableStateOf(PlayUpdateStatus(PlayCheck.Available))
    private val requests = mutableListOf<PlayRequest>()
    private val snackbar = SnackbarHostState()

    private val downloading =
        PlayUpdateStatus(delivery = PlayDelivery.Downloading, progress = UpdateProgress(53, 100))

    private fun acceptRestart() {
        compose.runOnIdle { status.value = PlayUpdateStatus(delivery = PlayDelivery.Downloaded) }
        compose.runOnIdle {
            val notice = checkNotNull(snackbar.currentSnackbarData)
            assertEquals("Install and restart", notice.visuals.actionLabel)
            notice.performAction()
        }
    }

    private fun actOnNotice(message: String) {
        compose.runOnIdle {
            val notice = checkNotNull(snackbar.currentSnackbarData)
            assertEquals(message, notice.visuals.message)
            notice.performAction()
        }
    }

    private fun render(required: Boolean = false) = compose.setContent {
        CompositionLocalProvider(LocalContext provides context) {
            PlayUpdateContent(
                "ai.okou.android",
                "1.0.0",
                required,
                status.value,
                { requests += it },
            ) { settings, _, _ ->
                settings.feedback(snackbar)
                settings.row()
            }
        }
    }

    @Test
    fun settingsShowsVersionThenChecksInPlaceWithNoStoreRedirect() {
        render()
        compose.onNodeWithText("Current version: 1.0.0").assertIsDisplayed()
        compose.onNodeWithText("App updates").performClick()
        compose.onNodeWithText("Update available on Google Play").assertIsDisplayed()
        assertEquals(listOf(PlayRequest.Check), requests)
        compose.onNodeWithText("Update").performClick()
        assertEquals(listOf(PlayRequest.Check, PlayRequest.Download), requests)
        compose.runOnIdle { status.value = downloading }
        compose.onNodeWithText("Downloading · 53%").assertIsDisplayed().assertHasNoClickAction()
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText("53%").assertIsDisplayed()
        compose.onNodeWithText("App updates").performClick()
        compose.runOnIdle {
            status.value = PlayUpdateStatus(delivery = PlayDelivery.DownloadFailed)
        }
        compose.onNodeWithText("Retry download").assertIsEnabled().performClick()
        compose.runOnIdle { status.value = PlayUpdateStatus(delivery = PlayDelivery.Downloaded) }
        compose.onNodeWithText("Install and restart").assertIsEnabled().performClick()
        val expected =
            listOf(
                PlayRequest.Check,
                PlayRequest.Download,
                PlayRequest.Download,
                PlayRequest.Install,
            )
        assertEquals(expected, requests)
        assertTrue(launches.isEmpty())
    }

    private val attached = mutableStateOf(true)

    private val play by lazy { FakeAppUpdateManager(ApplicationProvider.getApplicationContext()) }

    private fun startDownload(manager: AppUpdateManager = play) {
        play.setUpdateAvailable(42)
        val flow = PlayUpdateFlow(manager)
        compose.setContent {
            val window = retainManagedRetainedValuesStore()
            if (attached.value)
                LocalRetainedValuesStoreProvider(window) {
                    PlayUpdateSession(false, flow) { current, request ->
                        PlayUpdateContent("ai.okou.android", "1.0.0", false, current, request) {
                            settings,
                            _,
                            _ ->
                            settings.feedback(snackbar)
                            settings.row()
                        }
                    }
                }
        }
        compose.onNodeWithText("App updates").performClick()
        compose.onNodeWithText("Update").performClick()
        compose.runOnIdle {
            play.userAcceptsUpdate()
            play.downloadStarts()
        }
    }

    private fun checkUpdateAction(message: String, action: String): SemanticsNodeInteraction {
        compose.onNodeWithText(message).assertIsDisplayed()
        compose.onNodeWithText("App updates").performClick()
        return compose.onNodeWithText(action).assertIsEnabled()
    }

    private fun recreateWindow(whileDetached: () -> Unit = {}) {
        compose.runOnIdle { attached.value = false }
        compose.onNodeWithText("App updates").assertDoesNotExist()
        compose.runOnUiThread(whileDetached)
        compose.runOnIdle { attached.value = true }
    }

    @Test
    fun downloadFailureDuringRecreationOffersAnotherDownload() {
        startDownload()
        recreateWindow { play.downloadFails() }
        checkUpdateAction("Download failed", "Retry download")
    }

    @Test
    fun downloadCancellationDuringRecreationReturnsQuietly() {
        startDownload()
        recreateWindow { play.userCancelsDownload() }
        checkUpdateAction("New version", "Update")
    }

    @Test
    fun installationFailureDuringRecreationOffersACheckAfterPlayAcceptedTheRestart() {
        startDownload()
        compose.runOnIdle { play.downloadCompletes() }
        compose.onNodeWithText("Install and restart").performClick()
        compose
            .onNode(
                hasText("Installing…") and
                    SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo),
            )
            .assertIsDisplayed()
            .assertHasNoClickAction()
        compose.runOnIdle { assertTrue(play.isInstallSplashScreenVisible) }
        recreateWindow { play.installFails() }
        checkUpdateAction("Install failed", "Retry check")
    }

    @Test
    fun recreatedWindowKeepsThePendingRestartAndShowsItsFailure() {
        val restart = TaskCompletionSource<Void>()
        val manager =
            object : AppUpdateManager by play {
                override fun completeUpdate(): Task<Void> = restart.task
            }
        startDownload(manager)
        compose.runOnIdle { play.downloadCompletes() }
        compose.onNodeWithText("Install and restart").performClick()
        recreateWindow()
        compose.onNodeWithText("Installing…").assertIsDisplayed()
        compose.runOnIdle {
            restart.setException(InstallException(InstallErrorCode.ERROR_INTERNAL_ERROR))
        }
        checkUpdateAction("Install failed", "Retry check").performClick()
        compose.onNodeWithText("Install and restart").assertIsEnabled()
    }

    @Test
    fun completionAfterDismissalOffersOneDirectRestart() {
        status.value = downloading
        render()
        compose.onNodeWithText("App updates").performClick()
        compose.onNodeWithText("Close").performClick()
        acceptRestart()
        compose.runOnIdle {
            assertNull(snackbar.currentSnackbarData)
            assertEquals(listOf(PlayRequest.Install), requests)
        }
        compose.onNodeWithText("Close").assertDoesNotExist()
        compose.runOnIdle { status.value = PlayUpdateStatus(delivery = PlayDelivery.InstallFailed) }
        compose.onNodeWithText("Install failed").assertIsDisplayed()
        actOnNotice("Google Play couldn’t install the update.")
        compose.onNodeWithText("Retry check").assertIsEnabled()
    }

    @Test
    fun lostPackageAfterRestartActionOffersRecoveryWithoutReopeningThePanel() {
        status.value = downloading
        render()
        acceptRestart()
        compose.runOnIdle {
            assertEquals(listOf(PlayRequest.Install), requests)
            status.value = PlayUpdateStatus(delivery = PlayDelivery.DownloadFailed)
        }
        compose.onNodeWithText("Download failed").assertIsDisplayed()
        compose.onNodeWithText("Close").assertDoesNotExist()
        actOnNotice("The download didn’t finish.")
        compose.onNodeWithText("Retry download").assertIsEnabled()
        compose.onNodeWithText("Close").performClick()
        compose.runOnIdle { assertNull(snackbar.currentSnackbarData) }
    }

    @Test
    fun checkFailureOffersRetryAndConfirmedLowStorageCanOpenSettings() {
        status.value = PlayUpdateStatus(PlayCheck.Failed)
        render()
        compose.onNodeWithText("App updates").performClick()
        compose.onNodeWithText("You are up to date").assertDoesNotExist()
        compose.onNodeWithText("Retry check").performClick()
        assertEquals(listOf(PlayRequest.Check, PlayRequest.Check), requests)
        compose.runOnIdle { status.value = PlayUpdateStatus(PlayCheck.Storage) }
        compose.onNodeWithText("Free up space").performClick()
        assertEquals(Settings.ACTION_INTERNAL_STORAGE_SETTINGS, launches.single().action)
    }

    @Test
    fun failedInstallationRequiresConfirmationThatTheDownloadStillExists() {
        status.value = PlayUpdateStatus(PlayCheck.Failed, 42, PlayDelivery.InstallFailed)
        render()
        compose.onNodeWithText("Install failed").assertIsDisplayed()
        compose.onNodeWithText("App updates").performClick()
        compose.onNodeWithText("Install and restart").assertDoesNotExist()
        compose.onNodeWithText("Retry check").performClick()
        assertEquals(listOf(PlayRequest.Check), requests)
        compose.runOnIdle { status.value = PlayUpdateStatus(delivery = PlayDelivery.Downloaded) }
        compose.onNodeWithText("Install and restart").assertIsEnabled()
    }

    @Test
    fun aStoreOnlyOfferIsVisibleButDoesNotInterruptSettings() {
        render()
        compose.runOnIdle { status.value = PlayUpdateStatus(PlayCheck.Store, versionCode = 42) }
        compose.onNodeWithText("New version").assertIsDisplayed()
        compose.runOnIdle { assertNull(snackbar.currentSnackbarData) }
        compose.onNodeWithText("App updates").performClick()
        compose.onNodeWithText("Open Google Play").assertIsEnabled()
        assertTrue(launches.isEmpty())
    }

    @Test
    fun failedRestartLookupShowsRecoveryWithoutRetryingOrRedirecting() {
        status.value = PlayUpdateStatus(delivery = PlayDelivery.Downloading)
        render()
        acceptRestart()
        compose.runOnIdle { status.value = PlayUpdateStatus(PlayCheck.Checking) }
        compose.runOnIdle {
            status.value =
                PlayUpdateStatus(PlayCheck.Store, versionCode = 42, request = PlayRequest.Install)
        }
        actOnNotice("Check Google Play to update Okou.")
        compose.onNodeWithText("Open Google Play").assertIsDisplayed().assertIsEnabled()
        assertEquals(listOf(PlayRequest.Install), requests)
        assertTrue(launches.isEmpty())
    }

    @Test
    fun reopeningAfterFailedConsentKeepsTheStoreActionUntilTapped() {
        status.value = PlayUpdateStatus(PlayCheck.Available, 42, PlayDelivery.StoreRequired)
        render()
        compose.onNodeWithText("App updates").performClick()
        compose.onNodeWithText("Open Google Play").assertIsEnabled()
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText("App updates").performClick()
        assertTrue(requests.isEmpty())
        assertTrue(launches.isEmpty())
        compose.onNodeWithText("Open Google Play").performClick()
        assertEquals(listing, launches.single().dataString)
    }

    @Test
    fun onlyTheExplicitStoreActionLeavesTheApp() {
        status.value = PlayUpdateStatus(PlayCheck.Store)
        render()
        compose.onNodeWithText("App updates").performClick()
        assertTrue(launches.isEmpty())
        compose.onNodeWithText("Open Google Play").performClick()
        val intent = launches.single()
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("com.android.vending", intent.`package`)
        assertEquals(listing, intent.dataString)
    }

    @Test
    fun requiredUpdateAllowsRetryAndKeepsTheBlockWhenTheStoreIsUnavailable() {
        storeAvailable = false
        browserAvailable = false
        status.value = PlayUpdateStatus(PlayCheck.Store)
        render(required = true)
        val update = compose.onNodeWithText("Open Google Play")
        update.performClick()
        compose.onNodeWithText("Couldn’t open a browser.").assertIsDisplayed()
        browserAvailable = true
        update.performClick()
        val intent = launches.single()
        assertNull(intent.`package`)
        assertEquals(listing, intent.dataString)
        compose.onNodeWithText("Update Okou to continue").assertIsDisplayed()
        update.assertIsDisplayed()
    }

    @Test
    fun twoWindowsSharePlayUpdateFailuresAndClosingSecondKeepsFirstObserving() {
        play.setUpdateAvailable(42)
        val flow = PlayUpdateFlow(play)
        val secondOpen = mutableStateOf(true)
        var secondStatus: PlayUpdateStatus? = null
        compose.setContent {
            val firstWindow = retainManagedRetainedValuesStore()
            LocalRetainedValuesStoreProvider(firstWindow) {
                PlayUpdateSession(false, flow) { current, request ->
                    PlayUpdateContent("ai.okou.android", "1.0.0", false, current, request) {
                        settings,
                        _,
                        _ ->
                        settings.feedback(snackbar)
                        settings.row()
                    }
                }
            }
            if (secondOpen.value) {
                val secondWindow = retainManagedRetainedValuesStore()
                LocalRetainedValuesStoreProvider(secondWindow) {
                    PlayUpdateSession(false, flow) { current, _ -> secondStatus = current }
                }
            }
        }
        compose.onNodeWithText("App updates").performClick()
        compose.onNodeWithText("Update").performClick()
        compose.runOnIdle {
            play.userAcceptsUpdate()
            play.downloadStarts()
        }
        compose.runOnIdle { assertEquals(PlayDelivery.Downloading, secondStatus?.step) }

        compose.runOnIdle { play.downloadFails() }
        compose.runOnIdle { assertEquals(PlayDelivery.DownloadFailed, secondStatus?.step) }
        compose.onNodeWithText("Retry download").assertIsEnabled().performClick()
        compose.runOnIdle {
            play.userAcceptsUpdate()
            play.downloadStarts()
        }
        compose.runOnIdle { secondOpen.value = false }
        compose.runOnIdle { play.downloadFails() }
        compose.onNodeWithText("Retry download").assertIsEnabled()
    }
}
