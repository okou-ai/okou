package ai.okou.android

import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import ai.okou.android.api.generated.artifacts.*
import ai.okou.android.auth.*
import ai.okou.android.chat.*
import ai.okou.android.connectors.ConnectorService
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.chatlist.R as ChatListR
import ai.okou.android.feature.connectors.R as ConnectorsR
import ai.okou.android.feature.conversation.R as ConversationR
import ai.okou.android.feature.foryou.R as ForYouR
import ai.okou.android.feature.remotedevices.R as RemoteDevicesR
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.feature.workspaceselection.R as SelectionR
import ai.okou.android.foryou.ForYouService
import ai.okou.android.preferences.*
import ai.okou.android.remotedevices.CloudComputersUsage
import ai.okou.android.settings.*
import ai.okou.android.updates.*
import ai.okou.android.workflows.WorkflowService
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.SemanticsNodeInteraction as Node
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.DpRect
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.robolectric.annotation.*

class CachedMentionApplication : FreshWorkspaceAccessApplication() {
    override val cachedArtifacts =
        ArtifactSyncPage(
            "user-a",
            "org-a",
            true,
            1,
            false,
            listOf(
                ArtifactSyncPageUpsertsItem(
                    CHAT_PERSONAL,
                    ArtifactCatalogArtifactsItemVariant2(
                        id = MentionArtifactId,
                        title = "Orchid.png",
                        kind = ArtifactCatalogArtifactsItemVariant2Kind.IMAGE,
                        thumbnail = null,
                        createdAt = CHAT_DATE,
                        updatedAt = CHAT_DATE,
                    ),
                ),
            ),
            emptyList(),
        )

    override fun createWorkspaceSession(
        identity: WorkspaceIdentity,
        tokens: WorkspaceTokenProvider,
    ): WorkspaceSession {
        val base = super.createWorkspaceSession(identity, tokens)
        return object : WorkspaceSession by base {
            override val settings =
                object : WorkspaceSettingsService by base.settings {
                    override suspend fun featureSwitches(): EnabledFeatureSwitches {
                        authorizationResponse.await()
                        return EnabledFeatureSwitches(emptyList())
                    }
                }
        }
    }
}

class StaleCachedWorkspaceApplication : FreshWorkspaceAccessApplication() {
    override val chatCacheAgeMillis = 11 * 60_000L
}

class CachedHubStartupApplication : FreshWorkspaceAccessApplication() {
    override fun createWorkspaceSession(
        identity: WorkspaceIdentity,
        tokens: WorkspaceTokenProvider,
    ): WorkspaceSession {
        val base = super.createWorkspaceSession(identity, tokens)
        val transport =
            ApiTransport(
                origin = "http://127.0.0.1:1/".toHttpUrl(),
                tokens = tokens,
                version = installedVersion.name,
                allowLoopbackCleartext = true,
            )
        val workflows = WorkflowService(transport)
        val connectors = ConnectorService(transport) {}
        val directory =
            StubDirectoryService(
                listHandler = {
                    tokens.token()
                    emptyList()
                },
                usageHandler = {
                    tokens.token()
                    CloudComputersUsage(limit = 4, active = 0, available = 4)
                },
            )
        val feed =
            object : ForYouService {
                override suspend fun unreadCount(): Long {
                    tokens.token()
                    return 0L
                }

                override suspend fun cards(): ForYouCards {
                    tokens.token()
                    return ForYouCards(emptyList())
                }

                override suspend fun reflection(): String? = null

                override suspend fun markRead(id: String) = Unit

                override suspend fun source(id: String): ChatThreadMetadata? = null

                override suspend fun consume(id: String, request: ForYouConsumeRequest) = Unit

                override suspend fun feedback(id: String, request: ForYouFeedbackRequest) = Unit

                override suspend fun dismissEvent(id: String) = Unit

                override suspend fun enableAutomation(id: String) = Unit
            }
        val gatedConversation =
            object : RunControlService by base.conversation {
                override suspend fun threadDetail(threadId: String): ThreadDetail {
                    tokens.token()
                    return base.conversation.threadDetail(threadId)
                }

                override suspend fun historySnapshot(threadId: String): HistorySnapshot {
                    tokens.token()
                    return base.conversation.historySnapshot(threadId)
                }

                override suspend fun historyRows(
                    threadId: String,
                    cursor: HistoryCursor,
                ): HistoryPage {
                    tokens.token()
                    return base.conversation.historyRows(threadId, cursor)
                }
            }
        return object : WorkspaceSession by base {
            override val conversation = gatedConversation
            override val forYou = feed
            override val workflowService = workflows
            override val connectors = connectors
            override val remoteDeviceDirectory = directory

            override fun close() {
                try {
                    base.close()
                } finally {
                    transport.close()
                }
            }
        }
    }
}

