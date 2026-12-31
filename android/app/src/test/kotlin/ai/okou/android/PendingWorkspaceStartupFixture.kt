package ai.okou.android

import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import ai.okou.android.api.generated.artifacts.ArtifactSyncPage
import ai.okou.android.auth.*
import ai.okou.android.auth.scopeHash
import ai.okou.android.chat.*
import ai.okou.android.preferences.*
import ai.okou.android.settings.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.*
import org.robolectric.annotation.*

internal const val CACHED_CHAT = "Saved startup chat"

/** External responses are controllable, with the real Activity and disk cache. */
open class PendingWorkspaceApplication : TestOkouApplication() {
    protected open val selectedAccess: MembershipAccess? = null
    protected open val seedChats = true
    protected open val cachedArtifacts: ArtifactSyncPage? = null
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
                    listRequested.signalAndAwait { listResponse.await() }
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
                    throw httpError(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND")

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
                    val rows = listOf(HistoryEvent.decode(wire))
                    return HistoryPage(rows, HistoryCursor(HISTORY_LAST_EVENT, 37), false)
                }

                override suspend fun markRead(threadId: String, throughEventId: String?) =
                    ReadState(CHAT_DATE)
            }
        val jsonText = """{"events":[${chatEventWire(title = CACHED_CHAT)}],"hasMore":false}"""
        val events = Json.decodeFromString<ChatEvents>(jsonText)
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
                        cachedArtifacts?.let {
                            cache.writeArtifactDirectory(ArtifactSyncPage.serializer(), it)
                        }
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
                val cachedMemberPreferences =
                    CachedMemberPreferences(MemberTheme.DARK, MemberColorTheme.DAYDREAM)
                memberPreferencesCache.save(identity, cachedMemberPreferences)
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
            renamedChatWire("77777777-7777-4777-8777-777777777777", 18, title),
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
                    stubAttachmentService(
                        upload = { _, _ -> error("Unexpected upload") },
                        save = { target, text, attachments ->
                            drafts[target] = plainDraftDocument(text, attachments)
                        },
                    )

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

open class HeldConversationStartupApplication : FreshWorkspaceAccessApplication() {
    override val holdHistory = true
}

class UnscopedSettingsColdStartApplication : PendingWorkspaceApplication() {
    override val selectedAccess = MembershipAccess("org-a", "org:member", permissions = null)
    override val seedChats = false
    override val accountProfile = testAccountProfile
}

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = PendingWorkspaceApplication::class,
)
internal abstract class PendingWorkspaceStartupFixture : MainActivityFixture() {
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

    protected fun sessionState() = onIdle { compose.activity.sessionModel().uiState.value }
}
