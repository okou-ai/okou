package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.connectors.ConnectorAccountPolicyChoice
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorPermissionInvalidation
import ai.okou.android.connectors.ConnectorService
import ai.okou.android.connectors.PermissionDuration
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.job
import kotlinx.coroutines.test.*
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test

internal class ConnectorModelEnv(
    val stores: ConnectorCardStores,
    val overlay: ConversationConnectorAuthorization,
) {
    val policy: ConnectorPolicyApprovalStore
        get() = stores.policy

    val auth: ConnectorAuthorizationCardStore
        get() = stores.authorization
}

internal inline fun withMockConnectorService(
    configure: (MockWebServer) -> Unit,
    block: (MockWebServer, ConnectorService) -> Unit,
) {
    MockWebServer().use { server ->
        configure(server)
        server.start()
        ApiTransport(
                server.url("/"),
                { "fixture-token" },
                version = "1.0.0",
                allowLoopbackCleartext = true,
            )
            .use { transport -> block(server, ConnectorService(transport) {}) }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun TestScope.withConnectorModelEnv(
    service: ConnectorService,
    composer: ChatComposerService = TestChatComposerService(),
    clock: Clock = Clock.System,
    monotonicClock: TimeSource = TimeSource.Monotonic,
    invalidations: Flow<ChatChanges> = emptyFlow(),
    history: MutableStateFlow<ConversationUiState>? = null,
    permissionInvalidations: Flow<ConnectorPermissionInvalidation> = emptyFlow(),
    onPermissionsChanged: (String) -> Unit = {},
    onError: (Throwable) -> Unit = { throw it },
    verify: suspend (ConnectorModelEnv) -> Unit,
) {
    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
    val store = ViewModelStore()
    val jobs = mutableListOf<Job>()
    try {
        val auth =
            ConnectorModel(
                service,
                authorized = { true },
                snapshotClock = TimeSource.Monotonic,
                sessionFailure = { throw it },
            )
        store.put("auth", auth)
        jobs += auth.viewModelScope.coroutineContext.job
        val overlays = ConversationCardOverlaySlot()
        val overlay = ConversationConnectorAuthorization(auth, overlays)
        val cards =
            ConversationActionCards.forTesting(invalidations, overlays) { scope ->
                ConversationActionCardStores(
                    connectors =
                        ConnectorCardStores(
                            service,
                            ChatActionContinuation(composer, history),
                            overlay,
                            {},
                            onError,
                            scope = scope,
                            clock = clock,
                            monotonicClock = monotonicClock,
                            permissionInvalidations = permissionInvalidations,
                            onPermissionsChanged = onPermissionsChanged,
                        ),
                )
            }
        store.put("conversation", cards)
        jobs += cards.viewModelScope.coroutineContext.job
        verify(ConnectorModelEnv(checkNotNull(cards.connectors), overlay))
    } finally {
        try {
            try {
                store.clear()
            } finally {
                cancelAndJoinFixtureJobs(jobs)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }
}

internal suspend fun <T> StateFlow<Map<String, T>>.awaitConnectorEntry(
    id: String,
    predicate: (T) -> Boolean,
): T = first { it[id]?.let(predicate) == true }.getValue(id)

internal suspend fun <T : ConnectorCardEntry> StateFlow<Map<String, T>>.awaitConnectorPhase(
    id: String,
    phase: Phase,
): T = awaitConnectorEntry(id) { it.phase == phase }

internal suspend fun <T : ConnectorCardEntry> StateFlow<Map<String, T>>.awaitConnectorFollowup(
    id: String,
    followup: FollowupState,
): T = awaitConnectorEntry(id) { it.followup == followup }

private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
private val calendarPermission = Permission(CONNECTOR_CALENDAR, "读取日历与日程")
private val gmailPermission = Permission("gmail", "读取邮件")

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectorConversationModelTest {
    @Test
    fun keepsAnActiveAuthorizationAndFailedPolicyAcrossDeactivation() =
        fixtureTest(
            configureFixture = {
                it.firewallWriteStatusForSlug = { slug ->
                    if (slug == CONNECTOR_CALENDAR) 503 else null
                }
            },
        ) { _, env ->
            val policyId = "uncertain-policy"
            val policyReady =
                env.policy.activateReady(policyId, permissionRequest(listOf(calendarPermission)))
            env.policy.confirmPolicy(policyId, policyReady, PermissionDuration.Hour)
            env.policy.entries.awaitConnectorPhase(policyId, Phase.ApplyFailed)
            env.policy.deactivate(policyId)
            assertEquals(Phase.ApplyFailed, env.policy.entries.value[policyId]?.phase)

            val id = "new-authorization"
            val ready = env.auth.activateReady(id, authorizeRequest("gmail"))
            env.auth.openAuthorization(id, ready)
            env.auth.authorizing.first { it?.entryId == id }
            env.auth.deactivate(id)
            assertEquals(Phase.Ready, env.auth.entries.value[id]?.phase)
            env.auth.closeAuthorization()
            assertTrue(id !in env.auth.entries.value)
        }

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

            changes.emit(ChatChanges(connectorSlugs = setOf("gmail")))
            runCurrent()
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
                    .activateReady(id, permissionRequest(listOf(calendarPermission)))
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
    fun partialBatchApplyFailureIsNotClearedByOwnPermissionInvalidation() {
        val changes = MutableSharedFlow<ConnectorPermissionInvalidation>(extraBufferCapacity = 4)
        val realtime = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        val firstId = "30000000-0000-4000-8000-000000000005"
        val siblingId = "30000000-0000-4000-8000-000000000006"
        fixtureTest(
            invalidations = realtime,
            permissionInvalidations = changes,
            onPermissionsChanged = {
                changes.tryEmit(ConnectorPermissionInvalidation.CardApplied(it))
                realtime.tryEmit(ChatChanges(connectorPermissions = true))
            },
            onError = { if (it !is ApiFailure.Http || it.status != 503) throw it },
            configureFixture = { fixture ->
                fixture.authorizeGmail()
                fixture.firewallWriteStatusForSlug = { if (it == "gmail") 503 else null }
            },
        ) { fixture, env ->
            val model = env.policy
            model.activate(firstId, permissionRequest(listOf(calendarPermission, gmailPermission)))
            model.activate(siblingId, permissionRequest(listOf(calendarPermission)))
            val ready =
                model.entries.first {
                    it[firstId]?.phase == Phase.Ready && it[siblingId]?.phase == Phase.Ready
                }
            model.confirmPolicy(firstId, ready.getValue(firstId), PermissionDuration.Hour)
            val settled =
                model.entries.first {
                    it[firstId]?.phase == Phase.ApplyFailed &&
                        it[siblingId]?.let { sibling ->
                            sibling.phase == Phase.Ready && !sibling.needsPolicyChange
                        } == true
                }
            runCurrent()
            assertEquals(Phase.ApplyFailed, model.entries.value[firstId]?.phase)
            assertEquals(true, settled.getValue(siblingId).permissions.single().allowed)
            fixture.failPermissionReads = true
            realtime.emit(ChatChanges(connectorPermissions = true))
            model.entries.awaitConnectorPhase(firstId, Phase.Reading)
            val failed = model.entries.awaitConnectorEntry(firstId) { it.phase != Phase.Reading }
            assertEquals(Phase.ReadFailed, failed.phase)
            assertEquals(true, failed.permissions.first().allowed)
            assertEquals(PermissionDuration.Hour, model.entries.value[firstId]?.selectedDuration)

            fixture.failPermissionReads = false
            fixture.setFirewallGrant("gmail", gmailPermission.name, "allow")
            realtime.emit(ChatChanges(connectorPermissions = true))
            val recovered =
                model.entries.awaitConnectorEntry(firstId) {
                    it.phase == Phase.Ready && !it.needsPolicyChange
                }
            assertTrue(recovered.permissions.all { it.allowed == true })
        }
    }

    @Test
    fun savedBatchRechecksOnTargetedChangesAndReactivationWithoutWriting() {
        val changes = MutableSharedFlow<ChatChanges>()
        val request = permissionRequest(listOf(calendarPermission, gmailPermission))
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
            try {
                awaitLatch(fixture.firewallWriteStarted)
                changes.emit(ChatChanges(connectorSlugs = setOf(gmailPermission.slug)))
                runCurrent()
                assertEquals(Phase.Applying, model.entries.value.getValue("batch").phase)
                assertEquals(2, fixture.firewallReads.size)
            } finally {
                write.countDown()
            }
            model.entries.awaitConnectorPhase("batch", Phase.Applied)
            assertEquals(4, fixture.firewallReads.size)
            changes.emit(ChatChanges(connectorSlugs = setOf("unrelated")))
            runCurrent()
            assertEquals(Phase.Applied, model.entries.value.getValue("batch").phase)

            model.deactivate("batch")
            fixture.setFirewallGrant(calendarPermission.slug, calendarPermission.name, "deny")
            changes.emit(ChatChanges(connectorPermissions = true))
            runCurrent()
            assertEquals(4, fixture.firewallReads.size)

            val refreshed = model.activateReady("batch", request)
            assertEquals(setOf(calendarPermission), refreshed.permissionsNeedingChange)
            assertNull(refreshed.selectedDuration)
            assertEquals(6, fixture.firewallReads.size)
            assertEquals(1, fixture.firewallWrites.size)
        }
    }

    @Test
    fun hidingASavedCardStopsPolicyRetriesUntilReentry() {
        val changes = MutableSharedFlow<ChatChanges>()
        val request = permissionRequest(listOf(calendarPermission))
        fixtureTest(invalidations = changes) { fixture, env ->
            val model = env.policy
            val first = model.activateReady("single", request)
            model.confirmPolicy("single", first)
            model.entries.awaitConnectorPhase("single", Phase.Applied)

            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val retry = CountDownLatch(1)
            fixture.firewallCatalogStarted = started
            fixture.firewallCatalogGate = release
            fixture.failPermissionReads = true
            try {
                changes.emit(ChatChanges(connectorPermissions = true))
                awaitLatch(started)
                model.deactivate("single")
                fixture.firewallCatalogStarted = retry
            } finally {
                release.countDown()
            }
            model.entries.awaitConnectorEntry("single") { it.phase != Phase.Reading }
            assertEquals(1L, retry.count)

            fixture.failPermissionReads = false
            fixture.setFirewallGrant(calendarPermission.slug, calendarPermission.name, "deny")
            assertTrue(model.activateReady("single", request).needsPolicyChange)
            assertEquals(1, fixture.firewallWrites.size)
        }
    }

    @Test
    fun savedSinglePermissionExpiresWithoutPollingOrReapplying() {
        val start = Clock.System.now()
        fixtureTest(clock = { virtualClock(start) }) { fixture, env ->
            val model = env.policy
            val first = model.activateReady("single", permissionRequest(listOf(calendarPermission)))
            model.confirmPolicy("single", first)
            val saved = model.entries.awaitConnectorPhase("single", Phase.Applied)
            val expiry = checkNotNull(saved.permissions.single().grant?.expiresAt)
            advanceTimeBy(expiry - start + 1.seconds)
            runCurrent()
            val expired = checkNotNull(model.currentEntry("single"))
            assertEquals(Phase.Ready, expired.phase)
            assertEquals(setOf(calendarPermission), expired.permissionsNeedingChange)
            assertNull(expired.selectedDuration)
            assertEquals(1, fixture.firewallReads.size)
            assertEquals(1, fixture.firewallWrites.size)
        }
    }

    @Test
    fun visibleTimedGrantFallsBackToTheDefaultAtExpiryWithoutSendingOrPolling() = runConnectorTest {
        val now = Instant.parse("2026-12-10T00:00:00Z")
        val expiresAt = now + 1.seconds
        withMockConnectorService(
            configure = { server ->
                repeat(2) {
                    server.enqueue(
                        jsonResponse(
                            """{"permissions":{"connectorSlug":"github","label":"GitHub","icon":{"url":"https://example.test/icon.png","invertInDarkMode":false},"permissionCount":1,"permissions":[{"name":"repo:read"}],"categories":null,"defaultPolicy":{"permissionDefault":"deny","unknownPolicy":"ask"}}}""",
                        ),
                    )
                    server.enqueue(
                        jsonResponse(
                            """{"target":{"kind":"builtin","connectorSlug":"github"},"grants":[{"permission":"repo:read","action":"allow","expiresAt":"$expiresAt"}]}""",
                        ),
                    )
                }
            },
        ) { server, service ->
            withConnectorModelEnv(service, clock = virtualClock(now)) { env ->
                val request = permissionRequest(listOf(Permission("github", "repo:read")))
                val active = env.policy.activateReady("permission", request)
                assertEquals(expiresAt, active.permissions.single().grant?.expiresAt)
                assertFalse(active.needsPolicyChange)

                fun assertExpiredGrant(label: String, entry: ConnectorPolicyApprovalStore.Entry) {
                    assertEquals("$label allowed", false, entry.permissions.single().allowed)
                    assertNull("$label grant", entry.permissions.single().grant)
                    assertTrue("$label needsChange", entry.needsPolicyChange)
                }

                advanceTimeBy(1_000)
                runCurrent()
                assertExpiredGrant("at expiry", checkNotNull(env.policy.currentEntry("permission")))
                assertEquals(2, server.requestCount)

                env.policy.confirmPolicy("permission", active)
                runCurrent()
                assertExpiredGrant("after tap", env.policy.entries.value.getValue("permission"))
                assertEquals(2, server.requestCount)

                assertExpiredGrant("reloaded", env.policy.activateReady("expired-on-read", request))
            }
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
                if (failSends) throw ApiFailure.Http(503, null, null, null)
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
            env.auth.entries.awaitConnectorFollowup(authId, FollowupState.Failed)
            env.policy.entries.awaitConnectorFollowup(memberId, FollowupState.Failed)

            env.auth.deactivate(authId)
            env.policy.deactivate(memberId)
            env.auth.activate(authId, authRequest)
            env.policy.activate(memberId, memberRequest)
            val auth = env.auth.entries.awaitConnectorPhase(authId, Phase.Applied)
            val policyEntry = env.policy.entries.awaitConnectorPhase(memberId, Phase.Applied)
            assertEquals(FollowupState.Failed, auth.followup)
            assertEquals(FollowupState.Failed, policyEntry.followup)

            failSends = false
            env.auth.retryFollowup(authId)
            env.policy.retryFollowup(memberId)
            env.auth.entries.awaitConnectorFollowup(authId, FollowupState.Sent)
            env.policy.entries.awaitConnectorFollowup(memberId, FollowupState.Sent)
            assertEquals(2, sent.count { it.clientEventId == authId })
            assertEquals(2, sent.count { it.clientEventId == memberId })
            assertEquals(listOf(policy), fixture.memberApprovals.toList())
        }
    }

    @Test
    fun removedDefaultAccountRequiresConnectionAfterFailedMessage() =
        changedDefaultAfterFailure(null)

    @Test
    fun retryConfirmsAChangedDefaultEvenWithoutNotification() =
        changedDefaultAfterFailure("00000000-0000-4000-8000-000000000079")

    private fun changedDefaultAfterFailure(replacement: String?) {
        val id = "00000000-0000-4000-8000-000000000078"
        val (sent, composer) = recordingComposer { throw ApiFailure.Http(503, null, null, null) }
        fixtureTest(
            composer = composer,
            configureFixture = {
                it.authorizeGmail()
                it.selectDefaultAccount(CONNECTOR_GMAIL_ACCOUNT)
            },
        ) { fixture, env ->
            val auth = env.auth
            val ready = auth.activateReady(id, authorizeRequest("gmail", "Continue"))
            auth.continueWithAccount(id, ready)
            auth.entries.awaitConnectorFollowup(id, FollowupState.Failed)

            if (replacement == null) {
                fixture.removeAccount(CONNECTOR_GMAIL_ACCOUNT)
                env.stores.onChatChanges(ChatChanges(connectorSlugs = setOf("gmail")))
            } else {
                fixture.addAccount("gmail", replacement)
                fixture.selectDefaultAccount(replacement)
                auth.retryFollowup(id)
            }
            val changed = auth.entries.awaitConnectorEntry(id) { it.phase != Phase.Reading }
            assertEquals(Phase.Ready, changed.phase)
            assertEquals(FollowupState.Idle, changed.followup)
            assertEquals(replacement, changed.account?.id)
            assertEquals(replacement != null, auth.currentCard(id).reuseAccount)
            auth.retryFollowup(id)
            runCurrent()
            assertNull(auth.authorizing.value)
            assertEquals(listOf(id), sent.map { it.clientEventId })
        }
    }

    @Test
    fun customMemberContinuationUsesTheQualifiedSelectorAndOriginalId() = runConnectorTest {
        val connectorId = "44444444-4444-4444-8444-444444444444"
        val connectionId = "33333333-3333-4333-8333-333333333333"
        val requestId = "22222222-2222-4222-8222-222222222222"
        val (sent, composer) = recordingComposer()
        withMockConnectorService(
            configure = { server ->
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when (request.requestUrl?.encodedPath) {
                                "/api/connector-accounts/$connectionId" ->
                                    jsonResponse(
                                        """{"missingRequiredFields":[],"configuredFieldKeys":[],"id":"$connectionId","target":{"kind":"custom","customConnectorId":"$connectorId"},"authMethod":"manual","displayName":"Shared calendar","isDefault":false,"externalId":null,"externalUsername":null,"externalEmail":null,"oauthScopes":null,"connectionStatus":"connected","reconnectReason":null,"tokenExpiresAt":null,"createdAt":"2026-12-08T00:00:00Z","updatedAt":"2026-12-08T00:00:00Z"}""",
                                    )
                                "/api/connector-account-access/policies" ->
                                    jsonResponse(
                                        """[{"connectionId":"$connectionId","allowed":true,"enabled":true,"expiresAt":null}]""",
                                    )
                                "/api/custom-connectors" ->
                                    jsonResponse(
                                        """{"connectors":[{"id":"$connectorId","slug":"_calendar-tools","displayName":"Calendar Tools","kind":"http","prefixTemplates":["https://api.example.com"],"iconDataUrl":null,"authMode":"manual","fields":[],"headerInjections":[],"queryInjections":[],"oauthConfig":null}]}""",
                                    )
                                else -> MockResponse().setResponseCode(404)
                            }
                    }
            },
        ) { server, service ->
            withConnectorModelEnv(service, composer) { env ->
                val review =
                    env.policy.activateReady(
                        requestId,
                        memberApprovalRequest(
                            requestId,
                            connectionId,
                            "Read the calendar",
                            connector = connectorId,
                            custom = true,
                        ),
                    )
                assertEquals("Calendar Tools", review.branding?.label)
                env.policy.confirmPolicy(requestId, review)
                env.policy.entries.awaitConnectorFollowup(requestId, FollowupState.Sent)
                assertEquals(requestId, sent.single().clientEventId)
                assertTrue(
                    sent
                        .single()
                        .prompt
                        .orEmpty()
                        .contains("switch custom:$connectorId --connection-id $connectionId"),
                )
                assertEquals(3, server.requestCount)
            }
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
    fun receiptDuringBatchApplySettlesFollowupWithoutSending() = runConnectorTest {
        for ((scrollOffscreen, failure) in listOf(false to null, true to null, true to 400)) {
            val label = "scrollOffscreen=$scrollOffscreen failure=$failure"
            val id = "30000000-0000-4000-8000-000000000005"
            val history = chatHistory()
            val firstWrite = CompletableDeferred<Unit>()
            val reply = CountDownLatch(1)
            val request =
                permissionRequest(
                    listOf(calendarPermission, gmailPermission),
                    prompt = "Check meetings and mail",
                )
            ConnectorApiFixture().use { fixture ->
                fixture.holdFirstCalendarWrite(firstWrite, reply, failure)
                withConnectorModelEnv(fixture.service, history = history) { env ->
                    val review = env.policy.activateReady(id, request)
                    assertEquals(label, 2, review.permissionsNeedingChange.size)
                    env.policy.confirmPolicy(id, review, PermissionDuration.Hour)
                    try {
                        firstWrite.await()
                        history.record(revokedInput(id))
                        if (scrollOffscreen) {
                            runCurrent()
                            env.policy.deactivate(id)
                            runCurrent()
                        }
                    } finally {
                        reply.countDown()
                    }
                    val result =
                        env.policy.entries.awaitConnectorEntry(id) { it.phase != Phase.Applying }
                    assertEquals(label, FollowupState.Revoked, result.followup)
                    if (failure == null) {
                        assertTrue(label, result.permissions.all { it.allowed == true })
                        assertEquals(label, 2, fixture.firewallWrites.size)
                    } else {
                        assertEquals(label, 2, result.permissionsNeedingChange.size)
                        assertEquals(label, 1, fixture.firewallWrites.size)
                    }
                }
            }
        }
    }

    @Test
    fun switchingChatsAfterReceiptDuringWriteDoesNotRepeatTheFollowup() {
        val history = chatHistory()
        val id = "30000000-0000-4000-8000-000000000030"
        val request = permissionRequest(listOf(calendarPermission), prompt = "Check meetings")
        val (sent, composer) = recordingComposer()
        fixtureTest(composer = composer, history = history) { fixture, env ->
            val policy = env.policy
            val ready = policy.activateReady(id, request)
            val reply = CountDownLatch(1)
            fixture.firewallWriteGate = reply
            try {
                policy.confirmPolicy(id, ready)
                awaitLatch(fixture.firewallWriteStarted)
                history.record(promptInput(id, "Check meetings"))
                runCurrent()
                assertEquals(Phase.Applying, policy.currentEntry(id)?.phase)
                policy.deactivate(id)
                history.value = ConversationUiState(thread = testConfirmedChat(CHAT_PERSONAL))
                runCurrent()
            } finally {
                reply.countDown()
            }
            policy.entries.awaitConnectorFollowup(id, FollowupState.Sent)
            policy.retryFollowup(id)
            runCurrent()
            assertEquals(1, fixture.firewallWrites.size)
            assertTrue(sent.isEmpty())
        }
    }

    @Test
    fun acceptedFollowupSurvivesSwitchingChatsBeforeTheSendFails() {
        val id = "30000000-0000-4000-8000-000000000029"
        val history = chatHistory()
        val sending = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Unit>()
        val (sent, composer) =
            recordingComposer {
                sending.complete(Unit)
                reply.await()
                throw ApiFailure.Http(503, null, null, null)
            }
        fixtureTest(
            composer = composer,
            history = history,
            configureFixture = {
                it.authorizeGmail()
                it.selectDefaultAccount(CONNECTOR_GMAIL_ACCOUNT)
            },
        ) { _, env ->
            val model = env.auth
            val ready = model.activateReady(id, authorizeRequest("gmail", "Continue"))
            model.continueWithAccount(id, ready)
            sending.await()
            history.record(promptInput(id, "Continue"))
            runCurrent()
            model.deactivate(id)
            history.value = ConversationUiState(thread = testConfirmedChat(CHAT_PERSONAL))
            runCurrent()
            reply.complete(Unit)
            runCurrent()
            assertEquals(FollowupState.Sent, model.currentEntry(id)?.followup)
            model.retryFollowup(id)
            runCurrent()
            assertEquals(listOf(id), sent.map { it.clientEventId })
        }
    }

    @Test
    fun switchingChatsDuringRetryCheckRetainsAnObservedReceipt() {
        val id = "30000000-0000-4000-8000-000000000030"
        val history = chatHistory()
        val (sent, composer) = recordingComposer { throw ApiFailure.Http(503, null, null, null) }
        fixtureTest(composer = composer, history = history) { fixture, env ->
            val request = memberApprovalRequest(id, CONNECTOR_CALENDAR_PRIMARY, "Continue")
            val model = env.policy
            model.confirmPolicy(id, model.activateReady(id, request))
            model.entries.awaitConnectorFollowup(id, FollowupState.Failed)
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            fixture.onToken = {
                started.complete(Unit)
                release.await()
            }
            try {
                model.retryFollowup(id)
                started.await()
                history.record(promptInput(id, "Continue"))
                runCurrent()
                history.value = ConversationUiState(thread = testConfirmedChat(CHAT_PERSONAL))
                runCurrent()
                model.deactivate(id)
            } finally {
                release.complete(Unit)
            }
            model.activate(id, request)
            model.retryFollowup(id)
            runCurrent()
            assertEquals(FollowupState.Sent, model.currentEntry(id)?.followup)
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
            val (sent, composer) =
                recordingComposer { throw ApiFailure.Http(status, null, null, null) }
            ConnectorApiFixture().use { fixture ->
                fixture.denyCalendarAccount(account)
                withConnectorModelEnv(fixture.service, composer, history = history) { env ->
                    val model = env.policy
                    model.activate(
                        requestId,
                        memberApprovalRequest(requestId, account, "Read the calendar"),
                    )
                    val review =
                        model.entries.awaitConnectorEntry(requestId) { it.phase != Phase.Reading }
                    assertEquals(label, Phase.Ready, review.phase)
                    model.confirmPolicy(requestId, review)
                    model.entries.awaitConnectorFollowup(requestId, FollowupState.Failed)
                    assertEquals(
                        label,
                        true,
                        model.entries.value.getValue(requestId).member?.enabled,
                    )
                    assertEquals(label, listOf(requestId), sent.map { it.clientEventId })

                    val input = promptInput(requestId, "Calendar")
                    history.record(input)
                    assertEquals(label, FollowupState.Sent, model.currentEntry(requestId)?.followup)
                    history.record(input, revokedInput(requestId))
                    assertEquals(
                        label,
                        FollowupState.Revoked,
                        model.currentEntry(requestId)?.followup,
                    )
                    model.retryFollowup(requestId)
                    runCurrent()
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
            env.auth.activate(id, request)
            runCurrent()
            assertEquals(FollowupState.Sent, env.auth.currentEntry(id)?.followup)

            history.record(queued, revokedInput(id))
            assertEquals(FollowupState.Revoked, env.auth.currentEntry(id)?.followup)
            val _ =
                env.auth.observeEntry(id, request).first { it?.followup == FollowupState.Revoked }
            history.value = ConversationUiState(thread = testConfirmedChat(CHAT_PERSONAL))
            env.auth.deactivate(id)
            history.value = ConversationUiState(thread = testConfirmedChat(threadId))
            env.auth.activate(id, request)
            runCurrent()
            assertEquals(FollowupState.Revoked, env.auth.currentEntry(id)?.followup)
        }
    }

    @Test
    fun receiptDuringUnavailableReadAndManualAuthorizationSettlesFollowup() {
        val history = chatHistory()
        val readId = "30000000-0000-4000-8000-000000000020"
        val authId = "30000000-0000-4000-8000-000000000021"
        val (sent, composer) = recordingComposer()
        fixtureTest(includeGrantExamples = true, composer = composer, history = history) {
            fixture,
            env ->
            val model = env.auth
            fixture.denyAccountReads = true
            fixture.onAccountListReply = { history.record(revokedInput(readId)) }
            model.activate(readId, authorizeRequest("gmail", "Continue"))
            val readSettled =
                model.entries.awaitConnectorEntry(readId) {
                    it.phase != Phase.Initial && it.phase != Phase.Reading
                }
            assertEquals(Phase.Applied, readSettled.phase)
            assertEquals(FollowupState.Revoked, readSettled.followup)
            assertEquals(FollowupState.Revoked, model.currentEntry(readId)?.followup)

            fixture.denyAccountReads = false
            fixture.onAccountListReply = null
            history.value = ConversationUiState(thread = history.value.thread)
            val ready =
                model.activateReady(authId, authorizeRequest(CONNECTOR_MANUAL_EXAMPLE, "Continue"))
            model.openAuthorization(authId, ready)
            model.authorizing.first { it?.entryId == authId }
            model.authorization.uiState.first {
                it.detail.data?.entry?.slug == CONNECTOR_MANUAL_EXAMPLE && it.accounts.data != null
            }
            fixture.onAccountListReply = { history.record(revokedInput(authId)) }
            model.authorization.startAuthorization(
                null,
                "manual",
                mapOf("workspace" to "Example workspace"),
            )
            model.authorizing.first { it == null }
            val authSettled = model.entries.awaitConnectorFollowup(authId, FollowupState.Revoked)
            assertEquals(Phase.Applied, authSettled.phase)
            assertEquals(FollowupState.Revoked, authSettled.followup)
            assertEquals(FollowupState.Revoked, model.currentEntry(authId)?.followup)
            assertTrue(sent.isEmpty())
        }
    }

    @Test
    fun refreshDuringBatchApplyWithHistoryReceiptKeepsApplyingUntilWriteFinishes() =
        refreshWithReceipt(gmailAlreadyAllowed = false)

    @Test
    fun receiptDuringLastWriteSkipsTheQueuedPermissionCheck() =
        refreshWithReceipt(gmailAlreadyAllowed = true)

    private fun refreshWithReceipt(gmailAlreadyAllowed: Boolean) {
        val id = "30000000-0000-4000-8000-000000000025"
        val history = chatHistory()
        val changes = MutableSharedFlow<ChatChanges>()
        val firstWrite = CompletableDeferred<Unit>()
        val reply = CountDownLatch(1)
        val request =
            permissionRequest(
                listOf(calendarPermission, gmailPermission),
                prompt = "Check meetings and mail",
            )
        fixtureTest(
            composer = unexpectedSendComposer(),
            invalidations = changes,
            history = history,
            configureFixture = {
                it.holdFirstCalendarWrite(firstWrite, reply)
                if (gmailAlreadyAllowed) {
                    it.setFirewallGrant(gmailPermission.slug, gmailPermission.name, "allow")
                }
            },
        ) { fixture, env ->
            val ready = env.policy.activateReady(id, request)
            env.policy.confirmPolicy(id, ready, PermissionDuration.Hour)
            try {
                firstWrite.await()
                history.record(revokedInput(id))
                changes.emit(ChatChanges(connectorPermissions = true))
                runCurrent()
                assertEquals(Phase.Applying, env.policy.entries.value[id]?.phase)
                assertEquals(Phase.Applying, env.policy.currentEntry(id)?.phase)
                assertEquals(2, fixture.firewallReads.size)
            } finally {
                reply.countDown()
            }
            val settled = env.policy.entries.awaitConnectorEntry(id) { it.phase != Phase.Applying }
            runCurrent()
            assertEquals(Phase.Applied, settled.phase)
            assertEquals(FollowupState.Revoked, settled.followup)
            assertTrue(settled.permissions.all { it.allowed == true })
            // Recheck the batch only if a second write still needs to be made.
            val readsPerConnector = if (gmailAlreadyAllowed) 1 else 2
            val expectedReads =
                mapOf(
                    calendarPermission.slug to readsPerConnector,
                    gmailPermission.slug to readsPerConnector,
                )
            assertEquals(expectedReads, fixture.firewallReads.groupingBy { it }.eachCount())
            changes.emit(ChatChanges(connectorPermissions = true))
            runCurrent()
            assertEquals(expectedReads, fixture.firewallReads.groupingBy { it }.eachCount())
            assertEquals(if (gmailAlreadyAllowed) 1 else 2, fixture.firewallWrites.size)
        }
    }

    @Test
    fun unavailableAuthorizationShowsSavedReceiptOnlyAfterAccessReturns() {
        val history = chatHistory()
        val id = "30000000-0000-4000-8000-000000000026"
        val request = authorizeRequest("gmail", "Continue")
        val changes = MutableSharedFlow<ChatChanges>()
        fixtureTest(
            invalidations = changes,
            history = history,
            configureFixture = { it.denyAccountReads = true },
        ) { fixture, env ->
            env.auth.activate(id, request)
            env.auth.entries.awaitConnectorPhase(id, Phase.Unavailable)

            history.record(revokedInput(id))
            changes.emit(ChatChanges(connectorSlugs = setOf("gmail")))
            runCurrent()
            assertEquals(Phase.Unavailable, env.auth.currentCard(id).entry?.phase)
            env.auth.entries.awaitConnectorPhase(id, Phase.Unavailable)
            assertEquals(FollowupState.Idle, env.auth.currentEntry(id)?.followup)

            env.auth.deactivate(id)
            history.value = ConversationUiState(thread = history.value.thread)
            env.auth.activate(id, request)
            env.auth.entries.awaitConnectorPhase(id, Phase.Unavailable)
            assertEquals(FollowupState.Idle, env.auth.currentEntry(id)?.followup)

            fixture.denyAccountReads = false
            fixture.authorizeGmail()
            fixture.selectDefaultAccount(CONNECTOR_GMAIL_ACCOUNT)
            fixture.withHeldAccountReply({ env.stores.onChatChanges(ChatChanges(resync = true)) }) {
                fixture.denyAccountReads = true
                env.stores.onChatChanges(ChatChanges(connectorSlugs = setOf("gmail")))
            }
            val denied = env.auth.entries.awaitConnectorEntry(id) { it.phase != Phase.Reading }
            assertEquals(Phase.Unavailable, denied.phase)
            assertEquals(FollowupState.Idle, denied.followup)

            fixture.denyAccountReads = false
            changes.emit(ChatChanges(resync = true))
            val restored = env.auth.entries.awaitConnectorFollowup(id, FollowupState.Revoked)
            assertEquals(CONNECTOR_GMAIL_ACCOUNT, restored.account?.id)
        }
    }

    private fun ConnectorApiFixture.holdFirstCalendarWrite(
        entered: CompletableDeferred<Unit>,
        release: CountDownLatch,
        failure: Int? = null,
    ) {
        authorizeGmail()
        firewallWriteStatusForSlug = { slug ->
            if (slug == CONNECTOR_CALENDAR) {
                entered.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
            }
            failure
        }
    }

    private fun chatHistory() =
        MutableStateFlow(
            ConversationUiState(thread = testConfirmedChat(threadId, title = "Calendar")),
        )

    private fun promptInput(id: String, text: String) = promptInputHistoryEvent(id, threadId, text)

    private fun revokedInput(requestId: String) = revokedInputHistoryEvent(requestId, threadId)

    private fun MutableStateFlow<ConversationUiState>.record(vararg events: HistoryEvent) {
        val chat = checkNotNull(value.thread)
        value =
            ConversationUiState(
                thread = chat,
                transcript = projectEvents(events.toList(), threadId = chat.id),
            )
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectorConversationAuthorizationTest {
    @Test
    fun continuingChecksTheDisplayedDefaultEvenWithoutANotification() {
        val id = "30000000-0000-4000-8000-000000000034"
        val replacement = "10000000-0000-4000-8000-000000000099"
        val (sent, composer) = recordingComposer()
        fixtureTest(composer = composer) { fixture, env ->
            fixture.authorizeGmail()
            fixture.selectDefaultAccount(CONNECTOR_GMAIL_ACCOUNT)
            val original = env.auth.activateReady(id, authorizeRequest("gmail", "Continue"))
            fixture.addAccount("gmail", replacement)
            fixture.selectDefaultAccount(replacement)

            env.auth.continueWithAccount(id, original)
            val changed = env.auth.entries.awaitConnectorPhase(id, Phase.Ready)
            assertEquals(replacement, changed.account?.id)
            assertTrue(sent.isEmpty())
            env.auth.continueWithAccount(id, changed)
            env.auth.entries.awaitConnectorFollowup(id, FollowupState.Sent)
            assertEquals(listOf(id), sent.map { it.clientEventId })
        }
    }

    @Test
    fun changeDuringContinueInvalidatesTheHeldResponseEvenOffscreen() =
        continueOffscreen(changeDefault = true)

    @Test
    fun confirmedContinueFinishesOnceAfterLeavingTheChat() =
        continueOffscreen(changeDefault = false)

    private fun continueOffscreen(changeDefault: Boolean) {
        val id = "30000000-0000-4000-8000-000000000035"
        val request = authorizeRequest("gmail", "Continue")
        val replacement = "10000000-0000-4000-8000-000000000099"
        val (sent, composer) = recordingComposer()
        fixtureTest(composer = composer) { fixture, env ->
            fixture.authorizeGmail()
            fixture.selectDefaultAccount(CONNECTOR_GMAIL_ACCOUNT)
            val original = env.auth.activateReady(id, request)
            fixture.withHeldAccountReply({ env.auth.continueWithAccount(id, original) }) {
                env.auth.deactivate(id)
                if (changeDefault) {
                    fixture.addAccount("gmail", replacement)
                    fixture.selectDefaultAccount(replacement)
                    env.stores.onChatChanges(ChatChanges(connectorSlugs = setOf("gmail")))
                }
            }
            if (changeDefault) {
                env.auth.entries.first { it[id] == null }
                env.auth.activate(id, request)
                val current = env.auth.entries.awaitConnectorPhase(id, Phase.Ready)
                assertEquals(replacement, current.account?.id)
                assertTrue(sent.isEmpty())
            } else {
                env.auth.entries.awaitConnectorFollowup(id, FollowupState.Sent)
                assertEquals(listOf(id), sent.map { it.clientEventId })
            }
        }
    }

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
            env.auth.entries.awaitConnectorFollowup(id, FollowupState.Sent)
            assertEquals(listOf(id), sent.map { it.clientEventId })
            assertTrue(env.overlay.isOwnedBy(ConversationAuthorizationOwner.MailDraft))
        }
    }

    @Test
    fun authorizationDeactivateCancelsInFlightReadImmediately() = runConnectorTest {
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        withMockConnectorService(
            configure = { server ->
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            started.countDown()
                            gate.await(5, TimeUnit.SECONDS)
                            return MockResponse().setResponseCode(503)
                        }
                    }
            },
        ) { _, service ->
            withConnectorModelEnv(service) { env ->
                try {
                    val id = "30000000-0000-4000-8000-000000000028"
                    env.auth.activate(id, authorizeRequest("gmail", "Continue"))
                    awaitLatch(started)
                    assertEquals(Phase.Reading, env.auth.entries.value[id]?.phase)

                    env.auth.deactivate(id)
                    runCurrent()
                    assertNull(env.auth.entries.value[id])
                } finally {
                    gate.countDown()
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
    history: MutableStateFlow<ConversationUiState>? = null,
    permissionInvalidations: Flow<ConnectorPermissionInvalidation> = emptyFlow(),
    onPermissionsChanged: (String) -> Unit = {},
    onError: (Throwable) -> Unit = { throw it },
    configureFixture: suspend (ConnectorApiFixture) -> Unit = {},
    verify: suspend TestScope.(ConnectorApiFixture, ConnectorModelEnv) -> Unit,
) = runConnectorTest {
    ConnectorApiFixture(includeGrantExamples = includeGrantExamples).use { fixture ->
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
        ) { env ->
            verify(fixture, env)
        }
    }
}

private suspend fun awaitLatch(latch: CountDownLatch) =
    withContext(Dispatchers.IO) { assertTrue(latch.await(5, TimeUnit.SECONDS)) }

private suspend fun ConnectorApiFixture.withHeldAccountReply(
    start: () -> Unit,
    whileHeld: () -> Unit,
) {
    val entered = CompletableDeferred<Unit>()
    val release = CountDownLatch(1)
    onAccountListReply = {
        entered.complete(Unit)
        check(release.await(5, TimeUnit.SECONDS))
    }
    try {
        start()
        entered.await()
        whileHeld()
    } finally {
        onAccountListReply = null
        release.countDown()
    }
}

private suspend fun ConnectorApiFixture.denyCalendarAccount(account: String) =
    service.setAccountPolicy(
        CONNECTOR_CALENDAR,
        account,
        ConnectorAccountPolicyChoice.Deny,
    )

private fun permissionRequest(
    items: List<Permission>,
    prompt: String? = null,
    batch: Boolean = items.size > 1,
) =
    ConnectorConversationRequest(
        threadId,
        prompt,
        ConnectorConversationAction.Permissions(
            items,
            allow = true,
            duration = PermissionDuration.Hour,
            batch = batch,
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
