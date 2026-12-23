package ai.okou.android

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.httpError
import ai.okou.android.auth.MembershipAccess
import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.SessionStage
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.auth.scopeHash
import ai.okou.android.chat.SearchArtifactPage
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.instructions.PersonalInstructions
import ai.okou.android.settings.ConfirmedSetting
import ai.okou.android.settings.UsagePackCredits
import ai.okou.android.settings.testAccountProfile
import android.os.Looper
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.ViewModelProvider
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

class UnverifiedColdStartEntryApplication : PendingWorkspaceApplication() {
    override val seedChats = false
}

class UnscopedSettingsColdStartApplication : PendingWorkspaceApplication() {
    override val selectedAccess = MembershipAccess("org-a", "org:member", permissions = null)
    override val seedChats = false
    override val accountProfile = testAccountProfile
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
            override suspend fun searchArtifacts(keyword: String): SearchArtifactPage {
                artifactSearchStarted.complete(Unit)
                tokens.token()
                return session.searchArtifacts(keyword)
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

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = UnverifiedColdStartEntryApplication::class,
)
internal class ColdStartEntryRootTest : PendingWorkspaceStartupFixture() {
    override fun extraCleanup(application: PendingWorkspaceApplication): List<() -> Unit> =
        if (application is ColdStartInstructionsApplication) {
            listOf { application.instructionsResponse.cancel() }
        } else {
            emptyList()
        }

    @Test
    fun unverifiedWorkspaceOpensAllDirectoryRoutes() {
        tag("workspace_search_entry").assertIsEnabled().performClick()
        tag("search_type_Workflows").performScrollTo().performClick()
        tag("workflow_directory").assertIsDisplayed()
        tag("workflow_create").assertIsNotEnabled()
        awaitSkeleton("workflow_loading")
        tag("search_type_Connectors").performScrollTo().performClick()
        tag("connector_filter").assertIsDisplayed()
        awaitSkeleton("connector-directory-skeleton-row")
        tag("search_type_Artifacts").performScrollTo().performClick()
        tag("artifact_catalog").assertIsDisplayed()
        awaitSkeleton("artifact_row_skeleton")
        back()
        tag("search_type_All").assertIsSelected()
        back()
        // Nothing to list yet, so the switcher waits for the workspaces.
        val switcher = desc("Switch workspace", substring = true).assertIsNotEnabled()
        completeWorkspace()
        switcher.assertIsEnabled().performClick()
        tag("workspace_popup").assertIsDisplayed()
    }

    @Test
    fun projectFormKeepsFocusedInputAndSelectionUntilCreationIsReady() {
        desc("Filter").assertIsEnabled().performClick()
        text("Chats").assertIsNotEnabled()
        text("New project").assertIsEnabled().performClick()
        val name = desc("Project name")
        name.performClick().performTextInput("Startup project")
        val selection = TextRange(2, 7)
        name.performTextInputSelection(selection)
        val create = text("Create")
        create.assertIsNotEnabled()
        completeWorkspace()
        create.assertIsEnabled()
        name.assertIsFocused().assertTextContains("Startup project")
        assertEquals(selection, name.selectionRange())
    }

    @Test
    fun searchRetainsQueryAndSelectionAcrossWorkspacePreparation() {
        tag("workspace_search_entry").assertIsEnabled().performClick()
        val query = tag("chat_search_query")
        query.assertIsFocused().performTextInput("startup query")
        val selection = TextRange(2, 6)
        query.performTextInputSelection(selection)
        completeWorkspace()
        query.assertIsFocused().assertTextContains("startup query")
        assertEquals(selection, query.selectionRange())
    }

