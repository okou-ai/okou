package ai.okou.android.chat

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_RUN
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.ConversationShareCreated
import ai.okou.android.api.generated.ConversationShareVisibility
import ai.okou.android.api.generated.CreateConversationShareRequest
import ai.okou.android.api.generated.UpdateConversationShareVisibilityRequest
import ai.okou.android.historyEventWire
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
internal class GmailAttachmentCardTest : ConversationRouteTestFixture() {

    private data class PickInvocation(
        val photos: Boolean,
        val draftKey: String,
        val source: String,
        val replace: String?,
    )

    private fun testPicker(
        active: Boolean = false,
        picks: MutableList<PickInvocation> = mutableListOf(),
    ) =
        ChatAttachmentPicker(
            active = active,
            canTakePhoto = false,
            pick = { photos, draftKey, source, replace ->
                picks += PickInvocation(photos, draftKey, source, replace)
            },
            takePhoto = { _, _, _ -> },
        )

    @Test
    fun standaloneAndBareCurrentThreadLinksRenderCardAndLaunchFilePicker() {
        val picks = mutableListOf<PickInvocation>()
        var launches = 0
        val target = ComposerTarget(threadId = CHAT_PERSONAL)
        val onPick =
            conversationAttachmentPickerAction(
                hasComposer = true,
                confirmedTarget = target,
                draftKey = target.key,
                sharing = false,
                attachmentPicker = testPicker(picks = picks),
                onLaunch = { launches++ },
            )
        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(LocalConversationAttachmentPicker provides onPick) {
                    Column {
                        HistoryMarkdown(
                            source =
                                "Save invoice.pdf in Gmail.\n\n[Choose file](/chats/$CHAT_PERSONAL#gmail-attachment)",
                            style = MaterialTheme.typography.bodyLarge,
                            artifacts = null,
                            messageId = "assistant-markdown",
                            artifactTurnKey = "",
                            actionContext = ConversationActionContext(CHAT_PERSONAL),
                        )
                        HistoryMarkdown(
                            source = "/chats/$CHAT_PERSONAL#gmail-attachment",
                            style = MaterialTheme.typography.bodyLarge,
                            artifacts = null,
                            messageId = "assistant-bare",
                            artifactTurnKey = "",
                            actionContext = ConversationActionContext(CHAT_PERSONAL),
                        )
                    }
                }
            }
        }

        // Two cards render and neither duplicates the standalone Markdown link label as prose.
        compose.onAllNodesWithText("Add a Gmail attachment").fetchSemanticsNodes().let {
            assertEquals(2, it.size)
        }
        compose
            .onAllNodesWithText("Choose a saved file. Review it in chat before sending.")
            .fetchSemanticsNodes()
            .let { assertEquals(2, it.size) }
        val buttons =
            compose.onAllNodes(hasTestTag("gmail-attachment-choose-file") and hasClickAction())
        assertEquals(2, buttons.fetchSemanticsNodes().size)
        compose.onAllNodesWithText("Choose file").fetchSemanticsNodes().let {
            assertEquals(2, it.size)
        }

        buttons[0].assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(1, launches)
            assertEquals(
                listOf(
                    PickInvocation(false, "thread:$CHAT_PERSONAL", "thread:$CHAT_PERSONAL", null),
                ),
                picks,
            )
        }
    }

    @Test
    fun nonMatchingTableAndUserMessageLinksStayOutOfNativeCardAndKeepChatLinksWorking() {
        val opened = mutableListOf<ConversationLink>()
        val markdown =
            """
            | Attachment |
            | --- |
            | [In table](/chats/$CHAT_PERSONAL#gmail-attachment) |

            [Other thread](/chats/$CHAT_IN_PROJECT#gmail-attachment)

            [External](https://example.org/chats/$CHAT_PERSONAL#gmail-attachment)

            [Query](/chats/$CHAT_PERSONAL?foo=1#gmail-attachment)

            [Open chat](/chats/$CHAT_IN_PROJECT)

            [Open event](/chats/$CHAT_IN_PROJECT#event-evt-1)

            [Open run](/chats/$CHAT_IN_PROJECT#run-run-1)
            """
                .trimIndent()
        val userEntry =
            ConversationMessage(
                HistoryMessage(
                    id = "user-msg",
                    runId = HISTORY_RUN,
                    role = HistoryRole.User,
                    blocks =
                        listOf(
                            HistoryBlock(
                                HistoryBlockKind.Text,
                                "[User link](/chats/$CHAT_PERSONAL#gmail-attachment)",
                            ),
                        ),
                ),
            )
        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(LocalConversationAttachmentPicker provides {}) {
                    Column {
                        ConversationMessageRow(
                            userEntry,
                            actionContext = ConversationActionContext(CHAT_PERSONAL),
                        )
                        HistoryMarkdown(
                            source = markdown,
                            style = MaterialTheme.typography.bodyLarge,
                            artifacts = null,
                            messageId = "assistant-non-matches",
                            artifactTurnKey = "",
                            actionContext = ConversationActionContext(CHAT_PERSONAL),
                            links =
                                ConversationLinkActions(
                                    open = { link, _ -> opened += link },
                                    restoreKey = null,
                                    restored = {},
                                ),
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag("gmail-attachment-card").assertDoesNotExist()
        compose.onNodeWithText("In table").performFirstLinkClick()
        compose.onNodeWithText("Other thread").performFirstLinkClick()
        compose.onNodeWithText("Open chat", substring = true).performFirstLinkClick()
        compose.onNodeWithText("Open event", substring = true).performFirstLinkClick()
        compose.onNodeWithText("Open run", substring = true).performFirstLinkClick()

        compose.runOnIdle {
            assertEquals(5, opened.size)
            assertTrue(opened[0] is ConversationLink.Web)
            assertTrue(opened[1] is ConversationLink.Web)
            assertEquals(ConversationLink.Chat(CHAT_IN_PROJECT, null), opened[2])
            assertEquals(
                ConversationLink.Chat(CHAT_IN_PROJECT, MessageLinkAnchor("evt-1", false)),
                opened[3],
            )
            assertEquals(
                ConversationLink.Chat(CHAT_IN_PROJECT, MessageLinkAnchor("run-1", true)),
                opened[4],
            )
        }
    }

    @Test
    fun pickerUnavailableStatesDisableChooseFileButton() {
        val target = ComposerTarget(threadId = CHAT_PERSONAL)
        val idlePicker = testPicker(active = false)
        assertNull(
            conversationAttachmentPickerAction(
                hasComposer = false,
                confirmedTarget = target,
                draftKey = target.key,
                sharing = false,
                attachmentPicker = idlePicker,
            ),
        )
        assertNull(
            conversationAttachmentPickerAction(
                hasComposer = true,
                confirmedTarget = null,
                draftKey = target.key,
                sharing = false,
                attachmentPicker = idlePicker,
            ),
        )
        assertNull(
            conversationAttachmentPickerAction(
                hasComposer = true,
                confirmedTarget = target,
                draftKey = null,
                sharing = false,
                attachmentPicker = idlePicker,
            ),
        )
        assertNull(
            conversationAttachmentPickerAction(
                hasComposer = true,
                confirmedTarget = target,
                draftKey = target.key,
                sharing = true,
                attachmentPicker = idlePicker,
            ),
        )
        assertNull(
            conversationAttachmentPickerAction(
                hasComposer = true,
                confirmedTarget = target,
                draftKey = target.key,
                sharing = false,
                attachmentPicker = null,
            ),
        )
        assertNull(
            conversationAttachmentPickerAction(
                hasComposer = true,
                confirmedTarget = target,
                draftKey = target.key,
                sharing = false,
                attachmentPicker = testPicker(active = true),
            ),
        )

        var clicks = 0
        val onPick = mutableStateOf<(() -> Unit)?>(null)
        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(LocalConversationAttachmentPicker provides onPick.value) {
                    GmailAttachmentCard()
                }
            }
        }
        compose.onNodeWithTag("gmail-attachment-card").assertIsDisplayed()
        compose.onNodeWithTag("gmail-attachment-choose-file").assertIsNotEnabled().performClick()
        compose.runOnIdle { assertEquals(0, clicks) }

        compose.runOnUiThread { onPick.value = { clicks++ } }
        compose.waitForIdle()
        compose.onNodeWithTag("gmail-attachment-choose-file").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, clicks) }

        compose.runOnUiThread { onPick.value = null }
        compose.waitForIdle()
        compose.onNodeWithTag("gmail-attachment-choose-file").assertIsNotEnabled().performClick()
        compose.runOnIdle { assertEquals(1, clicks) }
    }

    @Test
    fun conversationRouteWiresPickerAndDisablesItInShareMode() {
        val reply =
            "Save invoice.pdf in Gmail.\n\n[Choose file](/chats/$CHAT_PERSONAL#gmail-attachment)"
        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                historyEventWire(
                    scrollEventId(1),
                    1L,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Check the invoice"}]}}""",
                    run = HISTORY_RUN,
                ),
                historyEventWire(
                    scrollEventId(2),
                    2L,
                    payload = """{"content":${JsonPrimitive(reply)}}""",
                    run = HISTORY_RUN,
                ),
                historyEventWire(
                    scrollEventId(3),
                    3L,
                    type = "run.completed",
                    payload = "null",
                    run = HISTORY_RUN,
                ),
            ),
        )
        var clicks = 0
        val shareVisit = mutableStateOf<ConversationShareVisit?>(null)
        val model = openRoute { listModel, list ->
            OkouTheme {
                ConversationRoute(
                    listModel.history,
                    CHAT_PERSONAL,
                    list,
                    shareVisit = shareVisit.value,
                    onPickAttachment = { clicks++ },
                )
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("gmail-attachment-card"), 5_000)
        compose.onNodeWithTag("gmail-attachment-choose-file").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, clicks) }

        compose.runOnUiThread {
            shareVisit.value =
                ConversationShareVisit(
                    CHAT_PERSONAL,
                    NoopShareService,
                    model.viewModelScope,
                    { model.history.uiState.value.transcript },
                    { true },
                    {},
                    {},
                )
        }
        compose.waitForIdle()
        compose.onNodeWithTag("gmail-attachment-choose-file").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(1, clicks) }

        compose.runOnUiThread { shareVisit.value = null }
        compose.mainClock.advanceTimeBy(500)
        compose.waitForIdle()
        compose.onNodeWithTag("gmail-attachment-choose-file").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(2, clicks) }
    }

    @Test
    fun narrowWidthAt200PercentFontScaleKeepsChooseFileWithinCardBounds() {
        compose.setContent {
            OkouTheme {
                val base = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(base.density, fontScale = 2f),
                    LocalConversationAttachmentPicker provides {},
                ) {
                    GmailAttachmentCard(modifier = Modifier.width(320.dp))
                }
            }
        }

        val cardBounds = compose.onNodeWithTag("gmail-attachment-card").getUnclippedBoundsInRoot()
        val buttonBounds =
            compose
                .onNode(
                    hasTestTag("gmail-attachment-choose-file") and
                        hasClickAction() and
                        hasAnyAncestor(hasTestTag("gmail-attachment-card")),
                )
                .getUnclippedBoundsInRoot()
        assertTrue(buttonBounds.right <= cardBounds.right + 1.dp)
        assertTrue(buttonBounds.bottom <= cardBounds.bottom + 1.dp)
    }

    private object NoopShareService : ConversationShareService {
        override suspend fun createConversationShare(
            threadId: String,
            request: CreateConversationShareRequest,
        ): ConversationShareCreated = error("unused")

        override suspend fun conversationShareVisibility(id: String): ConversationShareVisibility =
            error("unused")

        override suspend fun updateConversationShareVisibility(
            id: String,
            request: UpdateConversationShareVisibilityRequest,
        ): ConversationShareVisibility = error("unused")
    }
}
