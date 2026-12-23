package ai.okou.android

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.api.generated.Organization
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.ThreadDetail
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
import ai.okou.android.chat.ChatChanges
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
import ai.okou.android.feature.updates.R as UpdatesR
import ai.okou.android.preferences.CachedMemberPreferences
import ai.okou.android.preferences.MemberColorTheme
import ai.okou.android.preferences.MemberPreferences
import ai.okou.android.preferences.MemberTheme
import ai.okou.android.settings.DefaultModelPreference
import ai.okou.android.settings.ModelCatalogItem
import ai.okou.android.settings.ModelProvider
import ai.okou.android.settings.UserModelCatalog
import ai.okou.android.updates.ControlledUpdates
import ai.okou.android.updates.UpdateCheck
import ai.okou.android.updates.UpdateInfo
import ai.okou.android.updates.updateRelease
import android.os.Looper
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.DpRect
import androidx.lifecycle.Lifecycle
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
import org.robolectric.Shadows.shadowOf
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
        val cachedPayload = cachedHistoryReply?.let {
            buildJsonObject { put("content", it) }.toString()
        }
        testChats =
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
                ) = record(eventId, threadId, "pinned", ",\"pinOrder\":\"$pinOrder\"")

                override suspend fun setMuted(threadId: String, muted: Boolean, eventId: String) =
                    record(eventId, threadId, "sort_touched", ",\"muted\":$muted")

                override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

                override suspend fun historySnapshot(threadId: String): HistorySnapshot =
                    throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

                override suspend fun historyRows(
                    threadId: String,
                    cursor: HistoryCursor,
                ): HistoryPage {
                    historyResponse.await()
                    if (cursor.seqId != 0L) return HistoryPage(emptyList(), cursor, false)
                    val wire =
                        if (cachedPayload != null)
                            historyEventWire(thread = threadId, payload = cachedPayload)
                        else historyEventWire(thread = threadId)
                    return HistoryPage(
                        listOf(HistoryEvent.decode(wire)),
                        HistoryCursor(HISTORY_LAST_EVENT, 37),
                        false,
                    )
                }

                override suspend fun markRead(threadId: String, throughEventId: String?) =
                    ReadState(CHAT_DATE)
            }
        val events =
            Json.decodeFromString<ChatEvents>(
                """{"events":[${chatEventWire(title = CACHED_CHAT)}],"hasMore":false}""",
            )
        val scopes =
            if (selectedAccess == null) listOf("org:member")
            else listOf("org:member", "org:member", "known")
        val identity =
            WorkspaceIdentity(
                BuildConfig.API_ORIGIN,
                "user-a",
                "previous-session",
                "org-a",
                scopeHash(scopes),
            )
        runBlocking {
            val now = System.currentTimeMillis()
            if (cachedPayload != null || seedChats) {
                val history =
                    if (cachedPayload != null)
                        ConversationHistorySync(testChats).synchronize(CHAT_PERSONAL, null)
                    else null
                chatCache
                    .open(identity) { true }
                    .use { cache ->
                        if (history != null) cache.saveHistory(history, now)
                        if (seedChats) {
                            val cp =
                                ChatCheckpoint(
                                    ChatArchive(emptyList()),
                                    ChatCursor(),
                                    events.events,
                                    events.events.single().cursor(),
                                )
                            cache.save(cp, now - chatCacheAgeMillis)
                        }
                    }
            }
            if (selectedAccess != null) {
                memberPreferencesCache.save(
                    identity,
                    CachedMemberPreferences(
                        MemberTheme.DARK,
                        MemberColorTheme.DAYDREAM,
                    ),
                )
            }
        }
        if (holdHistory) historyResponse = CompletableDeferred()
        super.onCreate()
    }

    private fun record(id: String, thread: String, kind: String, extra: String) =
        recordEdit(chatEventWire(id, 18, thread, kind, extra))

    protected fun recordEdit(event: String) {
        editTail = Json.decodeFromString("""{"events":[$event],"hasMore":false}""")
    }

    fun renameOnServer(title: String) =
        recordEdit(
            chatEventWire(
                "77777777-7777-4777-8777-777777777777",
                18,
                kind = "renamed",
                title = title,
            ),
        )

    fun completeAllResponses() {
        authorizationResponse.complete(Unit)
        membershipsResponse.complete(Unit)
        organizationResponse.complete(Unit)
        preferencesResponse.complete(Unit)
        listResponse.complete(Unit)
        projectResponse.complete(Unit)
        historyResponse.complete(Unit)
    }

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

            override suspend fun preferences(): MemberPreferences {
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
        recoveryService =
            object : AssistantRecoveryService by TestAssistantRecoveryService() {
                override suspend fun userModels() = models
            }
        super.onCreate()
    }

    override val cachedHistoryReply =
        (1..16).joinToString("\n", "**Native history** reply\n\n```kt\n", "\n```") {
            "val item$it = $it"
        }
}

