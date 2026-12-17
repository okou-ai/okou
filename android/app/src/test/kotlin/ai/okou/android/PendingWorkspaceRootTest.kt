package ai.okou.android

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.AndroidUpdates
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.api.generated.Organization
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.api.generated.UserModels
import ai.okou.android.api.generated.UserModelsModelsItem
import ai.okou.android.api.generated.UserModelsModelsItemProvider
import ai.okou.android.api.generated.UserModelsPreference
import ai.okou.android.api.generated.UserPreferences
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.auth.Authentication
import ai.okou.android.auth.MembershipAccess
import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.SessionStage
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.auth.scopeHash
import ai.okou.android.chat.AssistantRecoveryService
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ChatAttachmentService
import ai.okou.android.chat.ChatCheckpoint
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.ChatCursor
import ai.okou.android.chat.ChatListSource
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ConversationHistorySync
import ai.okou.android.chat.DraftChatAttachment
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.HistoryPage
import ai.okou.android.chat.SearchRead
import ai.okou.android.chat.ServerDraftTarget
import ai.okou.android.chat.cursor
import ai.okou.android.chat.plainDraftDocument
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.preferences.CachedMemberPreferences
import ai.okou.android.updates.ControlledUpdates
import ai.okou.android.updates.UpdateCheck
import ai.okou.android.updates.updateRelease
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.ViewModelProvider
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** External responses are controllable, with the real Activity and disk cache. */
open class PendingWorkspaceApplication : TestOkouApplication() {
    protected open val selectedAccess: MembershipAccess? = null
    protected open val seedChats = true
    protected open val cachedHistoryReply: String? = null
    protected open val holdHistory = false
    var historyResponse = CompletableDeferred(Unit)
    protected open val chatCacheAgeMillis = 0L
    var authorizationResponse = CompletableDeferred<Unit>()
    var membershipsResponse = CompletableDeferred(Unit)
    var organizationResponse = CompletableDeferred<Unit>()
    @Volatile var listResponse = CompletableDeferred<Unit>()
    val listRequested = CompletableDeferred<Unit>()
    var projectResponse = CompletableDeferred(Unit)
    var preferencesResponse = CompletableDeferred<Unit>()
    @Volatile private var editTail = ChatEvents(emptyList(), false)

    override fun createAuthentication(): Authentication {
        val access = selectedAccess ?: return super.createAuthentication()
        return TestAuthentication(testAuthenticationState().copy(membershipAccess = listOf(access)))
            .apply {
                refreshAction = { authorizationResponse.await() }
                membershipsAction = {
                    membershipsResponse.await()
                    available
                }
            }
    }

    override fun onCreate() {
        val cachedPayload = cachedHistoryReply?.let { reply ->
            buildJsonObject { put("content", reply) }.toString()
        }
        chatService =
            object : TestChatService() {

                override suspend fun projectSnapshot() =
                    super.projectSnapshot().also { projectResponse.await() }

                override suspend fun chatEvents(since: Long?): ChatEvents {
                    listRequested.complete(Unit)
                    listResponse.await()
                    val tail = editTail
                    return if (since == null) tail
                    else tail.copy(events = tail.events.filter { it.cursor().seqId > since })
                }

                override suspend fun setPinned(
                    threadId: String,
                    pinOrder: String?,
                    eventId: String,
                ) =
                    recordEdit(
                        chatEventWire(
                            id = eventId,
                            seq = 18,
                            thread = threadId,
                            kind = "pinned",
                            extra = ",\"pinOrder\":\"$pinOrder\"",
                        ),
                    )

                override suspend fun setMuted(threadId: String, muted: Boolean, eventId: String) =
                    recordEdit(
                        chatEventWire(
                            id = eventId,
                            seq = 18,
                            thread = threadId,
                            kind = "sort_touched",
                            extra = ",\"muted\":$muted",
                        ),
                    )

                override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

                override suspend fun historySnapshot(threadId: String): HistorySnapshot =
                    throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

                override suspend fun historyRows(
                    threadId: String,
                    cursor: HistoryCursor,
                ): HistoryPage {
                    historyResponse.await()
                    return if (cursor.seqId == 0L) {
                        val wire =
                            if (cachedPayload != null)
                                historyEventWire(thread = threadId, payload = cachedPayload)
                            else historyEventWire(thread = threadId)
                        HistoryPage(
                            listOf(HistoryEvent.decode(wire)),
                            HistoryCursor(HISTORY_LAST_EVENT, 37),
                            false,
                        )
                    } else HistoryPage(emptyList(), cursor, false)
                }

                override suspend fun markRead(threadId: String, throughEventId: String?) =
                    ReadState(CHAT_DATE)
            }
        val events =
            Json.decodeFromString<ChatEvents>(
                """{"events":[${chatEventWire(title = CACHED_CHAT)}],"hasMore":false}""",
            )
        val identity =
            WorkspaceIdentity(
                BuildConfig.API_ORIGIN,
                "user-a",
                "previous-session",
                "org-a",
                if (selectedAccess == null) scopeHash(listOf("org:member"))
                else scopeHash(listOf("org:member", "org:member", "known")),
            )
        runBlocking {
            if (cachedPayload != null) {
                val checkpoint =
                    ConversationHistorySync(chatService).synchronize(CHAT_PERSONAL, null)
                chatCache
                    .open(identity) { true }
                    .use {
                        it.saveHistory(checkpoint, System.currentTimeMillis())
                    }
            }
            if (seedChats) {
                chatCache
                    .open(identity) { true }
                    .use { cache ->
                        cache.save(
                            ChatCheckpoint(
                                ChatArchive(emptyList()),
                                ChatCursor(),
                                events.events,
                                events.events.single().cursor(),
                            ),
                            System.currentTimeMillis() - chatCacheAgeMillis,
                        )
                    }
            }
            if (selectedAccess != null) {
                memberPreferencesCache.save(
                    identity,
                    CachedMemberPreferences(
                        UserPreferencesTheme.DARK,
                        UserPreferencesColorTheme.DAYDREAM,
                    ),
                )
            }
        }
        if (holdHistory) historyResponse = CompletableDeferred()
        super.onCreate()
    }

