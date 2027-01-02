package ai.okou.android.auth

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.ConversationShareVisibilityAudience
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.RunControlIntent
import ai.okou.android.chat.RunControlKind
import ai.okou.android.chat.SearchArtifactHit
import ai.okou.android.preferences.*
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*

class CanonicalWorkspaceSessionTest {
    private val server = MockWebServer()

    @Before fun start() = server.start()

    @After fun stop() = server.shutdown()

    private fun owner(timezone: String? = "Asia/Shanghai", workspaceId: String = "org-a") =
        CanonicalWorkspaceSession(
            WorkspaceIdentity(server.url("/").toString(), "user-a", "session-a", workspaceId),
            WorkspaceTokenProvider { "token" },
            ::testImageContext,
            TEST_APP_VERSION,
            MemberLocale.ZH_HANT,
            timezone,
        )

    private fun preferencesBody(
        timezone: String = "UTC",
        memoryInitialized: Boolean = true,
    ): String =
        TEST_PREFERENCES.replace("UTC", timezone).let {
            if (memoryInitialized) it
            else it.replace("\"memoryInitialized\":true", "\"memoryInitialized\":false")
        }

    private fun enqueuePreferences(timezone: String = "UTC", memoryInitialized: Boolean = true) =
        server.enqueueBody(preferencesBody(timezone, memoryInitialized))

    private fun sessionTest(
        block: suspend (CanonicalWorkspaceSession) -> Unit,
    ) = runTest { owner().use { block(it) } }

    @Test
    fun preferenceUpdateUsesTheCanonicalScopedRouteAndOnlyTheSelectedFields() = sessionTest {
        enqueuePreferences()
        it.memberPreferences.updatePreferences(
            MemberPreferencesUpdate(locale = MemberLocale.ZH_HANT),
        )
        val request = server.requireRequest("POST", "/api/user-preferences")
        assertEquals("Bearer token", request.getHeader("Authorization"))
        assertEquals("Android", request.getHeader("X-Client-Type"))
        assertEquals("""{"locale":"zh-Hant"}""", request.body.readUtf8())
    }

    @Test
    fun initializedCanonicalPreferencesNeedNoWrite() = sessionTest {
        enqueuePreferences(timezone = "America/Coyhaique")
        assertEquals("America/Coyhaique", it.memberPreferences.preferences().timezone)
        assertEquals(1, server.requestCount)
        assertEquals("/api/user-preferences", server.requireRequest().path)
    }

    @Test
    fun missingPreferencesOrMemoryUsesCanonicalIdempotentInitialization() = runTest {
        for (response in
            listOf(
                MockResponse()
                    .setResponseCode(409)
                    .setBody("""{"error":{"code":"NOT_INITIALIZED","message":"Initialize"}}"""),
                MockResponse().setBody(preferencesBody(memoryInitialized = false)),
            )) {
            server.enqueue(response)
            enqueuePreferences()
            owner().use { assertEquals("UTC", it.memberPreferences.preferences().timezone) }
            server.requireRequest()
            val initialize = server.requireRequest("POST", "/api/user-preferences/initialize")
            val expected = """{"timezone":"Asia/Shanghai","locale":"zh-Hant"}"""
            assertEquals(expected, initialize.body.readUtf8())
        }
    }

    @Test
    fun unsupportedDeviceTimezoneUsesTheServerDefaultDuringInitialization() = runTest {
        val timezone = initialTimezone("GMT+05:30")
        assertNull(timezone)
        server.enqueue(httpStatusResponse(409))
        enqueuePreferences(timezone = "America/Los_Angeles")
        owner(timezone).use {
            assertEquals("America/Los_Angeles", it.memberPreferences.preferences().timezone)
        }
        server.requireRequest()
        val initialize = server.requireRequest()
        assertEquals("/api/user-preferences/initialize", initialize.path)
        assertEquals("""{"locale":"zh-Hant"}""", initialize.body.readUtf8())
    }

    @Test
    fun organizationMustMatchTheActiveWorkspace() = runTest {
        server.enqueueBody(
            """{"id":"org-b","name":"Other","tier":"pro","role":"member","computerLimit":5}""",
        )
        owner().use { expectFailure<ApiFailure.Unauthenticated> { it.organization() } }
        assertEquals("/api/org", server.requireRequest().path)
        val body = """{"id":"org-a","name":"A","tier":"pro","role":"member","computerLimit":5}"""
        server.enqueueBody(body)
        owner().use { assertEquals("org-a", it.organization().id) }
    }

