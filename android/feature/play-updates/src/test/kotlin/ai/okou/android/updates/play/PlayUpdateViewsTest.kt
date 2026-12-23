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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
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

    private val phase = mutableStateOf(PlayPhase.Available)
    private val requests = mutableListOf<PlayRequest>()
    private val snackbar = SnackbarHostState()

    private fun render(required: Boolean = false) {
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                PlayUpdateContent(
                    "ai.okou.android",
                    "1.0.0",
                    required,
                    PlayUpdateStatus(
                        phase.value,
                        if (phase.value == PlayPhase.Downloading) UpdateProgress(53, 100) else null,
                    ),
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
        compose.runOnIdle { phase.value = PlayPhase.Downloading }
        compose.onNodeWithText("Downloading · 53%").assertIsDisplayed().assertHasNoClickAction()
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText("53%").assertIsDisplayed()
        compose.onNodeWithText("App updates").performClick()
        compose.runOnIdle { phase.value = PlayPhase.DownloadFailed }
        compose.onNodeWithText("Retry download").assertIsEnabled().performClick()
        compose.runOnIdle { phase.value = PlayPhase.Downloaded }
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

    @Test
    fun completionAfterDismissalOffersOneDirectRestart() {
        phase.value = PlayPhase.Downloading
        render()
        compose.onNodeWithText("App updates").performClick()
        compose.onNodeWithText("Close").performClick()
        compose.runOnIdle { phase.value = PlayPhase.Downloaded }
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
        compose.runOnIdle { phase.value = PlayPhase.InstallFailed }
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
        phase.value = PlayPhase.Downloading
        render()
        compose.runOnIdle { phase.value = PlayPhase.Downloaded }
        compose.runOnIdle { checkNotNull(snackbar.currentSnackbarData).performAction() }
        compose.runOnIdle {
            assertEquals(listOf(PlayRequest.Install), requests)
            phase.value = PlayPhase.DownloadFailed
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
        phase.value = PlayPhase.CheckFailed
        render()
        compose.onNodeWithText("App updates").performClick()
        compose.onNodeWithText("You are up to date").assertDoesNotExist()
        compose.onNodeWithText("Retry check").performClick()
        assertEquals(listOf(PlayRequest.Check, PlayRequest.Check), requests)
        compose.runOnIdle { phase.value = PlayPhase.Storage }
        compose.onNodeWithText("Free up space").performClick()
        assertEquals(Settings.ACTION_INTERNAL_STORAGE_SETTINGS, launches.single().action)
    }

    @Test
    fun failedInstallationRequiresConfirmationThatTheDownloadStillExists() {
        phase.value = PlayPhase.InstallFailed
        render()
        compose.onNodeWithText("App updates").performClick()
        compose.onNodeWithText("Install and restart").assertDoesNotExist()
        compose.onNodeWithText("Retry check").performClick()
        assertEquals(listOf(PlayRequest.Check), requests)
        compose.runOnIdle { phase.value = PlayPhase.Downloaded }
        compose.onNodeWithText("Install and restart").assertIsEnabled()
    }

    @Test
    fun onlyTheExplicitStoreActionLeavesTheApp() {
        phase.value = PlayPhase.Store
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
        phase.value = PlayPhase.Store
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
