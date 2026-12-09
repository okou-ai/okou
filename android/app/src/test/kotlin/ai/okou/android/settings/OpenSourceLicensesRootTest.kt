package ai.okou.android.settings

import ai.okou.android.FreshWorkspaceAccessApplication
import ai.okou.android.MainActivity
import ai.okou.android.PendingWorkspaceApplication
import ai.okou.android.R
import ai.okou.android.UnscopedSettingsColdStartApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.SessionStage
import android.os.Looper
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = UnscopedSettingsColdStartApplication::class,
)
class OpenSourceLicensesRootTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @After
    fun close() {
        val app = compose.activity.application as PendingWorkspaceApplication
        try {
            compose.activityRule.scenario.close()
        } finally {
            runBlocking { app.chatCache.close() }
        }
    }

    @Test
    fun opensThePackagedReaderAfterStartupFailureAndRestoresBothKeyboardAnchors() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            val session = compose.runOnIdle {
                val app = compose.activity.application as PendingWorkspaceApplication
                app.authorizationResponse.completeExceptionally(
                    ApiFailure.Http(400, "BAD_REQUEST", null, null),
                )
                ViewModelProvider(compose.activity)[SessionModel::class.java]
            }
            compose.waitUntil(10_000) {
                val state = session.uiState.value
                state.stage == SessionStage.Unavailable &&
                    state.opening is OpeningWorkspace.CheckingAccess
            }
            assertNull(PackagedOpenSourceLicenses.cached)
            compose.onNodeWithContentDescription("Settings").performClick()
            val label = compose.activity.getString(R.string.settings_open_source_licenses)
            val entry = compose.onNodeWithText(label).performScrollTo().assertIsEnabled()
            entry.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            val entryBounds = entry.assertIsFocused().getUnclippedBoundsInRoot()
            assertNull(PackagedOpenSourceLicenses.cached)
            entry.performKeyInput { pressKey(Key.Enter) }

            val search = awaitSearch()
            search.performTextReplacement("no installed library matches this")
            compose.onNodeWithText("No matching licenses").assertIsDisplayed()
            search.performTextReplacement("org.commonmark:commonmark")
            val library = compose.onNodeWithText("CommonMark")
            library.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            val libraryBounds = library.assertIsFocused().getUnclippedBoundsInRoot()
            library.performKeyInput { pressKey(Key.Enter) }
            compose.onNodeWithText("License text").performScrollTo().assertIsDisplayed()
            assertTrue(
                compose
                    .onAllNodesWithText("Copyright (c) 2015, Atlassian Pty Ltd", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty(),
            )

            compose.onNodeWithContentDescription("Back").performClick()
            search.assertTextContains("org.commonmark:commonmark")
            compose.waitUntilExactlyOneExists(hasText("CommonMark") and isFocused(), 10_000)
            assertEquals(libraryBounds, library.getUnclippedBoundsInRoot())
            compose.onNodeWithContentDescription("Back").performClick()
            entry.assertIsFocused().assertIsDisplayed()
            assertEquals(entryBounds, entry.getUnclippedBoundsInRoot())
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    @Config(application = FreshWorkspaceAccessApplication::class)
    fun recreatesTheSelectedLibraryAndStillReturnsToTheFilteredList() {
        val session = compose.runOnIdle {
            val app = compose.activity.application as PendingWorkspaceApplication
            app.authorizationResponse.complete(Unit)
            app.organizationResponse.complete(Unit)
            app.preferencesResponse.complete(Unit)
            ViewModelProvider(compose.activity)[SessionModel::class.java]
        }
        compose.waitUntil(10_000) { session.uiState.value.stage == SessionStage.Ready }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Open source licenses").performScrollTo().performClick()
        awaitSearch().performTextReplacement("org.commonmark:commonmark")
        compose.onNodeWithText("CommonMark").performClick()
        compose.onNodeWithText("License text").assertExists()

        compose.activityRule.scenario.recreate()
        compose.waitUntilExactlyOneExists(hasText("License text"), 10_000)
        compose.onNodeWithText("CommonMark").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        awaitSearch().assertTextContains("org.commonmark:commonmark")
        compose.onNodeWithText("CommonMark").assertIsDisplayed()
    }

    private fun awaitSearch(): SemanticsNodeInteraction {
        val label = compose.activity.getString(R.string.settings_licenses_search)
        compose.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(hasContentDescription(label)).fetchSemanticsNodes().isNotEmpty()
        }
        return compose.onNodeWithContentDescription(label)
    }
}
