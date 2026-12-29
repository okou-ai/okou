package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R as SettingsR
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@OptIn(ExperimentalTestApi::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = UnscopedSettingsColdStartApplication::class,
)
internal class OpenSourceLicensesRootTest : MainActivityFixture() {

    @Before fun resetLicenseCache(): Unit = PackagedOpenSourceLicenses.setCachedForTest(null)

    @After
    fun close() {
        val app = compose.activity.application as PendingWorkspaceApplication
        try {
            compose.activityRule.scenario.close()
        } finally {
            try {
                PackagedOpenSourceLicenses.setCachedForTest(null)
            } finally {
                runBlocking { app.chatCache.close() }
            }
        }
    }

    @Test
    @KeyboardInput
    fun opensThePackagedReaderAfterStartupFailureAndRestoresBothKeyboardAnchors() {
        val session = compose.runOnIdle {
            val app = compose.activity.application as PendingWorkspaceApplication
            val failure = ApiFailure.Http(400, "BAD_REQUEST", null, null)
            app.authorizationResponse.completeExceptionally(failure)
            compose.activity.sessionModel()
        }
        waitIdle {
            val state = session.uiState.value
            state.stage == SessionStage.Unavailable &&
                state.opening is OpeningWorkspace.CheckingAccess
        }
        assertNull(PackagedOpenSourceLicenses.cached)
        compose.openChatListSettings()
        val label = compose.activity.getString(SettingsR.string.settings_open_source_licenses)
        val entry = text(label).performScrollTo().assertIsEnabled().requestFocus()
        val entryBounds = entry.assertIsFocused().bounds()
        assertNull(PackagedOpenSourceLicenses.cached)
        entry.press(Key.Enter)

        val search = awaitSearch()
        search.performTextReplacement("no installed library matches this")
        assertDisplayed("No matching licenses")
        desc(compose.activity.getString(UiR.string.chat_search_clear)).performClick()
        assertMissing("No matching licenses")
        search.performTextReplacement("org.commonmark:commonmark")
        val library = text("CommonMark").requestFocus()
        val libraryBounds = library.assertIsFocused().bounds()
        library.press(Key.Enter)
        text("License text").scrollAndAssertDisplayed()
        assertTrue(hasAny(hasText("Copyright (c) 2015, Atlassian Pty Ltd", substring = true)))
        val android = shadowOf(compose.activity.application as PendingWorkspaceApplication)
        android.checkActivities(true)
        try {
            text(compose.activity.getString(SettingsR.string.settings_license_website))
                .scrollAndClick()
            waitExists(hasText(compose.activity.getString(UiR.string.browser_unavailable)))
        } finally {
            android.checkActivities(false)
        }

        clickBackAndExpect { search.assertTextContains("org.commonmark:commonmark") }
        waitExists(hasText("CommonMark") and isFocused())
        assertEquals(libraryBounds, library.bounds())
        clickBackAndExpect { entry.assertIsFocused().assertIsDisplayed() }
        assertEquals(entryBounds, entry.bounds())
    }

    private fun SemanticsNodeInteraction.requestFocus(): SemanticsNodeInteraction {
        performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        return this
    }

    private fun awaitSearch(): SemanticsNodeInteraction {
        val label = compose.activity.getString(SettingsR.string.settings_licenses_search)
        waitMainNode(hasContentDescription(label) and isEnabled())
        return desc(label)
    }
}