open class CachedConversationStartupApplication : HeldConversationStartupApplication() {
    override fun onCreate() {
        fun item(id: String, name: String, provider: ModelProvider) =
            ModelCatalogItem(id, name, provider, name)
        val models =
            UserModelCatalog(
                DefaultModelPreference("auto", null, emptyMap()),
                listOf(
                    item("auto", "Okou", ModelProvider.BUILT_IN),
                    item("gpt-test", "GPT 5.6 Sol", ModelProvider.CODEX),
                ),
            )
        recoveryService = TestAssistantRecoveryService { models }
        super.onCreate()
    }

    override val cachedHistoryReply =
        (1..16).joinToString("\n", "**Native history** reply\n\n```kt\n", "\n```") {
            "val item$it = $it"
        }
}

class CachedArtifactLinkStartupApplication : CachedConversationStartupApplication() {
    override val cachedHistoryReply =
        "**Native history** reply\n\n[Checklist](/artifacts/checklist1.md)"
}

internal class PendingWorkspaceRootTest : PendingWorkspaceStartupFixture() {
    private var connectorFixture: ConnectorApiFixture? = null

    override fun extraCleanup(application: PendingWorkspaceApplication): List<() -> Unit> = listOf {
        connectorFixture?.close()
    }

    @Test
    @Config(
        application = FreshWorkspaceAccessApplication::class,
        qualifiers = "en-rUS-w1000dp-h800dp",
    )
    fun wideStartupNewChatKeepsEmptyDraftSendDisabled() {
        openStartupDraft()
        tag("chat_list").assertIsDisplayed()
        complete(auth = true, org = true, prefs = true, waitReady = true)
        tag("chat-options-button").assertIsEnabled()
        desc("Send").assertIsNotEnabled()
    }

    @Test
    fun startupNewChatDoesNotNeedCachedWorkspacePermissions() {
        await { sessionState().opening is OpeningWorkspace.CheckingAccess }
        text("New Message").assertEnabledAndClick()
        val input = tag("message_input")
        input.performClick().performTextReplacement("Draft under the identified workspace")
        assertNotEnabled(tag("chat-options-button"), desc("Send"))
        complete(org = true, waitAuthorized = true)
        input.assertIsFocused().assert(hasText("Draft under the identified workspace"))
    }

    @Test
    @Config(application = CachedMentionApplication::class)
    fun cachedStartupInsertsArtifactMentionWhileAccessRefreshIsPending() {
        waitExists(hasText(CACHED_CHAT))
        openStartupDraft()
        val input = tag("message_input")
        input.performClick().performTextInput("@Orchid")
        val choice = hasContentDescription("Orchid.png, Artifact · $CACHED_CHAT")
        waitExists(choice)
        node(choice).performClick()
        input.assertRawDraft("Orchid.png ")
        desc("Send").assertIsNotEnabled()
        complete(auth = true, org = true, waitAuthorized = true)
        input.assertIsFocused().assertRawDraft("Orchid.png ")
    }

