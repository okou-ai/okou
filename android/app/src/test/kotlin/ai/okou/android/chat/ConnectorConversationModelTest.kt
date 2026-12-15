package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.CONNECTOR_GMAIL_ACCOUNT
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.TestChatComposerService
import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.ConnectorAccountPolicyRequestPolicy
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorService
import ai.okou.android.historyEventWire
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
                val composer =
                    object : ChatComposerService by TestChatComposerService() {
                        override suspend fun observeInput(threadId: String, eventId: String) =
                            InputObservation(threadId, eventId, null)
                    }
                withModel(
                    fixture.service,
                    composer,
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
    fun permissionPreflightReadFailureKeepsDurationEditableAndDrainsAQueuedRefresh() =
        runTest(timeout = 5.seconds) {
            val reads = AtomicInteger()
            val writes = AtomicInteger()
            val heldReadStarted = CompletableDeferred<Unit>()
            val releaseRead = CountDownLatch(1)
            val slug = "github"
            val permission = "repo:read"
            MockWebServer().use { server ->
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when (request.requestUrl?.encodedPath) {
                                "/api/connector-catalog/$slug/permissions" ->
                                    json(
                                        """{"permissions":{"connectorSlug":"$slug","label":"GitHub","icon":{"url":"https://example.test/git.svg","invertInDarkMode":false},"permissionCount":1,"permissions":[{"name":"$permission"}],"categories":null,"defaultPolicy":{"permissionDefault":"ask","unknownPolicy":"ask"}}}""",
                                    )
                                "/api/connector-permissions" ->
                                    if (request.method == "GET") {
                                        when (reads.incrementAndGet()) {
                                            2 -> MockResponse().setResponseCode(400)
                                            4 -> {
                                                heldReadStarted.complete(Unit)
                                                check(releaseRead.await(5, TimeUnit.SECONDS))
                                                MockResponse().setResponseCode(400)
                                            }
                                            5 ->
                                                json(
                                                    """{"target":{"kind":"builtin","connectorSlug":"$slug"},"grants":[{"permission":"$permission","action":"allow","expiresAt":null}]}""",
                                                )
                                            else ->
                                                json(
                                                    """{"target":{"kind":"builtin","connectorSlug":"$slug"},"grants":[]}""",
                                                )
                                        }
                                    } else {
                                        writes.incrementAndGet()
                                        MockResponse().setResponseCode(400)
                                    }
                                else -> MockResponse().setResponseCode(404)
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
                    val changes = MutableSharedFlow<ChatChanges>()
                    withModel(
                        ConnectorService(api),
                        TestChatComposerService(),
                        Clock.System,
                        invalidations = changes,
                    ) { stores ->
                        val model = stores.policy
                        val id = "permission"
                        val request =
                            ConnectorConversationRequest(
                                "01a24a49-3810-796a-a869-67ff8a19c3ee",
                                null,
                                ConnectorConversationAction.Permissions(
                                    listOf(Permission(slug, permission)),
                                    allow = true,
                                    duration = PermissionDuration.Day,
                                    batch = false,
                                ),
                            )
                        model.activate(id, request)
                        val ready = model.entries.first { it[id]?.phase == Phase.Ready }
                        model.confirmPolicy(id, ready.getValue(id), PermissionDuration.Week)
                        val failed = model.entries.first { it[id]?.phase == Phase.ReadFailed }
                        assertEquals(null, failed.getValue(id).selectedDuration)
                        assertTrue(failed.getValue(id).needsPolicyChange)

                        changes.emit(ChatChanges(resync = true))
                        val reopened = model.entries.first { it[id]?.phase == Phase.Ready }
                        model.confirmPolicy(
                            id,
                            reopened.getValue(id),
                            PermissionDuration.Day,
                        )
                        try {
                            heldReadStarted.await()
                            changes.emit(ChatChanges(connectorSlugs = setOf(slug)))
                            runCurrent()
                        } finally {
                            releaseRead.countDown()
                        }
                        val refreshed = model.entries.first { it[id]?.phase == Phase.Ready }
                        assertEquals(
                            true,
                            refreshed.getValue(id).permissions.single().allowed,
                        )
                        assertEquals(null, refreshed.getValue(id).selectedDuration)
                        assertEquals(0, writes.get())
                    }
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
                    val cards = ConversationActionCards.forTesting { scope ->
                        ConversationActionCardStores(
                            connectors =
                                ConnectorCardStores(
                                    fixture.service,
                                    TestChatComposerService(),
                                    ConversationConnectorAuthorization(authorization),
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
                    val cards =
                        ConversationActionCards.forTesting(realtime) { scope ->
                            ConversationActionCardStores(
                                connectors =
                                    ConnectorCardStores(
                                        fixture.service,
                                        TestChatComposerService(),
                                        ConversationConnectorAuthorization(authorization),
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
                    assertEquals(Phase.ApplyFailed, failed.getValue(firstId).phase)
                    assertEquals(true, failed.getValue(firstId).permissions.first().allowed)

                    model.confirmPolicy(firstId, failed.getValue(firstId))
                    model.entries.first { it[firstId]?.phase == Phase.ReadFailed }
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
                        assertEquals(4, fixture.firewallReads.size)
                    } finally {
                        write.countDown()
                    }
                    model.entries.first { it["batch"]?.phase == Phase.Applied }
                    assertEquals(6, fixture.firewallReads.size)
                    changes.emit(ChatChanges(connectorSlugs = setOf("unrelated")))
                    runCurrent()
                    assertEquals(Phase.Applied, model.entries.value.getValue("batch").phase)

                    model.deactivate("batch")
                    fixture.setFirewallGrant(calendar.slug, calendar.name, "deny")
                    changes.emit(ChatChanges(connectorPermissions = true))
                    runCurrent()
                    assertEquals(6, fixture.firewallReads.size)

                    model.activate("batch", request)
                    val refreshed =
                        model.entries.first { it["batch"]?.phase == Phase.Ready }.getValue("batch")

                    assertEquals(setOf(calendar), refreshed.permissionsNeedingChange)
                    assertEquals(null, refreshed.selectedDuration)
                    assertEquals(8, fixture.firewallReads.size)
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
                    val expired = model.entries.value.getValue("single")
                    assertEquals(Phase.Ready, expired.phase)
                    assertEquals(setOf(calendar), expired.permissionsNeedingChange)
                    assertEquals(null, expired.selectedDuration)
                    assertEquals(2, fixture.firewallReads.size)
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
                        val expired = model.entries.value.getValue("permission")
                        assertEquals(false, expired.permissions.single().allowed)
                        assertEquals(null, expired.permissions.single().grant)
                        assertTrue(expired.needsPolicyChange)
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
    fun lostContinuationPrerequisitesReturnEachRecoverableCardToReady() =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                val explicit = CONNECTOR_CALENDAR_SECONDARY
                val policy = CONNECTOR_CALENDAR_PRIMARY
                fixture.authorizeGmail()
                fixture.selectDefaultAccount(CONNECTOR_GMAIL_ACCOUNT)
                fixture.service.setAccountPolicy(
                    CONNECTOR_CALENDAR,
                    policy,
                    ConnectorAccountPolicyRequestPolicy.DENY,
                )
                val requests =
                    listOf(
                            ConnectorConversationAction.Authorize(CONNECTOR_CALENDAR, explicit),
                            ConnectorConversationAction.Authorize("gmail", null),
                            ConnectorConversationAction.MemberApproval(
                                CONNECTOR_CALENDAR,
                                false,
                                policy,
                                "member",
                            ),
                            ConnectorConversationAction.Permissions(
                                listOf(Permission(CONNECTOR_CALENDAR, "读取日历与日程")),
                                allow = true,
                                duration = PermissionDuration.Hour,
                                batch = false,
                            ),
                        )
                        .map { action ->
                            ConnectorConversationRequest(
                                "01a24a49-3810-796a-a869-67ff8a19c3ee",
                                "Continue",
                                action,
                            )
                        }
                val ids = requests.indices.map { "00000000-0000-4000-8000-%012d".format(it) }
                var allowInitialSendFailure = true
                val composer =
                    object : ChatComposerService by TestChatComposerService() {
                        override suspend fun observeInput(threadId: String, eventId: String) =
                            InputObservation(threadId, eventId, null)

                        override suspend fun sendInput(request: SendRequestVariant1): Nothing {
                            if (allowInitialSendFailure) {
                                throw ApiFailure.Http(409, null, null, null)
                            }
                            error("Lost prerequisites must not send the follow-up")
                        }
                    }
                withModel(fixture.service, composer, Clock.System) { stores ->
                    val model = stores.authorization
                    val approvals = stores.policy
                    val authIds = ids.take(2)
                    val policyIds = ids.drop(2)
                    fun activateCards() {
                        authIds.forEachIndexed { i, id -> model.activate(id, requests[i]) }
                        policyIds.zip(requests.drop(2)).forEach { (id, request) ->
                            approvals.activate(id, request)
                        }
                    }
                    activateCards()
                    val ready =
                        model.entries.first { entries ->
                            authIds.all { entries[it]?.phase == Phase.Ready }
                        }
                    val reviewed =
                        approvals.entries.first { entries ->
                            policyIds.all { entries[it]?.phase == Phase.Ready }
                        }

                    model.openAuthorization(ids[0], ready.getValue(ids[0]).account)
                    model.authorizing.first { it?.entryId == ids[0] }
                    model.authorization.uiState.first {
                        it.slug == CONNECTOR_CALENDAR &&
                            it.detail.data != null &&
                            it.accounts.data != null
                    }
                    model.authorization.startAuthorization(explicit, "oauth", emptyMap())
                    model.authorization.uiState.first {
                        it.action?.busy == false && it.action.authorization != null
                    }
                    model.authorization.openBrowser { true }
                    fixture.reauthorizeCalendar()
                    model.authorization.checkAuthorization()
                    model.entries.first { it[ids[0]]?.followup == FollowupState.Unconfirmed }

                    model.openAuthorization(ids[1], ready.getValue(ids[1]).account)
                    approvals.confirmPolicy(ids[2], reviewed.getValue(ids[2]))
                    approvals.confirmPolicy(
                        ids[3],
                        reviewed.getValue(ids[3]),
                        PermissionDuration.Hour,
                    )
                    model.entries.first { snapshot ->
                        authIds.all { snapshot[it]?.followup == FollowupState.Unconfirmed }
                    }
                    approvals.entries.first { snapshot ->
                        policyIds.all { snapshot[it]?.followup == FollowupState.Unconfirmed }
                    }

                    authIds.forEach(model::deactivate)
                    policyIds.forEach(approvals::deactivate)
                    allowInitialSendFailure = false
                    fixture.expiredExactAccountId = explicit
                    fixture.removeAccount(CONNECTOR_GMAIL_ACCOUNT)
                    fixture.service.setAccountPolicy(
                        CONNECTOR_CALENDAR,
                        policy,
                        ConnectorAccountPolicyRequestPolicy.DENY,
                    )
                    fixture.setFirewallGrant(CONNECTOR_CALENDAR, "读取日历与日程", "deny")

                    activateCards()
                    val settled =
                        model.entries.first { snapshot ->
                            authIds.all { snapshot[it]?.phase == Phase.Ready }
                        }
                    val policies =
                        approvals.entries.first { snapshot ->
                            policyIds.all { snapshot[it]?.phase == Phase.Ready }
                        }
                    assertEquals(
                        List(ids.size) { Phase.Ready },
                        authIds.map { settled[it]?.phase } + policyIds.map { policies[it]?.phase },
                    )
                    assertEquals(false, settled[ids[0]]?.account?.connected)
                    assertEquals(null, settled[ids[1]]?.account)
                    assertEquals(false, settled[ids[1]]?.defaultAccountMismatch)
                    assertEquals(true, policies[ids[2]]?.needsPolicyChange)
                    assertEquals(true, policies[ids[3]]?.needsPolicyChange)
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
                    override suspend fun observeInput(threadId: String, eventId: String) =
                        InputObservation(threadId, eventId, null)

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
                        assertEquals(5, server.requestCount)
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
    fun receiptDuringBatchApplyStopsRemainingPermissionWritesAndFollowup() =
        runTest(timeout = 5.seconds) {
            for ((leaveChat, failure) in listOf(false to null, true to null, true to 400)) {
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
                    val composer =
                        object : ChatComposerService by TestChatComposerService() {
                            override suspend fun observeInput(threadId: String, eventId: String) =
                                InputObservation(threadId, eventId, null)
                        }
                    withModel(fixture.service, composer, Clock.System, history = history) { stores
                        ->
                        val model = stores.policy
                        model.activate(id, request)
                        val ready = model.entries.first { it[id]?.phase == Phase.Ready }
                        val review = ready.getValue(id)
                        assertEquals(2, review.permissionsNeedingChange.size)
                        model.confirmPolicy(id, review, PermissionDuration.Hour)
                        try {
                            firstWrite.await()
                            history.value = revoked
                            if (leaveChat) {
                                runCurrent()
                                model.deactivate(id)
                                history.value = ConversationUiState()
                                runCurrent()
                            }
                        } finally {
                            reply.countDown()
                        }
                        val result =
                            model.entries.first { it[id]?.phase != Phase.Applying }.getValue(id)
                        assertEquals(FollowupState.Revoked, result.followup)
                        if (failure == null) {
                            assertEquals(true, result.permissions.first().allowed)
                        } else {
                            assertEquals(2, result.permissionsNeedingChange.size)
                        }
                        assertEquals(1, fixture.firewallWrites.size)
                    }
                }
            }
        }

    @Test
    fun historyReceiptSettlesMemberFollowupDuringBackoff() = checkMemberReceipt(refused = false)

    @Test
    fun historyReceiptAfterMemberFollowupRefusalKeepsTheGrant() = checkMemberReceipt(refused = true)

    private fun checkMemberReceipt(refused: Boolean) =
        runTest(timeout = 5.seconds) {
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
                val checkedAfterSend = CompletableDeferred<Unit>()
                val sentInputs = mutableListOf<String?>()
                val composer =
                    object : ChatComposerService by TestChatComposerService() {
                        override suspend fun observeInput(
                            threadId: String,
                            eventId: String,
                        ): InputObservation {
                            if (sentInputs.isNotEmpty()) checkedAfterSend.complete(Unit)
                            return InputObservation(threadId, eventId, null)
                        }

                        override suspend fun sendInput(request: SendRequestVariant1): Nothing {
                            sentInputs += request.clientEventId
                            if (refused) throw ApiFailure.Http(403, null, null, null)
                            throw ApiFailure.Http(503, null, null, retryAfterSeconds = 30)
                        }
                    }
                fixture.service.setAccountPolicy(
                    CONNECTOR_CALENDAR,
                    account,
                    ConnectorAccountPolicyRequestPolicy.DENY,
                )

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
                    val cards = ConversationActionCards.forTesting { scope ->
                        ConversationActionCardStores(
                            connectors =
                                ConnectorCardStores(
                                    fixture.service,
                                    composer,
                                    ConversationConnectorAuthorization(auth),
                                    {},
                                    { throw it },
                                    scope = scope,
                                    history = history,
                                ),
                        )
                    }
                    store.put("conversation", cards)
                    val model = checkNotNull(cards.connectors?.policy)
                    model.activate(requestId, request)
                    val review =
                        model.entries
                            .first { it[requestId]?.phase != Phase.Reading }
                            .getValue(requestId)
                    assertEquals(Phase.Ready, review.phase)
                    model.confirmPolicy(requestId, review)
                    if (refused) {
                        model.entries.first {
                            it[requestId]?.followup == FollowupState.Refused
                        }
                    } else checkedAfterSend.await()
                    val submitted = model.entries.value.getValue(requestId)
                    assertEquals(
                        if (refused) FollowupState.Refused else FollowupState.Sending,
                        submitted.followup,
                    )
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
                    runCurrent()
                    assertEquals(
                        FollowupState.Sent,
                        model.entries.value.getValue(requestId).followup,
                    )
                    history.value = withHistory(chat, input, revokedInput(threadId, requestId))
                    runCurrent()
                    assertEquals(
                        FollowupState.Revoked,
                        model.entries.value.getValue(requestId).followup,
                    )
                    advanceTimeBy(30_000)
                    runCurrent()
                    assertEquals(listOf(requestId), sentInputs)
                    assertEquals(listOf(account), fixture.memberApprovals.toList())
                } finally {
                    store.close()
                }
            }
        }

    private fun json(body: String) =
        MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    @Test
    fun queuedInputDuringConnectorReadDoesNotHideTheFinalReceipt() =
        checkQueuedConnectorReceipt(alreadyQueued = false)

    @Test
    fun cachedQueuedConnectorInputDoesNotHideTheFinalReceipt() =
        checkQueuedConnectorReceipt(alreadyQueued = true)

    @Test
    fun queuedInputDuringFollowupRecoveryCannotCancelTheFinalStatusRead() =
        checkQueuedConnectorReceipt(alreadyQueued = false, recovering = true)

    @Test
    fun queuedInputBeforeFollowupRecoveryStillChecksTheFinalStatus() =
        checkQueuedConnectorReceipt(alreadyQueued = true, recovering = true)

    private fun checkQueuedConnectorReceipt(alreadyQueued: Boolean, recovering: Boolean = false) =
        runTest {
            ConnectorApiFixture().use { fixture ->
                if (recovering) {
                    fixture.authorizeGmail()
                    fixture.selectDefaultAccount(CONNECTOR_GMAIL_ACCOUNT)
                }
                val chat = calendarChat("01a24a49-3810-796a-a869-67ff8a19c3ee")
                val id = "30000000-0000-4000-8000-000000000018"
                val request =
                    ConnectorConversationRequest(
                        chat.id,
                        "Continue",
                        ConnectorConversationAction.Authorize("gmail", null),
                    )
                val history = MutableStateFlow(ConversationUiState(thread = chat))
                val status = CompletableDeferred<TextDisposition>()
                var waitForStatus = !recovering
                var failSend = recovering
                val composer =
                    object : ChatComposerService by TestChatComposerService() {
                        override suspend fun observeInput(threadId: String, eventId: String) =
                            InputObservation(
                                threadId,
                                eventId,
                                when {
                                    eventId != id -> TextDisposition.Rejected
                                    waitForStatus -> status.await()
                                    else -> null
                                },
                            )

                        override suspend fun sendInput(request: SendRequestVariant1): Nothing {
                            if (failSend) throw ApiFailure.Http(409, null, null, null)
                            error("Unexpected continuation send")
                        }
                    }
                withModel(fixture.service, composer, Clock.System, history = history) { stores ->
                    val model = stores.authorization
                    if (recovering) {
                        model.activate(id, request)
                        val ready = model.entries.first { it[id]?.phase == Phase.Ready }
                        model.openAuthorization(id, ready.getValue(id).account)
                        model.entries.first { it[id]?.followup == FollowupState.Unconfirmed }
                        runCurrent()
                        model.deactivate(id)
                        waitForStatus = true
                        failSend = false
                    }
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
                    if (alreadyQueued) history.value = withHistory(chat, queued)
                    model.activate(id, request)
                    runCurrent()
                    if (!alreadyQueued) history.value = withHistory(chat, queued)
                    runCurrent()
                    assertEquals(FollowupState.Sent, model.entries.value[id]?.followup)
                    if (alreadyQueued) {
                        // Scroll past a full cache of settled cards while the original status
                        // read is still in flight. Its final disposition must survive offscreen.
                        model.deactivate(id)
                        repeat(ConversationCardTracker.DEFAULT_MAX_RETAINED) { index ->
                            val otherId = "other-$index"
                            model.activate(otherId, request)
                            runCurrent()
                            model.deactivate(otherId)
                        }
                    }
                    status.complete(TextDisposition.Revoked)
                    runCurrent()
                    assertEquals(FollowupState.Revoked, model.entries.value[id]?.followup)
                    if (alreadyQueued) {
                        assertEquals(
                            ConversationCardTracker.DEFAULT_MAX_RETAINED,
                            model.entries.value.size,
                        )
                    } else model.deactivate(id)
                    model.activate(id, request)
                    runCurrent()
                    assertEquals(FollowupState.Revoked, model.entries.value[id]?.followup)
                }
            }
        }

    @Test
    fun receiptDuringConnectorAccountReadPreventsOpeningAuthorization() =
        runTest(timeout = 5.seconds) {
            for (denied in listOf(false, true)) {
                ConnectorApiFixture().use { fixture ->
                    val chat = calendarChat("01a24a49-3810-796a-a869-67ff8a19c3ee")
                    val id = "30000000-0000-4000-8000-000000000019"
                    val request =
                        ConnectorConversationRequest(
                            chat.id,
                            "Continue",
                            ConnectorConversationAction.Authorize("gmail", null),
                        )
                    val history = MutableStateFlow(ConversationUiState(thread = chat))
                    val composer =
                        object : ChatComposerService by TestChatComposerService() {
                            override suspend fun observeInput(threadId: String, eventId: String) =
                                InputObservation(threadId, eventId, null)
                        }
                    withModel(fixture.service, composer, Clock.System, history = history) { stores
                        ->
                        val model = stores.authorization
                        model.activate(id, request)
                        val ready = model.entries.first { it[id]?.phase == Phase.Ready }
                        val revoked = withHistory(chat, revokedInput(chat.id, id))
                        fixture.denyAccountReads = denied
                        fixture.onAccountListReply = { history.value = revoked }
                        model.openAuthorization(id, ready.getValue(id).account)
                        // Scroll the card offscreen so only completion of the account read can
                        // publish the receipt. An explicit action outlives the card collector.
                        model.deactivate(id)
                        model.entries.first { it[id]?.followup == FollowupState.Revoked }
                        assertEquals(null, model.authorizing.value)
                        assertEquals(0, fixture.manualRequests.get())
                    }
                }
            }
        }

    @Test
    fun connectorPreflightFinishingAfterNavigationDoesNotOpenTheOldSheet() =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                val request =
                    ConnectorConversationRequest(
                        "01a24a49-3810-796a-a869-67ff8a19c3ee",
                        null,
                        ConnectorConversationAction.Authorize("gmail", null),
                    )
                withModel(fixture.service, TestChatComposerService(), Clock.System) { stores ->
                    val model = stores.authorization
                    model.activate("gmail-card", request)
                    val ready = model.entries.first { it["gmail-card"]?.phase == Phase.Ready }
                    val read = CountDownLatch(1)
                    fixture.accountsReplyGate = read
                    try {
                        model.openAuthorization(
                            "gmail-card",
                            ready.getValue("gmail-card").account,
                        )
                        runCurrent()
                        assertEquals(Phase.Reading, model.entries.value["gmail-card"]?.phase)
                        model.hideAuthorizationForNavigation()
                    } finally {
                        read.countDown()
                    }
                    model.entries.first { it["gmail-card"]?.phase == Phase.Ready }
                    assertEquals(null, model.authorizing.value)
                    model.openAuthorization("gmail-card", null)
                    model.authorizing.first { it?.presented == true }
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
            val cards =
                ConversationActionCards.forTesting(invalidations) { scope ->
                    ConversationActionCardStores(
                        connectors =
                            ConnectorCardStores(
                                service,
                                composer,
                                ConversationConnectorAuthorization(auth),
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