    @Test
    fun closingWorkspaceImmediatelyRejectsFurtherRequests() = sessionTest { session ->
        val body = """{"id":"org-a","name":"A","tier":"pro","role":"member","computerLimit":5}"""
        server.enqueueBody(body)
        assertEquals("org-a", session.organization().id)
        session.close()
        expectFailure<IllegalStateException> { session.organization() }
        expectFailure<IllegalStateException> { session.composer.newChatReady() }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun settingsPreferencesAndInstructionsShareTheWorkspaceTransportAndRetireTogether() =
        sessionTest { session ->
            server.enqueueJson(
                """{"id":"org-a","name":"A","tier":"pro","role":"member","computerLimit":5}""",
                """{"enabled":["_debug"]}""",
                preferencesBody(),
                """{"orgId":"org-a","userId":"user-a","content":"Notes","updatedAt":"2026-11-14T00:00:00Z","version":"v1"}""",
            )
            val settings = session.settings
            val preferences = session.memberPreferences
            val instructions = session.personalInstructions
            assertEquals("org-a", session.organization().id)
            assertEquals(listOf("_debug"), settings.featureSwitches().enabled)
            assertEquals("UTC", preferences.preferences().timezone)
            assertEquals("Notes", instructions.personalInstructions().content)

            val header = "X-Client-Session-Id"
            val id = checkNotNull(server.requireRequest("GET", "/api/org").getHeader(header))
            for (path in
                listOf(
                    "/api/feature-switches/enabled",
                    "/api/user-preferences",
                    "/api/instructions",
                )) {
                assertEquals(id, server.requireRequest("GET", path).getHeader(header))
            }
            session.close()
            expectFailure<IllegalStateException> { settings.featureSwitches() }
            expectFailure<IllegalStateException> { preferences.preferences() }
            expectFailure<IllegalStateException> { instructions.personalInstructions() }
            assertEquals(4, server.requestCount)
        }

    @Test
    fun listAndHistoryShareOneSessionWhilePreservingTheDisplayedReadBoundary() = sessionTest {
        val receipt = """{"lastReadAt":"$CHAT_DATE"}"""
        server.enqueueJson(receipt, receipt)
        assertEquals(CHAT_DATE, it.chatList.markRead(CHAT_PERSONAL).lastReadAt)
        assertEquals(CHAT_DATE, it.conversation.markRead(CHAT_PERSONAL, CHAT_EVENT).lastReadAt)

        val path = "/api/chat-threads/$CHAT_PERSONAL/mark-read"
        val explicit = server.requireRequest("POST", path)
        val displayed = server.requireRequest("POST", "$path?throughEventId=$CHAT_EVENT")
        val session = checkNotNull(explicit.getHeader("X-Client-Session-Id"))
        assertEquals(session, displayed.getHeader("X-Client-Session-Id"))
        assertNotEquals(
            explicit.getHeader("X-Client-Request-Id"),
            displayed.getHeader("X-Client-Request-Id"),
        )
    }

    @Test
    fun messageAndArtifactSearchShareTheSessionAndKeepTheFirstPage() = sessionTest { session ->
        val thumbnail = "https://example.org/cover.png"
        val message =
            """{"chatThreadId":"$CHAT_PERSONAL","role":"user","content":"launch notes","createdAt":"$CHAT_DATE","seqId":23,"runId":null}"""
        server.enqueueJson(
            """{"results":[{"chatThreadId":"$CHAT_PERSONAL","matchedMessage":$message,"matchedRanges":[{"start":0,"end":6}]}]}""",
            """{"userId":"user-a","orgId":"org-a","reset":true,"throughSeq":1,"more":false,"deletes":[],"favorites":{"reset":true,"more":false,"throughSeq":0,"upserts":[],"deletes":[]},"upserts":[{"threadId":null,"artifact":{"id":"cover","kind":"image","title":"launch cover","thumbnail":{"url":"$thumbnail"},"createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}}]}""",
        )

        val search = session.search
        val hit = search.searchMessages("launch").single()
        assertEquals(CHAT_PERSONAL, hit.threadId)
        assertEquals(23L, hit.seqId)
        session.artifacts.refreshDirectory("user-a", "org-a") { true }
        val query = ArtifactQuery(keyword = "launch")
        val page = search.searchArtifacts(query)
        assertEquals(
            SearchArtifactHit("cover", "launch cover", ArtifactKind.Image, thumbnail),
            page.hits.single(),
        )
        assertNull(page.nextCursor)
        assertTrue(search.searchArtifacts(query.copy(excludedIds = setOf("cover"))).hits.isEmpty())

        val messages = server.requireRequest("GET", "/api/chat/search?keyword=launch")
        val catalog = server.requireRequest()
        val url = checkNotNull(catalog.requestUrl)
        assertEquals("/api/artifacts/sync", url.encodedPath)
        assertEquals("favoritesSince=-1", url.query)
        val sessionId = checkNotNull(messages.getHeader("X-Client-Session-Id"))
        assertEquals(sessionId, catalog.getHeader("X-Client-Session-Id"))
    }

    @Test
    fun replacingTheWorkspaceRetiresSearchAndProvidesANewRealtimeService() = runTest {
        val (search, realtime) = owner().use { it.search to it.realtime }
        owner(workspaceId = "org-b").use { replacement ->
            server.enqueueJson(
                """{"results":[]}""",
                """{"userId":"user-a","orgId":"org-b","reset":true,"throughSeq":0,"more":false,"deletes":[],"upserts":[],"favorites":{"reset":true,"more":false,"throughSeq":0,"upserts":[],"deletes":[]}}""",
            )
            expectFailure<IllegalStateException> { search.searchMessages("launch") }
            val query = ArtifactQuery(keyword = "launch")
            expectFailure<IllegalStateException> { search.searchArtifacts(query) }
            val active = replacement.search
            val updates = replacement.realtime
            assertNotSame(realtime, updates)
            assertTrue(active.searchMessages("launch").isEmpty())
            replacement.artifacts.refreshDirectory("user-a", "org-b") { true }
            assertTrue(active.searchArtifacts(query).hits.isEmpty())
            assertSame(active, replacement.search)
            assertSame(updates, replacement.realtime)
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun replacingTheWorkspaceRetiresBothListTransports() = runTest {
        val retired = owner().use { it.chatList }
        val archive = server.url("/archive").toString()
        owner().use { replacement ->
            server.enqueueJson("""{"events":[],"hasMore":false}""", """{"chatThreads":[]}""")
            expectFailure<IllegalStateException> { retired.chatEvents(null) }
            expectFailure<IllegalStateException> { retired.chatArchive(archive) }
            assertTrue(replacement.chatList.chatEvents(null).events.isEmpty())
            assertTrue(replacement.chatList.chatArchive(archive).chatThreads.isEmpty())
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun replacingTheWorkspaceRetiresConversationRequestsAndSignedHistory() = runTest {
        val retired = owner().use { it }
        val archive = server.url("/history").toString()
        val cursors = mapOf(CHAT_PERSONAL to HistoryCursor())
        val interrupt =
            RunControlIntent(CHAT_EVENT, CHAT_PERSONAL, RunControlKind.Interrupt, HISTORY_RUN)
                .request()

        owner(workspaceId = "org-b").use { replacement ->
            server.enqueueBody("${historyEventWire()}\n")
            server.enqueueJson("""{"events":{"$CHAT_PERSONAL":[]},"notFoundThreads":[]}""")
            server.enqueue("""{"threadId":"$CHAT_PERSONAL"}""".toJsonResponse(201))
            server.enqueueJson(
                """{"id":"$CHAT_EVENT","audience":"private","revision":null,"organization":{"id":"org-b","name":"B"}}""",
            )

            expectFailure<IllegalStateException> { retired.conversation.historyArchive(archive) }
            expectFailure<IllegalStateException> { retired.historyWarming.historyCatchUp(cursors) }
            expectFailure<IllegalStateException> { retired.conversation.sendControl(interrupt) }
            expectFailure<IllegalStateException> {
                retired.conversationRunUsage.read(CHAT_PERSONAL, listOf(HISTORY_RUN))
            }
            expectFailure<IllegalStateException> {
                retired.conversationSharing.conversationShareVisibility(CHAT_EVENT)
            }

            val rows = replacement.conversation.historyArchive(archive)
            assertEquals(HISTORY_LAST_EVENT, rows.single().id)
            assertNull(server.requireRequest("GET", "/history").getHeader("Authorization"))
            val batch = replacement.historyWarming.historyCatchUp(cursors)
            assertTrue(batch.events.getValue(CHAT_PERSONAL).isEmpty())
            assertEquals(CHAT_PERSONAL, replacement.conversation.sendControl(interrupt).threadId)
            val link = replacement.conversationSharing.conversationShareVisibility(CHAT_EVENT)
            assertEquals(ConversationShareVisibilityAudience.PRIVATE, link.audience)
            assertEquals("org-b", link.organization.id)
            assertEquals(4, server.requestCount)
        }
    }

    @Test
    fun incompleteInitializationNeverGrantsReadyPreferences() = sessionTest {
        enqueuePreferences(memoryInitialized = false)
        enqueuePreferences(memoryInitialized = false)
        expectFailure<IllegalStateException> { it.memberPreferences.preferences() }
    }
}
