package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.SettingsApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.openChatListSettings
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class FeatureSwitchApplication : TestOkouApplication() {
    internal val transport = ChatListApiFixture()
    internal val fixture =
        SettingsApiFixture(transport).apply {
            enabledFeatureSwitches = listOf("_debug", "remoteDevices")
        }

    override fun onCreate() {
        chatService = transport.service
        recoveryService = transport.service
        super.onCreate()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = FeatureSwitchApplication::class,
)
class FeatureSwitchPageTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app
        get() = compose.activity.application as FeatureSwitchApplication

    @After
    fun close() {
        val application = app
        compose.activityRule.scenario.close()
        application.transport.close()
        InstrumentationRegistry.getInstrumentation().resetInTouchMode()
    }

    private fun open(keyboard: Boolean = false) {
        if (keyboard) {
            InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
            compose.activityRule.scenario.recreate()
        }
        fun activate(text: String) {
            val row = compose.onNodeWithText(text).performScrollTo()
            if (keyboard) {
                row.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
                row.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            } else row.performClick()
        }
        compose.waitUntilExactlyOneExists(hasContentDescription("Settings"), 10_000)
        compose.openChatListSettings()
        compose.waitUntilExactlyOneExists(hasText("Developer options"), 10_000)
        activate("Developer options")
        compose.waitUntilExactlyOneExists(hasText("Build commit"), 10_000)
        activate("Feature switches")
        compose.waitUntilExactlyOneExists(hasText("futureFeature"), 10_000)
    }

    @Test
    fun searchFiltersDynamicCatalogAndResetCancellationKeepsServerSettings() {
        open(keyboard = true)
        compose.onNodeWithContentDescription("Search feature switches").performTextInput("future")
        compose.onNodeWithText("futureFeature").assertExists()
        compose.onNodeWithText("_debug").assertDoesNotExist()
        compose.onNodeWithContentDescription("Clear search").performClick()
        compose.onNodeWithContentDescription("Search feature switches").assertIsFocused()
        compose.onNodeWithText("_debug").assertExists()
        compose.onNodeWithText("Maintainer: All maintainers").performScrollTo().performClick()
        compose.onNodeWithText("liangyou@okou.ai").performClick()
        compose.onNodeWithText("_debug").assertDoesNotExist()
        compose.onNodeWithText("futureFeature").assertExists()
        compose.onNodeWithContentDescription("More actions").performClick()
        compose.onNodeWithText("Reset all").performClick()
        compose.onNodeWithText("Reset all feature switches?").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(0, app.fixture.featureResets.get())
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Build commit").assertExists()
        compose.onNodeWithText("Push diagnostics").assertExists()
        compose.waitUntilExactlyOneExists(hasText("Feature switches") and isFocused(), 10_000)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilExactlyOneExists(hasText("Developer options") and isFocused(), 10_000)
    }

    @Test
    fun failedSaveShowsTheSettingsSnackbarAndRestoresBothControls() {
        open()
        app.fixture.featureWriteStatus = 503
        val row = compose.onNodeWithText("futureFeature").performScrollTo()
        row.assertIsOff().performClick()
        compose.waitUntilExactlyOneExists(
            hasText("Couldn’t confirm the feature switch changes."),
            5_000,
        )
        row.assertIsOff().assertIsEnabled()

        compose.onNodeWithContentDescription("More actions").performClick()
        compose.onNodeWithText("Reset all").assertIsEnabled()
        assertEquals(listOf(mapOf("futureFeature" to true)), app.fixture.featureWrites.toList())
    }

    @Test
    fun debugDisableRequiresConfirmationThenLeavesBothDeveloperDestinations() {
        open()
        compose.onNodeWithText("_debug").performScrollTo().performClick()
        compose.onNodeWithText("Turn off Developer options?").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(emptyList<Map<String, Boolean>>(), app.fixture.featureWrites.toList())
        compose.onNodeWithText("_debug").performScrollTo().performClick()
        compose.onNodeWithText("Turn off", substring = false).performClick()
        compose.waitUntilExactlyOneExists(hasText("Default model"), 10_000)
        compose.onNodeWithText("Developer options").assertDoesNotExist()
        assertEquals(listOf(mapOf("_debug" to false)), app.fixture.featureWrites.toList())
    }
}
