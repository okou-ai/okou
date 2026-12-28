package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.conversation.R as ConversationR
import android.content.ClipData
import androidx.compose.ui.test.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.experimental.runners.Enclosed
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

// Keep the API 32 clipboard sandbox on one Gradle worker. Each fixture owns its Activity.
@RunWith(Enclosed::class)
internal class Api32ClipboardTest {
    class ArtifactLink : ArtifactCatalogRootTestFixture() {
        @Test
        @Config(sdk = [32], shadows = [ConversationClipboardShadow::class])
        fun overflowCopyFailurePreemptsConfirmationAndCanBeRetried() {
            prepareTestApplicationPermissions(app)
            val fixture = installFixture()
            interceptArtifactVisibility(fixture.checklist.id) {
                artifactPolicy(fixture.checklist.id, "public")
            }
            openFilteredItem(fixture, null, fixture.checklist.title)
            val clipboard = testClipboard()
            val shadow = Shadow.extract<ConversationClipboardShadow>(clipboard)
            val confirmation = text("Link copied")
            val error = node(hasText("Couldn’t copy link.") and inTag("artifact_action_feedback"))
            fun assertLinkCopied() {
                openArtifactMenu("Copy link", awaitButton = true)
                assertEquals(SHARED_LINK, clipboardText(clipboard))
                confirmation.assertIsDisplayed()
            }

            assertLinkCopied()
            onIdle {
                clipboard.setPrimaryClip(ClipData.newPlainText(null, "previous"))
                shadow.rejection = CancellationException("Copy cancelled")
            }
            openArtifactMenu("Copy link", awaitButton = true)
            assertMissingThenDisplayed(error, confirmation)
            assertEquals("previous", clipboardText(clipboard))
            onIdle { shadow.rejection = SecurityException("Clipboard write rejected") }
            openArtifactMenu("Copy link", awaitButton = true)
            assertDisplayedWithout(error, confirmation)
            assertEquals("previous", clipboardText(clipboard))
            advanceAndExpect(5_500) { assertMissing(error, confirmation) }
            onIdle { shadow.rejection = null }
            assertLinkCopied()
        }
    }

    @Config(qualifiers = "en-rUS-w412dp-h780dp", application = ChatListDraftApplication::class)
    class ConversationLink : ConversationShareRootTestFixture() {
        @Test
        @Config(sdk = [32], shadows = [ConversationClipboardShadow::class])
        fun copyingAConversationLinkKeepsThePanelUsableAfterRejection() {
            prepareTestApplicationPermissions(app)
            val sharing = openReplyLink()
            val url = conversationShareUrl(checkNotNull(sharing.creates.single().id)).toString()
            val clipboard = testClipboard()
            val shadow = Shadow.extract<ConversationClipboardShadow>(clipboard)
            onIdle { clipboard.setPrimaryClip(ClipData.newPlainText(null, "previous")) }
            val copy = panelAction("Copy link").performScrollTo()
            val error = text("Couldn’t copy link.")
            val done = panelAction("Done")
            val doneBounds = done.bounds()
            fun rejectCopy(rejection: RuntimeException) {
                onIdle { shadow.rejection = rejection }
                copy.performClick()
            }
            rejectCopy(CancellationException("Copy cancelled"))
            assertMissingThenDisplayed(error, text(url))
            rejectCopy(SecurityException("Clipboard write rejected"))
            assertShown("Couldn’t copy link.", url)
            assertEquals(doneBounds, done.bounds())
            assertEquals("previous", clipboardText(clipboard))
            onIdle { shadow.rejection = null }
            copy.performClick()
            error.assertDoesNotExist()
            assertEquals(url, clipboardText(clipboard))
            text("Link copied").assertIsDisplayed()
        }
    }