    protected fun recordEdit(event: String) {
        editTail = Json.decodeFromString("""{"events":[$event],"hasMore":false}""")
    }

    fun renameOnServer(title: String) =
        recordEdit(
            chatEventWire(
                id = "77777777-7777-4777-8777-777777777777",
                seq = 18,
                kind = "renamed",
                title = title,
            ),
        )

    override fun createWorkspaceSession(
        identity: WorkspaceIdentity,
        tokens: WorkspaceTokenProvider,
    ): WorkspaceSession {
        val service = super.createWorkspaceSession(identity, tokens)
        return object : WorkspaceSession by service {
            override val connectors
                get() = connectorService

            override suspend fun organization(): Organization {
                organizationResponse.await()
                return service.organization()
            }

            override suspend fun preferences(): UserPreferences {
                preferencesResponse.await()
                return service.preferences()
            }
        }
    }
}

open class FreshWorkspaceAccessApplication : PendingWorkspaceApplication() {
    override val selectedAccess = MembershipAccess("org-a", "org:member", emptyList())

    override fun onCreate() {
        val drafts = mutableMapOf<ServerDraftTarget, ComposerDraft>()
        composerService =
            object : ChatComposerService by TestChatComposerService() {
                override val attachmentService =
                    object : ChatAttachmentService {
                        override suspend fun uploadChatAttachment(
                            file: File,
                            attachment: DraftChatAttachment,
                            progress: (Long) -> Unit,
                        ) = error("Unexpected upload")

                        override suspend fun saveAttachmentDraft(
                            target: ServerDraftTarget,
                            text: String,
                            attachments: List<ChatAttachmentReference>,
                        ) {
                            drafts[target] = plainDraftDocument(text, attachments)
                        }
                    }

                override suspend fun newChatReady() = true

                override suspend fun composerDraft(target: ServerDraftTarget) =
                    drafts[target] ?: plainDraftDocument("")

                override suspend fun saveComposerDraft(target: ServerDraftTarget, text: String) {
                    drafts[target] = plainDraftDocument(text)
                }
            }
        super.onCreate()
    }
}

class UncachedWorkspaceApplication : FreshWorkspaceAccessApplication() {
    override val seedChats = false
}

class StaleCachedWorkspaceApplication : FreshWorkspaceAccessApplication() {
    override val chatCacheAgeMillis = 11 * 60_000L
}

open class HeldConversationStartupApplication : FreshWorkspaceAccessApplication() {
    override val holdHistory = true
}

class CachedConversationStartupApplication : HeldConversationStartupApplication() {
    override fun onCreate() {
        val selectableModels =
            UserModels(
                UserModelsPreference("auto", null, emptyMap()),
                listOf(
                    UserModelsModelsItem(
                        "auto",
                        "Okou",
                        UserModelsModelsItemProvider.BUILT_IN,
                        "Okou",
                    ),
                    UserModelsModelsItem(
                        "gpt-test",
                        "GPT 5.6 Sol",
                        UserModelsModelsItemProvider.CODEX,
                        "GPT 5.6 Sol",
                    ),
                ),
            )
        recoveryService =
            object : AssistantRecoveryService by TestAssistantRecoveryService() {
                override suspend fun userModels() = selectableModels
            }
        super.onCreate()
    }

