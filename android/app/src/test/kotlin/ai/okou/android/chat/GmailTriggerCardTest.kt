package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.auth.FeatureSwitchSnapshot
import ai.okou.android.chat.GmailTriggerFixture.event
import ai.okou.android.chat.GmailTriggerFixture.id
import ai.okou.android.chat.GmailTriggerFixture.inbox
import ai.okou.android.chat.GmailTriggerFixture.link
import ai.okou.android.chat.GmailTriggerFixture.rejection
import ai.okou.android.chat.GmailTriggerFixture.review
import ai.okou.android.chat.GmailTriggerFixture.thread
import ai.okou.android.chat.GmailTriggerFixture.url
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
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
                    val gmailTriggerModel =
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
                        )
                    ConversationActionCardStores(gmailTriggers = gmailTriggerModel)
                }
            }
            CompositionLocalProvider(*conversationActionCardLocals(cards)) {
                Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) {
                    val context = ConversationActionContext(thread)
                    ActionCardMarkdown(
                        source,
                        context,
                        event,
                        externalActions = WorkspaceExternalActions(gmailTriggersEnabled = true),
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
        text("work@example.org").clickAndExpect { text("Create trigger").assertIsEnabled() }
        text("Cancel").performClick()
        assertDisplayedWithout("Request canceled", "Create trigger")
        assertEquals(1, server.requestCount)
        assertTrue(composer.writes.isEmpty())
    }

    @Test
    fun failedRefreshRequiresANewReviewBeforeUsingTheSelectedMailbox() =
        withMockApiTransport { server, transport ->
            val work = """{"id":"$inbox","email":"work@example.org","action":"use"}"""
            val other = """{"id":"$event","email":"personal@example.org","action":"use"}"""
            server.enqueue(review("$work,$other"))
            repeat(3) {
                server.enqueue(rejection(503, "UNAVAILABLE").setHeader("Retry-After", "0"))
            }
            server.enqueue(review("${other.replace("use", "reconnect")},$work"))
            render(transport)
            compose.waitForCardText("personal@example.org")
            text("personal@example.org").performClick()
            text("Create trigger").assertIsEnabled()

            compose.reenterForeground()
            compose.waitForCardText("Couldn’t check this request.")
            assertMissing("Create trigger", "Connect and create trigger")
            text("Try again").performClick()
            compose.waitForCardText("Connect and create trigger")
            text("Connect and create trigger").assertIsEnabled()
            assertEquals(5, server.requestCount)
            repeat(5) { assertEquals("GET", server.requireRequest().method) }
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
            clickThrough("personal@example.org", "Connect and create trigger")
            val message = "Couldn’t connect Gmail. Try again."
            compose.waitForCardText(message)
            assertMissing("Check status")
            text("Connect and create trigger").assertEnabledAndClick()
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
            server.enqueue("""{"id":"$event"}""".toJsonResponse(201))
            server.enqueue(review(created = true))
            render(transport)
            compose.waitForCardText("Create trigger")
            text("Create trigger").performClick()
            compose.waitForCardText("Choose the Gmail account requested for this trigger.")
            assertMissing("Check status", "Create trigger")
            text("Review again").clickAndExpect { compose.waitForCardText("Create trigger") }
            assertEquals(3, server.requestCount)
            text("Create trigger").clickAndExpect { compose.waitForCardText("Check status") }
            assertMissing("Review again", "Create trigger")
            text("Check status").clickAndExpect { compose.waitForCardText("Continue") }
            assertMissing("Check status", "Create trigger")
            assertEquals(5, server.requestCount)
            val expected = listOf("GET", "POST", "GET", "POST", "GET")
            assertEquals(expected, List(5) { server.requireRequest().method })
            assertTrue(composer.writes.isEmpty())
        }

    @Test
    fun accountAccessChangeChecksForCreationOnAnotherDeviceWithoutSendingAnything() =
        withMockApiTransport { server, transport ->
            server.enqueue(review())
            render(transport)
            compose.waitForCardText("Create trigger")
            text("Create trigger").assertIsEnabled()
            onIdle {
                ViewModelProvider(compose.activity)[ConversationActionCards::class.java]
                    .onChatChanges(ChatChanges(connectorAccountAccess = true))
            }
            assertEquals(listOf("GET", "GET"), List(2) { server.requireRequest().method })
            assertDisplayed("Track invoices", "work@example.org")
            text("Create trigger").assertIsNotEnabled()
            text("Cancel").assertIsEnabled()

            server.enqueue(review(created = true))
            compose.waitForCardText("Gmail trigger created")
            assertMissing("Create trigger")
            assertEquals(2, server.requestCount)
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
                    .onConversationReopened(thread)
            }
            compose.waitForCardText("work@example.org")
            text("Create trigger").assertIsEnabled()
            assertEquals("GET", server.requireRequest().method)
            assertEquals(2, server.requestCount)
            assertTrue(composer.writes.isEmpty())
        }

    @Test
    fun reopeningDuringConfirmationKeepsApprovalDisabledUntilTheOriginalReceipt() =
        withMockApiTransport { server, transport ->
            server.enqueue(review())
            render(transport)
            compose.waitForCardText("Create trigger")
            val cards = onIdle {
                ViewModelProvider(compose.activity)[ConversationActionCards::class.java].also {
                    it.onConversationChanged(thread)
                }
            }
            text("Create trigger").performClick()
            text("Create trigger").assertIsNotEnabled()
            assertEquals("GET", server.requireRequest().method)
            assertEquals("POST", server.requireRequest().method)

            // A deep link dismisses overlays before and after resolving the destination.
            onIdle {
                cards.dismissOverlays()
                cards.onConversationChanged(thread, detailPaneVisible = false)
                cards.dismissOverlays()
                cards.onConversationReopened(thread)
                cards.onConversationChanged(thread)
            }
            text("Create trigger").assertIsNotEnabled()
            text("Cancel").assertIsNotEnabled()
            assertTrue(composer.writes.isEmpty())

            server.enqueue("""{"id":"$id"}""".toJsonResponse(201))
            compose.waitForCardText("Follow-up sent")
            assertEquals(id, composer.writes.single().clientEventId)
            assertEquals(2, server.requestCount)
        }

    @Test
    fun confirmedCardSurvivesResumeAndReflectsLaterHistoryWithoutResubmitting() =
        withMockApiTransport { server, transport ->
            server.enqueue(review())
            server.enqueue("""{"id":"$id"}""".toJsonResponse(201))
            render(transport)
            compose.waitForCardText("work@example.org")
            text("Create trigger").clickAndExpect { compose.waitForCardText("Follow-up sent") }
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
            text("Continue").clickAndExpect { compose.waitForCardText("Follow-up sent") }
            assertEquals(1, server.requestCount)
            assertEquals(id, composer.writes.single().clientEventId)
        }

    @Test
    fun resumesCreatedMultiMailboxCardAfterUncertainConfirmation() =
        withMockApiTransport { server, transport ->
            val accounts =
                """{"id":"$inbox","email":"work@example.org","action":"use"},{"id":"$event","email":"personal@example.org","action":"use"}"""
            server.enqueue(review(accounts))
            server.enqueue(rejection(503, "UNAVAILABLE"))
            server.enqueue(review(accounts, created = true, mailbox = "personal@example.org"))
            render(transport)
            compose.waitForCardText("personal@example.org")
            clickThrough("personal@example.org", "Create trigger")
            compose.waitForCardText("Check status")
            assertMissing("Review again", "Create trigger")
            text("Check status").clickAndExpect { compose.waitForCardText("Continue") }
            assertDisplayed("Gmail trigger created", "personal@example.org", "Continue")
            assertMissing("work@example.org", "Create trigger", "Check status", "Try again")
            assertTrue(composer.writes.isEmpty())
            text("Continue").clickAndExpect { compose.waitForCardText("Follow-up sent") }
            assertMissing("Continue", "Create trigger")
            assertEquals(listOf("GET", "POST", "GET"), List(3) { server.requireRequest().method })
            assertEquals(3, server.requestCount)
            assertEquals(id, composer.writes.single().clientEventId)
        }

    @Test
    fun reopeningCreatedMultiMailboxCardShowsWatchedAddressAndRetiresOnReceipt() =
        withMockApiTransport { server, transport ->
            val accounts =
                """{"id":"$inbox","email":"work@example.org","action":"use"},{"id":"$event","email":"personal@example.org","action":"use"}"""
            server.enqueue(review(accounts, created = true, mailbox = "work@example.org"))
            render(transport)
            compose.waitForCardText("Continue")
            assertDisplayed("Gmail trigger created", "work@example.org", "Continue")
            assertMissing("personal@example.org", "Create trigger", "Try again")
            assertTrue(composer.writes.isEmpty())
            history.value = historyWithInput(thread, id)
            compose.waitForCardText("Follow-up sent")
            assertDisplayed("Gmail trigger created", "work@example.org")
            assertMissing("Continue", "Create trigger", "personal@example.org")
            assertEquals(1, server.requestCount)
            assertEquals("GET", server.requireRequest().method)
            assertTrue(composer.writes.isEmpty())
        }
}
