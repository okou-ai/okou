package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant7
import ai.okou.android.auth.FeatureSwitchSnapshot
import ai.okou.android.chat.GmailTriggerFixture.card
import ai.okou.android.chat.GmailTriggerFixture.event
import ai.okou.android.chat.GmailTriggerFixture.id
import ai.okou.android.chat.GmailTriggerFixture.inbox
import ai.okou.android.chat.GmailTriggerFixture.review
import ai.okou.android.chat.GmailTriggerFixture.thread
import ai.okou.android.chat.GmailTriggerFixture.url
import ai.okou.android.chat.GmailTriggerState.Unavailable
import ai.okou.android.connectors.ConnectorAuthorization
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class GmailTriggerModelTest {
    private val connection = "db4ed18e-0102-4fc8-934c-a02b0bdb63b7"
    private val path = "/api/chat-threads/$thread/events/$event/gmail-trigger"
    private val history = MutableStateFlow(ConversationUiState(thread = testConfirmedChat(thread)))
    private val enabled = FeatureSwitchSnapshot(full = setOf(GmailReviewSwitch))
    private val switches = MutableStateFlow(enabled)
    private val composer = RecordingChatComposerService()
    private val accepted = mutableListOf<String>()
    private val prompt = "Check the Gmail trigger and continue."

    private fun TestScope.model(
        transport: ApiTransport,
        authorize: suspend (String?) -> GmailSignIn = { error("Unexpected OAuth") },
    ) =
        GmailTriggerModel(
            GmailTriggerService(transport),
            composer,
            history,
            backgroundScope,
            switches,
            authorize,
            { accepted.add(it) },
            { if (it.isWorkspaceSessionFailure()) throw it },
        )

    private fun TestScope.rateLimitedTransport(attempts: MutableList<Long>) =
        ApiTransport(
            "https://api.example/".toHttpUrl(),
            tokens = {
                attempts += testScheduler.currentTime
                throw ApiFailure.Http(429, null, null, 8)
            },
            version = "0.1.0",
            dispatcher = StandardTestDispatcher(testScheduler),
        )

    @Test
    fun lastMountResumeKeepsTheDeadlineAndRemainingAttempts() = runTest {
        val attempts = mutableListOf<Long>()
        rateLimitedTransport(attempts).use { transport ->
            val model = model(transport)
            model.activate(card)
            advanceTimeBy(500)
            model.deactivate(card)
            advanceTimeBy(500)
            model.activate(card)
            advanceTimeBy(17_000)
            assertEquals(listOf(0L, 8_000L, 16_000L), attempts)
            assertEquals(Unavailable.CheckFailed, model.current(card))
        }
    }

    @Test
    fun hiddenDeadlineWaitsForResumeAndAReceiptRetiresTheNextRetry() = runTest {
        val attempts = mutableListOf<Long>()
        rateLimitedTransport(attempts).use { transport ->
            val model = model(transport)
            model.activate(card)
            advanceTimeBy(500)
            model.deactivate(card)
            advanceTimeBy(8_500)
            assertEquals(listOf(0L), attempts)
            model.activate(card)
            runCurrent()
            assertEquals(listOf(0L, 9_000L), attempts)

            history.value = historyWithInput(thread, id)
            advanceTimeBy(9_000)
            val created = model.current(card) as GmailTriggerState.Created
            assertEquals(FollowupState.Sent, created.followup)
            assertEquals(2, attempts.size)
        }
    }

    @Test
    fun duplicateCardsShareRetryAfterAndResumeRecoversAnExhaustedCheck() = runTest {
        val attempts = mutableListOf<Long>()
        val last = SuspendGate()
        MockWebServer().use { server ->
            server.start()
            ApiTransport(
                    server.url("/"),
                    tokens = {
                        attempts += testScheduler.currentTime
                        when (attempts.size) {
                            1 -> throw ApiFailure.Http(429, null, null, 7)
                            2 -> throw httpError(503)
                            3 -> {
                                last.hold()
                                throw httpError(503)
                            }
                            else -> "token"
                        }
                    },
                    version = "0.1.0",
                    dispatcher = StandardTestDispatcher(testScheduler),
                    allowLoopbackCleartext = true,
                )
                .use { transport ->
                    val model = model(transport)
                    model.activate(card)
                    model.activate(card)
                    testScheduler.advanceTimeBy(1_000)
                    model.deactivate(card)
                    repeat(3) { model.onChatChanges(ChatChanges(resync = true)) }
                    model.onConversationReopened(thread)
                    completeOnExit(last.release) {
                        testScheduler.advanceTimeBy(9_000)
                        testScheduler.runCurrent()
                        assertTrue(last.started.isCompleted)
                        model.onChatChanges(ChatChanges(resync = true))
                    }
                    testScheduler.runCurrent()
                    assertEquals(listOf(0L, 7_000L, 10_000L), attempts)
                    assertEquals(Unavailable.CheckFailed, model.current(card))
                    model.deactivate(card)
                    model.onChatChanges(ChatChanges(connectorAccountAccess = true))
                    testScheduler.runCurrent()
                    assertEquals(3, attempts.size)
                    server.enqueue(review())
                    model.activate(card)
                    model.observe(card).filterIsInstance<GmailTriggerState.Review>().first()
                    server.requireRequest("GET", path)
                    assertEquals(4, attempts.size)
                }
        }
    }

    @Test
    fun refreshRebindsTheSelectedMailboxAndIgnoresUnrelatedAndClosedCards() =
        withMockApiTransport { server, transport ->
            runTest {
                val model = model(transport)
                val home = """{"id":"$connection","email":"home@example.org","action":"use"}"""
                val work = """{"id":"$inbox","email":"work@example.org","action":"use"}"""
                server.enqueue(review("$home,$work"))
                model.activate(card)
                val reviews = model.observe(card).filterIsInstance<GmailTriggerState.Review>()
                val initial = reviews.first()
                model.select(card, initial.proposal.mailboxes.last())
                model.onChatChanges(
                    ChatChanges(automationThreads = setOf(event), connectorSlugs = setOf("slack")),
                )
                testScheduler.runCurrent()
                val selected = reviews.first()
                assertTrue(selected.canApprove)
                server.enqueue(review("${work.replace("use", "reconnect")},$home"))
                model.onChatChanges(ChatChanges(automationThreads = setOf(thread)))
                assertFalse(reviews.first().canApprove)
                model.approve(card, selected, prompt)
                val refreshed = reviews.first { it.proposal !== initial.proposal }
                assertSame(refreshed.proposal.mailboxes.first(), refreshed.selected)
                assertTrue(refreshed.needsConnection)
                assertTrue(refreshed.canApprove)
                model.approve(card, selected, prompt)
                assertEquals(refreshed, model.current(card))

                server.enqueue(review("$home,$work"))
                model.onConversationReopened(thread)
                val reopened = reviews.first { it.proposal !== refreshed.proposal }
                assertSame(reopened.proposal.mailboxes.last(), reopened.selected)

                server.enqueue(review("$home,${work.replace(inbox, event)}"))
                model.onChatChanges(ChatChanges(connectorSlugs = setOf("gmail")))
                assertNull(reviews.first { it.proposal !== reopened.proposal }.selected)
                server.enqueue(review())
                model.deactivate(card)
                model.activate(card)
                reviews.first { it.selected?.id == inbox }
                model.cancel(card)
                model.onChatChanges(ChatChanges(resync = true))
                testScheduler.runCurrent()
                assertEquals(GmailTriggerState.Closed, model.current(card))
                assertEquals(5, server.requestCount)
                assertTrue(composer.writes.isEmpty())
            }
        }

    @Test
    fun queuedMailboxCheckKeepsApprovalDisabledUntilTheLatestReview() =
        withMockApiTransport { server, transport ->
            runTest {
                val home = """{"id":"$connection","email":"home@example.org","action":"use"}"""
                val work = """{"id":"$inbox","email":"work@example.org","action":"reconnect"}"""
                val model = model(transport)
                val reviews = model.observe(card).filterIsInstance<GmailTriggerState.Review>()
                server.enqueue(review("$home,$work"))
                model.activate(card)
                val initial = reviews.first()
                server.requireRequest("GET", path)
                model.select(card, initial.proposal.mailboxes.last())
                val reconnect = reviews.first()
                assertTrue(reconnect.canApprove)

                model.onChatChanges(ChatChanges(connectorAccountAccess = true))
                withContext(Dispatchers.IO) { server.requireRequest("GET", path) }
                assertFalse(reviews.first().canApprove)
                model.approve(card, reconnect, prompt)
                model.onChatChanges(ChatChanges(automationThreads = setOf(thread)))
                model.select(card, initial.proposal.mailboxes.first())
                assertFalse(reviews.first().canApprove)

                // This response predates the workflow change and omits the new selection.
                server.enqueue(review(work))
                withContext(Dispatchers.IO) { server.requireRequest("GET", path) }
                val waiting = reviews.first()
                assertEquals(connection, waiting.selected?.id)
                assertFalse(waiting.canApprove)
                model.approve(card, waiting, prompt)

                server.enqueue(review("$work,$home"))
                val current = reviews.first { it.canApprove }
                assertEquals(connection, current.selected?.id)
                server.enqueue("""{"id":"$id"}""".toJsonResponse(201))
                model.approve(card, current, prompt)
                model.awaitCreated(FollowupState.Sent)
                val post = server.requireRequest("POST", path)
                assertEquals(confirmation(connection, connection), post.jsonBody())
                assertEquals(4, server.requestCount)
                val request = composer.writes.single()
                assertEquals(id, request.clientEventId)
                val info =
                    (request.userMessage.parts.last()
                            as SendRequestVariant1UserMessagePartsItemVariant7)
                        .text
                assertTrue(info.contains("okou workflow automation show $id"))
            }
        }

    @Test
    fun explicitSelectionCreatesOnceAndSendsWebCompatibleInput() =
        withMockApiTransport { server, transport ->
            runTest {
                switches.value =
                    FeatureSwitchSnapshot(full = setOf(GmailReviewSwitch, "workflowAsSkills"))
                val model = model(transport)
                server.enqueue(
                    review(
                        """{"id":"$connection","email":"home@example.org","action":"use"},{"id":"$inbox","email":"work@example.org","action":"use"}""",
                    ),
                )
                server.enqueue("""{"id":"$id"}""".toJsonResponse(201))
                model.activate(card)
                val initial = model.awaitReview()
                assertNull(initial.selected)
                model.approve(card, initial, prompt)
                val (home, work) = initial.proposal.mailboxes
                model.select(card, work)
                assertEquals(1, server.requestCount)
                val selected = model.current(card) as GmailTriggerState.Review
                // The UI can keep the displayed work selection if StateFlow conflates both taps.
                model.select(card, home)
                model.approve(card, selected, prompt)
                assertEquals(home, (model.current(card) as GmailTriggerState.Review).selected)
                model.select(card, work)
                model.approve(card, selected, prompt)
                assertTrue((model.current(card) as GmailTriggerState.Review).busy)
                model.approve(card, selected, prompt)
                model.check(card)
                model.awaitCreated(FollowupState.Sent)
                assertEquals(listOf(thread), accepted)
                assertEquals(2, server.requestCount)
                val get = server.requireRequest()
                assertEquals(path, get.path)
                assertEquals("GET", get.method)
                val post = server.requireRequest()
                assertEquals(path, post.path)
                assertEquals("POST", post.method)
                val expected = confirmation(inbox, inbox)
                assertEquals(expected, Json.parseToJsonElement(post.body.readUtf8()))
                val request = composer.writes.single()
                assertEquals(thread, request.threadId)
                assertEquals(id, request.clientEventId)
                assertEquals(id, request.chatThreadSortEventId)
                assertEquals(prompt, request.prompt)
                val parts = request.userMessage.parts
                val actual = (parts.first() as SendRequestVariant1UserMessagePartsItemVariant1).text
                assertEquals(prompt, actual)
                val info = (parts.last() as SendRequestVariant1UserMessagePartsItemVariant7).text
                assertTrue(info.contains(event))
                assertTrue(info.contains("okou skill automation show $id"))
            }
        }

    @Test
    fun automaticRecoveryKeepsTheChoiceUntilAccessIsLost() =
        withMockApiTransport { server, transport ->
            runTest {
                val home = """{"id":"$connection","email":"home@example.org","action":"use"}"""
                val work = """{"id":"$inbox","email":"work@example.org","action":"reconnect"}"""
                val model = model(transport) { GmailSignIn.Failed }
                val reviews = model.observe(card).filterIsInstance<GmailTriggerState.Review>()
                server.enqueue(review("$home,$work"))
                model.activate(card)
                model.select(card, reviews.first().proposal.mailboxes.last())
                model.approve(card, reviews.first(), prompt)
                val failed = reviews.first {
                    it.phase == GmailTriggerState.Review.Phase.SignInFailed
                }

                repeat(3) { server.enqueue(GmailTriggerFixture.rejection(503, "UNAVAILABLE")) }
                model.onChatChanges(ChatChanges(resync = true))
                model.observe(card).filterIsInstance<GmailTriggerState.RefreshFailed>().first()
                model.approve(card, failed, prompt)
                server.enqueue(review("$work,$home"))
                model.onChatChanges(ChatChanges(connectorAccountAccess = true))
                val recovered = reviews.first()
                assertSame(recovered.proposal.mailboxes.first(), recovered.selected)
                assertEquals(failed.phase, recovered.phase)

                server.enqueue(GmailTriggerFixture.rejection(403, "FORBIDDEN"))
                model.onChatChanges(ChatChanges(resync = true))
                assertEquals(Unavailable.CheckFailed, model.awaitFailure())
                server.enqueue(review("$work,$home"))
                model.onChatChanges(ChatChanges(resync = true))
                assertNull(reviews.first().selected)
                assertEquals(7, server.requestCount)
                assertTrue(composer.writes.isEmpty())
            }
        }

    @Test
    fun resumeKeepsBackgroundSignInFailureUntilTheMailboxIsUsable() =
        withMockApiTransport { server, transport ->
            runTest {
                val reconnect =
                    """{"id":"$inbox","email":"work@example.org","action":"reconnect"}"""
                for (accounts in listOf("", reconnect)) {
                    val result = CompletableDeferred<GmailSignIn>()
                    val model = model(transport) { result.await() }
                    val reviews = model.observe(card).filterIsInstance<GmailTriggerState.Review>()
                    server.enqueue(review(accounts))
                    model.activate(card)
                    val ready = reviews.first()
                    model.approve(card, ready, prompt)
                    model.deactivate(card)
                    result.complete(GmailSignIn.Failed)
                    val failed = reviews.first {
                        it.phase == GmailTriggerState.Review.Phase.SignInFailed
                    }

                    server.enqueue(review(accounts))
                    model.activate(card)
                    val resumed = reviews.first { it.proposal !== failed.proposal }
                    assertEquals(failed.phase, resumed.phase)
                    assertEquals(ready.selected?.id, resumed.selected?.id)
                    server.enqueue(review())
                    model.onChatChanges(ChatChanges(connectorAccountAccess = true))
                    val connected = reviews.first { it.proposal !== resumed.proposal }
                    assertFalse(connected.needsConnection)
                    assertEquals(GmailTriggerState.Review.Phase.Ready, connected.phase)
                    model.deactivate(card)
                }
                assertTrue(composer.writes.isEmpty())
                assertEquals(6, server.requestCount)
            }
        }

    @Test
    fun changesDuringSignInRequireAFreshReviewBeforeRetrying() =
        withMockApiTransport { server, transport ->
            runTest {
                for (outcome in listOf(GmailSignIn.Cancelled, GmailSignIn.Failed)) {
                    val result = CompletableDeferred<GmailSignIn>()
                    var attempts = 0
                    val model =
                        model(transport) {
                            attempts++
                            result.await()
                        }
                    val reviews = model.observe(card).filterIsInstance<GmailTriggerState.Review>()
                    server.enqueue(review(accounts = ""))
                    model.activate(card)
                    val ready = reviews.first()
                    server.requireRequest("GET", path)
                    model.approve(card, ready, prompt)
                    testScheduler.runCurrent()
                    assertEquals(1, attempts)
                    model.onChatChanges(ChatChanges(connectorAccountAccess = true))
                    model.onChatChanges(ChatChanges(resync = true))
                    result.complete(outcome)

                    val waiting = reviews.first { !it.busy }
                    assertFalse(waiting.canApprove)
                    model.approve(card, ready, prompt)
                    model.approve(card, waiting, prompt)
                    withContext(Dispatchers.IO) { server.requireRequest("GET", path) }
                    server.enqueue(review(accounts = ""))
                    val fresh = reviews.first { it.canApprove }
                    assertEquals(
                        outcome == GmailSignIn.Failed,
                        fresh.phase == GmailTriggerState.Review.Phase.SignInFailed,
                    )
                    model.approve(card, ready, prompt)
                    testScheduler.runCurrent()
                    assertEquals(1, attempts)
                }
                assertEquals(4, server.requestCount)
                assertTrue(composer.writes.isEmpty())
            }
        }

    @Test
    fun cancelledOrStaleAuthorizationDoesNotCreate() = withMockApiTransport { server, transport ->
        runTest {
            val result = CompletableDeferred<GmailSignIn>()
            val model = model(transport) { result.await() }
            server.enqueue(review(accounts = ""))
            model.activate(card)
            val ready = model.awaitReview()
            model.approve(card, ready, prompt)
            result.complete(GmailSignIn.Cancelled)
            val restored = model.observe(card).first { it == ready } as GmailTriggerState.Review
            switches.value = FeatureSwitchSnapshot()
            model.approve(card, restored, prompt)
            switches.value = enabled
            model.cancel(card)
            model.approve(card, restored, prompt)
            assertEquals(GmailTriggerState.Closed, model.current(card))
            assertTrue(accepted.isEmpty())
            assertEquals(1, server.requestCount)
            assertTrue(composer.writes.isEmpty())
        }
    }

    @Test
    fun switchingChatsDuringSignInIgnoresTheLateAccountResult() =
        withMockApiTransport { server, transport ->
            runTest {
                val opened = CompletableDeferred<Unit>()
                val result = CompletableDeferred<GmailSignIn>()
                val model = model(transport) { opened.signalAndAwait { result.await() } }
                server.enqueue(review(accounts = ""))
                model.activate(card)
                model.approve(card, model.awaitReview(), prompt)
                opened.await()
                model.deactivate(card)
                model.onConversationChanged("another-thread")
                result.complete(GmailSignIn.Connected(connection))
                testScheduler.runCurrent()
                assertEquals(GmailTriggerState.Checking, model.current(card))
                assertEquals(1, server.requestCount)
                assertTrue(composer.writes.isEmpty())
            }
        }

    @Test
    fun addKeepsSourceAndVerifiedAccountSeparateAndRetryOnlySendsTheInput() =
        withMockApiTransport { server, transport ->
            runTest {
                val model =
                    model(transport) {
                        assertNull(it)
                        GmailSignIn.Connected(connection)
                    }
                server.enqueue(
                    review("""{"id":"$inbox","email":"work@example.org","action":"add"}"""),
                )
                server.enqueue("""{"id":"$id"}""".toJsonResponse(201))
                composer.send = { throw ApiFailure.IncompatibleResponse() }
                model.activate(card)
                model.approve(card, model.awaitReview(), prompt)
                model.awaitCreated(FollowupState.Failed)
                assertTrue(accepted.isEmpty())
                server.requireRequest()
                assertEquals(
                    confirmation(connection, inbox),
                    Json.parseToJsonElement(server.requireRequest().body.readUtf8()),
                )
                composer.send = {}
                model.continueChat(card, prompt)
                model.continueChat(card, prompt)
                model.awaitCreated(FollowupState.Sent)
                assertEquals(listOf(id, id), composer.writes.map { it.clientEventId })
                assertEquals(listOf(thread), accepted)
                assertEquals(2, server.requestCount)
            }
        }

    @Test
    fun reviewAndReconnectMustMatchAndUncertainConfirmationRequiresReadback() =
        withMockApiTransport { server, transport ->
            runTest {
                val model =
                    model(transport) {
                        assertEquals(inbox, it)
                        GmailSignIn.Connected(connection)
                    }
                server.enqueue(review(source = "$url&other=1"))
                model.activate(card)
                assertEquals(Unavailable.CheckFailed, model.awaitFailure())
                server.enqueue(
                    review("""{"id":"$inbox","email":"work@example.org","action":"reconnect"}"""),
                )
                model.check(card)
                model.approve(card, model.awaitReview(), prompt)
                assertEquals(Unavailable.WrongMailbox, model.awaitFailure())
                assertEquals(2, server.requestCount)
                server.enqueue(review())
                server.enqueue("""{"id":"$event"}""".toJsonResponse(201))
                model.check(card)
                model.approve(card, model.awaitReview(), prompt)
                assertEquals(Unavailable.Unconfirmed, model.awaitFailure())
                assertTrue(composer.writes.isEmpty())
                model.deactivate(card)
                model.check(card)
                model.activate(card)
                model.onConversationReopened(thread)
                testScheduler.runCurrent()
                assertEquals(Unavailable.Unconfirmed, model.current(card))
                assertEquals(4, server.requestCount)
                server.enqueue(review(created = true))
                model.check(card)
                model.awaitCreated(FollowupState.Idle)
                assertTrue(composer.writes.isEmpty())
                model.continueChat(card, prompt)
                model.awaitCreated(FollowupState.Sent)
                assertEquals(id, composer.writes.single().clientEventId)
                assertEquals(5, server.requestCount)
            }
        }

    @Test
    fun receiptDuringOAuthRetiresTheCardAndReopeningNeedsNoReview() =
        withMockApiTransport { server, transport ->
            runTest {
                ConnectorApiFixture().use { fixture ->
                    withConnectorModelEnv(fixture.service) { env ->
                        val model = model(transport, env::authorizeGmail)
                        server.enqueue(review(accounts = ""))
                        model.activate(card)
                        model.approve(card, model.awaitReview(), prompt)
                        val connector = env.overlay.connector
                        val pending =
                            connector.uiState.first {
                                val action = it.action
                                action != null &&
                                    !action.busy &&
                                    action.authorization is ConnectorAuthorization.Browser
                            }
                        val step = pending.action?.authorization as ConnectorAuthorization.Browser
                        connector.openBrowser { true }
                        history.value = historyWithInput(thread, id)
                        model.awaitCreated(FollowupState.Sent)
                        env.overlay.owner.first { it == null }
                        assertFalse(connector.onNativeAuthorizationReturn(step.attemptId))
                        assertTrue(accepted.isEmpty())
                        val other = ConversationAuthorizationOwner.MailDraft
                        assertTrue(env.overlay.overlays.showAuthorization(other))
                        env.overlay.overlays.closeAuthorization(other)
                        model.deactivate(card)
                        model.clear()
                        model.activate(card)
                        model.awaitCreated(FollowupState.Sent)
                        history.value = historyWithInput(thread, id, FollowupDelivery.Revoked)
                        model.awaitCreated(FollowupState.Revoked)
                        model.continueChat(card, prompt)
                        assertTrue(composer.writes.isEmpty())
                        assertEquals(1, server.requestCount)
                    }
                }
            }
        }

    @Test
    fun rejectedConfirmationsRequireFreshReviewAndNeverReplayThePost() =
        withMockApiTransport { server, transport ->
            runTest {
                val model = model(transport)
                val failures =
                    listOf(
                        Triple(400, "GMAIL_MAILBOX_REQUIRED", Unavailable.WrongMailbox),
                        Triple(400, "GMAIL_LABEL_NOT_FOUND", Unavailable.MissingLabel),
                        Triple(403, "FORBIDDEN", Unavailable.ReviewRequired),
                        Triple(409, "CONFLICT", Unavailable.ReviewRequired),
                        Triple(503, "UNAVAILABLE", Unavailable.Unconfirmed),
                    )
                model.activate(card)
                for ((status, code, expected) in failures) {
                    server.enqueue(review())
                    server.enqueue(GmailTriggerFixture.rejection(status, code))
                    model.check(card)
                    val ready = model.awaitReview()
                    model.approve(card, ready, prompt)
                    assertEquals(expected, model.awaitFailure())
                    model.approve(card, ready, prompt)
                    assertEquals("GET", server.requireRequest().method)
                    assertEquals("POST", server.requireRequest().method)
                }
                assertEquals(failures.size * 2, server.requestCount)
                assertTrue(composer.writes.isEmpty())
            }
        }

    @Test
    fun receiptWhileConfirmationIsInFlightPreventsASecondChatInput() =
        withMockApiTransport { server, transport ->
            runTest {
                server.enqueue(review())
                server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
                val model = model(transport)
                model.activate(card)
                model.approve(card, model.awaitReview(), prompt)
                assertEquals("GET", server.requireRequest().method)
                assertEquals("POST", withContext(Dispatchers.IO) { server.requireRequest() }.method)
                history.value = historyWithInput(thread, id)
                model.awaitCreated(FollowupState.Sent)
                model.continueChat(card, prompt)
                assertAllTrue(accepted.isEmpty(), composer.writes.isEmpty())
                assertEquals(2, server.requestCount)
            }
        }

    @Test
    fun onlyActivationLoadsAndAnExistingReceiptRetiresAHiddenCard() =
        withMockApiTransport { server, transport ->
            runTest {
                val model = model(transport)
                assertEquals(GmailTriggerState.Checking, model.observe(card).first())
                assertEquals(0, server.requestCount)
                server.enqueue(review())
                model.activate(card)
                val ready = model.observe(card).filterIsInstance<GmailTriggerState.Review>().first()
                model.deactivate(card)
                history.value = historyWithInput(thread, id)
                model.approve(card, ready, prompt)
                model.awaitCreated(FollowupState.Sent)
                model.activate(card)
                model.onConversationReopened(thread)
                model.awaitCreated(FollowupState.Sent)
                assertEquals(1, server.requestCount)
                assertTrue(composer.writes.isEmpty())
            }
        }

    @Test
    fun resumesCreatedMultiMailboxTriggerAfterUncertainConfirmAndReopen() =
        withMockApiTransport { server, transport ->
            val accounts =
                """{"id":"$connection","email":"home@example.org","action":"use"},{"id":"$inbox","email":"work@example.org","action":"use"}"""
            val cases = listOf(connection to "home@example.org", inbox to "work@example.org")
            for ((chosen, watched) in cases) {
                history.value = ConversationUiState(thread = testConfirmedChat(thread))
                composer.writes.clear()
                accepted.clear()
                runTest {
                    val model = model(transport)
                    server.enqueue(review(accounts))
                    server.enqueue(GmailTriggerFixture.rejection(503, "UNAVAILABLE"))
                    model.activate(card)
                    val ready = model.awaitReview()
                    val choice = ready.proposal.mailboxes.first { it.id == chosen }
                    model.select(card, choice)
                    val selected = model.current(card) as GmailTriggerState.Review
                    model.approve(card, selected, prompt)
                    assertEquals(Unavailable.Unconfirmed, model.awaitFailure())
                    assertTrue(composer.writes.isEmpty())

                    server.enqueue(review(accounts, created = true, mailbox = watched))
                    model.check(card)
                    val recovered = model.awaitCreated(FollowupState.Idle)
                    assertEquals(watched, recovered.proposal?.mailbox)
                    assertTrue(composer.writes.isEmpty())

                    model.deactivate(card)
                    model.clear()
                    server.enqueue(review(accounts, created = true, mailbox = watched))
                    model.activate(card)
                    val reopened = model.awaitCreated(FollowupState.Idle)
                    assertEquals(watched, reopened.proposal?.mailbox)
                    assertTrue(composer.writes.isEmpty())

                    model.continueChat(card, prompt)
                    model.awaitCreated(FollowupState.Sent)
                    assertEquals(listOf(id), composer.writes.map { it.clientEventId })
                    assertEquals(listOf(thread), accepted)

                    history.value = historyWithInput(thread, id)
                    model.clear()
                    model.deactivate(card)
                    model.activate(card)
                    model.awaitCreated(FollowupState.Sent)
                    model.continueChat(card, prompt)
                    model.check(card)
                    assertEquals(listOf(id), composer.writes.map { it.clientEventId })
                    val methods = List(4) { server.requireRequest().method }
                    assertEquals(listOf("GET", "POST", "GET", "GET"), methods)
                }
            }
            assertEquals(8, server.requestCount)
        }

    @Test
    fun preservesSourceUrlMailboxIdentityAndPendingSelectionValidation() =
        withMockApiTransport { server, transport ->
            runTest {
                val model = model(transport)
                val accounts =
                    """{"id":"$connection","email":"home@example.org","action":"use"},{"id":"$inbox","email":"work@example.org","action":"use"}"""
                val invalidReviews =
                    listOf(
                        review(accounts, created = false, mailbox = "work@example.org"),
                        review(accounts = "", created = false, mailbox = "   "),
                        review(
                            accounts,
                            created = true,
                            source = "$url&other=1",
                            mailbox = "work@example.org",
                        ),
                        review(accounts, created = true, mailbox = "   "),
                        review(
                            """{"id":"not-a-uuid","email":"home@example.org","action":"use"},{"id":"$inbox","email":"work@example.org","action":"use"}""",
                            created = true,
                            mailbox = "work@example.org",
                        ),
                        review(
                            """{"id":"$connection","email":" ","action":"use"},{"id":"$inbox","email":"work@example.org","action":"use"}""",
                            created = true,
                            mailbox = "work@example.org",
                        ),
                    )
                model.activate(card)
                for (invalid in invalidReviews) {
                    server.enqueue(invalid)
                    model.check(card)
                    assertEquals(Unavailable.CheckFailed, model.awaitFailure())
                    assertEquals("GET", server.requireRequest().method)
                }

                server.enqueue(review(created = false, mailbox = "WORK@example.org"))
                model.check(card)
                val scoped = model.awaitReview()
                assertEquals("WORK@example.org", scoped.proposal.mailbox)
                assertEquals(inbox, scoped.selected?.id)
                assertEquals("GET", server.requireRequest().method)
                assertEquals(invalidReviews.size + 1, server.requestCount)
                assertTrue(composer.writes.isEmpty())
            }
        }

    private suspend fun GmailTriggerModel.awaitFailure() =
        observe(card).filterIsInstance<Unavailable>().first()

    private fun confirmation(connectionId: String, sourceId: String) = buildJsonObject {
        put("sourceUrl", url)
        put("gmailConnectionId", connectionId)
        put("gmailSourceId", sourceId)
    }

    private suspend fun GmailTriggerModel.awaitReview() =
        observe(card).filterIsInstance<GmailTriggerState.Review>().first()

    private suspend fun GmailTriggerModel.awaitCreated(followup: FollowupState) =
        observe(card).filterIsInstance<GmailTriggerState.Created>().first { state ->
            state.followup == followup
        }
}