    private fun openStartupDraft() {
        await { sessionState().opening is OpeningWorkspace.Cached }
        node(hasText("New Message") and hasClickAction()).assertEnabledAndClick()
        tag("message_input").assertIsDisplayed()
        assertNotEnabled(
            tag("chat-options-button").assertIsDisplayed(),
            desc("Send").assertIsDisplayed(),
        )
    }

    @Test
    // Compare the same top and bottom rows across the pending-to-ready handoff.
    @Config(
        application = FreshWorkspaceAccessApplication::class,
        qualifiers = "en-rUS-w400dp-h2600dp",
    )
    fun coldStartShowsLocalControlsAndCachedContentBeforeWorkspaceReads() {
        val avatar = desc("Switch workspace", substring = true)
        val filter = desc("Filter")
        val settingsEntry = desc("Settings")
        val search = tag("workspace_search_entry")
        onIdle { app.membershipsResponse = CompletableDeferred() }
        awaitCachedRow()
        assertActive(filter, settingsEntry, tag("chat_$CHAT_PERSONAL"))
        // The switcher has no workspace to list until the memberships are read.
        avatar.assertIsDisplayed().assertIsNotEnabled()
        val searchBounds = search.bounds()
        val avatarBounds = avatar.bounds()
        val list = tag("chat_list")
        val listBounds = list.bounds()
        check(!app.listRequested.isCompleted)
        assertMissing(text("Loading chats…"))
        filter.assertIsEnabled()
        openFilter("Archived")
        filter.assert(stateDesc("Archived"))
        openFilter("Chats")
        text(CACHED_CHAT).assertIsDisplayed()
        filter.performClick()
        val newProject = text("New project").assertIsEnabled()
        clickThrough(text("Chats"), settingsEntry)
        assertNotEnabled(text("Appearance"), text("Language"), text("Time zone"))
        val creditBalance = text("Credit balance").assertIsEnabled()
        val creditBounds = creditBalance.bounds()
        val preparing = text(str(SelectionR.string.auth_preparing_workspace)).assertIsDisplayed()
        assertMissing("Workspace A")
        text("Subscriptions").assertIsEnabled()
        assertExists(text("English"), partialText("UTC"))
        waitAny(hasText("Dark"))
        text("Daydream").assertExists()
        clickBackAndExpect { text(CACHED_CHAT).assertIsDisplayed() }
        onIdle {
            app.authorizationResponse.complete(Unit)
            app.renameOnServer("Synced startup chat")
            app.listResponse.complete(Unit)
        }
        await { listState()?.source == ChatListSource.Network }
        assertDisplayedWithout(text("Synced startup chat"), text(CACHED_CHAT))
        assertEquals(searchBounds, search.bounds())
        assertEquals(avatarBounds, avatar.bounds())
        assertEquals(listBounds, list.bounds())
        filter.performClick()
        newProject.assertIsEnabled().clickAndExpect { desc("Project name").assertIsDisplayed() }
        text("Cancel").performClick()
        compose.openChatListSettings()
        complete(org = true)
        waitAny(hasText("Workspace A"))
        assertEquals(creditBounds, creditBalance.bounds())
        preparing.assertIsDisplayed()
        text("Dark").assertExists()
        val account = text("Account and security")
        val timezone = text("Time zone")
        val accountGap = account.bounds().top - timezone.bounds().bottom
        complete(memberships = true, prefs = true, waitReady = true)
        preparing.assertDoesNotExist()
        assertEquals(creditBounds, creditBalance.bounds())
        assertEquals(accountGap, account.bounds().top - timezone.bounds().bottom)
        assertEnabled(text("Appearance"), creditBalance, text("Subscriptions"))
        assertMissing(str(UiR.string.settings_tools), str(SettingsR.string.settings_built_in_tools))
        text("System").assertExists()
    }