    @Test
    @Config(application = ColdStartInstructionsApplication::class)
    fun instructionsKeepTheVisibleSkeletonWhileTheScopedReadTakesOver() {
        val instructionsApp = app as ColdStartInstructionsApplication
        val session = compose.runOnIdle {
            ViewModelProvider(compose.activity)[SessionModel::class.java]
        }
        desc("Settings").performClick()
        text(label(SettingsR.string.instructions_title)).performScrollTo().performClick()
        val skeleton = desc(label(SettingsR.string.instructions_loading))
        compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
        skeleton.assertIsDisplayed()
        compose.runWithManualClock {
            compose.runOnIdle { app.organizationResponse.complete(Unit) }
            compose.waitUntil(10_000) {
                session.uiState.value.opening is OpeningWorkspace.Authorized
            }
            // Render the handoff without advancing through a fresh skeleton delay.
            repeat(6) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.mainClock.advanceTimeByFrame()
            }
            waitMainIdle {
                instructionsApp.instructionsRequested.isCompleted
            }
            compose.mainClock.advanceTimeByFrame()
            skeleton.assertIsDisplayed()
        }
        compose.runOnIdle {
            instructionsApp.instructionsResponse.complete(
                PersonalInstructions(
                    "org-a",
                    "user-a",
                    "Saved instructions",
                    "2026-11-14T00:00:00Z",
                    "v1",
                ),
            )
        }
        compose.waitUntilExactlyOneExists(hasTestTag("instructions_editor"), 10_000)
        tag("instructions_editor").assertTextContains("Saved instructions")
        skeleton.assertDoesNotExist()
    }

    @Test
    @Config(application = FreshWorkspaceAccessApplication::class)
    fun cachedSettingsOpensInstructionsBeforeAccessLoss() {
        waitTag("chat_$CHAT_PERSONAL")
        desc("Settings").performClick()
        text(str(SettingsR.string.settings_model_accounts)).assertIsEnabled().performClick()
        back()
        text(str(SettingsR.string.instructions_title)).assertIsEnabled().performClick()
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
        text("Credit balance").assertIsEnabled().performClick()
        compose.waitUntilAtLeastOneExists(hasText("117"), 10_000)
        assertMissing(text("239"), text("313"))
        check(!app.authorizationResponse.isCompleted)
    }

    @Test
    @Config(application = FreshWorkspaceAccessApplication::class)
    fun uncachedCreditPageShowsReadFailureWhenAccessCheckStops() {
        waitTag("chat_$CHAT_PERSONAL")
        desc("Settings").performClick()
        text("Credit balance").performClick()
        failAccessCheck()
        val failure = str(UiR.string.chat_list_first_load_failed)
        waitExists(hasText(failure))
        text(failure).assertIsDisplayed()
    }

    @Test
    @Config(application = ScopedSearchColdStartEntryApplication::class)
    fun searchShowsReadFailureWhenAccessCheckStops() {
        val searchApp = app as ScopedSearchColdStartEntryApplication
        compose.waitUntilExactlyOneExists(hasTestTag("chat_$CHAT_PERSONAL"), 10_000)
        tag("workspace_search_entry").performClick()
        val query = tag("chat_search_query")
        query.performTextReplacement("quarterly")
        compose.waitForIdle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        compose.waitUntil(10_000) { searchApp.artifactSearchStarted.isCompleted }
        failAccessCheck()
        val failure = label(UiR.string.chat_list_first_load_failed)
        compose.waitUntilExactlyOneExists(hasText(failure), 10_000)
        text(failure).assertIsDisplayed()
        text(label(R.string.chat_search_messages_loading)).assertDoesNotExist()
        query.assertTextContains("quarterly")
    }

    @Test
    @Config(application = UnscopedSettingsColdStartApplication::class)
    fun emailUpdatesKeepsTheSwitchFailureDeadlineWhenTheSettingsModelArrives() {
        desc("Settings").performClick()
        text(str(SettingsR.string.settings_email_updates)).performScrollTo().performClick()
        val scope = hasText(str(SettingsR.string.settings_email_scope))
        waitExists(scope)
        assertSwitchFailureSurvivesAuthorization(hasAnyAncestor(hasAnyDescendant(scope)))
    }