internal abstract class PendingWorkspaceStartupFixture : MainActivityComposeFixture {
    @get:Rule override val compose = createAndroidComposeRule<MainActivity>()

    protected open val app: PendingWorkspaceApplication
        get() = compose.activity.application as PendingWorkspaceApplication

    protected open fun extraCleanup(application: PendingWorkspaceApplication): List<() -> Unit> =
        emptyList()

    @After
    fun close() {
        val a = app
        runAllCleanups(
            listOf<() -> Unit>(
                { compose.activityRule.scenario.close() },
                { a.completeAllResponses() },
                { runBlocking { a.chatCache.close() } },
            ) + extraCleanup(a),
        )
    }

    protected fun sessionState() = compose.runOnIdle {
        ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = PendingWorkspaceApplication::class,
)
internal class PendingWorkspaceRootTest : PendingWorkspaceStartupFixture() {
    private var connectorFixture: ConnectorApiFixture? = null

    override fun extraCleanup(application: PendingWorkspaceApplication): List<() -> Unit> = listOf {
        connectorFixture?.close()
    }

    @Test
    @Config(application = FreshWorkspaceAccessApplication::class)
    fun startupNewChatKeepsTheDraftAndSelectionAsActionsBecomeAvailable() {
        openStartupDraft()
        val input = tag("message_input")
        val add = tag("chat-options-button")
        val send = desc("Send")
        input.performClick().performTextReplacement("A startup draft")
        add.performTouchInput { click() }
        send.performTouchInput { click() }
        input.assertIsFocused().press(Key.Enter)
        input.performTextReplacement("A startup draft")
        val selection = TextRange(2, 9)
        input.performTextInputSelection(selection)
        val inputBounds = input.bounds()
        val addBounds = add.bounds()
        val sendBounds = send.bounds()
        complete(auth = true, org = true, waitAuthorized = true)
        add.assertIsEnabled()
        send.assertIsNotEnabled()
        input.assertIsFocused()
        complete(prefs = true, waitReady = true)
        assertEnabled(add, send)
        assertDraftState(input, "A startup draft", selection, inputBounds)
        assertEquals(addBounds, add.bounds())
        assertEquals(sendBounds, send.bounds())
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
        text("New Message").assertIsEnabled().performClick()
        val input = tag("message_input")
        input.performClick().performTextReplacement("Draft under the identified workspace")
        assertNotEnabled(tag("chat-options-button"), desc("Send"))
        complete(org = true, waitAuthorized = true)
        input.assertIsFocused().assert(hasText("Draft under the identified workspace"))
    }

    private fun openStartupDraft() {
        await { sessionState().opening is OpeningWorkspace.Cached }
        compose.onNode(hasText("New Message") and hasClickAction()).assertIsEnabled().performClick()
        tag("message_input").assertIsDisplayed()
        assertNotEnabled(
            tag("chat-options-button").assertIsDisplayed(),
            desc("Send").assertIsDisplayed(),
        )
    }

