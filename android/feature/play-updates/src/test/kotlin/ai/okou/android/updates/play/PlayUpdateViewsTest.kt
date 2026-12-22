package ai.okou.android.updates.play

import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    @Test
    fun settingsOpensTheStoreListingDirectly() {
        val snackbar = SnackbarHostState()
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                PlayUpdateSettings("ai.okou.android", snackbar)
            }
        }
        compose.onNodeWithText("App updates").performClick()
        val intent = launches.single()
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("com.android.vending", intent.`package`)
        assertEquals(listing, intent.dataString)
    }

    @Test
    fun requiredUpdateAllowsRetryAndKeepsTheBlockWhenTheStoreIsUnavailable() {
        storeAvailable = false
        browserAvailable = false
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                RequiredPlayUpdate("ai.okou.android", "1.0.0")
            }
        }
        val update = compose.onNodeWithText("Update")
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
