package ai.okou.android

import ai.okou.android.api.*
import ai.okou.android.auth.*
import ai.okou.android.auth.scopeHash
import ai.okou.android.chat.SearchArtifactPage
import ai.okou.android.chat.WorkspaceSearchService
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.instructions.PersonalInstructions
import ai.okou.android.settings.*
import android.os.Looper
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

class UnverifiedColdStartEntryApplication : PendingWorkspaceApplication() {
    override val seedChats = false
}

class ColdStartInstructionsApplication : PendingWorkspaceApplication() {
    override val seedChats = false
    val instructionsRequested = CompletableDeferred<Unit>()
    val instructionsResponse = CompletableDeferred<PersonalInstructions>()

    override fun createWorkspaceSession(
        identity: WorkspaceIdentity,
        tokens: WorkspaceTokenProvider,
    ): WorkspaceSession {
        val session = super.createWorkspaceSession(identity, tokens)
        return object : WorkspaceSession by session {
            override suspend fun personalInstructions(): PersonalInstructions {
                instructionsRequested.complete(Unit)
                return instructionsResponse.await()
            }
        }
    }
}

class ScopedSearchColdStartEntryApplication : FreshWorkspaceAccessApplication() {
    val artifactSearchStarted = CompletableDeferred<Unit>()

    override fun createWorkspaceSession(
        identity: WorkspaceIdentity,
        tokens: WorkspaceTokenProvider,
    ): WorkspaceSession {
        val session = super.createWorkspaceSession(identity, tokens)
        return object : WorkspaceSession by session {
            override val search =
                object : WorkspaceSearchService by session.search {
                    override suspend fun searchArtifacts(keyword: String): SearchArtifactPage {
                        artifactSearchStarted.complete(Unit)
                        tokens.token()
                        return session.search.searchArtifacts(keyword)
                    }
                }
        }
    }
}

class ScopedSettingsColdStartEntryApplication : FreshWorkspaceAccessApplication() {
    override fun onCreate() {
        val identity =
            WorkspaceIdentity(
                BuildConfig.API_ORIGIN,
                "user-a",
                "previous-session",
                "org-a",
                scopeHash(listOf("org:member", "org:member", "known")),
            )
        fun seed(owner: WorkspaceIdentity, balance: Long) {
            workspaceSettingsCache.save(
                owner,
                "usage-pack-v2",
                UsagePackCredits.serializer(),
                ConfirmedSetting(UsagePackCredits(balance, balance, 0), System.currentTimeMillis()),
            )
        }
        seed(identity, 117)
        seed(identity.copy(authorizationScope = "old-access"), 239)
        seed(identity.copy(workspaceId = "org-b"), 313)
        super.onCreate()
    }
}

@Config(application = UnverifiedColdStartEntryApplication::class)
internal class ColdStartEntryRootTest : PendingWorkspaceStartupFixture() {
    override fun extraCleanup(application: PendingWorkspaceApplication): List<() -> Unit> =
        if (application is ColdStartInstructionsApplication)
            listOf { application.instructionsResponse.cancel() }
        else emptyList()

    @Test
    fun unverifiedWorkspaceOpensAllDirectoryRoutes() {
        tag("workspace_search_entry").assertEnabledAndClick()
        tag("search_type_Workflows").scrollAndClick()
        tag("workflow_directory").assertIsDisplayed()
        tag("workflow_create").assertIsNotEnabled()
        awaitSkeleton("workflow_loading")
        tag("search_type_Connectors").scrollAndClick()
        tag("connector_filter").assertIsDisplayed()
        awaitSkeleton("connector-directory-skeleton-row")
        tag("search_type_Artifacts").scrollAndClick()
        tag("artifact_catalog").assertIsDisplayed()
        awaitSkeleton("artifact_row_skeleton")
        back()
        tag("search_type_All").assertIsSelected()
        back()
        // Nothing to list yet, so the switcher waits for the workspaces.
        val switcher = desc("Switch workspace", substring = true).assertIsNotEnabled()
        completeWorkspace()
        switcher.assertIsEnabled().clickAndExpect { tag("workspace_popup").assertIsDisplayed() }
    }

    @Test
    fun searchRetainsQueryAndSelectionAcrossWorkspacePreparation() {
        tag("workspace_search_entry").assertEnabledAndClick()
        val query = tag("chat_search_query")
        query.assertIsFocused().performTextInput("startup query")
        val selection = TextRange(2, 6)
        query.performTextInputSelection(selection)
        completeWorkspace()
        query.assertIsFocused().assertTextContains("startup query")
        assertEquals(selection, query.selectionRange())
    }

    @Test
    @Config(application = FreshWorkspaceAccessApplication::class)
    fun cachedSettingsOpensInstructionsBeforeAccessLoss() {
        waitTag("chat_$CHAT_PERSONAL")
        desc("Settings").performClick()
        text(str(SettingsR.string.settings_model_accounts)).assertEnabledAndClick()
        back()
        text(str(SettingsR.string.instructions_title)).assertEnabledAndClick()
        tag("personal_instructions").assertIsDisplayed()
        text(str(UiR.string.instructions_save)).assertIsNotEnabled()
        failAccessCheck(ApiFailure.Unauthenticated())
        waitExists(hasText(str(R.string.auth_access_removed)))
        tag("personal_instructions").assertDoesNotExist()
    }

    @Test
    @Config(application = ScopedSettingsColdStartEntryApplication::class)
    fun creditPageShowsOnlyTheCachedBalanceForThisWorkspaceAndScope() {
        waitTag("chat_$CHAT_PERSONAL")
        desc("Settings").performClick()
        text("Credit balance").assertEnabledAndClick()
        compose.waitUntilAtLeastOneExists(hasText("117"), 10_000)
        assertMissing("239", "313")
        check(!app.authorizationResponse.isCompleted)
    }