    @Test
    @Config(application = FreshWorkspaceAccessApplication::class)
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
        filter.assert(hasState("Archived"))
        openFilter("Chats")
        text(CACHED_CHAT).assertIsDisplayed()
        filter.performClick()
        val newProject = text("New project").assertIsEnabled()
        text("Chats").performClick()
        settingsEntry.performClick()
        assertNotEnabled(text("Appearance"), text("Language"), text("Time zone"))
        val creditBalance = text("Credit balance").assertIsEnabled()
        val creditBounds = creditBalance.bounds()
        val preparing = text(str(R.string.auth_preparing_workspace)).assertIsDisplayed()
        text("Workspace A").assertDoesNotExist()
        text("Subscriptions").assertIsEnabled()
        assertExists(text("English"), text("UTC", substring = true))
        waitAny(hasText("Dark"))
        text("Daydream").assertExists()
        clickBack()
        text(CACHED_CHAT).assertIsDisplayed()
        onIdle {
            app.authorizationResponse.complete(Unit)
            app.renameOnServer("Synced startup chat")
            app.listResponse.complete(Unit)
        }
        await { listState()?.source == ChatListSource.Network }
        text("Synced startup chat").assertIsDisplayed()
        text(CACHED_CHAT).assertDoesNotExist()
        assertEquals(searchBounds, search.bounds())
        assertEquals(avatarBounds, avatar.bounds())
        assertEquals(listBounds, list.bounds())
        filter.performClick()
        newProject.assertIsEnabled().performClick()
        desc("Project name").assertIsDisplayed()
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
        assertMissing(
            text(str(UiR.string.settings_tools)),
            text(str(SettingsR.string.settings_built_in_tools)),
        )
        text("System").assertExists()
    }

    @Test
    @Config(application = FreshWorkspaceAccessApplication::class)
    fun realtimeWaitsForReadyAndStaysConnectedInSettingsUntilStopped() {
        val source = app.realtimeService as TestRealtimeService
        awaitCachedRow()
        assertEquals(0, source.opened.get())
        complete(auth = true, org = true, list = true, waitAuthorized = true)
        assertEquals(0, source.opened.get())
        complete(prefs = true, waitReady = true)
        await { source.opened.get() == 1 }

        fun changeLimit(limit: Long) {
            onIdle {
                app.workspaceComputerLimit = limit
                source.invalidate(ChatChanges(organization = true))
            }
            await { sessionState().ready?.organization?.computerLimit == limit }
        }

        compose.openChatListSettings()
        text("Display mode").assertIsEnabled()
        changeLimit(11)
        assertEquals(1, source.opened.get())
        assertEquals(0, source.closed.get())

        val scenario = compose.activityRule.scenario
        scenario.moveToState(Lifecycle.State.CREATED)
        await {
            shadowOf(Looper.getMainLooper()).idle()
            source.closed.get() == 1
        }
        scenario.moveToState(Lifecycle.State.RESUMED)
        await { source.opened.get() == 2 }
        text("Display mode").assertIsEnabled()
        changeLimit(12)
        clickBack()
        desc("Settings").assertIsEnabled()
        assertEquals(2, source.opened.get())
        assertEquals(1, source.closed.get())
    }

    @Test
    @Config(application = FreshWorkspaceAccessApplication::class)
    fun updateDiscoveredDuringWorkspaceOpeningKeepsTheToolbarStable() {
        val search = tag("workspace_search_entry")
        val startupBounds = search.bounds()
        val release = updateRelease("99.0.0")
        val action = str(UpdatesR.string.updates_download)
        val button = desc(action)
        val previousService = app.updateService
        try {
            await { app.updates.state.value.check == UpdateCheck.Checked }
            onIdle {
                app.updateService =
                    ControlledUpdates().apply { response = UpdateInfo(null, release) }
                app.updates.check()
            }
            waitAny(hasContentDescription(action))
            assertActive(button)
            assertEquals(startupBounds, search.bounds())
            awaitCachedRow()
            // The update sits beside the filter menu rather than folding it into an overflow, and
            // Settings stays the avatar at the opposite edge.
            val filter = desc("Filter")
            val settings = desc("Settings")
            assertActive(filter, settings)
            filter.performClick()
            text("Chats").assertIsEnabled().performClick()
            complete(auth = true)
            awaitCachedRow()
            assertActive(filter, settings)
            settings.performClick()
            clickBack()
            button.assertIsDisplayed()
            assertEquals(startupBounds, search.bounds())
            complete(org = true, prefs = true, waitReady = true)
            assertActive(button)
            assertEquals(startupBounds, search.bounds())
        } finally {
            onIdle { app.updateService = previousService }
        }
    }

