package ai.okou.android.settings

import ai.okou.android.FreshWorkspaceAccessApplication
import ai.okou.android.MainActivityFixture
import ai.okou.android.PendingWorkspaceApplication
import ai.okou.android.UnscopedSettingsColdStartApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.SessionStage
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.openChatListSettings
import ai.okou.android.textLayoutResult
import ai.okou.android.waitMainIdle
import ai.okou.android.withKeyboardInput
import ai.okou.android.withTestFontScale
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
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = UnscopedSettingsColdStartApplication::class,
)
internal class OpenSourceLicensesRootTest : MainActivityFixture() {

    @Before
    fun resetLicenseCache() {
        PackagedOpenSourceLicenses.setCachedForTest(null)
    }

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
    fun opensThePackagedReaderAfterStartupFailureAndRestoresBothKeyboardAnchors() {
        compose.withKeyboardInput {
            val session = compose.runOnIdle {
                val app = compose.activity.application as PendingWorkspaceApplication
                app.authorizationResponse.completeExceptionally(
                    ApiFailure.Http(400, "BAD_REQUEST", null, null),
                )
                ViewModelProvider(compose.activity)[SessionModel::class.java]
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
            val entryBounds = entry.assertIsFocused().getUnclippedBoundsInRoot()
            assertNull(PackagedOpenSourceLicenses.cached)
            entry.performKeyInput { pressKey(Key.Enter) }

            val search = awaitSearch()
            search.performTextReplacement("no installed library matches this")
            text("No matching licenses").assertIsDisplayed()
            desc(compose.activity.getString(UiR.string.chat_search_clear)).performClick()
            text("No matching licenses").assertDoesNotExist()
            search.performTextReplacement("org.commonmark:commonmark")
            val library = text("CommonMark").requestFocus()
            val libraryBounds = library.assertIsFocused().getUnclippedBoundsInRoot()
            library.performKeyInput { pressKey(Key.Enter) }
            text("License text").performScrollTo().assertIsDisplayed()
            assertTrue(
                compose
                    .onAllNodesWithText("Copyright (c) 2015, Atlassian Pty Ltd", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty(),
            )
            val app = compose.activity.application as PendingWorkspaceApplication
            val android = shadowOf(app)
            android.checkActivities(true)
            try {
                text(compose.activity.getString(SettingsR.string.settings_license_website))
                    .performScrollTo()
                    .performClick()
                compose.waitUntilExactlyOneExists(
                    hasText(compose.activity.getString(UiR.string.browser_unavailable)),
                    10_000,
                )
            } finally {
                android.checkActivities(false)
            }

            desc("Back").performClick()
            search.assertTextContains("org.commonmark:commonmark")
            waitExists(hasText("CommonMark") and isFocused())
            assertEquals(libraryBounds, library.getUnclippedBoundsInRoot())
            desc("Back").performClick()
            entry.assertIsFocused().assertIsDisplayed()
            assertEquals(entryBounds, entry.getUnclippedBoundsInRoot())
        }
    }

    @Test
    @Config(
        qualifiers = "en-rUS-w320dp-h800dp",
        application = FreshWorkspaceAccessApplication::class,
    )
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun wrapsTitlesAtLargeTextAndRecreatesTheSelectedLibrary() =
        withTestFontScale(2f, recreate = { compose.activityRule.scenario.recreate() }) {
            val configuration = compose.activity.resources.configuration
            assertEquals(320, configuration.screenWidthDp)
            assertEquals(2f, configuration.fontScale)
            val search = openReadyWorkspaceLicenses()
            assertTitleWraps("Open source licenses")
            val searchBounds = search.getUnclippedBoundsInRoot()
            val pageBounds = compose.onRoot().getUnclippedBoundsInRoot()
            assertEquals(16.dp, searchBounds.left - pageBounds.left)
            assertEquals(16.dp, pageBounds.right - searchBounds.right)

            val coordinate = "com.google.accompanist:accompanist-drawablepainter"
            val library = "Accompanist Drawable Painter library"
            search.performTextReplacement(coordinate)
            text(library).performClick()
            text("License text").assertExists()
            assertTitleWraps(library)

            compose.activityRule.scenario.recreate()
            waitExists(hasText("License text"))
            assertTitleWraps(library)
            desc("Back").performClick()
            awaitSearch().assertTextContains(coordinate)
            text(library).assertIsDisplayed()
        }

    @Test
    @Config(application = FreshWorkspaceAccessApplication::class)
    fun returnsToListWhenRecreatedDetailIdIsAbsentFromInstalledCatalog() {
        val search = openReadyWorkspaceLicenses()
        search.performTextReplacement("Unicode-3.0")
        text("Mermaid Native").performClick()
        text("Notices").performScrollTo().assertIsDisplayed()
        assertTrue(
            compose
                .onAllNodesWithText("Copyright © 1991-2026 Unicode, Inc.", substring = true)
                .fetchSemanticsNodes()
                .isNotEmpty(),
        )
        val installed = checkNotNull(PackagedOpenSourceLicenses.cached)
        PackagedOpenSourceLicenses.setCachedForTest(
            installed.copy(entries = installed.entries.filterNot { it.name == "Mermaid Native" }),
        )
        compose.activityRule.scenario.recreate()
        awaitSearch().assertTextContains("Unicode-3.0")
        text("No matching licenses").assertIsDisplayed()
    }

    private fun openReadyWorkspaceLicenses(): SemanticsNodeInteraction {
        val session = compose.runOnIdle {
            val app = compose.activity.application as PendingWorkspaceApplication
            app.authorizationResponse.complete(Unit)
            app.organizationResponse.complete(Unit)
            app.preferencesResponse.complete(Unit)
            ViewModelProvider(compose.activity)[SessionModel::class.java]
        }
        waitIdle { session.uiState.value.stage == SessionStage.Ready }
        compose.openChatListSettings()
        text(compose.activity.getString(SettingsR.string.settings_open_source_licenses))
            .performScrollTo()
            .performClick()
        return awaitSearch()
    }

    private fun SemanticsNodeInteraction.requestFocus(): SemanticsNodeInteraction {
        performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        return this
    }

    private fun assertTitleWraps(title: String) {
        val layout = text(title).assertIsDisplayed().textLayoutResult()
        assertTrue("Expected $title to wrap within ${layout.size.width}px", layout.lineCount > 1)
        assertFalse("Expected $title to remain visible", layout.hasVisualOverflow)
    }

    private fun awaitSearch(): SemanticsNodeInteraction {
        val label = compose.activity.getString(SettingsR.string.settings_licenses_search)
        waitMainIdle {
            compose.onAllNodes(hasContentDescription(label)).fetchSemanticsNodes().isNotEmpty()
        }
        return desc(label)
    }
}
