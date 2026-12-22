package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.OkouTheme
import ai.okou.android.SettingsApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.auth.SessionModel
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.openChatListSettings
import ai.okou.android.state.SettingsDestination
import ai.okou.android.textLayoutResult
import ai.okou.android.withKeyboardInput
import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

class DeveloperOptionsApplication : TestOkouApplication() {
    internal val transport = ChatListApiFixture()
    internal val settings = SettingsApiFixture(transport)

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
    application = DeveloperOptionsApplication::class,
)
class DeveloperOptionsSettingsUiTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app
        get() = compose.activity.application as DeveloperOptionsApplication

    @After
    fun closeTransport() {
        val application = app
        try {
            compose.activityRule.scenario.close()
        } finally {
            application.transport.close()
        }
    }

    @Test
    fun debugSwitchDisabledHidesDeveloperOptionsInSettings() {
        app.settings.enabledFeatureSwitches = emptyList()
        compose.waitUntilExactlyOneExists(hasContentDescription("Settings"), 10_000)
        compose.openChatListSettings()
        val model = compose.runOnIdle {
            checkNotNull(
                    ViewModelProvider(compose.activity)[SessionModel::class.java]
                        .uiState
                        .value
                        .ready,
                )
                .settings
        }
        compose.waitUntil("Feature switch read settles as disabled", 10_000) {
            // The cache read resumes on Android's main looper, outside the Compose test clock.
            shadowOf(Looper.getMainLooper()).idle()
            app.settings.featureSwitchReads.get() > 0 &&
                model.uiState.value.conversationOptions.value?.debug == false
        }
        compose.waitForIdle()
        compose
            .onNodeWithText(app.getString(SettingsR.string.settings_developer_options))
            .assertDoesNotExist()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun debugSwitchEnabledOpensDeveloperOptionsRestoresFocusAndExitsWhenRevoked() {
        val commitSha =
            app.assets.open("build_commit_sha.txt").bufferedReader().use { it.readLine() }
        app.settings.enabledFeatureSwitches = listOf("_debug")
        compose.withKeyboardInput {
            compose.waitUntilExactlyOneExists(hasContentDescription("Settings"), 10_000)
            compose.openChatListSettings()
            val model = compose.runOnIdle {
                checkNotNull(
                        ViewModelProvider(compose.activity)[SessionModel::class.java]
                            .uiState
                            .value
                            .ready,
                    )
                    .settings
            }
            compose.waitUntil("Debug option read enables Developer options", 10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.uiState.value.conversationOptions.value?.debug == true
            }
            val developerRow = hasText(app.getString(SettingsR.string.settings_developer_options))
            compose.waitUntilExactlyOneExists(developerRow, 10_000)

            val entry = compose.onNode(developerRow).performScrollTo()
            entry.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            entry.assertIsFocused().performKeyInput { pressKey(Key.Enter) }

            compose.waitUntilExactlyOneExists(
                hasText(app.getString(SettingsR.string.settings_developer_build_commit)),
                10_000,
            )
            compose.onNodeWithText(commitSha).assertIsDisplayed()
            compose.onNodeWithText("Push diagnostics").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Registration result").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Push handling").performScrollTo().assertIsDisplayed()

            compose.onNodeWithContentDescription("Back").performClick()
            compose.waitUntilExactlyOneExists(developerRow and isFocused(), 10_000)

            compose.onNode(developerRow).assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            compose.waitUntilExactlyOneExists(hasText(commitSha), 10_000)

            app.settings.enabledFeatureSwitches = emptyList()
            compose.runOnIdle {
                model.visible(null)
                model.visible(SettingsDestination.DeveloperOptions)
            }
            compose.waitUntil("Revoked debug switch refreshes to disabled", 10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.uiState.value.conversationOptions.value?.debug == false
            }

            compose.waitUntilExactlyOneExists(
                hasText(app.getString(SettingsR.string.settings_default_model)),
                10_000,
            )
            compose.onNode(developerRow).assertDoesNotExist()
            compose.onNodeWithText(commitSha).assertDoesNotExist()
        }
    }

    @Test
    fun searchFiltersDynamicCatalogAndResetCancellationKeepsServerSettings() {
        app.settings.enabledFeatureSwitches = listOf("_debug", "remoteDevices")
        compose.withKeyboardInput {
            openFeatureSwitches(keyboard = true)
            compose
                .onNodeWithContentDescription("Search feature switches")
                .performTextInput("future")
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
            assertEquals(0, app.settings.featureResets.get())
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithText("Build commit").assertExists()
            compose.onNodeWithText("Push diagnostics").assertExists()
            compose.waitUntilExactlyOneExists(hasText("Feature switches") and isFocused(), 10_000)
            compose.onNodeWithContentDescription("Back").performClick()
            compose.waitUntilExactlyOneExists(hasText("Developer options") and isFocused(), 10_000)
        }
    }

    @Test
    fun failedSaveShowsTheSettingsSnackbarAndRestoresBothControls() {
        app.settings.enabledFeatureSwitches = listOf("_debug", "remoteDevices")
        openFeatureSwitches()
        app.settings.featureWriteStatus = 503
        val row = compose.onNodeWithText("futureFeature").performScrollTo()
        row.assertIsOff().performClick()
        compose.waitUntilExactlyOneExists(
            hasText("Couldn’t confirm the feature switch changes."),
            5_000,
        )
        row.assertIsOff().assertIsEnabled()

        compose.onNodeWithContentDescription("More actions").performClick()
        compose.onNodeWithText("Reset all").assertIsEnabled()
        assertEquals(listOf(mapOf("futureFeature" to true)), app.settings.featureWrites.toList())
    }

    @Test
    fun debugDisableRequiresConfirmationThenLeavesBothDeveloperDestinations() {
        app.settings.enabledFeatureSwitches = listOf("_debug", "remoteDevices")
        openFeatureSwitches()
        compose.onNodeWithText("_debug").performScrollTo().performClick()
        compose.onNodeWithText("Turn off Developer options?").assertIsDisplayed()
        compose
            .onNodeWithText(
                "Developer options will disappear from Settings. You can’t turn them back on in the app.",
            )
            .assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(emptyList<Map<String, Boolean>>(), app.settings.featureWrites.toList())
        compose.onNodeWithText("_debug").performScrollTo().performClick()
        compose.onNodeWithText("Turn off", substring = false).performClick()
        compose.waitUntilExactlyOneExists(hasText("Default model"), 10_000)
        compose.onNodeWithText("Developer options").assertDoesNotExist()
        assertEquals(listOf(mapOf("_debug" to false)), app.settings.featureWrites.toList())
    }

    private fun openFeatureSwitches(keyboard: Boolean = false) {
        fun activate(text: String) {
            val row = compose.onNodeWithText(text).performScrollTo()
            if (keyboard) {
                row.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
                row.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            } else {
                row.performClick()
            }
        }
        compose.waitUntilExactlyOneExists(hasContentDescription("Settings"), 10_000)
        compose.openChatListSettings()
        compose.waitUntilExactlyOneExists(hasText("Developer options"), 10_000)
        activate("Developer options")
        compose.waitUntilExactlyOneExists(hasText("Build commit"), 10_000)
        activate("Feature switches")
        compose.waitUntilExactlyOneExists(hasText("futureFeature"), 10_000)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h640dp", application = TestOkouApplication::class)
class DeveloperOptionsPageTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun buildCommitRowRequestsCustomTabsAndShowsTheSettingsSnackbarOnFailure() {
        val sampleSha = "0123456789abcdef0123456789abcdef01234567"
        val opened = mutableListOf<Intent>()
        var failure: RuntimeException? = null
        val snackbar = SnackbarHostState()
        compose.setContent {
            val context = LocalContext.current
            val launcher =
                remember(context) {
                    object : ContextWrapper(context) {
                        override fun startActivity(intent: Intent, options: Bundle?) {
                            failure?.let { throw it }
                            opened += intent
                        }
                    }
                }
            CompositionLocalProvider(LocalContext provides launcher) {
                OkouTheme {
                    Box(Modifier.fillMaxSize()) {
                        DeveloperOptionsPage(snackbar, commitSha = sampleSha)
                        WorkspaceFeedbackHost(snackbar, Modifier.align(Alignment.BottomCenter))
                    }
                }
            }
        }

        compose.onNodeWithText("Build commit").assertIsDisplayed().performClick()
        val intent = opened.single()
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("https://github.com/okou-ai/okou/commit/$sampleSha", intent.dataString)
        assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
        assertNull(intent.`package`)

        compose.runOnIdle { failure = ActivityNotFoundException("No browser") }
        compose.onNodeWithText("Build commit").performClick()
        compose.onNodeWithText("Couldn’t open a browser.").assertIsDisplayed()
        compose.onNodeWithText("Build commit").assertIsDisplayed()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun buildCommitShaWrapsWithoutClippingAt320dpAnd200PercentFontScale() {
        val sampleSha = "0123456789abcdef0123456789abcdef01234567"
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2f)) {
                OkouTheme {
                    Box(Modifier.width(320.dp)) {
                        DeveloperOptionsPage(
                            remember { SnackbarHostState() },
                            commitSha = sampleSha,
                        )
                    }
                }
            }
        }

        val shaLayout =
            compose
                .onNodeWithText(sampleSha, useUnmergedTree = true)
                .assertIsDisplayed()
                .textLayoutResult()
        assertEquals(sampleSha, shaLayout.layoutInput.text.text)
        assertTrue(
            "Expected 40-char commit SHA to wrap across multiple lines at 320dp / 200% font scale " +
                "(lines=${shaLayout.lineCount})",
            shaLayout.lineCount > 1,
        )
        assertFalse(
            "Commit SHA should wrap rather than clip or ellipsize at 320dp / 200% font scale " +
                "(lines=${shaLayout.lineCount}, size=${shaLayout.size}, " +
                "overflowW=${shaLayout.didOverflowWidth}, overflowH=${shaLayout.didOverflowHeight})",
            shaLayout.hasVisualOverflow,
        )
    }
}
