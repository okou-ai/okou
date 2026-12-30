package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.chat.ChatResourceOrigin
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.link
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class ChatResourcesOriginTest : ArtifactPreviewUiFixture() {
    private val relations = "/api/chat-threads/$CHAT_PERSONAL/relations"
    private val open = mutableStateOf(true)
    private val origin = "Source conversation"

    private fun mountResources(
        model: ArtifactCatalogModel,
        extraThreads: List<ConfirmedChat> = emptyList(),
        onOpenLink: (ConversationLink, String) -> Unit = { _, _ -> },
    ) {
        val threads =
            listOf(testConfirmedChat(CHAT_IN_PROJECT, origin, hidden = false)) + extraThreads
        val history =
            ChatResourceHistory(
                ChatResourceHistory.Status.Available,
                ChatResourceHistory.References(
                    external = null,
                    forwarded = ChatResourceOrigin.Forwarded(CHAT_IN_PROJECT, HISTORY_RUN).link(),
                    workflows = null,
                ),
            )
        compose.setOkouContent {
            if (open.value) {
                ChatResourcesScreen(
                    model = model,
                    threadId = CHAT_PERSONAL,
                    wide = false,
                    onClose = { open.value = false },
                    history = history,
                    resourceFocusKey = null,
                    resolveRelatedChats = threads::visibleRelatedChatTitles,
                    onResourceFocusTaken = {},
                    onOpenLink = onOpenLink,
                    actions = rememberArtifactPreviewActions(),
                )
            }
        }
    }

    @Test
    fun originStaysHiddenAcrossHeldAndFailedReopenUntilRelatedAccessRecovers() =
        ChatListApiFixture().use { api ->
            val model = createModel(api)
            val denial = LatchGate()
            api.interceptCommandPath("$relations/communications") {
                denial.hold(10)
                httpStatusResponse(403)
            }
            val recheck = LatchGate()
            releaseLatches(denial.release, recheck.release) {
                mountResources(model)
                waitMainIdle { denial.started.count == 0L }
                waitMainText("No artifacts yet")
                text(origin).assertIsDisplayed().assertHasClickAction()
                denial.release.signalAndAwait {
                    waitMainText("Related chats are no longer available")
                }
                assertMissing(origin, "Origin")

                clickBack()
                tag("chat_artifact_resources").assertDoesNotExist()
                api.commandResponse = { request ->
                    if (request.requestUrl?.encodedPath?.startsWith("$relations/") == true) {
                        recheck.hold(10)
                        httpStatusResponse(503, retryAfter = "0")
                    } else null
                }
                updateAndSettle { open.value = true }
                tag("chat_artifact_resources").assertIsDisplayed()
                waitMainIdle("related read on reopen") { recheck.started.count == 0L }
                assertDisplayed("No artifacts yet", "Related chats are no longer available")
                assertMissing(origin, "Origin")
                recheck.release.signalAndAwait {
                    compose.waitForRetryError("Couldn’t load related chats")
                }
                assertMissing(origin, "Origin")

                api.commandResponse = { null }
                compose.runOnIdle(model::pauseAndResume)
                waitMainText(origin)
                text(origin).assertIsDisplayed().assertHasClickAction()
                assertDisplayed("Origin")
            }
        }

    @Test
    fun unavailableOriginStaysHiddenAcrossEvictionFailureAndPartialRefreshUntilRecovered() =
        ChatListApiFixture().use { api ->
            api.isAdditionalHistoryThread = { true }
            val peerId = "66666666-6666-4666-8666-666666666666"
            val peerTitle = "Eligible peer"
            val chatQuery = ArtifactQuery(chatThreadId = CHAT_PERSONAL)
            val opened = mutableListOf<ConversationLink>()
            var loadRelated: suspend (ConfirmedRelatedChats?) -> ConfirmedRelatedChats? = { it }
            val cache =
                RelatedResourcesTestCache { id, stored ->
                    if (id == CHAT_PERSONAL) loadRelated(stored) else stored
                }
            val model = createModel(api, cache)
            fun setRelations(children: () -> MockResponse, communications: () -> MockResponse) {
                api.commandResponse = { request ->
                    when (request.requestUrl?.encodedPath) {
                        "$relations/children" -> children()
                        "$relations/communications" -> communications()
                        else -> null
                    }
                }
            }
            fun evictChatFromRelatedCache() {
                repeat(8) { index ->
                    val other =
                        ArtifactQuery(chatThreadId = "10000000-1000-4000-8000-00000000000$index")
                    compose.runOnIdle {
                        if (index == 0) model.setActive(true, other)
                        else model.query(other, debounce = false)
                    }
                    waitMainIdle("evict related cache $index") {
                        val state = model.observeCatalog(other).value.relatedChats
                        state.confirmed != null && !state.checking
                    }
                }
                compose.runOnIdle { model.setActive(false) }
                assertNull(
                    compose.runOnIdle {
                        model.observeCatalog(chatQuery).value.relatedChats.confirmed
                    },
                )
            }
            fun childItem(id: String, title: String, status: String) =
                """{"id":"$CHAT_PERSONAL","threadId":"$id","title":"$title","status":"$status","sourceRunId":"$HISTORY_RUN","createdAt":"$CHAT_DATE"}"""
            fun commItem(id: String, title: String, status: String) =
                """{"threadId":"$id","title":"$title","status":"$status","sentCount":1,"receivedCount":0,"lastMessageAt":"$CHAT_DATE"}"""

            setRelations(
                children = {
                    """{"items":[${childItem(peerId, peerTitle, "idle")}]}""".toJsonResponse()
                },
                communications = {
                    """{"items":[${commItem(CHAT_IN_PROJECT, "Origin", "unavailable")}]}"""
                        .toJsonResponse()
                },
            )
            mountResources(
                model = model,
                extraThreads = listOf(testConfirmedChat(peerId, peerTitle, hidden = false)),
                onOpenLink = { link, _ -> opened += link },
            )
            waitMainText(peerTitle)
            waitMainIdle("initial related chat cache save") {
                val state = model.observeCatalog(chatQuery).value.relatedChats
                state.confirmed != null &&
                    !state.checking &&
                    cache.peekRelated(CHAT_PERSONAL) != null
            }
            text(peerTitle).assertIsDisplayed().assertHasClickAction()
            assertMissing(origin, "Origin")

            clickBack()
            tag("chat_artifact_resources").assertDoesNotExist()
            evictChatFromRelatedCache()

            val restoreGate = SuspendGate()
            loadRelated = { stored ->
                restoreGate.hold()
                stored
            }
            completeOnExit(restoreGate.release) {
                updateAndSettle { open.value = true }
                tag("chat_artifact_resources").assertIsDisplayed()
                waitMainIdle("held disk restore") { restoreGate.started.isCompleted }
                assertMissing(origin, "Origin")
                restoreGate.release.complete(Unit)
                waitMainText(peerTitle)
                assertMissing(origin, "Origin")
            }

            clickBack()
            tag("chat_artifact_resources").assertDoesNotExist()
            loadRelated = { it }
            evictChatFromRelatedCache()

            loadRelated = { throw IOException("disk read failed") }
            val failGate = LatchGate()
            setRelations(
                children = {
                    failGate.hold(10)
                    httpStatusResponse(503, retryAfter = "0")
                },
                communications = { httpStatusResponse(503, retryAfter = "0") },
            )
            releaseLatches(failGate.release) {
                updateAndSettle { open.value = true }
                tag("chat_artifact_resources").assertIsDisplayed()
                waitMainIdle("held http failure after disk error") { failGate.started.count == 0L }
                assertMissing(origin, "Origin")
                failGate.release.signalAndAwait {
                    compose.waitForRetryError("Couldn’t load related chats")
                }
                assertMissing(origin, "Origin")
            }

            setRelations(
                children = {
                    """{"items":[${childItem(CHAT_IN_PROJECT, "Child origin", "idle")},${childItem(peerId, peerTitle, "idle")}]}"""
                        .toJsonResponse()
                },
                communications = { httpStatusResponse(503, retryAfter = "0") },
            )
            compose.runOnIdle(model::pauseAndResume)
            val snackbar =
                hasText("Couldn’t load related chats") and inTag("artifact_refresh_feedback")
            compose.waitThroughRetries { hasAny(hasText(peerTitle)) && hasAny(snackbar) }
            node(snackbar).assertIsDisplayed()
            assertMissing(origin, "Origin", "Child origin")
            text(peerTitle).assertIsDisplayed().assertHasClickAction()
            text(peerTitle).performClick()
            assertEquals(listOf(ConversationLink.Chat(peerId, null)), opened)

            setRelations(
                children = {
                    """{"items":[${childItem(peerId, peerTitle, "idle")}]}""".toJsonResponse()
                },
                communications = { """{"items":[]}""".toJsonResponse() },
            )
            compose.runOnIdle(model::pauseAndResume)
            waitMainText(origin)
            text(origin).assertIsDisplayed().assertHasClickAction()
            assertDisplayed("Origin", peerTitle)
        }

    @Test
    fun unavailableChildSuppressesTheOrigin() =
        checkUnavailableOrigin(child = "unavailable", communication = "idle")

    @Test
    fun unavailableCommunicationSuppressesTheOrigin() =
        checkUnavailableOrigin(child = "idle", communication = "unavailable")

    private fun checkUnavailableOrigin(child: String, communication: String) =
        ChatListApiFixture().use { api ->
            api.interceptCommandPath("$relations/children") {
                """{"items":[{"id":"$CHAT_PERSONAL","threadId":"$CHAT_IN_PROJECT","title":"Child","status":"$child","sourceRunId":"$HISTORY_RUN","createdAt":"$CHAT_DATE"}]}"""
                    .toJsonResponse()
            }
            api.interceptCommandPath("$relations/communications") {
                """{"items":[{"threadId":"$CHAT_IN_PROJECT","title":"Peer","status":"$communication","sentCount":1,"receivedCount":0,"lastMessageAt":"$CHAT_DATE"}]}"""
                    .toJsonResponse()
            }
            mountResources(createModel(api))
            waitMainText("No chat resources yet")
            assertMissing(origin, "Origin", "Child", "Peer")
        }
}

