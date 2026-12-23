package ai.okou.android.chat

import ai.okou.android.ActivityComposeFixture
import ai.okou.android.RecordingChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.auth.FeatureSwitchSnapshot
import ai.okou.android.chat.GmailTriggerFixture.event
import ai.okou.android.chat.GmailTriggerFixture.id
import ai.okou.android.chat.GmailTriggerFixture.inbox
import ai.okou.android.chat.GmailTriggerFixture.link
import ai.okou.android.chat.GmailTriggerFixture.rejection
import ai.okou.android.chat.GmailTriggerFixture.review
import ai.okou.android.chat.GmailTriggerFixture.thread
import ai.okou.android.chat.GmailTriggerFixture.url
import ai.okou.android.jsonResponse
import ai.okou.android.requireRequest
import ai.okou.android.setOkouContent
import ai.okou.android.testConfirmedChat
import ai.okou.android.withMockApiTransport
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
internal class GmailTriggerCardTest : ActivityComposeFixture() {
    private val history = MutableStateFlow(ConversationUiState(thread = testConfirmedChat(thread)))
    private val composer = RecordingChatComposerService()

    private fun render(
        transport: ApiTransport,
        source: String = link,
        authorize: suspend (String?) -> GmailSignIn = { error("Unexpected OAuth") },
    ) {
        compose.setOkouContent {
            val cards = viewModel {
                ConversationActionCards.forTesting { scope ->
                    ConversationActionCardStores(
                        gmailTriggers =
                            GmailTriggerModel(
                                service = GmailTriggerService(transport),
                                composer = composer,
                                history = history,
                                switches =
                                    MutableStateFlow(
                                        FeatureSwitchSnapshot(full = setOf(GmailReviewSwitch)),
                                    ),
                                authorize = authorize,
                                scope = scope,
                                onAccepted = {},
                                onSessionFailure = { if (it.isWorkspaceSessionFailure()) throw it },
                            ),
                    )
                }
            }
            CompositionLocalProvider(LocalConversationActionCards provides cards) {
                Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) {
                    ActionCardMarkdown(
                        source,
                        ConversationActionContext(thread, gmailTriggersEnabled = true),
                        event,
                    )
                }
            }
        }
    }

    @Test
    fun selectingAMailboxThenCancellingNeverWrites() = withMockApiTransport { server, transport ->
        server.enqueue(
            review(
                """{"id":"$inbox","email":"work@example.org","action":"use"},{"id":"$event","email":"personal@example.org","action":"add"}""",
            ),
        )
        render(transport)
        compose.waitForCardText("Track invoices")
        assertDisplayed("Gmail message received", "Subject contains “Invoice”")
        text("Create trigger").assertIsNotEnabled()
        text("personal@example.org").performClick()
        text("Connect and create trigger").assertIsEnabled()
        text("work@example.org").performClick()
        text("Create trigger").assertIsEnabled()
        text("Cancel").performClick()
        text("Request canceled").assertIsDisplayed()
        assertMissing("Create trigger")
        assertEquals(1, server.requestCount)
        assertTrue(composer.writes.isEmpty())
    }

    @Test
    fun signInFailureKeepsTheChoiceAndASecondCancelledAttemptIsSilent() =
        withMockApiTransport { server, transport ->
            server.enqueue(
                review(
                    """{"id":"$inbox","email":"work@example.org","action":"use"},{"id":"$event","email":"personal@example.org","action":"reconnect"}""",
                ),
            )
            val attempts = ArrayDeque(listOf(GmailSignIn.Failed, GmailSignIn.Cancelled))
            render(transport) { selected ->
                assertEquals(event, selected)
                attempts.removeFirst()
            }
            compose.waitForCardText("personal@example.org")
            text("personal@example.org").performClick()
            text("Connect and create trigger").performClick()
            val message = "Couldn’t connect Gmail. Try again."
            compose.waitForCardText(message)
            assertMissing("Check status")
            text("Connect and create trigger").assertIsEnabled().performClick()
            assertMissing(message, "Check status")
            text("Connect and create trigger").assertIsEnabled()
            assertTrue(attempts.isEmpty())
            assertEquals(1, server.requestCount)
            assertTrue(composer.writes.isEmpty())
        }

    @Test
    fun rejectedMailboxCanBeReviewedWithoutResubmittingAndALostReceiptCanBeChecked() =
        withMockApiTransport { server, transport ->
            server.enqueue(review())
            server.enqueue(rejection(400, "GMAIL_MAILBOX_REQUIRED"))
            server.enqueue(review())
            server.enqueue(jsonResponse("""{"id":"$event"}""").setResponseCode(201))
            server.enqueue(review(created = true))
            render(transport)
            compose.waitForCardText("Create trigger")
            text("Create trigger").performClick()
            compose.waitForCardText("Choose the Gmail account requested for this trigger.")
            assertMissing("Check status", "Create trigger")
            text("Review again").performClick()
            compose.waitForCardText("Create trigger")
            assertEquals(3, server.requestCount)
            text("Create trigger").performClick()
            compose.waitForCardText("Check status")
            assertMissing("Review again", "Create trigger")
            text("Check status").performClick()
            compose.waitForCardText("Continue")
            assertMissing("Check status", "Create trigger")
            assertEquals(5, server.requestCount)
            assertEquals(
                listOf("GET", "POST", "GET", "POST", "GET"),
                List(5) { server.requireRequest().method },
            )
            assertTrue(composer.writes.isEmpty())
        }

    @Test
    fun sameChatNavigationDuringReviewRestartsOnlyTheRead() =
        withMockApiTransport { server, transport ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.enqueue(review())
            render(transport)
            compose.onNodeWithTag("gmail-trigger-card").assertExists()
            assertEquals("GET", server.requireRequest().method)
            compose.runOnIdle {
                ViewModelProvider(compose.activity)[ConversationActionCards::class.java]
                    .dismissOverlays()
            }
            compose.waitForCardText("work@example.org")
            text("Create trigger").assertIsEnabled()
            assertEquals("GET", server.requireRequest().method)
            assertEquals(2, server.requestCount)
            assertTrue(composer.writes.isEmpty())
        }

    @Test
    fun confirmedCardSurvivesResumeAndReflectsLaterHistoryWithoutResubmitting() =
        withMockApiTransport { server, transport ->
            server.enqueue(review())
            server.enqueue(jsonResponse("""{"id":"$id"}""").setResponseCode(201))
            render(transport)
            compose.waitForCardText("work@example.org")
            text("Create trigger").performClick()
            compose.waitForCardText("Follow-up sent")
            compose.reenterForeground()
            text("Gmail trigger created").assertIsDisplayed()
            history.value = historyWithInput(thread, id, FollowupDelivery.Rejected)
            compose.waitForCardText("Follow-up rejected")
            assertMissing("Create trigger", "Continue")
            assertEquals(2, server.requestCount)
            assertEquals(id, composer.writes.single().clientEventId)
        }

    @Test
    fun alreadyCreatedLabelRuleOffersOnlyChatContinuation() =
        withMockApiTransport { server, transport ->
            val source =
                url.substringBefore("&config=") +
                    "&config=%7B%22provider%22%3A%22gmail%22%2C%22event%22%3A%22label_applied%22%2C%22labelName%22%3A%22Receipts%22%7D"
            server.enqueue(
                review(
                    created = true,
                    source = source,
                    config =
                        """{"provider":"gmail","event":"label_applied","labelName":"Receipts"}""",
                ),
            )
            render(transport, source)
            compose.waitForCardText("Continue")
            assertDisplayed("Gmail label applied", "Receipts")
            assertMissing("Create trigger")
            assertTrue(composer.writes.isEmpty())
            text("Continue").performClick()
            compose.waitForCardText("Follow-up sent")
            assertEquals(1, server.requestCount)
            assertEquals(id, composer.writes.single().clientEventId)
        }
}
