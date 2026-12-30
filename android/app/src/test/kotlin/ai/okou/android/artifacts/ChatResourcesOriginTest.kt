package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.chat.ChatResourceOrigin
import ai.okou.android.chat.link
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import org.junit.Test

internal class ChatResourcesOriginTest : ArtifactPreviewUiFixture() {
    private val relations = "/api/chat-threads/$CHAT_PERSONAL/relations"
    private val open = mutableStateOf(true)
    private val origin = "Source conversation"

    private fun mountResources(model: ArtifactCatalogModel) {
        val threads = listOf(testConfirmedChat(CHAT_IN_PROJECT, origin, hidden = false))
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
                    onOpenLink = { _, _ -> },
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