    @Test
    @Config(application = FreshWorkspaceAccessApplication::class)
    fun uncachedCreditPageShowsReadFailureWhenAccessCheckStops() {
        waitTag("chat_$CHAT_PERSONAL")
        clickThrough(desc("Settings"), text("Credit balance"))
        failAccessCheck()
        awaitLabel(str(UiR.string.chat_list_first_load_failed)).assertIsDisplayed()
    }

    @Test
    @Config(application = ScopedSearchColdStartEntryApplication::class)
    fun searchShowsReadFailureWhenAccessCheckStops() {
        val searchApp = app as ScopedSearchColdStartEntryApplication
        compose.waitUntilExactlyOneExists(hasTestTag("chat_$CHAT_PERSONAL"), 10_000)
        tag("workspace_search_entry").performClick()
        val query = tag("chat_search_query")
        query.replaceTextAndExpect("quarterly") { compose.waitForIdle() }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        compose.waitUntil(10_000) { searchApp.artifactSearchStarted.isCompleted }
        failAccessCheck()
        awaitLabel(label(UiR.string.chat_list_first_load_failed)).assertIsDisplayed()
        text(label(R.string.chat_search_messages_loading)).assertDoesNotExist()
        query.assertTextContains("quarterly")
    }

    @Test
    @Config(application = UnscopedSettingsColdStartApplication::class)
    fun emailUpdatesKeepsTheSwitchFailureDeadlineWhenTheSettingsModelArrives() {
        desc("Settings").performClick()
        text(str(SettingsR.string.settings_email_updates)).scrollAndClick()
        val scope = hasText(str(SettingsR.string.settings_email_scope))
        waitExists(scope)
        assertSwitchFailureSurvivesAuthorization(hasAnyAncestor(hasAnyDescendant(scope)))
    }

    @Test
    @Config(application = UnscopedSettingsColdStartApplication::class)
    fun workflowDirectoryKeepsTheSwitchFailureDeadlineWhenTheCatalogAttaches() {
        tag("workspace_search_entry").performClick()
        tag("search_type_Workflows").scrollAndClick()
        waitTag("workflow_directory")
        assertSwitchFailureSurvivesAuthorization(inTag("workflow_directory"))
    }

    private fun assertSwitchFailureSurvivesAuthorization(inPane: SemanticsMatcher) {
        tapUnavailableWorkspaceNotification()
        val failure = hasText(str(R.string.auth_switch_workspace_failed))
        waitExists(failure and inPane)
        node(failure).assertIsDisplayed()
        advance(2_000)
        completeWorkspace()
        advanceAndExpect(1_000) { node(failure and inPane).assertIsDisplayed() }
        advanceAndExpect(2_500) { node(failure).assertDoesNotExist() }
    }

    @Test
    @Config(application = UnscopedSettingsColdStartApplication::class)
    fun accountPageShowsReadFailureWhenPreferencesFailAfterAuthorization() {
        desc("Settings").performClick()
        val title = str(SettingsR.string.settings_account_security)
        text(title).scrollAndClick()
        authorizeWorkspace()
        onIdle { app.preferencesResponse.completeExceptionally(httpError(400, "BAD_REQUEST")) }
        val failure = str(UiR.string.chat_list_first_load_failed)
        waitExists(hasText(failure))
        assertDisplayed(title, failure)
        assertMissing(text("Close profile"), desc(str(R.string.auth_preparing_workspace)))
        back()
        text(str(R.string.auth_sign_out)).performScrollTo().assertIsEnabled()
    }

    @Test
    @Config(application = UnscopedSettingsColdStartApplication::class)
    fun rejectedSignOutDuringAccessCheckKeepsSettingsAndLetsTheProfileOpen() {
        onIdle {
            (app.authentication as TestAuthentication).signOutAction = { error("Sign-out failed") }
        }
        desc("Settings").performClick()
        val signOut = str(R.string.auth_sign_out)
        text(signOut).scrollAndClick()
        node(hasText(signOut) and hasAnyAncestor(isDialog())).performClick()
        val failure = str(R.string.auth_sign_out_failed)
        awaitLabel(failure).scrollAndAssertDisplayed()
        completeWorkspace()
        text(failure).scrollAndAssertDisplayed()
        text(str(SettingsR.string.settings_account_security)).scrollAndClick()
        assertDisplayed("Close profile")
    }

    private fun failAccessCheck(error: Throwable = httpError(400, "BAD_REQUEST")): Unit = onIdle {
        val _ = app.authorizationResponse.completeExceptionally(error)
    }

    private fun authorizeWorkspace() {
        onIdle {
            app.authorizationResponse.complete(Unit)
            app.membershipsResponse.complete(Unit)
            app.organizationResponse.complete(Unit)
        }
        compose.waitUntil(10_000) { sessionState().opening is OpeningWorkspace.Authorized }
    }

    private fun completeWorkspace() {
        authorizeWorkspace()
        onIdle { app.preferencesResponse.complete(Unit) }
        compose.waitUntil(10_000) { sessionState().stage == SessionStage.Ready }
    }

    private fun awaitSkeleton(tag: String) {
        advance(ContentReadFeedbackDelayMillis + 48)
        compose.onAllNodesWithTag(tag)[0].assertIsDisplayed()
    }

    private fun back() {
        val activity = compose.activity
        onIdle { activity.onBackPressedDispatcher.onBackPressed() }
    }

    private fun label(id: Int) = str(id)
}