    @Test
    @Config(application = UnscopedSettingsColdStartApplication::class)
    fun workflowDirectoryKeepsTheSwitchFailureDeadlineWhenTheCatalogAttaches() {
        tag("workspace_search_entry").performClick()
        tag("search_type_Workflows").performScrollTo().performClick()
        waitTag("workflow_directory")
        assertSwitchFailureSurvivesAuthorization(hasAnyAncestor(hasTestTag("workflow_directory")))
    }

    private fun assertSwitchFailureSurvivesAuthorization(inPane: SemanticsMatcher) {
        tapUnavailableWorkspaceNotification()
        val failure = hasText(str(R.string.auth_switch_workspace_failed))
        waitExists(failure and inPane)
        node(failure).assertIsDisplayed()
        advance(2_000)
        completeWorkspace()
        advance(1_000)
        node(failure and inPane).assertIsDisplayed()
        advance(2_500)
        node(failure).assertDoesNotExist()
    }

    @Test
    @Config(application = UnscopedSettingsColdStartApplication::class)
    fun accountPageWaitsForWorkspaceReadinessBeforeShowingProfileActions() {
        desc("Settings").performClick()
        val title = str(SettingsR.string.settings_account_security)
        text(title).performScrollTo().assertIsEnabled().performClick()
        val loading = desc(str(R.string.auth_preparing_workspace))
        advance(ContentReadFeedbackDelayMillis + 48)
        assertDisplayed(text(title), loading)
        text("Close profile").assertDoesNotExist()
        authorizeWorkspace()
        assertDisplayed(text(title), loading)
        text("Close profile").assertDoesNotExist()
        compose.runOnIdle { app.preferencesResponse.complete(Unit) }
        waitExists(hasText("Close profile"))
        loading.assertDoesNotExist()
        text("Close profile").assertIsDisplayed().performClick()
        assertDisplayed(text("Settings"), text(title))
    }

    @Test
    @Config(application = UnscopedSettingsColdStartApplication::class)
    fun accountPageShowsReadFailureWhenPreferencesFailAfterAuthorization() {
        desc("Settings").performClick()
        val title = str(SettingsR.string.settings_account_security)
        text(title).performScrollTo().performClick()
        authorizeWorkspace()
        compose.runOnIdle {
            app.preferencesResponse.completeExceptionally(httpError(400, "BAD_REQUEST"))
        }
        val failure = str(UiR.string.chat_list_first_load_failed)
        waitExists(hasText(failure))
        assertDisplayed(text(title), text(failure))
        assertMissing(text("Close profile"), desc(str(R.string.auth_preparing_workspace)))
        back()
        text(str(R.string.auth_sign_out)).performScrollTo().assertIsEnabled()
    }

    @Test
    @Config(application = UnscopedSettingsColdStartApplication::class)
    fun rejectedSignOutDuringAccessCheckKeepsSettingsAndLetsTheProfileOpen() {
        compose.runOnIdle {
            (app.authentication as TestAuthentication).signOutAction = { error("Sign-out failed") }
        }
        desc("Settings").performClick()
        val signOut = str(R.string.auth_sign_out)
        text(signOut).performScrollTo().performClick()
        node(hasText(signOut) and hasAnyAncestor(isDialog())).performClick()
        val failure = str(R.string.auth_sign_out_failed)
        waitExists(hasText(failure))
        text(failure).performScrollTo().assertIsDisplayed()
        completeWorkspace()
        text(failure).performScrollTo().assertIsDisplayed()
        text(str(SettingsR.string.settings_account_security)).performScrollTo().performClick()
        text("Close profile").assertIsDisplayed()
    }

