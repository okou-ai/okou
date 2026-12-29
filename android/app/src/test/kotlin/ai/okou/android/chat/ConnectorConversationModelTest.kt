package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.ConnectorApiFixture as ConnectorApi
import ai.okou.android.SuspendGate
import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.chat.ConversationUiState as UiState
import ai.okou.android.chat.FollowupState as Followup
import ai.okou.android.connectors.*
import androidx.lifecycle.*
import java.util.concurrent.*
import kotlin.time.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
private val calendarPermission = Permission(CONNECTOR_CALENDAR, "读取日历与日程")
private val gmailPermission = Permission("gmail", "读取邮件")

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectorConversationModelTest {
    @Test
    fun memberApprovalReadsBackALostResponseWhenItsConnectorChanges() {
        val id = "30000000-0000-4000-8000-000000000007"
        val account = CONNECTOR_CALENDAR_PRIMARY
        val changes = MutableSharedFlow<ChatChanges>()
        fixtureTest(
            invalidations = changes,
            configureFixture = { fixture ->
                fixture.denyCalendarAccount(account)
                fixture.loseMemberApprovalReply = true
            },
        ) { fixture, env ->
            val ready = env.policy.activateReady(id, memberApprovalRequest(id, account, "Continue"))
            assertTrue(ready.needsPolicyChange)
            assertEquals("Google Calendar", ready.branding?.label)
            assertTrue(ready.branding?.icon != null)
            env.policy.confirmPolicy(id, ready)
            env.policy.entries.awaitConnectorPhase(id, Phase.ApplyFailed)

            runStep { changes.emit(ChatChanges(connectorSlugs = setOf("gmail"))) }
            assertEquals(Phase.ApplyFailed, env.policy.entries.value[id]?.phase)

            changes.emit(ChatChanges(connectorSlugs = setOf(CONNECTOR_CALENDAR)))
            val recovered = env.policy.entries.awaitConnectorPhase(id, Phase.Ready)
            assertEquals(true, recovered.member?.enabled)
            assertEquals(listOf(account), fixture.memberApprovals.toList())
        }
    }

    @Test
    fun visiblePermissionCardRefreshesAfterTheEditorSaves() {
        val changes = MutableSharedFlow<ConnectorPermissionInvalidation>()
        val id = "30000000-0000-4000-8000-000000000004"
        fixtureTest(permissionInvalidations = changes) { fixture, env ->
            assertTrue(
                env.policy
                    .activateReady(id, permissionRequest(calendarPermission))
                    .needsPolicyChange,
            )
            fixture.setFirewallGrant(CONNECTOR_CALENDAR, calendarPermission.name, "allow")
            changes.emit(ConnectorPermissionInvalidation.EditorSaved)
            val updated =
                env.policy.entries.awaitConnectorEntry(id) {
                    it.phase == Phase.Ready && !it.needsPolicyChange
                }
            assertEquals(true, updated.permissions.single().allowed)
        }
    }

    @Test
    fun savedBatchRechecksOnTargetedChangesAndReactivationWithoutWriting() {
        val changes = MutableSharedFlow<ChatChanges>()
        val request = permissionRequest(calendarPermission, gmailPermission)
        fixtureTest(
            invalidations = changes,
            configureFixture = { fixture ->
                fixture.authorizeGmail()
                fixture.setFirewallGrant(gmailPermission.slug, gmailPermission.name, "allow")
            },
        ) { fixture, env ->
            val model = env.policy
            val first = model.activateReady("batch", request)
            val write = CountDownLatch(1)
            fixture.firewallWriteGate = write
            model.confirmPolicy("batch", first, PermissionDuration.Day)
            releaseLatches(write) {
                awaitLatch(fixture.firewallWriteStarted)
                changes.emit(ChatChanges(connectorSlugs = setOf(gmailPermission.slug)))
                runCurrent()
                assertEquals(Phase.Applying, model.entries.value.getValue("batch").phase)
                assertEquals(2, fixture.firewallReads.size)
            }
            model.entries.awaitConnectorPhase("batch", Phase.Applied)
            assertEquals(4, fixture.firewallReads.size)
            runStep { changes.emit(ChatChanges(connectorSlugs = setOf("unrelated"))) }
            assertEquals(Phase.Applied, model.entries.value.getValue("batch").phase)

            model.deactivate("batch")
            fixture.setFirewallGrant(calendarPermission.slug, calendarPermission.name, "deny")
            runStep { changes.emit(ChatChanges(connectorPermissions = true)) }
            assertEquals(4, fixture.firewallReads.size)

            val refreshed = model.activateReady("batch", request)
            assertEquals(setOf(calendarPermission), refreshed.permissionsNeedingChange)
            assertNull(refreshed.selectedDuration)
            assertEquals(6, fixture.firewallReads.size)
            assertEquals(1, fixture.firewallWrites.size)
        }
    }

    @Test
    fun savedSinglePermissionExpiresWithoutPollingOrReapplying() {
        val start = Clock.System.now()
        fixtureTest(clock = { virtualClock(start) }) { fixture, env ->
            val model = env.policy
            val first = model.activateReady("single", permissionRequest(calendarPermission))
            model.confirmPolicy("single", first)
            val saved = model.entries.awaitConnectorPhase("single", Phase.Applied)
            val expiry = checkNotNull(saved.permissions.single().grant?.expiresAt)
            advanceTimeBy(expiry - start + 1.seconds)
            runCurrent()
            val expired = checkNotNull(model.currentEntry("single"))
            assertEquals(Phase.Ready, expired.phase)
            assertEquals(setOf(calendarPermission), expired.permissionsNeedingChange)
            assertNull(expired.selectedDuration)
            assertEachCount(1, fixture.firewallReads.size, fixture.firewallWrites.size)
        }
    }

    @Test
    fun failedFollowupRemainsRetryableWithoutReapplyingPolicyOrAuthorization() {
        val policy = CONNECTOR_CALENDAR_PRIMARY
        val authId = "00000000-0000-4000-8000-000000000001"
        val memberId = "00000000-0000-4000-8000-000000000002"
        val authRequest = authorizeRequest("gmail", "Continue")
        val memberRequest = memberApprovalRequest("member", policy, "Continue")
        var failSends = true
        val (sent, composer) =
            recordingComposer { request ->
                if (failSends) throw httpError(503)
                AcceptedInput(checkNotNull(request.threadId))
            }
        fixtureTest(
            composer = composer,
            configureFixture = { fixture ->
                fixture.authorizeGmail()
                fixture.selectDefaultAccount(CONNECTOR_GMAIL_ACCOUNT)
                fixture.denyCalendarAccount(policy)
            },
        ) { fixture, env ->
            val readyAuth = env.auth.activateReady(authId, authRequest)
            val readyMember = env.policy.activateReady(memberId, memberRequest)

            env.auth.continueWithAccount(authId, readyAuth)
            env.policy.confirmPolicy(memberId, readyMember)
            env.auth.entries.awaitConnectorFollowup(authId, Followup.Failed)
            env.policy.entries.awaitConnectorFollowup(memberId, Followup.Failed)

            env.auth.deactivate(authId)
            env.policy.deactivate(memberId)
            env.auth.activate(authId, authRequest)
            env.policy.activate(memberId, memberRequest)
            val auth = env.auth.entries.awaitConnectorPhase(authId, Phase.Applied)
            val policyEntry = env.policy.entries.awaitConnectorPhase(memberId, Phase.Applied)
            assertEquals(Followup.Failed, auth.followup)
            assertEquals(Followup.Failed, policyEntry.followup)

            failSends = false
            env.auth.retryFollowup(authId)
            env.policy.retryFollowup(memberId)
            env.auth.entries.awaitConnectorFollowup(authId, Followup.Sent)
            env.policy.entries.awaitConnectorFollowup(memberId, Followup.Sent)
            assertEquals(2, sent.count { it.clientEventId == authId })
            assertEquals(2, sent.count { it.clientEventId == memberId })
            assertEquals(listOf(policy), fixture.memberApprovals.toList())
        }
    }

    private fun TestScope.virtualClock(start: Instant): Clock =
        object : Clock {
            override fun now() = start + testScheduler.currentTime.milliseconds
        }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectorConversationReceiptTest {
    @Test
    fun switchingChatsDuringRetryCheckRetainsAnObservedReceipt() {
        val id = "30000000-0000-4000-8000-000000000030"
        val history = chatHistory()
        val (sent, composer) = recordingComposer { throw httpError(503) }
        fixtureTest(composer = composer, history = history) { fixture, env ->
            val request = memberApprovalRequest(id, CONNECTOR_CALENDAR_PRIMARY, "Continue")
            val model = env.policy
            model.confirmPolicy(id, model.activateReady(id, request))
            model.entries.awaitConnectorFollowup(id, Followup.Failed)
            val requestGate = SuspendGate()
            fixture.onToken = { requestGate.hold() }
            completeOnExit(requestGate.release) {
                model.retryFollowup(id)
                requestGate.started.await()
                runStep { history.record(promptInput(id, "Continue")) }
                runStep { history.value = UiState(thread = testConfirmedChat(CHAT_PERSONAL)) }
                model.deactivate(id)
            }
            model.activate(id, request)
            runStep { model.retryFollowup(id) }
            assertEquals(Followup.Sent, model.currentEntry(id)?.followup)
            assertEquals(listOf(id), sent.map { it.clientEventId })
        }
    }

    @Test
    fun historyReceiptSettlesFailedMemberFollowupAndKeepsTheGrant() = runConnectorTest {
        for (status in listOf(503, 403)) {
            val label = "status=$status"
            val requestId = "30000000-0000-4000-8000-000000000003"
            val account = CONNECTOR_CALENDAR_PRIMARY
            val history = chatHistory()
            val (sent, composer) = recordingComposer { throw httpError(status) }
            ConnectorApi().use { fixture ->
                fixture.denyCalendarAccount(account)
                withConnectorModelEnv(fixture.service, composer, history = history) { env ->
                    val model = env.policy
                    val approvalRequest =
                        memberApprovalRequest(requestId, account, "Read the calendar")
                    model.activate(requestId, approvalRequest)
                    val review =
                        model.entries.awaitConnectorEntry(requestId) { it.phase != Phase.Reading }
                    assertEquals(label, Phase.Ready, review.phase)
                    model.confirmPolicy(requestId, review)
                    model.entries.awaitConnectorFollowup(requestId, Followup.Failed)
                    val actual = model.entries.value.getValue(requestId).member?.enabled
                    assertEquals(label, true, actual)
                    assertEquals(label, listOf(requestId), sent.map { it.clientEventId })

                    val input = promptInput(requestId, "Calendar")
                    history.record(input)
                    assertEquals(label, Followup.Sent, model.currentEntry(requestId)?.followup)
                    history.record(input, revokedInput(requestId))
                    assertEquals(label, Followup.Revoked, model.currentEntry(requestId)?.followup)
                    runStep { model.retryFollowup(requestId) }
                    assertEquals(label, listOf(requestId), sent.map { it.clientEventId })
                    assertEquals(label, listOf(account), fixture.memberApprovals.toList())
                }
            }
        }
    }

    @Test
    fun historyRevocationSupersedesSentReceiptOnObserveAndReactivation() {
        val history = chatHistory()
        val id = "30000000-0000-4000-8000-000000000018"
        val request = authorizeRequest("gmail", "Continue")
        fixtureTest(composer = unexpectedSendComposer(), history = history) { _, env ->
            val queued = promptInput(id, "Continue")
            history.record(queued)
            runStep { env.auth.activate(id, request) }
            assertEquals(Followup.Sent, env.auth.currentEntry(id)?.followup)

            history.record(queued, revokedInput(id))
            assertEquals(Followup.Revoked, env.auth.currentEntry(id)?.followup)
            val _ = env.auth.observeEntry(id, request).first { it?.followup == Followup.Revoked }
            history.value = UiState(thread = testConfirmedChat(CHAT_PERSONAL))
            env.auth.deactivate(id)
            history.value = UiState(thread = testConfirmedChat(threadId))
            runStep { env.auth.activate(id, request) }
            assertEquals(Followup.Revoked, env.auth.currentEntry(id)?.followup)
        }
    }

    private fun chatHistory() =
        MutableStateFlow(UiState(thread = testConfirmedChat(threadId, title = "Calendar")))

    private fun promptInput(id: String, text: String) = promptInputHistoryEvent(id, threadId, text)

    private fun revokedInput(requestId: String) = revokedInputHistoryEvent(requestId, threadId)

    private fun MutableStateFlow<UiState>.record(vararg events: HistoryEvent) {
        val chat = checkNotNull(value.thread)
        value =
            UiState(thread = chat, transcript = projectEvents(events.toList(), threadId = chat.id))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectorConversationAuthorizationTest {
    @Test
    fun reuseAccountBypassesOccupiedAuthorizationOverlay() {
        val id = "30000000-0000-4000-8000-000000000027"
        val (sent, composer) = recordingComposer()
        fixtureTest(
            composer = composer,
            configureFixture = { fixture ->
                fixture.authorizeGmail()
                fixture.selectDefaultAccount(CONNECTOR_GMAIL_ACCOUNT)
            },
        ) { _, env ->
            val ready = env.auth.activateReady(id, authorizeRequest("gmail", "Continue with gmail"))
            assertTrue(env.auth.currentCard(id).reuseAccount)
            assertTrue(env.overlay.tryAcquire(ConversationAuthorizationOwner.MailDraft, "gmail"))
            assertFalse(env.auth.currentCard(id).canOpenAuthorization)
            env.auth.continueWithAccount(id, ready)
            env.auth.entries.awaitConnectorFollowup(id, Followup.Sent)
            assertEquals(listOf(id), sent.map { it.clientEventId })
            assertTrue(env.overlay.isOwnedBy(ConversationAuthorizationOwner.MailDraft))
        }
    }

    @Test
    fun authorizationDeactivateCancelsInFlightReadImmediately() = runConnectorTest {
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        withMockConnectorService({ server ->
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        started.signalAndAwait { gate.await(5, TimeUnit.SECONDS) }
                        return MockResponse().setResponseCode(503)
                    }
                }
        }) { _, service ->
            withConnectorModelEnv(service) { env ->
                releaseLatches(gate) {
                    val id = "30000000-0000-4000-8000-000000000028"
                    env.auth.activate(id, authorizeRequest("gmail", "Continue"))
                    awaitLatch(started)
                    assertEquals(Phase.Reading, env.auth.entries.value[id]?.phase)

                    runStep { env.auth.deactivate(id) }
                    assertNull(env.auth.entries.value[id])
                }
            }
        }
    }
}

private fun runConnectorTest(block: suspend TestScope.() -> Unit) =
    runTest(timeout = 5.seconds, testBody = block)

private fun fixtureTest(
    includeGrantExamples: Boolean = false,
    composer: ChatComposerService = TestChatComposerService(),
    clock: TestScope.() -> Clock = { Clock.System },
    invalidations: Flow<ChatChanges> = emptyFlow(),
    history: MutableStateFlow<UiState>? = null,
    permissionInvalidations: Flow<ConnectorPermissionInvalidation> = emptyFlow(),
    onPermissionsChanged: (String) -> Unit = {},
    onError: (Throwable) -> Unit = { throw it },
    configureFixture: suspend (ConnectorApi) -> Unit = {},
    verify: suspend TestScope.(ConnectorApi, ConnectorModelEnv) -> Unit,
) = runConnectorTest {
    ConnectorApi(includeGrantExamples = includeGrantExamples).use { fixture ->
        configureFixture(fixture)
        withConnectorModelEnv(
            service = fixture.service,
            composer = composer,
            clock = clock(),
            invalidations = invalidations,
            history = history,
            permissionInvalidations = permissionInvalidations,
            onPermissionsChanged = onPermissionsChanged,
            onError = onError,
        ) {
            verify(fixture, it)
        }
    }
}

private suspend fun awaitLatch(latch: CountDownLatch) =
    withContext(Dispatchers.IO) { assertTrue(latch.await(5, TimeUnit.SECONDS)) }

private suspend fun ConnectorApi.denyCalendarAccount(account: String) =
    service.setAccountPolicy(CONNECTOR_CALENDAR, account, ConnectorAccountPolicyChoice.Deny)

private fun permissionRequest(
    vararg items: Permission,
    prompt: String? = null,
) =
    ConnectorConversationRequest(
        threadId,
        prompt,
        ConnectorConversationAction.Permissions(
            items.asList(),
            allow = true,
            duration = PermissionDuration.Hour,
            batch = items.size > 1,
        ),
    )

private fun authorizeRequest(slug: String, prompt: String? = null) =
    ConnectorConversationRequest(
        threadId,
        prompt,
        ConnectorConversationAction.Authorize(slug, null),
    )

private fun memberApprovalRequest(
    requestId: String,
    connectionId: String,
    prompt: String,
    connector: String = CONNECTOR_CALENDAR,
    custom: Boolean = false,
) =
    ConnectorConversationRequest(
        threadId,
        prompt,
        ConnectorConversationAction.MemberApproval(connector, custom, connectionId, requestId),
    )

private fun recordingComposer(
    onSend: suspend (SendRequestVariant1) -> AcceptedInput = { AcceptedInput(threadId) },
): Pair<MutableList<SendRequestVariant1>, ChatComposerService> {
    val sent = mutableListOf<SendRequestVariant1>()
    val service = TestChatComposerService { request ->
        sent += request
        onSend(request)
    }
    return sent to service
}

private fun unexpectedSendComposer(): ChatComposerService = recordingComposer {
    error("Unexpected continuation send")
}
    .second

private suspend fun ConnectorPolicyApprovalStore.activateReady(
    id: String,
    request: ConnectorConversationRequest,
) = activate(id, request).let { entries.awaitConnectorPhase(id, Phase.Ready) }

private suspend fun ConnectorAuthorizationCardStore.activateReady(
    id: String,
    request: ConnectorConversationRequest,
) = activate(id, request).let { entries.awaitConnectorPhase(id, Phase.Ready) }