    @Test
    @Config(application = UncachedWorkspaceApplication::class)
    fun cacheMissWaitsForChatsInTheIdentifiedWorkspaceShell() {
        val skeleton = text("Loading chats…")
        await { sessionState().opening is OpeningWorkspace.Cached }
        advanceAndExpect(ContentReadFeedbackDelayMillis + 48) { skeleton.assertIsDisplayed() }
        compose.runWithManualClock {
            complete(auth = true)
            await { app.listRequested.isCompleted }
            // Sample the handoff within the new read's delay.
            repeat(3) { advanceFrame() }
            skeleton.assertIsDisplayed()
        }
        val empty = str(ChatListR.string.chat_empty)
        text(empty).assertDoesNotExist()
        assertEnabled(desc("Filter"), desc("Settings"))
        complete(list = true)
        await { listState()?.source == ChatListSource.Network }
        waitAny(hasText(empty))
        skeleton.assertDoesNotExist()
    }

    @Test
    @Config(application = StaleCachedWorkspaceApplication::class)
    fun staleCacheStaysQuietWhileAuthorizationIsPending() {
        awaitCachedRow()
        assertMissing(text("Loading chats…"), tag("chat_list_feedback"))
        check(!app.listRequested.isCompleted)
    }

    @Test
    @Config(
        application = FreshWorkspaceAccessApplication::class,
        qualifiers = "en-rUS-w1000dp-h800dp",
    )
    fun clerkDenialRetiresTheLocallyRestoredChatListAndStartupDraft() {
        awaitCachedRow()
        openStartupDraft()
        text(CACHED_CHAT).assertIsDisplayed()
        tag("message_input").performClick().performTextReplacement("Local draft")
        denyAuth()
        assertMissing(tag("message_input"), text(CACHED_CHAT))
    }