    @Test
    @Config(application = UnscopedSettingsColdStartApplication::class)
    fun unavailableSettingsSubpagesShowTheSharedFailureAndReturnToSettings() {
        val session = compose.runOnIdle {
            ViewModelProvider(compose.activity)[SessionModel::class.java]
        }
        failAccessCheck()
        compose.waitUntil(10_000) {
            val state = session.uiState.value
            state.stage == SessionStage.Unavailable &&
                state.opening is OpeningWorkspace.CheckingAccess
        }
        desc("Settings").performClick()
        val failure = str(UiR.string.chat_list_first_load_failed)
        val workspaceStatus = str(R.string.auth_unavailable)
        text(workspaceStatus).performScrollTo().assertIsDisplayed()
        listOf(
                SettingsR.string.settings_model_accounts,
                SettingsR.string.settings_credit_balance,
                SettingsR.string.settings_built_in_tools,
                SettingsR.string.settings_proactive_services,
                SettingsR.string.settings_account_security,
            )
            .forEach { destination ->
                val title = str(destination)
                text(title).performScrollTo().performClick()
                assertDisplayed(
                    text(title),
                    text(failure),
                    tag("content-read-failure-illustration"),
                )
                assertMissing(text(workspaceStatus), text(str(UiR.string.okou_retry)))
                back()
                assertDisplayed(text("Settings"), text(title))
            }
    }

    @Test
    @Config(application = UncachedWorkspaceApplication::class)
    fun searchStopsWaitingForTheChatListWhenWorkspacePreparationFails() {
        tag("workspace_search_entry").performClick()
        val query = tag("chat_search_query")
        query.performTextReplacement("quarterly")
        val searching = label(R.string.chat_search_messages_loading)
        val loadingChats = label(R.string.chat_loading)
        compose.waitUntilExactlyOneExists(hasText(searching), 10_000)
        failAccessCheck()
        val workspaceFailure = label(R.string.auth_unavailable)
        compose.waitUntilExactlyOneExists(hasText(workspaceFailure), 10_000)
        assertEquals(1, compose.onAllNodesWithText(workspaceFailure).fetchSemanticsNodes().size)
        val searchBarBounds = tag("chat_search_bar").getUnclippedBoundsInRoot()
        text(searching).assertDoesNotExist()
        text(loadingChats).assertDoesNotExist()
        text(label(UiR.string.chat_list_first_load_failed)).assertIsDisplayed()
        tag("search_type_Chats").performScrollTo().performClick().assertIsSelected()
        assertEquals(1, compose.onAllNodesWithText(workspaceFailure).fetchSemanticsNodes().size)
        assertEquals(searchBarBounds, tag("chat_search_bar").getUnclippedBoundsInRoot())
        text(loadingChats).assertDoesNotExist()
        text(label(R.string.chat_search_chats_failed)).assertIsDisplayed()
        query.assertTextContains("quarterly")
        listOf(
                "search_type_Workflows" to "workflow_loading",
                "search_type_Connectors" to "connector-directory-skeleton-row",
                "search_type_Artifacts" to "artifact_row_skeleton",
            )
            .forEach { (tabTag, skeletonTag) ->
                tag(tabTag).performScrollTo().performClick().assertIsSelected()
                compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
                assertEquals(
                    1,
                    compose.onAllNodesWithText(workspaceFailure).fetchSemanticsNodes().size,
                )
                assertEquals(searchBarBounds, tag("chat_search_bar").getUnclippedBoundsInRoot())
                tag(skeletonTag).assertDoesNotExist()
            }
    }

    private fun failAccessCheck(error: Throwable = httpError(400, "BAD_REQUEST")): Unit =
        compose.runOnIdle {
            val _ = app.authorizationResponse.completeExceptionally(error)
        }

    private fun authorizeWorkspace() {
        compose.runOnIdle {
            app.authorizationResponse.complete(Unit)
            app.membershipsResponse.complete(Unit)
            app.organizationResponse.complete(Unit)
        }
        compose.waitUntil(10_000) { sessionState().opening is OpeningWorkspace.Authorized }
    }

    private fun completeWorkspace() {
        authorizeWorkspace()
        compose.runOnIdle { app.preferencesResponse.complete(Unit) }
        compose.waitUntil(10_000) { sessionState().stage == SessionStage.Ready }
    }

    private fun awaitSkeleton(tag: String) {
        advance(ContentReadFeedbackDelayMillis + 48)
        compose.onAllNodesWithTag(tag)[0].assertIsDisplayed()
    }

    private fun back() {
        val activity = compose.activity
        compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
    }

    private fun label(id: Int) = str(id)
}