    @Test
    @Config(application = UncachedWorkspaceApplication::class)
    fun cacheMissWaitsForChatsInTheIdentifiedWorkspaceShell() {
        val skeleton = text("Loading chats…")
        await { sessionState().opening is OpeningWorkspace.Cached }
        compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
        skeleton.assertIsDisplayed()
        compose.runWithManualClock {
            complete(auth = true)
            await { app.listRequested.isCompleted }
            // Sample the handoff within the new read's delay.
            repeat(3) { compose.mainClock.advanceTimeByFrame() }
            skeleton.assertIsDisplayed()
        }
        val empty = str(R.string.chat_empty)
        text(empty).assertDoesNotExist()
        assertEnabled(desc("Filter"), desc("Settings"))
        complete(list = true)
        await { listState()?.source == ChatListSource.Network }
        waitAny(hasText(empty))
        skeleton.assertDoesNotExist()
    }

    @Test
    @Config(application = UncachedWorkspaceApplication::class)
    fun aFastChatListReadShowsTheEmptyStateWithoutASkeleton() {
        val skeleton = text("Loading chats…")
        compose.runWithManualClock {
            // Start the measurement at the list's first frame.
            val list = compose.onAllNodes(hasTestTag("chat_list"))
            await {
                compose.mainClock.advanceTimeByFrame()
                list.fetchSemanticsNodes().isNotEmpty()
            }
            compose.mainClock.advanceTimeBy(160)
            skeleton.assertDoesNotExist()
            complete(list = true, auth = true)
            await {
                val state = listState()
                state?.source == ChatListSource.Network &&
                    state.projectsPhase == ChatReadPhase.Ready
            }
            val empty = str(R.string.chat_empty)
            await {
                compose.mainClock.advanceTimeByFrame()
                skeleton.assertDoesNotExist()
                compose.onAllNodes(hasText(empty)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.mainClock.advanceTimeBy(160)
            text(empty).assertIsDisplayed()
            skeleton.assertDoesNotExist()
        }
    }

    @Test
    @Config(application = StaleCachedWorkspaceApplication::class)
    fun staleCacheStaysQuietWhileAuthorizationIsPending() {
        awaitCachedRow()
        assertMissing(text("Loading chats…"), tag("chat_list_feedback"))
        check(!app.listRequested.isCompleted)
    }

    @Test
    @Config(application = FreshWorkspaceAccessApplication::class)
    fun verificationFailureRetainsCachedRowsUntilTheRetrySucceeds() {
        awaitCachedRow()
        val row = tag("chat_$CHAT_PERSONAL")
        onIdle {
            val failed = app.authorizationResponse
            app.authorizationResponse = CompletableDeferred()
            failed.completeExceptionally(ApiFailure.Network(java.io.IOException("connection lost")))
        }
        await { sessionState().stage == SessionStage.Unavailable }
        assertActive(row)
        complete(auth = true)
        compose.waitThroughRetries { sessionState().opening is OpeningWorkspace.Authorized }
        assertActive(row)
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
        tag("chat_$CHAT_PERSONAL").assertIsEnabled().performClick()
        waitExists(hasText("View full code"))
        text("View full code").assertIsDisplayed().performClick()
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
        add.performClick()
        tag("chat-options-files").assertIsEnabled()
        complete(prefs = true, waitReady = true)
        assertEnabled(tag("chat-options-files"))
        compose
            .onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
            .performSemanticsAction(SemanticsActions.Dismiss)
        send.assertIsEnabled()
        waitExists(hasTestTag("composer-model") and isEnabled())
        assertEquals(modelBounds, model.bounds())
        assertDraftState(input, "A cached chat reply", selection, bounds)
    }

    @Test
    @Config(application = HeldConversationStartupApplication::class)
    fun uncachedConversationKeepsItsEditorWhileHistoryWaitsAndClosesOnDenial() {
        awaitCachedRow()
        tag("chat_$CHAT_PERSONAL").performClick()
        compose.mainClock.advanceTimeBy(304)
        desc(str(R.string.history_loading)).assertExists()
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
        onIdle {
            app.organizationResponse.completeExceptionally(ApiFailure.Http(403, null, null, null))
        }
        text(str(R.string.auth_access_removed)).assertIsDisplayed()
        assertMissing(tag("chat_list"), text(CACHED_CHAT), desc("Settings"))
    }

    @Test
    fun authorizedCacheOpensChatAndSearchWhilePreferencesAndLiveChatsWait() {
        tag("chat_list").assertExists()
        compose.mainClock.advanceTimeBy(304)
        text("Loading chats…").assertExists()
        text(CACHED_CHAT).assertDoesNotExist()
        desc("Search").assertIsEnabled()
        val searchEntry = tag("workspace_search_entry")
        val startupBounds = searchEntry.bounds()
        openAuthorizedCache()
        tag("chat_$CHAT_PERSONAL").assertIsEnabled().performClick()
        waitAny(hasText("Native history", substring = true))
        tag("message_input").assertExists()
        desc("Send").assertIsNotEnabled()
        clickBack()
        assertEnabled(text("New Message"), desc("Settings"))
        desc("Search").performClick()
        tag("chat_search_query").performTextReplacement("startup")
        text(CACHED_CHAT).performClick()
        tag("conversation").assertExists()
        compose.activityRule.scenario.recreate()
        assertExists(tag("conversation"), tag("message_input"))
        desc("Send").assertIsNotEnabled()
        complete(prefs = true)
        tag("message_input").assertExists()
        // The cached reply's run has not finished, so an empty composer offers to stop it.
        tag("composer-primary").assertContentDescriptionEquals(str(R.string.controls_stop))
        clickBack()
        tag("chat_search_query").assert(hasText("startup"))
        text(CACHED_CHAT).assertExists()
        clickBack()
        desc("Settings").assertExists()
        text("New Message").assertIsEnabled()
        assertEquals(startupBounds, searchEntry.bounds())
    }

    @Test
    fun workspaceSearchWaitsForAllIncludedScopesWhilePreferencesLoad() {
        openAuthorizedCache()
        desc("Search").performClick()
        tag("chat_search_query").performTextReplacement("unmatched term")
        await {
            val opening = sessionState().opening as? OpeningWorkspace.Authorized
            (opening?.entries?.search?.results?.value?.messages as? SearchRead.Ready)
                ?.rows
                ?.isEmpty() == true
        }
        compose.mainClock.advanceTimeBy(280)
        text("No results").assertDoesNotExist()
        text("Searching…").assertExists()
        tag("search_type_Workflows").performScrollTo().performClick()
        compose.mainClock.advanceTimeBy(280)
        tag("workflow_directory").assertIsDisplayed()
        tag("workflow_loading").assertExists()
        tag("search_type_All").performScrollTo().performClick()
        complete(prefs = true)
        waitAny(hasText("No results"))
    }

    @Test
    fun connectorsDirectoryOpensDuringPreparationAndStaysOpenWhenReady() {
        val searchEntry = tag("workspace_search_entry")
        searchEntry.assertIsDisplayed().assertIsEnabled().performClick()
        tag("search_type_Connectors").performScrollTo().performClick()
        tag("connector_filter").assertIsDisplayed()
        val fixture = ConnectorApiFixture().also { connectorFixture = it }
        onIdle {
            app.connectorService = fixture.service
            app.organizationResponse.complete(Unit)
        }
        complete(prefs = true, waitReady = true)
        tag("connector_filter").assertIsDisplayed()
        clickBack()
        tag("search_type_All").assertIsSelected()
        clickBack()
        assertActive(searchEntry)
        awaitCachedRow()
    }

    @Test
    fun terminalPreparationFailureShowsStatusWithoutAnActionInSettings() {
        openAuthorizedCache()
        onIdle {
            app.preferencesResponse.completeExceptionally(
                ApiFailure.Http(400, "BAD_REQUEST", null, null),
            )
        }
        await { sessionState().let { it.stage == SessionStage.Unavailable && !it.working } }
        compose.openChatListSettings()
        text(str(R.string.auth_unavailable)).performScrollTo().assertIsDisplayed()
        text(str(UiR.string.okou_retry)).assertDoesNotExist()
        clickBack()
        text(CACHED_CHAT).assertExists()
    }

    @Test
    fun temporaryPreferenceFailureRetriesWithoutInterruptingCachedChats() {
        openAuthorizedCache()
        desc("Search").performClick()
        text(CACHED_CHAT).assertExists()
        onIdle {
            val failed = app.preferencesResponse
            app.preferencesResponse = CompletableDeferred()
            failed.completeExceptionally(ApiFailure.Http(503, null, null, null))
        }
        await { sessionState().stage == SessionStage.Unavailable }
        text("Try again").assertDoesNotExist()
        text(CACHED_CHAT).assertExists()
        clickBack()
        compose.openChatListSettings()
        text(str(UiR.string.chat_list_first_load_failed)).performScrollTo().assertIsDisplayed()
        text("Try again").assertDoesNotExist()
        clickBack()
        tag("chat_list").performScrollToNode(hasText(CACHED_CHAT))
        val row = tag("chat_$CHAT_PERSONAL")
        row.assertIsEnabled().performSemanticsAction(SemanticsActions.OnLongClick)
        text("Mute chat").performClick()
        row.assert(hasState("Muted, Updating chat…"))
        assertEnabled(desc("Settings"), text("New Message"))
        row.performClick()
        tag("conversation").assertExists()
        text("Try again").assertDoesNotExist()
        assertExists(tag("conversation"), tag("message_input"))
        desc("Send").assertIsNotEnabled()
        complete(prefs = true)
        compose.waitThroughRetries { sessionState().stage == SessionStage.Ready }
        tag("message_input").assertExists()
        clickBack()
        assertExists(row, desc("Settings"))
    }

    @Test
    fun pinUsesTheSynchronizedListWhileTheNextRefreshWaits() {
        openAuthorizedCache()
        complete(list = true)
        await {
            listState()?.let { it.source == ChatListSource.Network && it.projectsSource != null } ==
                true
        }
        val chats = requireNotNull(listModel())
        onIdle {
            app.listResponse = CompletableDeferred()
            chats.refresh()
        }
        await { listState()?.listPhase == ChatReadPhase.Loading }
        text("Refreshing chats…").assertDoesNotExist()
        val row = hasTestTag("chat_$CHAT_PERSONAL")
        compose.onNode(row).performSemanticsAction(SemanticsActions.OnLongClick)
        text("Pin chat").performClick()
        waitAny(row and hasState("Pinned, Updating chat…"))
        text("Refreshing chats…").assertDoesNotExist()
        complete(list = true)
        waitAny(row and hasState("Pinned"))
        text("Couldn’t confirm the chat change.").assertDoesNotExist()
    }

    private fun openAuthorizedCache() {
        complete(org = true)
        awaitCachedRow()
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
        text(str(R.string.auth_access_removed)).assertIsDisplayed()
    }

    private fun assertDraftState(
        input: SemanticsNodeInteraction,
        content: String,
        selection: TextRange,
        expectedBounds: DpRect? = null,
    ) {
        input.assertIsFocused().assert(hasText(content))
        assertEquals(selection, input.selectionRange())
        if (expectedBounds != null) assertEquals(expectedBounds, input.bounds())
    }

    private fun assertActive(vararg nodes: SemanticsNodeInteraction) = nodes.forEach {
        it.assertIsDisplayed().assertIsEnabled()
    }

    private fun assertEnabled(vararg nodes: SemanticsNodeInteraction) = nodes.forEach {
        it.assertIsEnabled()
    }

    private fun assertNotEnabled(vararg nodes: SemanticsNodeInteraction) = nodes.forEach {
        it.assertIsNotEnabled()
    }

    private fun assertExists(vararg nodes: SemanticsNodeInteraction) = nodes.forEach {
        it.assertExists()
    }

    private fun hasState(value: String) =
        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, value)

    private fun await(predicate: () -> Boolean) = compose.waitUntil(10_000, predicate)

    private fun clickBack() = desc("Back").performClick()

    private fun openFilter(label: String) {
        desc("Filter").performClick()
        text(label).performClick()
    }

    private fun onIdle(block: () -> Unit) = compose.runOnIdle(block)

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

private const val CACHED_CHAT = "Saved startup chat"