private class RelatedResourcesTestCache(
    private val onLoadRelated: suspend (String, ConfirmedRelatedChats?) -> ConfirmedRelatedChats?,
) : ArtifactCatalogCache {
    private val related = ConcurrentHashMap<String, ConfirmedRelatedChats>()

    fun peekRelated(threadId: String): ConfirmedRelatedChats? = related[threadId]

    override suspend fun loadArtifactCatalog(threadId: String): ConfirmedArtifactCatalog? = null

    override suspend fun saveArtifactCatalog(
        threadId: String,
        snapshot: ConfirmedArtifactCatalog,
        appendedTo: ConfirmedArtifactCatalog?,
    ) = Unit

    override suspend fun deleteArtifactCatalog(threadId: String?) = Unit

    override suspend fun invalidateArtifactCatalogs(ids: Set<String>) = Unit

    override suspend fun loadRelatedResources(threadId: String): ConfirmedRelatedChats? =
        onLoadRelated(threadId, related[threadId])

    override suspend fun saveRelatedResources(threadId: String, data: ConfirmedRelatedChats) {
        related[threadId] = data
    }

    override suspend fun loadWorkflowResources(): ConfirmedWorkflowResources? = null

    override suspend fun saveWorkflowResources(data: ConfirmedWorkflowResources?) = Unit

    override suspend fun deleteRelatedResources(threadId: String?) {
        if (threadId == null) related.clear() else related.remove(threadId)
    }
}