    override val cachedHistoryReply =
        (1..16).joinToString("\n", "**Native history** reply\n\n```kt\n", "\n```") {
            "val item$it = $it"
        }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = PendingWorkspaceApplication::class,
)
class PendingWorkspaceRootTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app
        get() = compose.activity.application as PendingWorkspaceApplication

    private var connectorFixture: ConnectorApiFixture? = null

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
            runBlocking { application.chatCache.close() }
            connectorFixture?.close()
        }
    }

    @Test
    @Config(application = FreshWorkspaceAccessApplication::class)
    fun startupNewChatKeepsTheDraftAndSelectionAsActionsBecomeAvailable() {
        openStartupDraft()
        val input = compose.onNodeWithTag("message_input")
        val add = compose.onNodeWithTag("chat-options-button")
        val send = compose.onNodeWithContentDescription("Send")
        input.performClick().performTextReplacement("A startup draft")
        add.performTouchInput { click() }
        send.performTouchInput { click() }
        input.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        input.performTextReplacement("A startup draft")
        val selection = TextRange(2, 9)
        input.performTextInputSelection(selection)
        val inputBounds = input.getUnclippedBoundsInRoot()
        val addBounds = add.getUnclippedBoundsInRoot()
        val sendBounds = send.getUnclippedBoundsInRoot()

        compose.runOnIdle {
            app.authorizationResponse.complete(Unit)
            app.organizationResponse.complete(Unit)
        }
        compose.waitUntil(10_000) { sessionState().opening is OpeningWorkspace.Authorized }
        add.assertIsEnabled()
        send.assertIsNotEnabled()
        input.assertIsFocused()
        compose.runOnIdle { app.preferencesResponse.complete(Unit) }
        compose.waitUntil(10_000) { sessionState().stage == SessionStage.Ready }

        add.assertIsEnabled()
        send.assertIsEnabled()
        input.assertIsFocused().assert(hasText("A startup draft"))
        assertEquals(
            selection,
            input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
        assertEquals(inputBounds, input.getUnclippedBoundsInRoot())
        assertEquals(addBounds, add.getUnclippedBoundsInRoot())
        assertEquals(sendBounds, send.getUnclippedBoundsInRoot())
    }

    @Test
    @Config(
        application = FreshWorkspaceAccessApplication::class,
        qualifiers = "en-rUS-w1000dp-h800dp",
    )
    fun wideStartupNewChatKeepsEmptyDraftSendDisabled() {
        openStartupDraft()
        compose.onNodeWithTag("chat_list").assertIsDisplayed()
        compose.runOnIdle {
            app.authorizationResponse.complete(Unit)
            app.organizationResponse.complete(Unit)
            app.preferencesResponse.complete(Unit)
        }
        compose.waitUntil(10_000) { sessionState().stage == SessionStage.Ready }
        compose.onNodeWithTag("chat-options-button").assertIsEnabled()
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
    }

    @Test
    fun startupNewChatDoesNotNeedCachedWorkspacePermissions() {
        compose.waitUntil(10_000) {
            sessionState().opening is OpeningWorkspace.CheckingAccess
        }
        compose.onNodeWithText("New chat").assertIsEnabled().performClick()
        val input = compose.onNodeWithTag("message_input")
        input.performClick().performTextReplacement("Draft under the identified workspace")
        compose.onNodeWithTag("chat-options-button").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
        compose.runOnIdle { app.organizationResponse.complete(Unit) }
        compose.waitUntil(10_000) { sessionState().opening is OpeningWorkspace.Authorized }
        input.assertIsFocused().assert(hasText("Draft under the identified workspace"))
    }

    private fun openStartupDraft() {
        compose.waitUntil(10_000) {
            sessionState().opening is OpeningWorkspace.Cached
        }
        compose.onNode(hasText("New chat") and hasClickAction()).assertIsEnabled().performClick()
        compose.onNodeWithTag("message_input").assertIsDisplayed()
        compose.onNodeWithTag("chat-options-button").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithContentDescription("Send").assertIsDisplayed().assertIsNotEnabled()
    }

    @Test
    @Config(application = FreshWorkspaceAccessApplication::class)
    fun coldStartShowsLocalControlsAndCachedContentBeforeWorkspaceReads() {
        val avatar = compose.onNodeWithContentDescription("Switch workspace", substring = true)
        val filter = compose.onNodeWithContentDescription("Filter")
        val settingsEntry = compose.onNodeWithContentDescription("Settings")
        val search = compose.onNodeWithTag("workspace_search_entry")
        compose.runOnIdle { app.membershipsResponse = CompletableDeferred() }
        awaitCachedRow()
        avatar.assertIsDisplayed().assertIsEnabled()
        filter.assertIsDisplayed().assertIsEnabled()
        settingsEntry.assertIsDisplayed().assertIsEnabled()
        val searchBounds = search.getUnclippedBoundsInRoot()
        val avatarBounds = avatar.getUnclippedBoundsInRoot()
        val list = compose.onNodeWithTag("chat_list")
        val listBounds = list.getUnclippedBoundsInRoot()
        check(!app.listRequested.isCompleted)
        val row = compose.onNodeWithTag("chat_$CHAT_PERSONAL")
        row.assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithContentDescription("Loading chats…").assertDoesNotExist()
        compose
            .onNodeWithContentDescription(app.getString(R.string.chat_syncing))
            .assertDoesNotExist()
        filter.assertIsEnabled().performClick()
        compose.onNodeWithText("Archived").performClick()
        compose.onNodeWithTag("chat_filter_heading").assert(hasText("Archived"))
        filter.performClick()
        compose.onNodeWithText("Inbox").performClick()
        compose.onNodeWithText(CACHED_CHAT).assertIsDisplayed()

        filter.performClick()
        val newProject = compose.onNodeWithText("New Project").assertIsEnabled()
        compose.onNodeWithText("Inbox").performClick()
        settingsEntry.performClick()
        compose.onNodeWithText("Display mode").assertIsNotEnabled()
        val creditBalance = compose.onNodeWithText("Credit balance").assertIsEnabled()
        val creditBounds = creditBalance.getUnclippedBoundsInRoot()
        val preparing = compose.onNodeWithText(app.getString(R.string.auth_preparing_workspace))
        preparing.assertIsDisplayed()
        compose.onNodeWithText("Workspace A").assertDoesNotExist()
        compose.onNodeWithText("Model accounts").assertIsEnabled()
        compose.onNodeWithText("Language").assertIsNotEnabled()
        compose.onNodeWithText("English").assertExists()
        compose.onNodeWithText("Time zone").assertIsNotEnabled()
        compose.onNodeWithText("UTC", substring = true).assertExists()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("Dark").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Daydream").assertExists()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText(CACHED_CHAT).assertIsDisplayed()

        compose.runOnIdle {
            app.authorizationResponse.complete(Unit)
            app.renameOnServer("Synced startup chat")
            app.listResponse.complete(Unit)
        }
        compose.waitUntil(10_000) { listState()?.source == ChatListSource.Network }
        compose.onNodeWithText("Synced startup chat").assertIsDisplayed()
        compose.onNodeWithText(CACHED_CHAT).assertDoesNotExist()
        assertEquals(searchBounds, search.getUnclippedBoundsInRoot())
        assertEquals(avatarBounds, avatar.getUnclippedBoundsInRoot())
        assertEquals(listBounds, list.getUnclippedBoundsInRoot())
        filter.performClick()
        newProject.assertIsEnabled().performClick()
        compose.onNodeWithContentDescription("Project name").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.openChatListSettings()
        compose.runOnIdle { app.organizationResponse.complete(Unit) }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("Workspace A").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(creditBounds, creditBalance.getUnclippedBoundsInRoot())
        preparing.assertIsDisplayed()
        compose.onNodeWithText("Dark").assertExists()
        val account = compose.onNodeWithText("Account and security")
        val timezone = compose.onNodeWithText("Time zone")
        val accountGap =
            account.getUnclippedBoundsInRoot().top - timezone.getUnclippedBoundsInRoot().bottom
        compose.runOnIdle {
            app.membershipsResponse.complete(Unit)
            app.preferencesResponse.complete(Unit)
        }
        compose.waitUntil(10_000) { sessionState().stage == SessionStage.Ready }
        preparing.assertDoesNotExist()
        assertEquals(creditBounds, creditBalance.getUnclippedBoundsInRoot())
        assertEquals(
            accountGap,
            account.getUnclippedBoundsInRoot().top - timezone.getUnclippedBoundsInRoot().bottom,
        )
        compose.onNodeWithText("Display mode").assertIsEnabled()
        creditBalance.assertIsEnabled()
        compose.onNodeWithText("Model accounts").assertIsEnabled()
        compose.onNodeWithText(app.getString(UiR.string.settings_tools)).assertDoesNotExist()
        compose
            .onNodeWithText(app.getString(SettingsR.string.settings_built_in_tools))
            .assertDoesNotExist()
        compose.onNodeWithText("Follow system").assertExists()
    }

    @Test
    @Config(application = FreshWorkspaceAccessApplication::class)
    fun updateDiscoveredDuringWorkspaceOpeningKeepsTheToolbarStable() {
        val search = compose.onNodeWithTag("workspace_search_entry")
        val startupBounds = search.getUnclippedBoundsInRoot()
        val release = updateRelease("99.0.0")
        val action = app.getString(R.string.updates_download)
        val button = compose.onNodeWithContentDescription(action)
        val overflow = compose.onNodeWithContentDescription("More actions")
        val previousService = app.updateService
        try {
            compose.waitUntil(10_000) { app.updates.state.value.check == UpdateCheck.Checked }
            compose.runOnIdle {
                app.updateService =
                    ControlledUpdates().apply { response = AndroidUpdates(null, release) }
                app.updates.check()
            }
            compose.waitUntil(10_000) {
                compose.onAllNodesWithContentDescription(action).fetchSemanticsNodes().isNotEmpty()
            }
            button.assertIsDisplayed().assertIsEnabled()
            assertEquals(startupBounds, search.getUnclippedBoundsInRoot())

            awaitCachedRow()
            overflow.performClick()
            compose.onNodeWithText("Filter").assertIsEnabled()
            compose.onNodeWithText("Settings").assertIsEnabled()
            compose.runOnIdle { app.authorizationResponse.complete(Unit) }
            awaitCachedRow()
            compose.onNodeWithText("Filter").assertIsEnabled()
            compose.onNodeWithText("Settings").assertIsEnabled().performClick()
            compose.onNodeWithContentDescription("Back").performClick()
            button.assertIsDisplayed()
            assertEquals(startupBounds, search.getUnclippedBoundsInRoot())

            compose.runOnIdle {
                app.organizationResponse.complete(Unit)
                app.preferencesResponse.complete(Unit)
            }
            compose.waitUntil(10_000) { sessionState().stage == SessionStage.Ready }
            button.assertIsDisplayed().assertIsEnabled()
            assertEquals(startupBounds, search.getUnclippedBoundsInRoot())
        } finally {
            compose.runOnIdle { app.updateService = previousService }
        }
    }

    @Test
    @Config(application = UncachedWorkspaceApplication::class)
    fun cacheMissWaitsForChatsInTheIdentifiedWorkspaceShell() {
        val skeleton = compose.onNodeWithContentDescription("Loading chats…")
        compose.waitUntil(10_000) { sessionState().opening is OpeningWorkspace.Cached }
        compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
        skeleton.assertIsDisplayed()

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { app.authorizationResponse.complete(Unit) }
            compose.waitUntil(10_000) { app.listRequested.isCompleted }
            // Sample the handoff within the new read's delay.
            repeat(3) { compose.mainClock.advanceTimeByFrame() }
            skeleton.assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
        }
        val empty = compose.activity.getString(R.string.chat_empty)
        compose.onNodeWithText(empty).assertDoesNotExist()
        compose.onNodeWithContentDescription("Filter").assertIsEnabled()
        compose.onNodeWithContentDescription("Settings").assertIsEnabled()

        compose.runOnIdle { app.listResponse.complete(Unit) }
        compose.waitUntil(10_000) { listState()?.source == ChatListSource.Network }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText(empty).fetchSemanticsNodes().isNotEmpty()
        }
        skeleton.assertDoesNotExist()
    }

    @Test
    @Config(application = UncachedWorkspaceApplication::class)
    fun aFastChatListReadShowsTheEmptyStateWithoutASkeleton() {
        val skeleton = compose.onNodeWithContentDescription("Loading chats…")
        compose.mainClock.autoAdvance = false
        try {
            // Start the measurement at the list's first frame.
            val list = compose.onAllNodes(hasTestTag("chat_list"))
            compose.waitUntil(10_000) {
                compose.mainClock.advanceTimeByFrame()
                list.fetchSemanticsNodes().isNotEmpty()
            }
            compose.mainClock.advanceTimeBy(160)
            skeleton.assertDoesNotExist()
            compose.runOnIdle {
                app.listResponse.complete(Unit)
                app.authorizationResponse.complete(Unit)
            }
            compose.waitUntil(10_000) {
                val state = listState()
                state?.source == ChatListSource.Network &&
                    state.projectsPhase == ChatReadPhase.Ready
            }
            val empty = compose.activity.getString(R.string.chat_empty)
            compose.waitUntil(10_000) {
                compose.mainClock.advanceTimeByFrame()
                skeleton.assertDoesNotExist()
                compose.onAllNodesWithText(empty).fetchSemanticsNodes().isNotEmpty()
            }
            compose.mainClock.advanceTimeBy(160)
            compose.onNodeWithText(empty).assertIsDisplayed()
            skeleton.assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    @Config(application = StaleCachedWorkspaceApplication::class)
    fun staleCacheShowsSyncProgressWhileAuthorizationIsPending() {
        awaitCachedRow()
        compose
            .onNodeWithContentDescription(app.getString(R.string.chat_syncing))
            .assertIsDisplayed()
        compose.onNodeWithContentDescription("Loading chats…").assertDoesNotExist()
        check(!app.listRequested.isCompleted)
    }

    @Test
    @Config(application = FreshWorkspaceAccessApplication::class)
    fun verificationFailureRetainsCachedRowsUntilTheRetrySucceeds() {
        awaitCachedRow()
        val row = compose.onNodeWithTag("chat_$CHAT_PERSONAL")
        compose.runOnIdle {
            val failed = app.authorizationResponse
            app.authorizationResponse = CompletableDeferred()
            failed.completeExceptionally(ApiFailure.Network(java.io.IOException("connection lost")))
        }
        compose.waitUntil(10_000) { sessionState().stage == SessionStage.Unavailable }
        row.assertIsDisplayed().assertIsEnabled()
        compose.runOnIdle { app.authorizationResponse.complete(Unit) }
        compose.waitThroughRetries { sessionState().opening is OpeningWorkspace.Authorized }
        row.assertIsDisplayed().assertIsEnabled()
    }

    @Test
    @Config(application = FreshWorkspaceAccessApplication::class)
    fun clerkDenialClosesTheStartupDraft() {
        openStartupDraft()
        compose.onNodeWithTag("message_input").performClick().performTextReplacement("Local draft")
        compose.runOnIdle {
            app.authorizationResponse.completeExceptionally(ApiFailure.Unauthenticated())
        }
        compose
            .onNodeWithText(compose.activity.getString(R.string.auth_access_removed))
            .assertIsDisplayed()
        compose.onNodeWithTag("message_input").assertDoesNotExist()
    }

    @Test
    @Config(application = CachedConversationStartupApplication::class)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun cachedConversationKeepsItsDraftAcrossStagedReadiness() {
        awaitCachedRow()
        compose.onNodeWithTag("chat_$CHAT_PERSONAL").assertIsEnabled().performClick()
        val viewCode = "View full code"
        compose.waitUntilExactlyOneExists(hasText(viewCode), 10_000)
        compose.onNodeWithText(viewCode).assertIsDisplayed().performClick()
        compose.waitUntilExactlyOneExists(
            hasContentDescription("Copy code") and isEnabled(),
            10_000,
        )
        compose.onNodeWithTag("conversation_full_code").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        val input = compose.onNodeWithTag("message_input")
        val add = compose.onNodeWithTag("chat-options-button")
        val send = compose.onNodeWithContentDescription("Send")
        add.assertIsDisplayed().assertIsNotEnabled()
        send.assertIsDisplayed().assertIsNotEnabled()
        input.performClick().performTextReplacement("A cached chat reply")
        val selection = TextRange(2, 8)
        input.performTextInputSelection(selection)
        val bounds = input.getUnclippedBoundsInRoot()

        compose.runOnIdle {
            app.authorizationResponse.complete(Unit)
            app.organizationResponse.complete(Unit)
        }
        compose.waitUntil(10_000) { sessionState().opening is OpeningWorkspace.Authorized }
        add.assertIsEnabled()
        send.assertIsNotEnabled()
        input.assertIsFocused().assert(hasText("A cached chat reply"))
        assertEquals(
            selection,
            input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
        add.performClick()
        compose.onNodeWithTag("chat-options-files").assertIsEnabled()
        compose.onNodeWithTag("chat-options-connectors").assertDoesNotExist()
        val model = compose.onNodeWithTag("chat-options-model")
        model.assertIsDisplayed().assertIsNotEnabled()
        val modelBounds = model.getUnclippedBoundsInRoot()

        compose.runOnIdle { app.preferencesResponse.complete(Unit) }
        compose.waitUntil(10_000) { sessionState().stage == SessionStage.Ready }
        compose.waitUntilExactlyOneExists(hasTestTag("chat-options-model") and isEnabled(), 10_000)
        compose.onNodeWithTag("chat-options-files").assertIsEnabled()
        model.assertIsDisplayed().assertIsEnabled()
        assertEquals(modelBounds, model.getUnclippedBoundsInRoot())
        compose
            .onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
            .performSemanticsAction(SemanticsActions.Dismiss)
        send.assertIsEnabled()
        input.assertIsFocused().assert(hasText("A cached chat reply"))
        assertEquals(
            selection,
            input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
        assertEquals(bounds, input.getUnclippedBoundsInRoot())
    }

    @Test
    @Config(application = HeldConversationStartupApplication::class)
    fun uncachedConversationKeepsItsEditorWhileHistoryWaitsAndClosesOnDenial() {
        awaitCachedRow()
        compose.onNodeWithTag("chat_$CHAT_PERSONAL").performClick()
        compose.mainClock.advanceTimeBy(304)
        compose.onNodeWithContentDescription(app.getString(R.string.history_loading)).assertExists()
        compose.onNodeWithTag("message_input").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("chat-options-button").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
        compose.runOnIdle {
            app.authorizationResponse.completeExceptionally(ApiFailure.Unauthenticated())
        }
        compose.onNodeWithText(app.getString(R.string.auth_access_removed)).assertIsDisplayed()
        compose.onNodeWithTag("message_input").assertDoesNotExist()
    }

    @Test
    @Config(application = FreshWorkspaceAccessApplication::class)
    fun clerkDenialRetiresTheLocallyRestoredChatList() {
        awaitCachedRow()
        compose.runOnIdle {
            app.authorizationResponse.completeExceptionally(ApiFailure.Unauthenticated())
        }
        compose
            .onNodeWithText(compose.activity.getString(R.string.auth_access_removed))
            .assertIsDisplayed()
        compose.onNodeWithText(CACHED_CHAT).assertDoesNotExist()
    }

    @Test
    @Config(application = FreshWorkspaceAccessApplication::class)
    fun lateOrganizationDenialRetiresTheVisibleCachedWorkspace() {
        compose.runOnIdle { app.authorizationResponse.complete(Unit) }
        awaitCachedRow()
        compose.runOnIdle {
            app.organizationResponse.completeExceptionally(ApiFailure.Http(403, null, null, null))
        }
        compose
            .onNodeWithText(compose.activity.getString(R.string.auth_access_removed))
            .assertIsDisplayed()
        compose.onNodeWithTag("chat_list").assertDoesNotExist()
        compose.onNodeWithText(CACHED_CHAT).assertDoesNotExist()
        compose.onNodeWithContentDescription("Settings").assertDoesNotExist()
    }

    @Test
    fun authorizedCacheOpensChatAndSearchWhilePreferencesAndLiveChatsWait() {
        compose.onNodeWithTag("chat_list").assertExists()
        compose.mainClock.advanceTimeBy(304)
        compose.onNodeWithContentDescription("Loading chats…").assertExists()
        compose.onNodeWithText(CACHED_CHAT).assertDoesNotExist()
        compose.onNodeWithContentDescription("Search workspace").assertIsEnabled()
        val searchEntry = compose.onNodeWithTag("workspace_search_entry")
        val startupBounds = searchEntry.getUnclippedBoundsInRoot()
        compose.runOnIdle { app.organizationResponse.complete(Unit) }
        awaitCachedRow()
        compose.onNodeWithTag("chat_$CHAT_PERSONAL").assertIsEnabled().performClick()
        compose.waitUntil(10_000) {
            compose
                .onAllNodesWithText("Native history", substring = true)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        compose.onNodeWithTag("message_input").assertExists()
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("New chat").assertIsEnabled()
        compose.onNodeWithContentDescription("Settings").assertIsEnabled()
        compose.onNodeWithContentDescription("Search workspace").performClick()
        compose.onNodeWithTag("chat_search_query").performTextReplacement("startup")
        compose.onNodeWithText(CACHED_CHAT).performClick()
        compose.onNodeWithTag("conversation").assertExists()

        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("conversation").assertExists()
        compose.onNodeWithTag("message_input").assertExists()
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
        compose.runOnIdle { app.preferencesResponse.complete(Unit) }
        compose.onNodeWithTag("message_input").assertExists()
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithTag("chat_search_query").assert(hasText("startup"))
        compose.onNodeWithText(CACHED_CHAT).assertExists()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("Settings").assertExists()
        compose.onNodeWithText("New chat").assertIsEnabled()
        assertEquals(startupBounds, searchEntry.getUnclippedBoundsInRoot())
    }

    @Test
    fun workspaceSearchWaitsForAllIncludedScopesWhilePreferencesLoad() {
        compose.runOnIdle { app.organizationResponse.complete(Unit) }
        awaitCachedRow()
        compose.onNodeWithContentDescription("Search workspace").performClick()
        compose.onNodeWithTag("chat_search_query").performTextReplacement("unmatched term")
        compose.waitUntil(10_000) {
            val opening = sessionState().opening as? OpeningWorkspace.Authorized
            (opening?.entries?.search?.results?.value?.messages as? SearchRead.Ready)
                ?.rows
                ?.isEmpty() == true
        }
        compose.mainClock.advanceTimeBy(280)
        compose.onNodeWithText("No matching results").assertDoesNotExist()
        compose.onNodeWithContentDescription("Searching…").assertExists()

        compose.onNodeWithTag("search_type_Workflows").performScrollTo().performClick()
        compose.mainClock.advanceTimeBy(280)
        compose.onNodeWithTag("workflow_directory").assertIsDisplayed()
        compose.onNodeWithTag("workflow_loading").assertExists()

        compose.onNodeWithTag("search_type_All").performScrollTo().performClick()
        compose.runOnIdle { app.preferencesResponse.complete(Unit) }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("No matching results").fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun connectorsDirectoryOpensDuringPreparationAndStaysOpenWhenReady() {
        val searchEntry = compose.onNodeWithTag("workspace_search_entry")
        searchEntry.assertIsDisplayed().assertIsEnabled().performClick()
        compose.onNodeWithTag("search_type_Connectors").performScrollTo().performClick()
        compose.onNodeWithTag("connector_filter").assertIsDisplayed()
        val fixture = ConnectorApiFixture().also { connectorFixture = it }
        compose.runOnIdle {
            app.connectorService = fixture.service
            app.organizationResponse.complete(Unit)
        }
        compose.runOnIdle { app.preferencesResponse.complete(Unit) }
        compose.waitUntil(10_000) { sessionState().stage == SessionStage.Ready }
        compose.onNodeWithTag("connector_filter").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        searchEntry.assertIsDisplayed().assertIsEnabled()
        awaitCachedRow()
    }

    @Test
    fun terminalPreparationFailureShowsStatusWithoutAnActionInSettings() {
        compose.runOnIdle { app.organizationResponse.complete(Unit) }
        awaitCachedRow()
        compose.runOnIdle {
            app.preferencesResponse.completeExceptionally(
                ApiFailure.Http(400, "BAD_REQUEST", null, null),
            )
        }
        compose.waitUntil(10_000) {
            val state = sessionState()
            state.stage == SessionStage.Unavailable && !state.working
        }
        compose.openChatListSettings()
        compose
            .onNodeWithText(app.getString(R.string.auth_unavailable))
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.retry)).assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText(CACHED_CHAT).assertExists()
    }

    @Test
    fun temporaryPreferenceFailureRetriesWithoutInterruptingCachedChats() {
        compose.runOnIdle { app.organizationResponse.complete(Unit) }
        awaitCachedRow()
        compose.onNodeWithContentDescription("Search workspace").performClick()
        compose.onNodeWithText(CACHED_CHAT).assertExists()
        compose.runOnIdle {
            val failed = app.preferencesResponse
            app.preferencesResponse = CompletableDeferred()
            failed.completeExceptionally(ApiFailure.Http(503, null, null, null))
        }
        compose.waitUntil(10_000) { sessionState().stage == SessionStage.Unavailable }
        compose.onNodeWithText("Try again").assertDoesNotExist()
        compose.onNodeWithText(CACHED_CHAT).assertExists()
        compose.onNodeWithContentDescription("Back").performClick()

        compose.openChatListSettings()
        compose
            .onNodeWithText(app.getString(UiR.string.chat_list_first_load_failed))
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText("Try again").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()

        compose.onNodeWithTag("chat_list").performScrollToNode(hasText(CACHED_CHAT))
        val row = compose.onNodeWithTag("chat_$CHAT_PERSONAL")
        row.assertIsEnabled().performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText("Mute chat").performClick()
        row.assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription,
                "Muted, Updating chat…",
            ),
        )
        compose.onNodeWithContentDescription("Settings").assertIsEnabled()
        compose.onNodeWithText("New chat").assertIsEnabled()
        row.performClick()
        compose.onNodeWithTag("conversation").assertExists()
        compose.onNodeWithText("Try again").assertDoesNotExist()
        compose.onNodeWithTag("conversation").assertExists()
        compose.onNodeWithTag("message_input").assertExists()
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
        compose.runOnIdle { app.preferencesResponse.complete(Unit) }
        compose.waitThroughRetries { sessionState().stage == SessionStage.Ready }
        compose.onNodeWithTag("message_input").assertExists()
        compose.onNodeWithContentDescription("Back").performClick()
        row.assertExists()
        compose.onNodeWithContentDescription("Settings").assertExists()
    }

    @Test
    fun pinUsesTheSynchronizedListWhileTheNextRefreshWaits() {
        compose.runOnIdle { app.organizationResponse.complete(Unit) }
        awaitCachedRow()
        compose.runOnIdle { app.listResponse.complete(Unit) }
        compose.waitUntil(10_000) {
            val list = listState()
            list?.source == ChatListSource.Network && list.projectsSource != null
        }

        val chats = requireNotNull(listModel())
        compose.runOnIdle {
            app.listResponse = CompletableDeferred()
            chats.refresh()
        }
        compose.waitUntil(10_000) { listState()?.listPhase == ChatReadPhase.Loading }
        compose.onNodeWithText("Refreshing chats…").assertDoesNotExist()
        val row = hasTestTag("chat_$CHAT_PERSONAL")
        compose.onNode(row).performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText("Pin chat").performClick()

        val pendingPin =
            SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription,
                "Pinned, Updating chat…",
            )
        compose.waitUntil(10_000) {
            compose.onAllNodes(row.and(pendingPin)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Refreshing chats…").assertDoesNotExist()
        compose.runOnIdle { app.listResponse.complete(Unit) }
        val confirmedPin =
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Pinned")
        compose.waitUntil(10_000) {
            compose.onAllNodes(row.and(confirmedPin)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Couldn’t confirm the chat change.").assertDoesNotExist()
    }

    private fun awaitCachedRow() {
        val list = compose.onNodeWithTag("chat_list")
        compose.waitUntil(10_000) { listState()?.source == ChatListSource.Cache }
        list.performScrollToNode(hasText(CACHED_CHAT))
        compose.onNodeWithText(CACHED_CHAT).assertExists()
    }

    private fun sessionState() = compose.runOnIdle {
        ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value
    }

    private fun listModel() =
        sessionState().let {
            it.ready?.chats
                ?: (it.opening as? OpeningWorkspace.Authorized)?.chats
                ?: (it.opening as? OpeningWorkspace.Cached)?.chats
        }

    private fun listState() = listModel()?.uiState?.value
}

private const val CACHED_CHAT = "Saved startup chat"
