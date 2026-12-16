package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.CONNECTOR_GMAIL_ACCOUNT
import ai.okou.android.CONNECTOR_MANUAL_EXAMPLE
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.TestChatComposerService
import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.ConnectorAccountPolicyRequestPolicy
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorPermissionInvalidation
import ai.okou.android.connectors.ConnectorService
import ai.okou.android.connectors.PermissionDuration
import ai.okou.android.historyEventWire
import androidx.lifecycle.ViewModel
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectorConversationModelTest {
    @Test
    fun keepsAnActiveAuthorizationAndFailedPolicyAcrossDeactivation() =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                fixture.firewallWriteStatusForSlug = { if (it == CONNECTOR_CALENDAR) 503 else null }
                val authRequest =
                    ConnectorConversationRequest(
                        "01a24a49-3810-796a-a869-67ff8a19c3ee",
                        null,
                        ConnectorConversationAction.Authorize("gmail", null),
                    )
                val policyRequest =
                    ConnectorConversationRequest(
                        "01a24a49-3810-796a-a869-67ff8a19c3ee",
                        null,
                        ConnectorConversationAction.Permissions(
                            listOf(Permission(CONNECTOR_CALENDAR, "读取日历与日程")),
                            allow = true,
                            duration = PermissionDuration.Hour,
                            batch = false,
                        ),
                    )
                withModel(
                    fixture.service,
                    TestChatComposerService(),
                    Clock.System,
                ) { stores ->
                    val model = stores.policy
                    val policyId = "uncertain-policy"
                    model.activate(policyId, policyRequest)
                    val policyReady = model.entries.first { it[policyId]?.phase == Phase.Ready }
                    model.confirmPolicy(
                        policyId,
                        policyReady.getValue(policyId),
                        PermissionDuration.Hour,
                    )
                    model.entries.first { it[policyId]?.phase == Phase.ApplyFailed }
                    model.deactivate(policyId)
                    assertEquals(Phase.ApplyFailed, model.entries.value[policyId]?.phase)

                    val id = "new-authorization"
                    stores.authorization.activate(id, authRequest)
                    val ready = stores.authorization.entries.first { it[id]?.phase == Phase.Ready }
                    stores.authorization.openAuthorization(id, ready.getValue(id).account)
                    stores.authorization.authorizing.first { it?.entryId == id }
                    stores.authorization.deactivate(id)
                    assertEquals(Phase.Ready, stores.authorization.entries.value[id]?.phase)
                    stores.authorization.closeAuthorization()
                    assertTrue(id !in stores.authorization.entries.value)
                }
            }
        }

    @Test
    fun memberApprovalReadsBackALostResponseWhenItsConnectorChanges() =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                val id = "30000000-0000-4000-8000-000000000007"
                val account = CONNECTOR_CALENDAR_PRIMARY
                val action =
                    ConnectorConversationAction.MemberApproval(
                        CONNECTOR_CALENDAR,
                        false,
                        account,
                        id,
                    )
                val request =
                    ConnectorConversationRequest(
                        "01a24a49-3810-796a-a869-67ff8a19c3ee",
                        "Continue",
                        action,
                    )
                fixture.service.setAccountPolicy(
                    CONNECTOR_CALENDAR,
                    account,
                    ConnectorAccountPolicyRequestPolicy.DENY,
                )
                fixture.loseMemberApprovalReply = true
                val changes = MutableSharedFlow<ChatChanges>()
                withModel(
                    fixture.service,
                    TestChatComposerService(),
                    Clock.System,
                    invalidations = changes,
                ) { stores ->
                    val model = stores.policy
                    model.activate(id, request)
                    val ready = model.entries.first { it[id]?.phase == Phase.Ready }
                    assertTrue(ready.getValue(id).needsPolicyChange)
                    assertEquals("Google Calendar", ready.getValue(id).branding?.label)
                    assertTrue(ready.getValue(id).branding?.icon != null)
                    model.confirmPolicy(id, ready.getValue(id))
                    model.entries.first { it[id]?.phase == Phase.ApplyFailed }

                    changes.emit(ChatChanges(connectorSlugs = setOf("gmail")))
                    runCurrent()
                    assertEquals(Phase.ApplyFailed, model.entries.value[id]?.phase)

                    changes.emit(ChatChanges(connectorSlugs = setOf(CONNECTOR_CALENDAR)))
                    val recovered = model.entries.first { it[id]?.phase == Phase.Ready }
                    assertEquals(true, recovered.getValue(id).member?.enabled)
                    assertEquals(listOf(account), fixture.memberApprovals.toList())
                }
            }
        }

    @Test
    fun visiblePermissionCardRefreshesAfterTheEditorSaves() =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                val changes = MutableSharedFlow<ConnectorPermissionInvalidation>()
                val id = "30000000-0000-4000-8000-000000000004"
                val permission = Permission(CONNECTOR_CALENDAR, "读取日历与日程")
                val request =
                    ConnectorConversationRequest(
                        "01a24a49-3810-796a-a869-67ff8a19c3ee",
                        null,
                        ConnectorConversationAction.Permissions(
                            listOf(permission),
                            allow = true,
                            duration = PermissionDuration.Hour,
                            batch = false,
                        ),
                    )
                Dispatchers.setMain(StandardTestDispatcher(testScheduler))
                val store = TestModels()
                try {
                    val authorization =
                        ConnectorModel(
                            fixture.service,
                            authorized = { true },
                            snapshotClock = TimeSource.Monotonic,
                            sessionFailure = { throw it },
                        )
                    store.put("authorization", authorization)
                    val overlays = ConversationCardOverlaySlot()
                    val overlay = ConversationConnectorAuthorization(authorization, overlays)
                    val cards =
                        ConversationActionCards.forTesting(overlays = overlays) { scope ->
                            ConversationActionCardStores(
                                connectors =
                                    ConnectorCardStores(
                                        fixture.service,
                                        TestChatComposerService(),
                                        overlay,
                                        {},
                                        { throw it },
                                        scope = scope,
                                        permissionInvalidations = changes,
                                    ),
                            )
                        }
                    store.put("conversation", cards)
                    val model = checkNotNull(cards.connectors?.policy)
                    model.activate(id, request)
                    val first = model.entries.first { it[id]?.phase == Phase.Ready }
                    assertTrue(first.getValue(id).needsPolicyChange)

                    fixture.setFirewallGrant(CONNECTOR_CALENDAR, permission.name, "allow")
                    changes.emit(ConnectorPermissionInvalidation.EditorSaved)
                    val updated =
                        model.entries.first {
                            it[id]?.let { entry ->
                                entry.phase == Phase.Ready && !entry.needsPolicyChange
                            } == true
                        }
                    assertEquals(true, updated.getValue(id).permissions.single().allowed)
                } finally {
                    store.close()
                }
            }
        }

    @Test
    fun partialBatchApplyFailureIsNotClearedByOwnPermissionInvalidation() =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                fixture.authorizeGmail()
                fixture.firewallWriteStatusForSlug = { if (it == "gmail") 503 else null }
                val changes =
                    MutableSharedFlow<ConnectorPermissionInvalidation>(extraBufferCapacity = 4)
                val realtime = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
                val firstId = "30000000-0000-4000-8000-000000000005"
                val siblingId = "30000000-0000-4000-8000-000000000006"
                val calendarPermission = Permission(CONNECTOR_CALENDAR, "读取日历与日程")
                val gmailPermission = Permission("gmail", "读取邮件")
                val batchRequest =
                    ConnectorConversationRequest(
                        "01a24a49-3810-796a-a869-67ff8a19c3ee",
                        null,
                        ConnectorConversationAction.Permissions(
                            listOf(calendarPermission, gmailPermission),
                            allow = true,
                            duration = PermissionDuration.Hour,
                            batch = true,
                        ),
                    )
                val siblingRequest =
                    ConnectorConversationRequest(
                        "01a24a49-3810-796a-a869-67ff8a19c3ee",
                        null,
                        ConnectorConversationAction.Permissions(
                            listOf(calendarPermission),
                            allow = true,
                            duration = PermissionDuration.Hour,
                            batch = false,
                        ),
                    )
                Dispatchers.setMain(StandardTestDispatcher(testScheduler))
                val store = TestModels()
                try {
                    val authorization =
                        ConnectorModel(
                            fixture.service,
                            authorized = { true },
                            snapshotClock = TimeSource.Monotonic,
                            sessionFailure = { throw it },
                        )
                    store.put("authorization", authorization)
                    val overlays = ConversationCardOverlaySlot()
                    val overlay = ConversationConnectorAuthorization(authorization, overlays)
                    val cards =
                        ConversationActionCards.forTesting(realtime, overlays) { scope ->
                            ConversationActionCardStores(
                                connectors =
                                    ConnectorCardStores(
                                        fixture.service,
                                        TestChatComposerService(),
                                        overlay,
                                        {},
                                        {
                                            if (it !is ApiFailure.Http || it.status != 503) throw it
                                        },
                                        scope = scope,
                                        permissionInvalidations = changes,
                                        onPermissionsChanged = {
                                            changes.tryEmit(
                                                ConnectorPermissionInvalidation.CardApplied(it),
                                            )
                                            realtime.tryEmit(
                                                ChatChanges(connectorPermissions = true),
                                            )
                                        },
                                    ),
                            )
                        }
                    store.put("conversation", cards)
                    val model = checkNotNull(cards.connectors?.policy)
                    model.activate(firstId, batchRequest)
                    model.activate(siblingId, siblingRequest)
                    val ready =
                        model.entries.first {
                            it[firstId]?.phase == Phase.Ready && it[siblingId]?.phase == Phase.Ready
                        }
                    model.confirmPolicy(
                        firstId,
                        ready.getValue(firstId),
                        PermissionDuration.Hour,
                    )
                    val settled =
                        model.entries.first {
                            it[firstId]?.phase == Phase.ApplyFailed &&
                                it[siblingId]?.let { sibling ->
                                    sibling.phase == Phase.Ready && !sibling.needsPolicyChange
                                } == true
                        }
                    runCurrent()
                    assertEquals(Phase.ApplyFailed, model.entries.value[firstId]?.phase)
                    assertEquals(
                        true,
                        settled.getValue(siblingId).permissions.single().allowed,
                    )
                    fixture.failPermissionReads = true
                    realtime.emit(ChatChanges(connectorPermissions = true))
                    model.entries.first { it[firstId]?.phase == Phase.Reading }
                    val failed = model.entries.first { it[firstId]?.phase != Phase.Reading }
                    assertEquals(Phase.ReadFailed, failed.getValue(firstId).phase)
                    assertEquals(true, failed.getValue(firstId).permissions.first().allowed)
                    assertEquals(
                        PermissionDuration.Hour,
                        model.entries.value[firstId]?.selectedDuration,
                    )

                    fixture.failPermissionReads = false
                    fixture.setFirewallGrant("gmail", gmailPermission.name, "allow")
                    realtime.emit(ChatChanges(connectorPermissions = true))
                    val recovered =
                        model.entries.first {
                            it[firstId]?.let { entry ->
                                entry.phase == Phase.Ready && !entry.needsPolicyChange
                            } == true
                        }
                    assertTrue(
                        recovered.getValue(firstId).permissions.all { it.allowed == true },
                    )
                } finally {
                    store.close()
                }
            }
        }

    @Test
    fun savedBatchRechecksOnTargetedChangesAndReactivationWithoutWriting() =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                fixture.authorizeGmail()
                val changes = MutableSharedFlow<ChatChanges>()
                val calendar = Permission(CONNECTOR_CALENDAR, "读取日历与日程")
                val gmail = Permission("gmail", "读取邮件")
                fixture.setFirewallGrant(gmail.slug, gmail.name, "allow")
                val request = permissionRequest(listOf(calendar, gmail))
                withModel(
                    fixture.service,
                    TestChatComposerService(),
                    Clock.System,
                    invalidations = changes,
                ) { stores ->
                    val model = stores.policy
                    model.activate("batch", request)
                    val first = model.entries.first { it["batch"]?.phase == Phase.Ready }
                    val write = CountDownLatch(1)
                    fixture.firewallWriteGate = write
                    model.confirmPolicy(
                        "batch",
                        first.getValue("batch"),
                        PermissionDuration.Day,
                    )
                    try {
                        withContext(Dispatchers.IO) {
                            assertTrue(fixture.firewallWriteStarted.await(5, TimeUnit.SECONDS))
                        }
                        changes.emit(ChatChanges(connectorSlugs = setOf(gmail.slug)))
                        runCurrent()
                        assertEquals(
                            Phase.Applying,
                            model.entries.value.getValue("batch").phase,
                        )
                        assertEquals(2, fixture.firewallReads.size)
                    } finally {
                        write.countDown()
                    }
                    model.entries.first { it["batch"]?.phase == Phase.Applied }
                    assertEquals(4, fixture.firewallReads.size)
                    changes.emit(ChatChanges(connectorSlugs = setOf("unrelated")))
                    runCurrent()
                    assertEquals(Phase.Applied, model.entries.value.getValue("batch").phase)

                    model.deactivate("batch")
                    fixture.setFirewallGrant(calendar.slug, calendar.name, "deny")
                    changes.emit(ChatChanges(connectorPermissions = true))
                    runCurrent()
                    assertEquals(4, fixture.firewallReads.size)

                    model.activate("batch", request)
                    val refreshed =
                        model.entries.first { it["batch"]?.phase == Phase.Ready }.getValue("batch")

                    assertEquals(setOf(calendar), refreshed.permissionsNeedingChange)
                    assertEquals(null, refreshed.selectedDuration)
                    assertEquals(6, fixture.firewallReads.size)
                    assertEquals(1, fixture.firewallWrites.size)
                }
            }
        }

    @Test
    fun hidingASavedCardStopsPolicyRetriesUntilReentry() =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                val changes = MutableSharedFlow<ChatChanges>()
                val calendar = Permission(CONNECTOR_CALENDAR, "读取日历与日程")
                val request = permissionRequest(listOf(calendar))
                withModel(
                    fixture.service,
                    TestChatComposerService(),
                    Clock.System,
                    invalidations = changes,
                ) { stores ->
                    val model = stores.policy
                    model.activate("single", request)
                    val first = model.entries.first { it["single"]?.phase == Phase.Ready }
                    model.confirmPolicy("single", first.getValue("single"))
                    model.entries.first { it["single"]?.phase == Phase.Applied }

                    val started = CountDownLatch(1)
                    val release = CountDownLatch(1)
                    val retry = CountDownLatch(1)
                    fixture.firewallCatalogStarted = started
                    fixture.firewallCatalogGate = release
                    fixture.failPermissionReads = true
                    try {
                        changes.emit(ChatChanges(connectorPermissions = true))
                        withContext(Dispatchers.IO) {
                            assertTrue(started.await(5, TimeUnit.SECONDS))
                        }
                        model.deactivate("single")
                        fixture.firewallCatalogStarted = retry
                    } finally {
                        release.countDown()
                    }
                    model.entries.first { it["single"]?.phase != Phase.Reading }
                    assertEquals(1L, retry.count)

                    fixture.failPermissionReads = false
                    fixture.setFirewallGrant(calendar.slug, calendar.name, "deny")
                    model.activate("single", request)
                    val review = model.entries.first { it["single"]?.phase == Phase.Ready }
                    assertTrue(review.getValue("single").needsPolicyChange)
                    assertEquals(1, fixture.firewallWrites.size)
                }
            }
        }

    @Test
    fun savedSinglePermissionExpiresWithoutPollingOrReapplying() =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                val start = Clock.System.now()
                val clock =
                    object : Clock {
                        override fun now() = start + testScheduler.currentTime.milliseconds
                    }
                val calendar = Permission(CONNECTOR_CALENDAR, "读取日历与日程")
                withModel(fixture.service, TestChatComposerService(), clock) { stores ->
                    val model = stores.policy
                    model.activate("single", permissionRequest(listOf(calendar)))
                    val first = model.entries.first { it["single"]?.phase == Phase.Ready }
                    model.confirmPolicy("single", first.getValue("single"))
                    val saved = model.entries.first { it["single"]?.phase == Phase.Applied }
                    val expiry =
                        checkNotNull(
                            saved.getValue("single").permissions.single().grant?.expiresAt,
                        )
                    advanceTimeBy(expiry - start + 1.seconds)
                    runCurrent()
                    val expired = checkNotNull(model.currentEntry("single"))
                    assertEquals(Phase.Ready, expired.phase)
                    assertEquals(setOf(calendar), expired.permissionsNeedingChange)
                    assertEquals(null, expired.selectedDuration)
                    assertEquals(1, fixture.firewallReads.size)
                    assertEquals(1, fixture.firewallWrites.size)
                }
            }
        }

    private fun permissionRequest(items: List<Permission>) =
        ConnectorConversationRequest(
            "01a24a49-3810-796a-a869-67ff8a19c3ee",
            null,
            ConnectorConversationAction.Permissions(
                items,
                allow = true,
                duration = PermissionDuration.Hour,
                batch = items.size > 1,
            ),
        )

    @Test
    fun visibleTimedGrantFallsBackToTheDefaultAtExpiryWithoutSendingOrPolling() =
        runTest(timeout = 5.seconds) {
            val now = Instant.parse("2026-12-10T00:00:00Z")
            val clock =
                object : Clock {
                    override fun now() = now + testScheduler.currentTime.milliseconds
                }
            MockWebServer().use { server ->
                server.start()
                val expiresAt = now + 1.seconds
                repeat(2) {
                    server.enqueue(
                        json(
                            """{"permissions":{"connectorSlug":"github","label":"GitHub","icon":{"url":"https://example.test/icon.png","invertInDarkMode":false},"permissionCount":1,"permissions":[{"name":"repo:read"}],"categories":null,"defaultPolicy":{"permissionDefault":"deny","unknownPolicy":"ask"}}}""",
                        ),
                    )
                    server.enqueue(
                        json(
                            """{"target":{"kind":"builtin","connectorSlug":"github"},"grants":[{"permission":"repo:read","action":"allow","expiresAt":"$expiresAt"}]}""",
                        ),
                    )
                }
                val api =
                    ApiClient(
                        server.url("/"),
                        { "fixture-token" },
                        version = "1.0.0",
                        allowLoopbackCleartext = true,
                    )
                api.use {
                    withModel(ConnectorService(api), TestChatComposerService(), clock) { stores ->
                        val model = stores.policy
                        val request =
                            ConnectorConversationRequest(
                                "01a24a49-3810-796a-a869-67ff8a19c3ee",
                                null,
                                ConnectorConversationAction.Permissions(
                                    listOf(Permission("github", "repo:read")),
                                    allow = true,
                                    duration = PermissionDuration.Hour,
                                    batch = false,
                                ),
                            )
                        model.activate("permission", request)
                        val active = model.entries.first { it["permission"]?.phase == Phase.Ready }
                        assertEquals(
                            expiresAt,
                            active.getValue("permission").permissions.single().grant?.expiresAt,
                        )
                        assertEquals(false, active.getValue("permission").needsPolicyChange)

                        advanceTimeBy(1_000)
                        runCurrent()
                        val expired = checkNotNull(model.currentEntry("permission"))
                        assertEquals(false, expired.permissions.single().allowed)
                        assertEquals(null, expired.permissions.single().grant)
                        assertTrue(expired.needsPolicyChange)
                        assertEquals(2, server.requestCount)

                        model.confirmPolicy("permission", active.getValue("permission"))
                        runCurrent()
                        val refreshedAfterTap = model.entries.value.getValue("permission")
                        assertEquals(false, refreshedAfterTap.permissions.single().allowed)
                        assertEquals(null, refreshedAfterTap.permissions.single().grant)
                        assertTrue(refreshedAfterTap.needsPolicyChange)
                        assertEquals(2, server.requestCount)

                        model.activate("expired-on-read", request)
                        val reloaded =
                            model.entries
                                .first {
                                    it["expired-on-read"]?.phase == Phase.Ready
                                }
                                .getValue("expired-on-read")
                        assertEquals(false, reloaded.permissions.single().allowed)
                        assertEquals(null, reloaded.permissions.single().grant)
                        assertTrue(reloaded.needsPolicyChange)
                    }
                }
            }
        }

    @Test
    fun failedFollowupRemainsRetryableWithoutReapplyingPolicyOrAuthorization() =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                val policy = CONNECTOR_CALENDAR_PRIMARY
                fixture.authorizeGmail()
                fixture.selectDefaultAccount(CONNECTOR_GMAIL_ACCOUNT)
                fixture.service.setAccountPolicy(
                    CONNECTOR_CALENDAR,
                    policy,
                    ConnectorAccountPolicyRequestPolicy.DENY,
                )
                val authRequest =
                    ConnectorConversationRequest(
                        "01a24a49-3810-796a-a869-67ff8a19c3ee",
                        "Continue",
                        ConnectorConversationAction.Authorize("gmail", null),
                    )
                val memberRequest =
                    ConnectorConversationRequest(
                        "01a24a49-3810-796a-a869-67ff8a19c3ee",
                        "Continue",
                        ConnectorConversationAction.MemberApproval(
                            CONNECTOR_CALENDAR,
                            false,
                            policy,
                            "member",
                        ),
                    )
                val authId = "00000000-0000-4000-8000-000000000001"
                val memberId = "00000000-0000-4000-8000-000000000002"
                var failSends = true
                val sent = mutableListOf<String?>()
                val composer =
                    object : ChatComposerService by TestChatComposerService() {
                        override suspend fun sendInput(
                            request: SendRequestVariant1,
                        ): AcceptedInput {
                            sent += request.clientEventId
                            if (failSends) throw ApiFailure.Http(503, null, null, null)
                            return AcceptedInput(checkNotNull(request.threadId))
                        }
                    }
                withModel(fixture.service, composer, Clock.System) { stores ->
                    val auth = stores.authorization
                    val approvals = stores.policy
                    auth.activate(authId, authRequest)
                    approvals.activate(memberId, memberRequest)
                    val readyAuth = auth.entries.first { it[authId]?.phase == Phase.Ready }
                    val readyMember = approvals.entries.first { it[memberId]?.phase == Phase.Ready }

                    auth.openAuthorization(authId, readyAuth.getValue(authId).account)
                    approvals.confirmPolicy(memberId, readyMember.getValue(memberId))
                    auth.entries.first { it[authId]?.followup == FollowupState.Failed }
                    approvals.entries.first { it[memberId]?.followup == FollowupState.Failed }

                    auth.deactivate(authId)
                    approvals.deactivate(memberId)
                    auth.activate(authId, authRequest)
                    approvals.activate(memberId, memberRequest)
                    runCurrent()
                    assertEquals(FollowupState.Failed, auth.entries.value[authId]?.followup)
                    assertEquals(FollowupState.Failed, approvals.entries.value[memberId]?.followup)

                    failSends = false
                    auth.retryFollowup(authId)
                    approvals.retryFollowup(memberId)
                    auth.entries.first { it[authId]?.followup == FollowupState.Sent }
                    approvals.entries.first { it[memberId]?.followup == FollowupState.Sent }
                    assertEquals(2, sent.count { it == authId })
                    assertEquals(2, sent.count { it == memberId })
                    assertEquals(listOf(policy), fixture.memberApprovals.toList())
                }
            }
        }

    @Test
    fun customMemberContinuationUsesTheQualifiedSelectorAndOriginalId() =
        runTest(timeout = 5.seconds) {
            val connectorId = "44444444-4444-4444-8444-444444444444"
            val connectionId = "33333333-3333-4333-8333-333333333333"
            val requestId = "22222222-2222-4222-8222-222222222222"
            val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
            val sent = mutableListOf<SendRequestVariant1>()
            val composer =
                object : ChatComposerService by TestChatComposerService() {
                    override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
                        sent += request
                        return AcceptedInput(threadId)
                    }
                }
            MockWebServer().use { server ->
                server.start()
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when (request.requestUrl?.encodedPath) {
                                "/api/connector-accounts/$connectionId" ->
                                    json(
                                        """{"missingRequiredFields":[],"configuredFieldKeys":[],"id":"$connectionId","target":{"kind":"custom","customConnectorId":"$connectorId"},"authMethod":"manual","displayName":"Shared calendar","isDefault":false,"externalId":null,"externalUsername":null,"externalEmail":null,"oauthScopes":null,"connectionStatus":"connected","reconnectReason":null,"tokenExpiresAt":null,"createdAt":"2026-12-08T00:00:00Z","updatedAt":"2026-12-08T00:00:00Z"}""",
                                    )
                                "/api/connector-account-access/policies" ->
                                    json(
                                        """[{"connectionId":"$connectionId","allowed":true,"enabled":true,"expiresAt":null}]""",
                                    )
                                "/api/custom-connectors" ->
                                    json(
                                        """{"connectors":[{"id":"$connectorId","slug":"_calendar-tools","displayName":"Calendar Tools","iconDataUrl":null,"authMode":"manual","fields":[],"oauthConfig":null}]}""",
                                    )
                                else -> MockResponse().setResponseCode(404)
                            }
                    }
                val api =
                    ApiClient(
                        server.url("/"),
                        { "fixture-token" },
                        version = "1.0.0",
                        allowLoopbackCleartext = true,
                    )
                api.use {
                    withModel(ConnectorService(api), composer, Clock.System) { stores ->
                        val model = stores.policy
                        model.activate(
                            requestId,
                            ConnectorConversationRequest(
                                threadId,
                                "Read the calendar",
                                ConnectorConversationAction.MemberApproval(
                                    connectorId,
                                    true,
                                    connectionId,
                                    requestId,
                                ),
                            ),
                        )
                        val review = model.entries.first { it[requestId]?.phase == Phase.Ready }
                        assertEquals("Calendar Tools", review.getValue(requestId).branding?.label)
                        model.confirmPolicy(requestId, review.getValue(requestId))
                        model.entries.first {
                            it[requestId]?.followup == FollowupState.Sent
                        }
                        assertEquals(requestId, sent.single().clientEventId)
                        assertTrue(
                            sent
                                .single()
                                .prompt
                                .orEmpty()
                                .contains(
                                    "switch custom:$connectorId --connection-id $connectionId",
                                ),
                        )
                        assertEquals(3, server.requestCount)
                    }
                }
            }
        }

    private fun calendarChat(threadId: String) =
        ConfirmedChat(
            threadId,
            title = "Calendar",
            sortAt = CHAT_DATE,
            createdAt = CHAT_DATE,
            updatedAt = CHAT_DATE,
            pinnedAt = null,
            archived = false,
            renamedAt = null,
        )

    private fun revokedInput(threadId: String, requestId: String) =
        HistoryEvent.decode(
            historyEventWire(
                seq = 2,
                thread = threadId,
                type = "control.revoke",
                run = null,
                payload = "null",
                revoke = requestId,
            ),
        )

    private fun withHistory(chat: ConfirmedChat, vararg events: HistoryEvent): ConversationUiState {
        val last = events.last()
        return ConversationUiState(
            thread = chat,
            transcript =
                projectHistory(
                    HistoryCheckpoint(
                        chat.id,
                        events.toList(),
                        HistoryCursor(last.id, last.seqId),
                    ),
                ),
        )
    }

    @Test
    fun receiptDuringBatchApplySettlesFollowupWithoutSending() =
        runTest(timeout = 5.seconds) {
            for ((scrollOffscreen, failure) in listOf(false to null, true to null, true to 400)) {
                ConnectorApiFixture().use { fixture ->
                    fixture.authorizeGmail()
                    val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
                    val id = "30000000-0000-4000-8000-000000000005"
                    val chat = calendarChat(threadId)
                    val history = MutableStateFlow(ConversationUiState(thread = chat))
                    val revoked = withHistory(chat, revokedInput(threadId, id))
                    val firstWrite = CompletableDeferred<Unit>()
                    val reply = CountDownLatch(1)
                    fixture.firewallWriteStatusForSlug = { slug ->
                        if (slug == CONNECTOR_CALENDAR) {
                            firstWrite.complete(Unit)
                            check(reply.await(5, TimeUnit.SECONDS))
                        }
                        failure
                    }
                    val request =
                        ConnectorConversationRequest(
                            threadId,
                            "Check meetings and mail",
                            ConnectorConversationAction.Permissions(
                                listOf(
                                    Permission(CONNECTOR_CALENDAR, "读取日历与日程"),
                                    Permission("gmail", "读取邮件"),
                                ),
                                allow = true,
                                duration = PermissionDuration.Hour,
                                batch = true,
                            ),
                        )
                    withModel(
                        fixture.service,
                        TestChatComposerService(),
                        Clock.System,
                        history = history,
                    ) { stores ->
                        val model = stores.policy
                        model.activate(id, request)
                        val ready = model.entries.first { it[id]?.phase == Phase.Ready }
                        val review = ready.getValue(id)
                        assertEquals(2, review.permissionsNeedingChange.size)
                        model.confirmPolicy(id, review, PermissionDuration.Hour)
                        try {
                            firstWrite.await()
                            history.value = revoked
                            if (scrollOffscreen) {
                                runCurrent()
                                model.deactivate(id)
                                runCurrent()
                            }
                        } finally {
                            reply.countDown()
                        }
                        val result =
                            model.entries.first { it[id]?.phase != Phase.Applying }.getValue(id)
                        assertEquals(FollowupState.Revoked, result.followup)
                        if (failure == null) {
                            assertTrue(result.permissions.all { it.allowed == true })
                            assertEquals(2, fixture.firewallWrites.size)
                        } else {
                            assertEquals(2, result.permissionsNeedingChange.size)
                            assertEquals(1, fixture.firewallWrites.size)
                        }
                    }
                }
            }
        }

    @Test
    fun historyReceiptSettlesFailedMemberFollowupAndKeepsTheGrant() =
        runTest(timeout = 5.seconds) {
            for (status in listOf(503, 403)) {
                ConnectorApiFixture().use { fixture ->
                    val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
                    val requestId = "30000000-0000-4000-8000-000000000003"
                    val account = CONNECTOR_CALENDAR_PRIMARY
                    val request =
                        ConnectorConversationRequest(
                            threadId,
                            "Read the calendar",
                            ConnectorConversationAction.MemberApproval(
                                CONNECTOR_CALENDAR,
                                custom = false,
                                account,
                                requestId,
                            ),
                        )
                    val chat = calendarChat(threadId)
                    val history = MutableStateFlow(ConversationUiState(thread = chat))
                    val sentInputs = mutableListOf<String?>()
                    val composer =
                        object : ChatComposerService by TestChatComposerService() {
                            override suspend fun sendInput(request: SendRequestVariant1): Nothing {
                                sentInputs += request.clientEventId
                                throw ApiFailure.Http(status, null, null, null)
                            }
                        }
                    fixture.service.setAccountPolicy(
                        CONNECTOR_CALENDAR,
                        account,
                        ConnectorAccountPolicyRequestPolicy.DENY,
                    )
                    withModel(fixture.service, composer, Clock.System, history = history) { stores
                        ->
                        val model = stores.policy
                        model.activate(requestId, request)
                        val review =
                            model.entries
                                .first { it[requestId]?.phase != Phase.Reading }
                                .getValue(requestId)
                        assertEquals(Phase.Ready, review.phase)
                        model.confirmPolicy(requestId, review)
                        model.entries.first { it[requestId]?.followup == FollowupState.Failed }
                        val submitted = model.entries.value.getValue(requestId)
                        assertEquals(true, submitted.member?.enabled)
                        assertEquals(listOf(requestId), sentInputs)

                        val input =
                            HistoryEvent.decode(
                                historyEventWire(
                                    id = requestId,
                                    seq = 1,
                                    thread = threadId,
                                    type = "input.prompt",
                                    run = null,
                                    payload =
                                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Calendar"}]}}""",
                                ),
                            )
                        history.value = withHistory(chat, input)
                        assertEquals(
                            FollowupState.Sent,
                            model.currentEntry(requestId)?.followup,
                        )
                        history.value = withHistory(chat, input, revokedInput(threadId, requestId))
                        assertEquals(
                            FollowupState.Revoked,
                            model.currentEntry(requestId)?.followup,
                        )
                        model.retryFollowup(requestId)
                        runCurrent()
                        assertEquals(listOf(requestId), sentInputs)
                        assertEquals(listOf(account), fixture.memberApprovals.toList())
                    }
                }
            }
        }

    private fun json(body: String) =
        MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    @Test
    fun historyRevocationSupersedesSentReceiptOnObserveAndReactivation() =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                val chat = calendarChat("01a24a49-3810-796a-a869-67ff8a19c3ee")
                val id = "30000000-0000-4000-8000-000000000018"
                val request =
                    ConnectorConversationRequest(
                        chat.id,
                        "Continue",
                        ConnectorConversationAction.Authorize("gmail", null),
                    )
                val history = MutableStateFlow(ConversationUiState(thread = chat))
                val composer =
                    object : ChatComposerService by TestChatComposerService() {
                        override suspend fun sendInput(request: SendRequestVariant1): Nothing =
                            error("Unexpected continuation send")
                    }
                withModel(fixture.service, composer, Clock.System, history = history) { stores ->
                    val model = stores.authorization
                    val queued =
                        HistoryEvent.decode(
                            historyEventWire(
                                id = id,
                                seq = 1,
                                thread = chat.id,
                                type = "input.prompt",
                                run = null,
                                payload =
                                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Continue"}]}}""",
                            ),
                        )
                    history.value = withHistory(chat, queued)
                    model.activate(id, request)
                    runCurrent()
                    assertEquals(FollowupState.Sent, model.currentEntry(id)?.followup)

                    history.value = withHistory(chat, queued, revokedInput(chat.id, id))
                    assertEquals(FollowupState.Revoked, model.observeEntry(id).first()?.followup)
                    model.deactivate(id)
                    model.activate(id, request)
                    runCurrent()
                    assertEquals(FollowupState.Revoked, model.currentEntry(id)?.followup)
                }
            }
        }

    @Test
    fun receiptDuringUnavailableReadAndManualAuthorizationSettlesFollowup() =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture(includeGrantExamples = true).use { fixture ->
                val chat = calendarChat("01a24a49-3810-796a-a869-67ff8a19c3ee")
                val readId = "30000000-0000-4000-8000-000000000020"
                val authId = "30000000-0000-4000-8000-000000000021"
                val readRequest =
                    ConnectorConversationRequest(
                        chat.id,
                        "Continue",
                        ConnectorConversationAction.Authorize("gmail", null),
                    )
                val authRequest =
                    ConnectorConversationRequest(
                        chat.id,
                        "Continue",
                        ConnectorConversationAction.Authorize(CONNECTOR_MANUAL_EXAMPLE, null),
                    )
                val history = MutableStateFlow(ConversationUiState(thread = chat))
                val sent = mutableListOf<SendRequestVariant1>()
                val composer =
                    object : ChatComposerService by TestChatComposerService() {
                        override suspend fun sendInput(
                            request: SendRequestVariant1,
                        ): AcceptedInput {
                            sent += request
                            return AcceptedInput(chat.id)
                        }
                    }
                withModel(fixture.service, composer, Clock.System, history = history) { stores ->
                    val model = stores.authorization
                    fixture.denyAccountReads = true
                    fixture.onAccountListReply = {
                        history.value = withHistory(chat, revokedInput(chat.id, readId))
                    }
                    model.activate(readId, readRequest)
                    val readSettled =
                        model.entries
                            .first {
                                val entry = it[readId]
                                entry != null &&
                                    entry.phase != Phase.Initial &&
                                    entry.phase != Phase.Reading
                            }
                            .getValue(readId)
                    assertEquals(Phase.Applied, readSettled.phase)
                    assertEquals(FollowupState.Revoked, readSettled.followup)
                    assertEquals(FollowupState.Revoked, model.currentEntry(readId)?.followup)

                    fixture.denyAccountReads = false
                    fixture.onAccountListReply = null
                    history.value = ConversationUiState(thread = chat)
                    model.activate(authId, authRequest)
                    val ready = model.entries.first { it[authId]?.phase == Phase.Ready }
                    model.openAuthorization(authId, ready.getValue(authId).account)
                    model.authorizing.first { it?.entryId == authId }
                    model.authorization.uiState.first {
                        it.detail.data?.entry?.slug == CONNECTOR_MANUAL_EXAMPLE &&
                            it.accounts.data != null
                    }
                    fixture.onAccountListReply = {
                        history.value = withHistory(chat, revokedInput(chat.id, authId))
                    }
                    model.authorization.startAuthorization(
                        null,
                        "manual",
                        mapOf("workspace" to "Example workspace"),
                    )
                    model.authorizing.first { it == null }
                    val authSettled =
                        model.entries
                            .first { it[authId]?.followup == FollowupState.Revoked }
                            .getValue(authId)
                    assertEquals(Phase.Applied, authSettled.phase)
                    assertEquals(FollowupState.Revoked, authSettled.followup)
                    assertEquals(FollowupState.Revoked, model.currentEntry(authId)?.followup)
                    assertTrue(sent.isEmpty())
                }
            }
        }

    @Test
    fun refreshDuringBatchApplyWithHistoryReceiptKeepsApplyingUntilWriteFinishes() =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                fixture.authorizeGmail()
                val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
                val id = "30000000-0000-4000-8000-000000000025"
                val chat = calendarChat(threadId)
                val history = MutableStateFlow(ConversationUiState(thread = chat))
                val changes = MutableSharedFlow<ChatChanges>()
                val firstWrite = CompletableDeferred<Unit>()
                val reply = CountDownLatch(1)
                fixture.firewallWriteStatusForSlug = { slug ->
                    if (slug == CONNECTOR_CALENDAR) {
                        firstWrite.complete(Unit)
                        check(reply.await(5, TimeUnit.SECONDS))
                    }
                    null
                }
                val request =
                    ConnectorConversationRequest(
                        threadId,
                        "Check meetings and mail",
                        ConnectorConversationAction.Permissions(
                            listOf(
                                Permission(CONNECTOR_CALENDAR, "读取日历与日程"),
                                Permission("gmail", "读取邮件"),
                            ),
                            allow = true,
                            duration = PermissionDuration.Hour,
                            batch = true,
                        ),
                    )
                val composer =
                    object : ChatComposerService by TestChatComposerService() {
                        override suspend fun sendInput(request: SendRequestVariant1): Nothing =
                            error("Unexpected continuation send")
                    }
                withModel(
                    fixture.service,
                    composer,
                    Clock.System,
                    invalidations = changes,
                    history = history,
                ) { stores ->
                    val model = stores.policy
                    model.activate(id, request)
                    val ready = model.entries.first { it[id]?.phase == Phase.Ready }.getValue(id)
                    model.confirmPolicy(id, ready, PermissionDuration.Hour)
                    try {
                        firstWrite.await()
                        history.value = withHistory(chat, revokedInput(threadId, id))
                        changes.emit(ChatChanges(connectorPermissions = true))
                        runCurrent()
                        assertEquals(Phase.Applying, model.entries.value[id]?.phase)
                        assertEquals(Phase.Applying, model.currentEntry(id)?.phase)
                    } finally {
                        reply.countDown()
                    }
                    val settled =
                        model.entries.first { it[id]?.phase != Phase.Applying }.getValue(id)
                    runCurrent()
                    assertEquals(Phase.Applied, settled.phase)
                    assertEquals(FollowupState.Revoked, settled.followup)
                    assertTrue(settled.permissions.all { it.allowed == true })
                    assertEquals(2, fixture.firewallWrites.size)
                    assertEquals(2, fixture.firewallReads.size)
                }
            }
        }

    @Test
    fun unavailableAuthorizationIgnoresHistoryReceiptOnRefreshAndReactivation() =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                val chat = calendarChat("01a24a49-3810-796a-a869-67ff8a19c3ee")
                val id = "30000000-0000-4000-8000-000000000026"
                val request =
                    ConnectorConversationRequest(
                        chat.id,
                        "Continue",
                        ConnectorConversationAction.Authorize("gmail", null),
                    )
                val history = MutableStateFlow(ConversationUiState(thread = chat))
                val changes = MutableSharedFlow<ChatChanges>()
                fixture.denyAccountReads = true
                withModel(
                    fixture.service,
                    TestChatComposerService(),
                    Clock.System,
                    invalidations = changes,
                    history = history,
                ) { stores ->
                    val model = stores.authorization
                    model.activate(id, request)
                    model.entries.first { it[id]?.phase == Phase.Unavailable }

                    history.value = withHistory(chat, revokedInput(chat.id, id))
                    changes.emit(ChatChanges(connectorSlugs = setOf("gmail")))
                    runCurrent()
                    assertEquals(Phase.Unavailable, model.entries.value[id]?.phase)
                    assertEquals(FollowupState.Idle, model.currentEntry(id)?.followup)

                    model.deactivate(id)
                    model.activate(id, request)
                    runCurrent()
                    assertEquals(Phase.Unavailable, model.entries.value[id]?.phase)
                    assertEquals(FollowupState.Idle, model.currentEntry(id)?.followup)
                }
            }
        }

    @Test
    fun reuseAccountBypassesOccupiedAuthorizationOverlay() =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                fixture.authorizeGmail()
                fixture.selectDefaultAccount(CONNECTOR_GMAIL_ACCOUNT)
                val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
                val id = "30000000-0000-4000-8000-000000000027"
                val request =
                    ConnectorConversationRequest(
                        threadId,
                        "Continue with gmail",
                        ConnectorConversationAction.Authorize("gmail", null),
                    )
                val sent = mutableListOf<SendRequestVariant1>()
                val composer =
                    object : ChatComposerService by TestChatComposerService() {
                        override suspend fun sendInput(
                            request: SendRequestVariant1,
                        ): AcceptedInput {
                            sent += request
                            return AcceptedInput(threadId)
                        }
                    }
                Dispatchers.setMain(StandardTestDispatcher(testScheduler))
                val store = TestModels()
                try {
                    val auth =
                        ConnectorModel(
                            fixture.service,
                            authorized = { true },
                            snapshotClock = TimeSource.Monotonic,
                            sessionFailure = { throw it },
                        )
                    store.put("auth", auth)
                    val overlays = ConversationCardOverlaySlot()
                    val overlay = ConversationConnectorAuthorization(auth, overlays)
                    val cards =
                        ConversationActionCards.forTesting(overlays = overlays) { scope ->
                            ConversationActionCardStores(
                                connectors =
                                    ConnectorCardStores(
                                        fixture.service,
                                        composer,
                                        overlay,
                                        {},
                                        { throw it },
                                        scope = scope,
                                    ),
                            )
                        }
                    store.put("conversation", cards)
                    val model = checkNotNull(cards.connectors?.authorization)
                    model.activate(id, request)
                    val ready = model.entries.first { it[id]?.phase == Phase.Ready }.getValue(id)
                    assertTrue(ready.reuseAccount)

                    assertTrue(
                        overlay.tryAcquire(ConversationAuthorizationOwner.MailDraft, "gmail"),
                    )
                    assertFalse(model.currentCard(id).canOpenAuthorization)

                    assertFalse(model.openAuthorization(id, ready.account))
                    model.entries.first { it[id]?.followup == FollowupState.Sent }
                    assertEquals(listOf(id), sent.map { it.clientEventId })
                    assertTrue(overlay.isOwnedBy(ConversationAuthorizationOwner.MailDraft))
                } finally {
                    store.close()
                }
            }
        }

    @Test
    fun authorizationDeactivateCancelsInFlightReadImmediately() =
        runTest(timeout = 5.seconds) {
            val started = CountDownLatch(1)
            val gate = CountDownLatch(1)
            MockWebServer().use { server ->
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            started.countDown()
                            gate.await(5, TimeUnit.SECONDS)
                            return MockResponse().setResponseCode(503)
                        }
                    }
                server.start()
                val api =
                    ApiClient(
                        server.url("/"),
                        { "fixture-token" },
                        version = "1.0.0",
                        allowLoopbackCleartext = true,
                    )
                api.use {
                    try {
                        withModel(ConnectorService(api), TestChatComposerService(), Clock.System) {
                            stores ->
                            val model = stores.authorization
                            val id = "30000000-0000-4000-8000-000000000028"
                            val request =
                                ConnectorConversationRequest(
                                    "01a24a49-3810-796a-a869-67ff8a19c3ee",
                                    "Continue",
                                    ConnectorConversationAction.Authorize("gmail", null),
                                )
                            model.activate(id, request)
                            withContext(Dispatchers.IO) {
                                assertTrue(started.await(5, TimeUnit.SECONDS))
                            }
                            assertEquals(Phase.Reading, model.entries.value[id]?.phase)

                            model.deactivate(id)
                            runCurrent()
                            assertNull(model.entries.value[id])
                        }
                    } finally {
                        gate.countDown()
                    }
                }
            }
        }

    private suspend fun kotlinx.coroutines.test.TestScope.withModel(
        service: ConnectorService,
        composer: ChatComposerService,
        clock: Clock,
        invalidations: Flow<ChatChanges> = emptyFlow(),
        history: MutableStateFlow<ConversationUiState>? = null,
        verify: suspend (ConnectorCardStores) -> Unit,
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = TestModels()
        try {
            val auth =
                ConnectorModel(
                    service,
                    authorized = { true },
                    snapshotClock = TimeSource.Monotonic,
                    sessionFailure = { throw it },
                )
            store.put("auth", auth)
            val overlays = ConversationCardOverlaySlot()
            val overlay = ConversationConnectorAuthorization(auth, overlays)
            val cards =
                ConversationActionCards.forTesting(invalidations, overlays) { scope ->
                    ConversationActionCardStores(
                        connectors =
                            ConnectorCardStores(
                                service,
                                composer,
                                overlay,
                                {},
                                { throw it },
                                scope = scope,
                                history = history,
                                clock = clock,
                            ),
                    )
                }
            store.put("conversation", cards)
            verify(checkNotNull(cards.connectors))
        } finally {
            store.close()
        }
    }

    private class TestModels {
        private val store = ViewModelStore()
        private val jobs = mutableListOf<Job>()

        fun put(key: String, model: ViewModel) {
            store.put(key, model)
            jobs += model.viewModelScope.coroutineContext.job
        }

        suspend fun close() {
            try {
                store.clear()
                // HTTP continuations can still return from IO after the store cancels the scopes.
                withContext(NonCancellable) { jobs.joinAll() }
            } finally {
                Dispatchers.resetMain()
            }
        }
    }
}