    class ProvisionalReply : ChatSendReceiptTestFixture() {
        @Test
        @Config(sdk = [32], shadows = [ConversationClipboardShadow::class])
        fun provisionalConversationKeepsUnsupportedLinksReadOnlyAndReportsCopyOutcome() {
            val fixture = app.fixture
            prepareTestApplicationPermissions(app)
            val prompt = "Ask from a provisional conversation"
            val url = "https://example.org/provisional"
            val reply = "A provisional reply.\n\n$url\n\n| ID | Task |\n| --- | --- |\n| 1 | Ship |"
            val table = "ID\tTask\n1\tShip"
            val wholeReply = "A provisional reply.\n\n$url\n\n$table"
            fixture.chats.historyCatchUp = { emptyCatchUpResponse() }
            val previous = fixture.chats.commandResponse
            fixture.chats.commandResponse = response@{ request ->
                val provisionalId =
                    fixture.created.firstOrNull()?.get("clientThreadId")?.jsonPrimitive?.content
                        ?: return@response previous(request)
                if (
                    request.method != "GET" ||
                        request.requestUrl?.encodedPath !=
                            "/api/chat-threads/$provisionalId/event-rows"
                )
                    return@response previous(request)
                val since = request.requestUrl?.queryParameter("sinceSeqId")?.toLong() ?: 0L
                val received =
                    fixture.inputs.values.any {
                        it["threadId"]?.jsonPrimitive?.content == provisionalId
                    }
                val replyPayload = buildJsonObject { put("content", reply) }.toString()
                val lastEventId = "55241000-0000-4000-8000-000000000003"
                // The reply arrives before the first input's canonical receipt.
                val rows =
                    if (since == 0L && received)
                        listOf(
                            historyEventWire(
                                "55241000-0000-4000-8000-000000000002",
                                41,
                                provisionalId,
                                payload = replyPayload,
                            ),
                            completedEventWire(lastEventId, 42, thread = provisionalId),
                        )
                    else emptyList()
                val lastEventIdJson = if (!received) "null" else "\"$lastEventId\""
                eventRowsResponse(rows, lastEventIdJson, if (!received) since.toInt() else 42)
            }
            app.contextGate.countDown()
            releaseLatches(app.sendGate) {
                openChat("New Message", waitJournal = true)
                sendPrompt(prompt)
                awaitConversation { fixture.inputs.size == 1 }
                onIdle {
                    checkNotNull(compose.activity.sessionModel().uiState.value.ready)
                        .chats
                        .refresh()
                }
                waitExists(hasContentDescription("Copy reply"))
                val firstSend =
                    checkNotNull(editor?.uiState?.value?.entry(ComposerTarget())?.pending)
                val rendered = unmergedText(url).textLayoutResult().layoutInput.text
                assertTrue(rendered.getLinkAnnotations(0, rendered.length).isEmpty())
                val copy = desc("Copy reply")
                val clipboard = onIdle { compose.activity.clipboardManager() }
                fun verifyCopy(copyNow: () -> Unit, expectedClip: String, feedbackRes: Int) {
                    copyNow()
                    waitIdle(5_000) {
                        clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expectedClip
                    }
                    waitExists(conversationFeedback(str(feedbackRes)), 5_000)
                }
                val tableNode = node(hasTableCopy)
                verifyCopy(
                    { onIdle { tableNode.copyTable() } },
                    table,
                    UiR.string.conversation_table_copied,
                )
                verifyCopy(
                    { copy.performClick() },
                    wholeReply,
                    ConversationR.string.conversation_reply_copied,
                )
                onIdle {
                    Shadow.extract<ConversationClipboardShadow>(clipboard).rejection =
                        SecurityException("Clipboard blocked by fixture")
                }
                copy.performClick()
                waitExists(
                    conversationFeedback(str(ConversationR.string.conversation_reply_copy_failed)),
                    5_000,
                )
                val actual = onIdle { clipboard.primaryClip?.getItemAt(0)?.text?.toString() }
                assertEquals(wholeReply, actual)
                assertEquals(
                    firstSend.threadId,
                    editor?.uiState?.value?.entry(ComposerTarget())?.pending?.threadId,
                )
            }
        }
    }
}
