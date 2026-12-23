package ai.okou.android.updates.play

import ai.okou.android.UpdateProgress
import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.retain.LocalRetainedValuesStoreProvider
import androidx.compose.runtime.retain.retainManagedRetainedValuesStore
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.testing.FakeAppUpdateManager
import com.google.android.play.core.install.InstallException
import com.google.android.play.core.install.model.InstallErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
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

    private fun render(required: Boolean = false) {
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                PlayUpdateContent(
                    "ai.okou.android",
                    "1.0.0",
                    required,
                    status.value,
                    { requests += it },
                ) { settings, _, _ ->
                    settings(snackbar)
                }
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
        compose.runOnIdle {
            status.value =
                PlayUpdateStatus(
                    delivery = PlayDelivery.Downloading,
                    progress = UpdateProgress(53, 100),
                )
        }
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
        assertEquals(
            listOf(
                PlayRequest.Check,
                PlayRequest.Download,
                PlayRequest.Download,
                PlayRequest.Install,
            ),
            requests,
        )
        assertTrue(launches.isEmpty())
    }

    private val attached = mutableStateOf(true)

    private fun startDownload(play: FakeAppUpdateManager, manager: AppUpdateManager = play) {
        play.setUpdateAvailable(42)
        compose.setContent {
            val window = retainManagedRetainedValuesStore()
            if (attached.value) {
                LocalRetainedValuesStoreProvider(window) {
                    PlayUpdateSession(false, { manager }) { current, request ->
                        PlayUpdateContent("ai.okou.android", "1.0.0", false, current, request) {
                            settings,
                            _,
                            _ ->
                            settings(snackbar)
                        }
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

    private fun recreateWindow(whileDetached: () -> Unit = {}) {
        compose.runOnIdle { attached.value = false }
        compose.onNodeWithText("App updates").assertDoesNotExist()
        compose.runOnUiThread(whileDetached)
        compose.runOnIdle { attached.value = true }
    }

    @Test
    fun downloadFailureDuringRecreationOffersAnotherDownload() {
        val play = FakeAppUpdateManager(ApplicationProvider.getApplicationContext())
        startDownload(play)
        recreateWindow { play.downloadFails() }
        compose.onNodeWithText("Download failed").assertIsDisplayed()
        compose.onNodeWithText("App updates").performClick()
        compose.onNodeWithText("Retry download").assertIsEnabled()
    }

    @Test
    fun downloadCancellationDuringRecreationReturnsQuietly() {
        val play = FakeAppUpdateManager(ApplicationProvider.getApplicationContext())
        startDownload(play)
        recreateWindow { play.userCancelsDownload() }
        compose.onNodeWithText("New version").assertIsDisplayed()
        compose.onNodeWithText("App updates").performClick()
        compose.onNodeWithText("Update").assertIsEnabled()
    }

    @Test
    fun installationFailureDuringRecreationOffersACheckAfterPlayAcceptedTheRestart() {
        val play = FakeAppUpdateManager(ApplicationProvider.getApplicationContext())
        startDownload(play)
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
        compose.onNodeWithText("Install failed").assertIsDisplayed()
        compose.onNodeWithText("App updates").performClick()
        compose.onNodeWithText("Retry check").assertIsEnabled()
    }

    @Test
    fun recreatedWindowKeepsThePendingRestartAndShowsItsFailure() {
        val play = FakeAppUpdateManager(ApplicationProvider.getApplicationContext())
        val restart = TaskCompletionSource<Void>()
        val manager =
            object : AppUpdateManager by play {
                override fun completeUpdate(): Task<Void> = restart.task
            }
        startDownload(play, manager)
        compose.runOnIdle { play.downloadCompletes() }
        compose.onNodeWithText("Install and restart").performClick()
        recreateWindow()
        compose.onNodeWithText("Installing…").assertIsDisplayed()
        compose.runOnIdle {
            restart.setException(InstallException(InstallErrorCode.ERROR_INTERNAL_ERROR))
        }
        compose.onNodeWithText("Install failed").assertIsDisplayed()
        compose.onNodeWithText("App updates").performClick()
        compose.onNodeWithText("Retry check").assertIsEnabled().performClick()
        compose.onNodeWithText("Install and restart").assertIsEnabled()
    }

    @Test
    fun completionAfterDismissalOffersOneDirectRestart() {
        status.value =
            PlayUpdateStatus(
                delivery = PlayDelivery.Downloading,
                progress = UpdateProgress(53, 100),
            )
        render()
        compose.onNodeWithText("App updates").performClick()
        compose.onNodeWithText("Close").performClick()
        compose.runOnIdle { status.value = PlayUpdateStatus(delivery = PlayDelivery.Downloaded) }
        compose.runOnIdle {
            val notice = checkNotNull(snackbar.currentSnackbarData)
            assertEquals("Install and restart", notice.visuals.actionLabel)
            notice.performAction()
        }
        compose.runOnIdle {
            assertNull(snackbar.currentSnackbarData)
            assertEquals(listOf(PlayRequest.Install), requests)
        }
        compose.onNodeWithText("Close").assertDoesNotExist()
        compose.runOnIdle { status.value = PlayUpdateStatus(delivery = PlayDelivery.InstallFailed) }
        compose.onNodeWithText("Install failed").assertIsDisplayed()
        compose.runOnIdle {
            val error = checkNotNull(snackbar.currentSnackbarData)
            assertEquals("Google Play couldn’t install the update.", error.visuals.message)
            error.performAction()
        }
        compose.onNodeWithText("Retry check").assertIsEnabled()
    }

    @Test
    fun lostPackageAfterRestartActionOffersRecoveryWithoutReopeningThePanel() {
        status.value =
            PlayUpdateStatus(
                delivery = PlayDelivery.Downloading,
                progress = UpdateProgress(53, 100),
            )
        render()
        compose.runOnIdle { status.value = PlayUpdateStatus(delivery = PlayDelivery.Downloaded) }
        compose.runOnIdle { checkNotNull(snackbar.currentSnackbarData).performAction() }
        compose.runOnIdle {
            assertEquals(listOf(PlayRequest.Install), requests)
            status.value = PlayUpdateStatus(delivery = PlayDelivery.DownloadFailed)
        }
        compose.onNodeWithText("Download failed").assertIsDisplayed()
        compose.onNodeWithText("Close").assertDoesNotExist()
        compose.runOnIdle {
            val error = checkNotNull(snackbar.currentSnackbarData)
            assertEquals("The download didn’t finish.", error.visuals.message)
            error.performAction()
        }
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
        compose.runOnIdle { status.value = PlayUpdateStatus(delivery = PlayDelivery.Downloaded) }
        compose.runOnIdle { checkNotNull(snackbar.currentSnackbarData).performAction() }
        compose.runOnIdle { status.value = PlayUpdateStatus(PlayCheck.Checking) }
        compose.runOnIdle {
            status.value =
                PlayUpdateStatus(PlayCheck.Store, versionCode = 42, request = PlayRequest.Install)
        }
        compose.runOnIdle {
            val notice = checkNotNull(snackbar.currentSnackbarData)
            assertEquals("Check Google Play to update Okou.", notice.visuals.message)
            notice.performAction()
        }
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
}
