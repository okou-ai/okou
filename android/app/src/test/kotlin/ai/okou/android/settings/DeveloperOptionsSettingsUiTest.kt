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
import ai.okou.android.state.WorkspaceNavigation
import ai.okou.android.state.rememberWorkspaceNavigation
import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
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

    @After
    fun closeTransport() {
        val app = compose.activity.application as DeveloperOptionsApplication
        compose.activityRule.scenario.close()
        app.transport.close()
    }

    @Test
    fun debugSwitchDisabledHidesDeveloperOptionsInSettings() {
        val app = compose.activity.application as DeveloperOptionsApplication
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
        val app = compose.activity.application as DeveloperOptionsApplication
        val commitSha =
            app.assets.open("build_commit_sha.txt").bufferedReader().use { it.readLine() }
        app.settings.enabledFeatureSwitches = listOf("_debug")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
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
        } finally {
            instrumentation.resetInTouchMode()
        }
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
    fun savedWorkspaceNavigationRestoresDeveloperOptionsDestination() {
        val restoration = StateRestorationTester(compose)
        val expected = WorkspaceNavigation(settings = SettingsDestination.DeveloperOptions)
        var observed = WorkspaceNavigation()
        restoration.setContent {
            var navigation by rememberWorkspaceNavigation()
            SideEffect { observed = navigation }
            Button(onClick = { navigation = expected }) { Text("Open developer options") }
        }

        compose.onNodeWithText("Open developer options").performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertEquals(expected, observed) }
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

        val layouts = mutableListOf<TextLayoutResult>()
        compose
            .onNodeWithText(sampleSha, useUnmergedTree = true)
            .assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { action ->
                assertTrue(action(layouts))
            }
        val shaLayout = layouts.single()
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
