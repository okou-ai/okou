package ai.okou.android

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.WorkspaceTokenProvider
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
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.ViewModelProvider
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

class UnverifiedColdStartEntryApplication : PendingWorkspaceApplication() {
    override val seedChats = false
}

class UnscopedSettingsColdStartApplication : PendingWorkspaceApplication() {
    override val selectedAccess = MembershipAccess("org-a", "org:member", permissions = null)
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

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = UnverifiedColdStartEntryApplication::class,
)
class ColdStartEntryRootTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val app
        get() = compose.activity.application as PendingWorkspaceApplication

    @After
    fun close() {
        val application = app
        try {
            compose.activityRule.scenario.close()
        } finally {
            application.authorizationResponse.complete(Unit)
            application.membershipsResponse.complete(Unit)
            application.organizationResponse.complete(Unit)
            application.preferencesResponse.complete(Unit)
            application.listResponse.complete(Unit)
            application.historyResponse.complete(Unit)
            if (application is ColdStartInstructionsApplication) {
                application.instructionsResponse.cancel()
            }
            runBlocking { application.chatCache.close() }
        }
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
        desc("Switch workspace", substring = true).assertIsEnabled().performClick()
        text("Switch workspace").assertIsDisplayed()
    }

    @Test
    fun projectFormKeepsFocusedInputAndSelectionUntilCreationIsReady() {
        desc("Filter").assertIsEnabled().performClick()
        text("Inbox").assertIsNotEnabled()
        text("New Project").assertIsEnabled().performClick()
        val name = desc("Project name")
        name.performClick().performTextInput("Startup project")
        val selection = TextRange(2, 7)
        name.performTextInputSelection(selection)
        val create = text("Create")
        create.assertIsNotEnabled()
        completeWorkspace()
        create.assertIsEnabled()
        name.assertIsFocused().assertTextContains("Startup project")
        assertEquals(
            selection,
            name.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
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
        assertEquals(
            selection,
            query.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
    }

    @Test
    @Config(application = ColdStartInstructionsApplication::class)
    fun instructionsKeepTheVisibleSkeletonWhileTheScopedReadTakesOver() {
        val instructionsApp = app as ColdStartInstructionsApplication
        val session = compose.runOnIdle {
            ViewModelProvider(compose.activity)[SessionModel::class.java]
        }
        desc("Settings").performClick()
        text(label(SettingsR.string.instructions_title)).performClick()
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
            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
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
        compose.waitUntilExactlyOneExists(hasTestTag("chat_$CHAT_PERSONAL"), 10_000)
        desc("Settings").performClick()
        text(label(SettingsR.string.settings_model_accounts)).assertIsEnabled().performClick()
        back()
        text(label(SettingsR.string.instructions_title)).assertIsEnabled().performClick()
        tag("personal_instructions").assertIsDisplayed()
        text(label(UiR.string.instructions_save)).assertIsNotEnabled()
        failAccessCheck(ApiFailure.Unauthenticated())
        compose.waitUntilExactlyOneExists(hasText(label(R.string.auth_access_removed)), 10_000)
        tag("personal_instructions").assertDoesNotExist()
    }

    @Test
    @Config(application = ScopedSettingsColdStartEntryApplication::class)
    fun creditPageShowsOnlyTheCachedBalanceForThisWorkspaceAndScope() {
        compose.waitUntilExactlyOneExists(hasTestTag("chat_$CHAT_PERSONAL"), 10_000)
        desc("Settings").performClick()
        text("Credit balance").assertIsEnabled().performClick()
        compose.waitUntilAtLeastOneExists(hasText("117"), 10_000)
        text("239").assertDoesNotExist()
        text("313").assertDoesNotExist()
        check(!app.authorizationResponse.isCompleted)
    }

    @Test
    @Config(application = FreshWorkspaceAccessApplication::class)
    fun uncachedCreditPageShowsReadFailureWhenAccessCheckStops() {
        compose.waitUntilExactlyOneExists(hasTestTag("chat_$CHAT_PERSONAL"), 10_000)
        desc("Settings").performClick()
        text("Credit balance").performClick()
        failAccessCheck()
        val failure = label(UiR.string.chat_list_first_load_failed)
        compose.waitUntilExactlyOneExists(hasText(failure), 10_000)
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
        desc(label(R.string.chat_search_loading)).assertDoesNotExist()
        query.assertTextContains("quarterly")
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
        val failure = label(UiR.string.chat_list_first_load_failed)
        val workspaceStatus = label(R.string.auth_unavailable)
        text(workspaceStatus).performScrollTo().assertIsDisplayed()

        listOf(
                SettingsR.string.settings_model_accounts,
                SettingsR.string.settings_credit_balance,
                SettingsR.string.settings_built_in_tools,
                SettingsR.string.settings_proactive_services,
            )
            .forEach { destination ->
                val title = label(destination)
                text(title).performScrollTo().performClick()
                text(title).assertIsDisplayed()
                text(failure).assertIsDisplayed()
                tag("content-read-failure-illustration").assertIsDisplayed()
                text(workspaceStatus).assertDoesNotExist()
                text(label(UiR.string.okou_retry)).assertDoesNotExist()

                back()
                text("Settings").assertIsDisplayed()
                text(title).assertIsDisplayed()
            }
    }

    @Test
    @Config(application = UncachedWorkspaceApplication::class)
    fun searchStopsWaitingForTheChatListWhenWorkspacePreparationFails() {
        tag("workspace_search_entry").performClick()
        val query = tag("chat_search_query")
        query.performTextReplacement("quarterly")
        val searching = label(R.string.chat_search_loading)
        val loadingChats = label(R.string.chat_loading)
        compose.waitUntilExactlyOneExists(hasContentDescription(searching), 10_000)

        failAccessCheck()
        val workspaceFailure = label(R.string.auth_unavailable)
        compose.waitUntilExactlyOneExists(hasText(workspaceFailure), 10_000)
        assertEquals(1, compose.onAllNodesWithText(workspaceFailure).fetchSemanticsNodes().size)
        val searchBarBounds = tag("chat_search_bar").getUnclippedBoundsInRoot()
        desc(searching).assertDoesNotExist()
        desc(loadingChats).assertDoesNotExist()
        text(label(UiR.string.chat_list_first_load_failed)).assertIsDisplayed()

        tag("search_type_Chats").performScrollTo().performClick().assertIsSelected()
        assertEquals(1, compose.onAllNodesWithText(workspaceFailure).fetchSemanticsNodes().size)
        assertEquals(searchBarBounds, tag("chat_search_bar").getUnclippedBoundsInRoot())
        desc(loadingChats).assertDoesNotExist()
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

    private fun tag(name: String) = compose.onNodeWithTag(name)

    private fun text(label: String) = compose.onNodeWithText(label)

    private fun desc(label: String, substring: Boolean = false) =
        compose.onNodeWithContentDescription(label, substring = substring)

    private fun label(id: Int) = app.getString(id)

    private fun failAccessCheck(
        error: Throwable = ApiFailure.Http(400, "BAD_REQUEST", null, null),
    ) {
        compose.runOnIdle {
            val _ = app.authorizationResponse.completeExceptionally(error)
        }
    }

    private fun completeWorkspace() {
        compose.runOnIdle {
            app.authorizationResponse.complete(Unit)
            app.membershipsResponse.complete(Unit)
            app.organizationResponse.complete(Unit)
            app.preferencesResponse.complete(Unit)
        }
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value.stage ==
                    SessionStage.Ready
            }
        }
    }

    private fun awaitSkeleton(tag: String) {
        compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
        compose.onAllNodesWithTag(tag)[0].assertIsDisplayed()
    }

    private fun back() {
        val activity = compose.activity
        compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
    }
}