    @Test
    @Config(application = CachedConversationStartupApplication::class)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun cachedConversationKeepsItsDraftAcrossStagedReadiness() {
        awaitCachedRow()
        tag("chat_$CHAT_PERSONAL").assertEnabledAndClick()
        awaitLabel("View full code").assertDisplayedAndClick()
        waitExists(hasContentDescription("Copy code") and isEnabled())
        tag("conversation_full_code").assertIsDisplayed()
        clickBack()
        val input = tag("message_input")
        val add = tag("chat-options-button").assertIsDisplayed().assertIsNotEnabled()
        val send = desc("Send").assertIsDisplayed().assertIsNotEnabled()
        input.performClick().performTextReplacement("A cached chat reply")
        val selection = TextRange(2, 8)
        input.performTextInputSelection(selection)
        val bounds = input.bounds()
        complete(auth = true, org = true, waitAuthorized = true)
        add.assertIsEnabled()
        send.assertIsNotEnabled()
        // The model's place is kept while its settings load.
        val model = tag("composer-model").assertIsDisplayed().assertIsNotEnabled()
        val modelBounds = model.bounds()
        assertDraftState(input, "A cached chat reply", selection)
        add.clickAndExpect { tag("chat-options-files").assertIsEnabled() }
        complete(prefs = true, waitReady = true)
        assertEnabled(tag("chat-options-files"))
        node(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
            .performSemanticsAction(SemanticsActions.Dismiss)
        send.assertIsEnabled()
        waitExists(hasTestTag("composer-model") and isEnabled())
        assertEquals(modelBounds, model.bounds())
        assertDraftState(input, "A cached chat reply", selection, bounds)
    }

    @Test
    @Config(application = HeldConversationStartupApplication::class)
    fun reopeningBeforeHistoryArrivesKeepsTheDraftWhenLoadingFails() {
        awaitCachedRow()
        val chat = tag("chat_$CHAT_PERSONAL")
        val loading = desc(str(ConversationR.string.history_loading))
        chat.performClick()
        loading.assertIsDisplayed()
        clickBack()
        chat.performClick()
        complete(auth = true, org = true, prefs = true, list = true, waitReady = true)
        loading.assertIsDisplayed()
        val input = tag("message_input")
        val draft = "Keep this reply"
        val selection = TextRange(2, 8)
        input.performClick().performTextReplacement(draft)
        input.performTextInputSelection(selection)

        onIdle { app.historyResponse.completeExceptionally(httpError(400, "BAD_REQUEST")) }
        waitExists(hasText(str(ConversationR.string.conversation_load_failed)))
        loading.assertDoesNotExist()
        assertDraftState(input, draft, selection)
    }

    @Test
    @Config(application = HeldConversationStartupApplication::class)
    fun uncachedConversationKeepsItsEditorWhileHistoryWaitsAndClosesOnDenial() {
        awaitCachedRow()
        tag("chat_$CHAT_PERSONAL").performClick()
        advanceAndExpect(304) { desc(str(ConversationR.string.history_loading)).assertExists() }
        assertActive(tag("message_input"))
        assertNotEnabled(tag("chat-options-button"), desc("Send"))
        denyAuth()
        tag("message_input").assertDoesNotExist()
    }

    @Test
    @Config(application = FreshWorkspaceAccessApplication::class)
    fun lateOrganizationDenialRetiresTheVisibleCachedWorkspace() {
        complete(auth = true)
        awaitCachedRow()
        onIdle { app.organizationResponse.completeExceptionally(httpError(403, "FORBIDDEN")) }
        text(str(SelectionR.string.auth_access_removed)).assertIsDisplayed()
        assertMissing(tag("chat_list"), text(CACHED_CHAT), desc("Settings"))
    }

    @Test
    @Config(application = FreshWorkspaceAccessApplication::class)
    fun transientStartupAndBareProxyForbiddenKeepCachedWorkspaceVisible() {
        awaitCachedRow()
        val firstAuth = app.authorizationResponse
        val retryAuth = CompletableDeferred<Unit>()
        onIdle {
            app.authorizationResponse = retryAuth
            firstAuth.completeExceptionally(httpError(429, retryAfter = 0L))
        }
        await { sessionState().stage == SessionStage.LoadingWorkspace && sessionState().working }
        text(CACHED_CHAT).assertIsDisplayed()
        assertMissing(
            str(SelectionR.string.auth_unavailable),
            str(SelectionR.string.auth_access_removed),
        )
        onIdle { retryAuth.complete(Unit) }
        await { sessionState().opening is OpeningWorkspace.Authorized }
        onIdle { app.organizationResponse.completeExceptionally(httpError(403)) }
        await { sessionState().stage == SessionStage.Unavailable && !sessionState().working }
        text(CACHED_CHAT).assertIsDisplayed()
        assertMissing(
            str(SelectionR.string.auth_access_removed),
            str(SelectionR.string.auth_unavailable),
        )
    }

    @Test
    @Config(application = UnscopedSettingsColdStartApplication::class)
    fun uncachedStartupFailureShowsEntryRetryAndRecoversWorkspace() {
        val firstAuth = app.authorizationResponse
        val retryAuth = CompletableDeferred<Unit>()
        onIdle {
            app.authorizationResponse = retryAuth
            firstAuth.completeExceptionally(httpError(400, "BAD_REQUEST"))
        }
        await { sessionState().stage == SessionStage.Unavailable && sessionState().opening == null }
        text(str(SelectionR.string.auth_unavailable)).assertIsDisplayed()
        val retry = text(str(UiR.string.okou_retry)).assertIsDisplayed()
        val signOut = text(str(SelectionR.string.auth_sign_out)).assertIsDisplayed()
        assertTrue(retry.bounds().bottom <= signOut.bounds().top)
        complete(auth = true, org = true, prefs = true, list = true)
        retry.performClick()
        await { sessionState().stage == SessionStage.Ready }
        tag("chat_list_first_read_status").assertDoesNotExist()
    }

    @Test
    @Config(application = CachedHubStartupApplication::class)
    fun cachedStartupFailureKeepsCachedChatsAndShowsHubAndForYouReadErrors() {
        awaitCachedRow()
        val firstAuth = app.authorizationResponse
        val retryAuth = CompletableDeferred<Unit>()
        onIdle {
            app.authorizationResponse = retryAuth
            firstAuth.completeExceptionally(httpError(400, "BAD_REQUEST"))
        }
        await {
            sessionState().stage == SessionStage.Unavailable &&
                sessionState().opening is OpeningWorkspace.Cached
        }
        text(CACHED_CHAT).assertIsDisplayed()

        tag("workspace_search_entry").performClick()
        tag("search_type_Artifacts").scrollAndClick()
        waitExists(hasTestTag("artifact_read_failure"))
        tag("search_type_Workflows").scrollAndClick()
        waitExists(hasTestTag("workflow_read_failure"))
        tag("search_type_Connectors").scrollAndClick()
        waitExists(hasText(str(ConnectorsR.string.connector_load_failed_title)))
        tag("search_type_Computers").scrollAndClick()
        waitExists(hasText(str(RemoteDevicesR.string.computers_load_failed)))
        desc("Back").performClick()
        tag("search_type_All").assertIsSelected()
        desc("Back").performClick()

        openFilter("Unread")
        text(str(ChatListR.string.chat_first_load_failed)).assertIsDisplayed()
        text(str(UiR.string.recovery_retry)).assertIsDisplayed()
        openFilter("Chats")
        text(CACHED_CHAT).assertIsDisplayed()

        tag("chat_list").performScrollToKey(ForYouRowKey)
        tag("for_you_entry").performClick()
        waitExists(hasText(str(ForYouR.string.for_you_read_failed)))
        val retry = text(str(UiR.string.okou_retry)).assertIsDisplayed()
        complete(auth = true, org = true, prefs = true, list = true)
        retry.performClick()
        await { sessionState().stage == SessionStage.Ready }
    }

    @Test
    @Config(application = UncachedWorkspaceApplication::class)
    fun cachedStartupWithEmptyCacheShowsChatLoadErrorAndRetryRecoversWorkspace() {
        await { sessionState().opening is OpeningWorkspace.Cached }
        val firstAuth = app.authorizationResponse
        val retryAuth = CompletableDeferred<Unit>()
        onIdle {
            app.authorizationResponse = retryAuth
            firstAuth.completeExceptionally(httpError(400, "BAD_REQUEST"))
        }
        await {
            sessionState().stage == SessionStage.Unavailable &&
                sessionState().opening is OpeningWorkspace.Cached
        }
        text(str(ChatListR.string.chat_first_load_failed)).assertIsDisplayed()
        val retry = text(str(UiR.string.recovery_retry)).assertIsDisplayed()
        complete(auth = true, org = true, prefs = true, list = true)
        retry.performClick()
        await { sessionState().stage == SessionStage.Ready }
        tag("chat_list_first_read_status").assertDoesNotExist()
    }

    @Test
    @Config(application = CachedHubStartupApplication::class)
    fun uncachedConversationUnderCachedStartupFailureShowsLoadErrorAndRetryRecovers() {
        awaitCachedRow()
        val firstAuth = app.authorizationResponse
        val retryAuth = CompletableDeferred<Unit>()
        onIdle {
            app.authorizationResponse = retryAuth
            firstAuth.completeExceptionally(httpError(400, "BAD_REQUEST"))
        }
        await {
            sessionState().stage == SessionStage.Unavailable &&
                sessionState().opening is OpeningWorkspace.Cached
        }
        tag("chat_$CHAT_PERSONAL").performClick()
        waitExists(hasText(str(ConversationR.string.conversation_load_failed)))
        text(str(ConversationR.string.conversation_load_failed)).assertIsDisplayed()
        val retry = text(str(UiR.string.okou_retry)).assertIsDisplayed()
        complete(auth = true, org = true, prefs = true, list = true)
        retry.performClick()
        await { sessionState().stage == SessionStage.Ready }
        text(str(ConversationR.string.conversation_load_failed)).assertDoesNotExist()
    }

    @Test
    @Config(application = CachedConversationStartupApplication::class)
    fun cachedConversationUnderCachedStartupFailureRemainsReadable() {
        awaitCachedRow()
        onIdle { app.authorizationResponse.completeExceptionally(httpError(400, "BAD_REQUEST")) }
        await {
            sessionState().stage == SessionStage.Unavailable &&
                sessionState().opening is OpeningWorkspace.Cached
        }
        tag("chat_$CHAT_PERSONAL").performClick()
        waitExists(hasText("Native history reply", substring = true))
        text(str(ConversationR.string.conversation_load_failed)).assertDoesNotExist()
    }

    @Test
    @Config(application = CachedArtifactLinkStartupApplication::class)
    fun cachedConversationArtifactLinkUnderCachedStartupFailureRetriesStartup() {
        awaitCachedRow()
        val firstAuth = app.authorizationResponse
        val retryAuth = CompletableDeferred<Unit>()
        onIdle {
            app.authorizationResponse = retryAuth
            firstAuth.completeExceptionally(httpError(400, "BAD_REQUEST"))
        }
        await {
            sessionState().stage == SessionStage.Unavailable &&
                sessionState().opening is OpeningWorkspace.Cached
        }
        tag("chat_$CHAT_PERSONAL").performClick()
        waitExists(hasText("Checklist") and hasClickAction())
        node(hasText("Checklist") and hasClickAction()).assertEnabledAndClick()
        waitExists(hasText(str(UiR.string.okou_retry)))
        val retry = text(str(UiR.string.okou_retry)).assertIsDisplayed()
        complete(auth = true, org = true, prefs = true, list = true)
        retry.performClick()
        await { sessionState().stage == SessionStage.Ready }
        text(str(UiR.string.okou_retry)).assertDoesNotExist()
    }

    private fun awaitCachedRow() {
        await { listState()?.source == ChatListSource.Cache }
        tag("chat_list").performScrollToNode(hasText(CACHED_CHAT))
        text(CACHED_CHAT).assertExists()
    }

    private fun listModel() =
        sessionState().let {
            it.ready?.chats
                ?: (it.opening as? OpeningWorkspace.Authorized)?.chats
                ?: (it.opening as? OpeningWorkspace.Cached)?.chats
        }

    private fun listState() = listModel()?.uiState?.value

    private fun denyAuth() {
        onIdle { app.authorizationResponse.completeExceptionally(ApiFailure.Unauthenticated()) }
        text(str(SelectionR.string.auth_access_removed)).assertIsDisplayed()
    }

    private fun assertDraftState(
        input: Node,
        content: String,
        selection: TextRange,
        expectedBounds: DpRect? = null,
    ) {
        input.assertIsFocused().assert(hasText(content))
        assertEquals(selection, input.selectionRange())
        if (expectedBounds != null) assertEquals(expectedBounds, input.bounds())
    }

    private fun assertActive(vararg nodes: Node) = nodes.forEach { it.assertDisplayedAndEnabled() }

    private fun assertEnabled(vararg nodes: Node) = nodes.forEach { it.assertIsEnabled() }

    private fun assertNotEnabled(vararg nodes: Node) = nodes.forEach { it.assertIsNotEnabled() }

    private fun await(predicate: () -> Boolean) = compose.waitUntil(10_000, predicate)

    private fun openFilter(label: String) = clickThrough(desc("Filter"), text(label))

    private fun complete(
        auth: Boolean = false,
        org: Boolean = false,
        prefs: Boolean = false,
        list: Boolean = false,
        memberships: Boolean = false,
        waitAuthorized: Boolean = false,
        waitReady: Boolean = false,
    ) {
        onIdle {
            if (list) app.listResponse.complete(Unit)
            if (auth) app.authorizationResponse.complete(Unit)
            if (memberships) app.membershipsResponse.complete(Unit)
            if (org) app.organizationResponse.complete(Unit)
            if (prefs) app.preferencesResponse.complete(Unit)
        }
        if (waitAuthorized) await { sessionState().opening is OpeningWorkspace.Authorized }
        if (waitReady) await { sessionState().stage == SessionStage.Ready }
    }
}
