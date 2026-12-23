package ai.okou.android.updates.play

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
    private val requests = mutableListOf<Boolean>()

    private fun render(required: Boolean = false) {
        val snackbar = SnackbarHostState()
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                PlayUpdateContent(
                    "ai.okou.android",
                    "1.0.0",
                    required,
                    phase.value,
                    if (phase.value == PlayPhase.Downloading) 53 else null,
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
        assertEquals(listOf(false), requests)
        compose.onNodeWithText("Update").performClick()
        assertEquals(listOf(false, true), requests)
        compose.runOnIdle { phase.value = PlayPhase.Downloading }
        compose.onNodeWithText("Downloading · 53%").assertIsDisplayed().assertHasNoClickAction()
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText("53%").assertIsDisplayed()
        compose.onNodeWithText("App updates").performClick()
        compose.runOnIdle { phase.value = PlayPhase.DownloadFailed }
        compose.onNodeWithText("Retry download").assertIsEnabled().performClick()
        compose.runOnIdle { phase.value = PlayPhase.Downloaded }
        compose.onNodeWithText("Install and restart").assertIsEnabled().performClick()
        assertEquals(listOf(false, true, true, true), requests)
        assertTrue(launches.isEmpty())
    }

    @Test
    fun checkFailureOffersRetryAndConfirmedLowStorageCanOpenSettings() {
        phase.value = PlayPhase.CheckFailed
        render()
        compose.onNodeWithText("App updates").performClick()
        compose.onNodeWithText("You are up to date").assertDoesNotExist()
        compose.onNodeWithText("Retry check").performClick()
        assertEquals(listOf(false, false), requests)
        compose.runOnIdle { phase.value = PlayPhase.Storage }
        compose.onNodeWithText("Free up space").performClick()
        assertEquals(Settings.ACTION_INTERNAL_STORAGE_SETTINGS, launches.single().action)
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
