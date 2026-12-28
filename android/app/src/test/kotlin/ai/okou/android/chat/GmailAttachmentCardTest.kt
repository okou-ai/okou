package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.auth.FeatureSwitchSnapshot
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

@Config(application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
internal class GmailAttachmentCardTest : ActivityComposeFixture() {
    // Fixed gmailAttachmentInputId values for the Web mail card fixtures, events 712 and 711.
    private val thread = "b0000000-0000-4000-a000-000000000801"
    private val event = "a0000000-0000-4000-a000-000000000712"
    private val input = "be6dcc70-36ca-5d6a-ba86-65d1535b0519"
    private val otherInput = "5b25b12a-ab35-5bc6-84a1-9d49b1e62e97"
    private val url =
        "/chats/$thread#gmail-attachment?connectionId=0bc97d7a-816c-4aab-995b-d3f4894f32b0&messageId=19a0b123abcde456&from=billing%40example.com&file=items.csv"

    @Test
    fun webApprovalReplacesOnlyTheMatchingReviewWithoutLeavingTheForeground() =
        withMockApiTransport { server, transport ->
            val history = MutableStateFlow(ConversationUiState())
            val switches = MutableStateFlow(FeatureSwitchSnapshot(full = setOf(GmailReviewSwitch)))
            val visible = mutableStateOf(true)
            val approve = "Allow once and continue"
            val submitted = "Files submitted for one run."
            compose.setContent {
                val cards = viewModel {
                    ConversationActionCards.forTesting { scope ->
                        ConversationActionCardStores(
                            gmailAttachments =
                                ConversationGmailAttachments(
                                    GmailAttachmentService(transport),
                                    history,
                                    switches,
                                    authorization = null,
                                    scope = scope,
                                    onAccepted = { error("Unexpected local submission") },
                                    onSessionFailure = { throw it },
                                ),
                        )
                    }
                }
                CompositionLocalProvider(*conversationActionCardLocals(cards)) {
                    OkouTheme(dark = false) {
                        if (visible.value)
                            ActionCardMarkdown(
                                source = "[Review attachments]($url)",
                                actionContext = ConversationActionContext(thread),
                                messageId = event,
                                externalActions =
                                    WorkspaceExternalActions(gmailAttachmentsEnabled = true),
                            )
                    }
                }
            }
            compose.waitForCardText("Read Gmail attachments?")
            server.enqueueJson("""{"kind":"ready"}""")
            compose.waitUntilAtLeastOneExists(hasText(approve) and isEnabled(), 5_000)
            val path = "/api/web/chats/$thread/gmail-attachments/$event"
            server.requireRequest("GET", path)

            server.enqueueJson(
                """{"kind":"connect","email":"billing@example.com","account":{"intent":"add"}}""",
            )
            onIdle {
                ViewModelProvider(compose.activity)[ConversationActionCards::class.java]
                    .onChatChanges(ChatChanges(resync = true))
            }
            compose.waitUntilAtLeastOneExists(
                hasText("Connect Gmail for billing@example.com.", substring = true),
                5_000,
            )
            server.requireRequest("GET", path)
            server.enqueueJson("""{"kind":"ready"}""")
            compose.reenterForeground()
            compose.waitUntilAtLeastOneExists(
                hasText("Okou will download these files from Gmail", substring = true),
                5_000,
            )
            server.requireRequest("GET", path)

            onIdle { history.value = historyWithInput(thread, otherInput) }
            text(approve).assertIsEnabled()
            onIdle {
                history.value = historyWithInput("b0000000-0000-4000-a000-000000000802", input)
            }
            text(approve).assertIsEnabled()

            onIdle { history.value = historyWithInput(thread.uppercase(), input) }
            compose.waitForCardText(submitted)
            text(approve).assertDoesNotExist()
            onIdle { visible.value = false }
            text(submitted).assertDoesNotExist()
            onIdle { visible.value = true }
            compose.waitForCardText(submitted)
            compose.reenterForeground()
            assertDisplayedWithout(text(submitted), text(approve))

            onIdle { history.value = historyWithInput(thread, input, FollowupDelivery.Revoked) }
            compose.waitForCardText("This request is closed.")
            text(approve).assertDoesNotExist()
            assertEquals(3, server.requestCount)
        }
}
