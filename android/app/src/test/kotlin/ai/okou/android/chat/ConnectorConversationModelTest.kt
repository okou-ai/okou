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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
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
    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val calendarPermission = Permission(CONNECTOR_CALENDAR, "读取日历与日程")
    private val gmailPermission = Permission("gmail", "读取邮件")

    @Test
    fun keepsAnActiveAuthorizationAndFailedPolicyAcrossDeactivation() = runConnectorTest {
        withFixtureModel(
            configureFixture = {
                it.firewallWriteStatusForSlug = { slug ->
                    if (slug == CONNECTOR_CALENDAR) 503 else null
                }
            },
        ) { _, env ->
            val model = env.stores.policy
            val policyId = "uncertain-policy"
            model.activate(policyId, permissionRequest(listOf(calendarPermission)))
            val policyReady = model.entries.awaitEntry(policyId) { it.phase == Phase.Ready }
            model.confirmPolicy(policyId, policyReady, PermissionDuration.Hour)
            model.entries.awaitEntry(policyId) { it.phase == Phase.ApplyFailed }
            model.deactivate(policyId)
            assertEquals(Phase.ApplyFailed, model.entries.value[policyId]?.phase)

            val id = "new-authorization"
            val auth = env.stores.authorization
            auth.activate(id, authorizeRequest("gmail"))
            val ready = auth.entries.awaitEntry(id) { it.phase == Phase.Ready }
            auth.openAuthorization(id, ready.account)
            auth.authorizing.first { it?.entryId == id }
            auth.deactivate(id)
            assertEquals(Phase.Ready, auth.entries.value[id]?.phase)
            auth.closeAuthorization()
            assertTrue(id !in auth.entries.value)
        }
    }

    @Test
    fun memberApprovalReadsBackALostResponseWhenItsConnectorChanges() = runConnectorTest {
        val id = "30000000-0000-4000-8000-000000000007"
        val account = CONNECTOR_CALENDAR_PRIMARY
        val changes = MutableSharedFlow<ChatChanges>()
        withFixtureModel(
            invalidations = changes,
            configureFixture = { fixture ->
                fixture.service.setAccountPolicy(
                    CONNECTOR_CALENDAR,
                    account,
                    ConnectorAccountPolicyRequestPolicy.DENY,
                )
                fixture.loseMemberApprovalReply = true
            },
        ) { fixture, env ->
            val model = env.stores.policy
            model.activate(id, memberApprovalRequest(id, account, "Continue"))
            val ready = model.entries.awaitEntry(id) { it.phase == Phase.Ready }
            assertTrue(ready.needsPolicyChange)
            assertEquals("Google Calendar", ready.branding?.label)
            assertTrue(ready.branding?.icon != null)
            model.confirmPolicy(id, ready)
            model.entries.awaitEntry(id) { it.phase == Phase.ApplyFailed }

            changes.emit(ChatChanges(connectorSlugs = setOf("gmail")))
            runCurrent()
            assertEquals(Phase.ApplyFailed, model.entries.value[id]?.phase)

            changes.emit(ChatChanges(connectorSlugs = setOf(CONNECTOR_CALENDAR)))
            val recovered = model.entries.awaitEntry(id) { it.phase == Phase.Ready }
            assertEquals(true, recovered.member?.enabled)
            assertEquals(listOf(account), fixture.memberApprovals.toList())
        }
    }

    @Test
    fun visiblePermissionCardRefreshesAfterTheEditorSaves() = runConnectorTest {
        val changes = MutableSharedFlow<ConnectorPermissionInvalidation>()
        val id = "30000000-0000-4000-8000-000000000004"
        withFixtureModel(permissionInvalidations = changes) { fixture, env ->
            val model = env.stores.policy
            model.activate(id, permissionRequest(listOf(calendarPermission)))
            val first = model.entries.awaitEntry(id) { it.phase == Phase.Ready }
            assertTrue(first.needsPolicyChange)

            fixture.setFirewallGrant(CONNECTOR_CALENDAR, calendarPermission.name, "allow")
            changes.emit(ConnectorPermissionInvalidation.EditorSaved)
            val updated =
                model.entries.awaitEntry(id) { it.phase == Phase.Ready && !it.needsPolicyChange }
            assertEquals(true, updated.permissions.single().allowed)
        }
    }

    @Test
    fun partialBatchApplyFailureIsNotClearedByOwnPermissionInvalidation() = runConnectorTest {
        val changes = MutableSharedFlow<ConnectorPermissionInvalidation>(extraBufferCapacity = 4)
        val realtime = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        val firstId = "30000000-0000-4000-8000-000000000005"
        val siblingId = "30000000-0000-4000-8000-000000000006"
        withFixtureModel(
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
            val model = env.stores.policy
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
            model.entries.awaitEntry(firstId) { it.phase == Phase.Reading }
            val failed = model.entries.awaitEntry(firstId) { it.phase != Phase.Reading }
            assertEquals(Phase.ReadFailed, failed.phase)
            assertEquals(true, failed.permissions.first().allowed)
            assertEquals(PermissionDuration.Hour, model.entries.value[firstId]?.selectedDuration)

            fixture.failPermissionReads = false
            fixture.setFirewallGrant("gmail", gmailPermission.name, "allow")
            realtime.emit(ChatChanges(connectorPermissions = true))
            val recovered =
                model.entries.awaitEntry(firstId) {
                    it.phase == Phase.Ready && !it.needsPolicyChange
                }
            assertTrue(recovered.permissions.all { it.allowed == true })
        }
    }

    @Test
    fun savedBatchRechecksOnTargetedChangesAndReactivationWithoutWriting() = runConnectorTest {
        val changes = MutableSharedFlow<ChatChanges>()
        val request = permissionRequest(listOf(calendarPermission, gmailPermission))
        withFixtureModel(
            invalidations = changes,
            configureFixture = { fixture ->
                fixture.authorizeGmail()
                fixture.setFirewallGrant(gmailPermission.slug, gmailPermission.name, "allow")
            },
        ) { fixture, env ->
            val model = env.stores.policy
            model.activate("batch", request)
            val first = model.entries.awaitEntry("batch") { it.phase == Phase.Ready }
            val write = CountDownLatch(1)
            fixture.firewallWriteGate = write
            model.confirmPolicy("batch", first, PermissionDuration.Day)
            try {
                withContext(Dispatchers.IO) {
                    assertTrue(fixture.firewallWriteStarted.await(5, TimeUnit.SECONDS))
                }
                changes.emit(ChatChanges(connectorSlugs = setOf(gmailPermission.slug)))
                runCurrent()
                assertEquals(Phase.Applying, model.entries.value.getValue("batch").phase)
                assertEquals(2, fixture.firewallReads.size)
            } finally {
                write.countDown()
            }
            model.entries.awaitEntry("batch") { it.phase == Phase.Applied }
            assertEquals(4, fixture.firewallReads.size)
            changes.emit(ChatChanges(connectorSlugs = setOf("unrelated")))
            runCurrent()
            assertEquals(Phase.Applied, model.entries.value.getValue("batch").phase)

            model.deactivate("batch")
            fixture.setFirewallGrant(calendarPermission.slug, calendarPermission.name, "deny")
            changes.emit(ChatChanges(connectorPermissions = true))
            runCurrent()
            assertEquals(4, fixture.firewallReads.size)

            model.activate("batch", request)
            val refreshed = model.entries.awaitEntry("batch") { it.phase == Phase.Ready }

            assertEquals(setOf(calendarPermission), refreshed.permissionsNeedingChange)
            assertEquals(null, refreshed.selectedDuration)
            assertEquals(6, fixture.firewallReads.size)
            assertEquals(1, fixture.firewallWrites.size)
        }
    }

    @Test
    fun hidingASavedCardStopsPolicyRetriesUntilReentry() = runConnectorTest {
        val changes = MutableSharedFlow<ChatChanges>()
        val request = permissionRequest(listOf(calendarPermission))
        withFixtureModel(invalidations = changes) { fixture, env ->
            val model = env.stores.policy
            model.activate("single", request)
            val first = model.entries.awaitEntry("single") { it.phase == Phase.Ready }
            model.confirmPolicy("single", first)
            model.entries.awaitEntry("single") { it.phase == Phase.Applied }

            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val retry = CountDownLatch(1)
            fixture.firewallCatalogStarted = started
            fixture.firewallCatalogGate = release
            fixture.failPermissionReads = true
            try {
                changes.emit(ChatChanges(connectorPermissions = true))
                withContext(Dispatchers.IO) { assertTrue(started.await(5, TimeUnit.SECONDS)) }
                model.deactivate("single")
                fixture.firewallCatalogStarted = retry
            } finally {
                release.countDown()
            }
            model.entries.awaitEntry("single") { it.phase != Phase.Reading }
            assertEquals(1L, retry.count)

            fixture.failPermissionReads = false
            fixture.setFirewallGrant(calendarPermission.slug, calendarPermission.name, "deny")
            model.activate("single", request)
            val review = model.entries.awaitEntry("single") { it.phase == Phase.Ready }
            assertTrue(review.needsPolicyChange)
            assertEquals(1, fixture.firewallWrites.size)
        }
    }

    @Test
    fun savedSinglePermissionExpiresWithoutPollingOrReapplying() = runConnectorTest {
        val start = Clock.System.now()
        withFixtureModel(clock = virtualClock(start)) { fixture, env ->
            val model = env.stores.policy
            model.activate("single", permissionRequest(listOf(calendarPermission)))
            val first = model.entries.awaitEntry("single") { it.phase == Phase.Ready }
            model.confirmPolicy("single", first)
            val saved = model.entries.awaitEntry("single") { it.phase == Phase.Applied }
            val expiry = checkNotNull(saved.permissions.single().grant?.expiresAt)
            advanceTimeBy(expiry - start + 1.seconds)
            runCurrent()
            val expired = checkNotNull(model.currentEntry("single"))
            assertEquals(Phase.Ready, expired.phase)
            assertEquals(setOf(calendarPermission), expired.permissionsNeedingChange)
            assertEquals(null, expired.selectedDuration)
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
            },
        ) { server, service ->
            withModel(service, TestChatComposerService(), virtualClock(now)) { env ->
                val model = env.stores.policy
                val request = permissionRequest(listOf(Permission("github", "repo:read")))
                model.activate("permission", request)
                val active = model.entries.awaitEntry("permission") { it.phase == Phase.Ready }
                assertEquals(expiresAt, active.permissions.single().grant?.expiresAt)
                assertEquals(false, active.needsPolicyChange)

                advanceTimeBy(1_000)
                runCurrent()
                val expired = checkNotNull(model.currentEntry("permission"))
                assertEquals(false, expired.permissions.single().allowed)
                assertEquals(null, expired.permissions.single().grant)
                assertTrue(expired.needsPolicyChange)
                assertEquals(2, server.requestCount)

                model.confirmPolicy("permission", active)
                runCurrent()
                val refreshedAfterTap = model.entries.value.getValue("permission")
                assertEquals(false, refreshedAfterTap.permissions.single().allowed)
                assertEquals(null, refreshedAfterTap.permissions.single().grant)
                assertTrue(refreshedAfterTap.needsPolicyChange)
                assertEquals(2, server.requestCount)

                model.activate("expired-on-read", request)
                val reloaded =
                    model.entries.awaitEntry("expired-on-read") { it.phase == Phase.Ready }
                assertEquals(false, reloaded.permissions.single().allowed)
                assertEquals(null, reloaded.permissions.single().grant)
                assertTrue(reloaded.needsPolicyChange)
            }
        }
    }

    @Test
    fun failedFollowupRemainsRetryableWithoutReapplyingPolicyOrAuthorization() = runConnectorTest {
        val policy = CONNECTOR_CALENDAR_PRIMARY
        val authId = "00000000-0000-4000-8000-000000000001"
        val memberId = "00000000-0000-4000-8000-000000000002"
        val authRequest = authorizeRequest("gmail", "Continue")
        val memberRequest = memberApprovalRequest("member", policy, "Continue")
        var failSends = true
        val sent = mutableListOf<String?>()
        val composer =
            composerService { request ->
                sent += request.clientEventId
                if (failSends) throw ApiFailure.Http(503, null, null, null)
                AcceptedInput(checkNotNull(request.threadId))
            }
        withFixtureModel(
            composer = composer,
            configureFixture = { fixture ->
                fixture.authorizeGmail()
                fixture.selectDefaultAccount(CONNECTOR_GMAIL_ACCOUNT)
                fixture.service.setAccountPolicy(
                    CONNECTOR_CALENDAR,
                    policy,
                    ConnectorAccountPolicyRequestPolicy.DENY,
                )
            },
        ) { fixture, env ->
            val auth = env.stores.authorization
            val approvals = env.stores.policy
            auth.activate(authId, authRequest)
            approvals.activate(memberId, memberRequest)
            val readyAuth = auth.entries.awaitEntry(authId) { it.phase == Phase.Ready }
            val readyMember = approvals.entries.awaitEntry(memberId) { it.phase == Phase.Ready }

            auth.openAuthorization(authId, readyAuth.account)
            approvals.confirmPolicy(memberId, readyMember)
            auth.entries.awaitEntry(authId) { it.followup == FollowupState.Failed }
            approvals.entries.awaitEntry(memberId) { it.followup == FollowupState.Failed }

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
            auth.entries.awaitEntry(authId) { it.followup == FollowupState.Sent }
            approvals.entries.awaitEntry(memberId) { it.followup == FollowupState.Sent }
            assertEquals(2, sent.count { it == authId })
            assertEquals(2, sent.count { it == memberId })
            assertEquals(listOf(policy), fixture.memberApprovals.toList())
        }
    }

    @Test
    fun customMemberContinuationUsesTheQualifiedSelectorAndOriginalId() = runConnectorTest {
        val connectorId = "44444444-4444-4444-8444-444444444444"
        val connectionId = "33333333-3333-4333-8333-333333333333"
        val requestId = "22222222-2222-4222-8222-222222222222"
        val sent = mutableListOf<SendRequestVariant1>()
        val composer =
            composerService { request ->
                sent += request
                AcceptedInput(threadId)
            }
        withMockConnectorService(
            configure = { server ->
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
            },
        ) { server, service ->
            withModel(service, composer, Clock.System) { env ->
                val model = env.stores.policy
                model.activate(
                    requestId,
                    memberApprovalRequest(
                        requestId,
                        connectionId,
                        "Read the calendar",
                        connector = connectorId,
                        custom = true,
                    ),
                )
                val review = model.entries.awaitEntry(requestId) { it.phase == Phase.Ready }
                assertEquals("Calendar Tools", review.branding?.label)
                model.confirmPolicy(requestId, review)
                model.entries.awaitEntry(requestId) { it.followup == FollowupState.Sent }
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

    @Test
    fun receiptDuringBatchApplySettlesFollowupWithoutSending() = runConnectorTest {
        for ((scrollOffscreen, failure) in listOf(false to null, true to null, true to 400)) {
            val id = "30000000-0000-4000-8000-000000000005"
            val chat = calendarChat(threadId)
            val history = MutableStateFlow(ConversationUiState(thread = chat))
            val revoked = withHistory(chat, revokedInput(threadId, id))
            val firstWrite = CompletableDeferred<Unit>()
            val reply = CountDownLatch(1)
            val request =
                permissionRequest(
                    listOf(calendarPermission, gmailPermission),
                    prompt = "Check meetings and mail",
                )
            withFixtureModel(
                history = history,
                configureFixture = { fixture ->
                    fixture.authorizeGmail()
                    fixture.firewallWriteStatusForSlug = { slug ->
                        if (slug == CONNECTOR_CALENDAR) {
                            firstWrite.complete(Unit)
                            check(reply.await(5, TimeUnit.SECONDS))
                        }
                        failure
                    }
                },
            ) { fixture, env ->
                val model = env.stores.policy
                model.activate(id, request)
                val review = model.entries.awaitEntry(id) { it.phase == Phase.Ready }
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
                val result = model.entries.awaitEntry(id) { it.phase != Phase.Applying }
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

    @Test
    fun historyReceiptSettlesFailedMemberFollowupAndKeepsTheGrant() = runConnectorTest {
        for (status in listOf(503, 403)) {
            val requestId = "30000000-0000-4000-8000-000000000003"
            val account = CONNECTOR_CALENDAR_PRIMARY
            val chat = calendarChat(threadId)
            val history = MutableStateFlow(ConversationUiState(thread = chat))
            val sentInputs = mutableListOf<String?>()
            val composer =
                composerService { request ->
                    sentInputs += request.clientEventId
                    throw ApiFailure.Http(status, null, null, null)
                }
            withFixtureModel(
                composer = composer,
                history = history,
                configureFixture = { fixture ->
                    fixture.service.setAccountPolicy(
                        CONNECTOR_CALENDAR,
                        account,
                        ConnectorAccountPolicyRequestPolicy.DENY,
                    )
                },
            ) { fixture, env ->
                val model = env.stores.policy
                model.activate(
                    requestId,
                    memberApprovalRequest(requestId, account, "Read the calendar"),
                )
                val review = model.entries.awaitEntry(requestId) { it.phase != Phase.Reading }
                assertEquals(Phase.Ready, review.phase)
                model.confirmPolicy(requestId, review)
                model.entries.awaitEntry(requestId) { it.followup == FollowupState.Failed }
                val submitted = model.entries.value.getValue(requestId)
                assertEquals(true, submitted.member?.enabled)
                assertEquals(listOf(requestId), sentInputs)

                val input = promptInput(requestId, threadId, "Calendar")
                history.value = withHistory(chat, input)
                assertEquals(FollowupState.Sent, model.currentEntry(requestId)?.followup)
                history.value = withHistory(chat, input, revokedInput(threadId, requestId))
                assertEquals(FollowupState.Revoked, model.currentEntry(requestId)?.followup)
                model.retryFollowup(requestId)
                runCurrent()
                assertEquals(listOf(requestId), sentInputs)
                assertEquals(listOf(account), fixture.memberApprovals.toList())
            }
        }
    }

    @Test
    fun historyRevocationSupersedesSentReceiptOnObserveAndReactivation() = runConnectorTest {
        val chat = calendarChat(threadId)
        val id = "30000000-0000-4000-8000-000000000018"
        val request = authorizeRequest("gmail", "Continue")
        val history = MutableStateFlow(ConversationUiState(thread = chat))
        withFixtureModel(composer = unexpectedSendComposer(), history = history) { _, env ->
            val model = env.stores.authorization
            val queued = promptInput(id, chat.id, "Continue")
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

    @Test
    fun receiptDuringUnavailableReadAndManualAuthorizationSettlesFollowup() = runConnectorTest {
        val chat = calendarChat(threadId)
        val readId = "30000000-0000-4000-8000-000000000020"
        val authId = "30000000-0000-4000-8000-000000000021"
        val history = MutableStateFlow(ConversationUiState(thread = chat))
        val sent = mutableListOf<SendRequestVariant1>()
        val composer =
            composerService { request ->
                sent += request
                AcceptedInput(chat.id)
            }
        withFixtureModel(
            includeGrantExamples = true,
            composer = composer,
            history = history,
        ) { fixture, env ->
            val model = env.stores.authorization
            fixture.denyAccountReads = true
            fixture.onAccountListReply = {
                history.value = withHistory(chat, revokedInput(chat.id, readId))
            }
            model.activate(readId, authorizeRequest("gmail", "Continue"))
            val readSettled =
                model.entries.awaitEntry(readId) {
                    it.phase != Phase.Initial && it.phase != Phase.Reading
                }
            assertEquals(Phase.Applied, readSettled.phase)
            assertEquals(FollowupState.Revoked, readSettled.followup)
            assertEquals(FollowupState.Revoked, model.currentEntry(readId)?.followup)

            fixture.denyAccountReads = false
            fixture.onAccountListReply = null
            history.value = ConversationUiState(thread = chat)
            model.activate(authId, authorizeRequest(CONNECTOR_MANUAL_EXAMPLE, "Continue"))
            val ready = model.entries.awaitEntry(authId) { it.phase == Phase.Ready }
            model.openAuthorization(authId, ready.account)
            model.authorizing.first { it?.entryId == authId }
            model.authorization.uiState.first {
                it.detail.data?.entry?.slug == CONNECTOR_MANUAL_EXAMPLE && it.accounts.data != null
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
                model.entries.awaitEntry(authId) { it.followup == FollowupState.Revoked }
            assertEquals(Phase.Applied, authSettled.phase)
            assertEquals(FollowupState.Revoked, authSettled.followup)
            assertEquals(FollowupState.Revoked, model.currentEntry(authId)?.followup)
            assertTrue(sent.isEmpty())
        }
    }

    @Test
    fun refreshDuringBatchApplyWithHistoryReceiptKeepsApplyingUntilWriteFinishes() =
        runConnectorTest {
            val id = "30000000-0000-4000-8000-000000000025"
            val chat = calendarChat(threadId)
            val history = MutableStateFlow(ConversationUiState(thread = chat))
            val changes = MutableSharedFlow<ChatChanges>()
            val firstWrite = CompletableDeferred<Unit>()
            val reply = CountDownLatch(1)
            val request =
                permissionRequest(
                    listOf(calendarPermission, gmailPermission),
                    prompt = "Check meetings and mail",
                )
            withFixtureModel(
                composer = unexpectedSendComposer(),
                invalidations = changes,
                history = history,
                configureFixture = { fixture ->
                    fixture.authorizeGmail()
                    fixture.firewallWriteStatusForSlug = { slug ->
                        if (slug == CONNECTOR_CALENDAR) {
                            firstWrite.complete(Unit)
                            check(reply.await(5, TimeUnit.SECONDS))
                        }
                        null
                    }
                },
            ) { fixture, env ->
                val model = env.stores.policy
                model.activate(id, request)
                val ready = model.entries.awaitEntry(id) { it.phase == Phase.Ready }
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
                val settled = model.entries.awaitEntry(id) { it.phase != Phase.Applying }
                runCurrent()
                assertEquals(Phase.Applied, settled.phase)
                assertEquals(FollowupState.Revoked, settled.followup)
                assertTrue(settled.permissions.all { it.allowed == true })
                assertEquals(2, fixture.firewallWrites.size)
                assertEquals(2, fixture.firewallReads.size)
            }
        }

    @Test
    fun unavailableAuthorizationIgnoresHistoryReceiptOnRefreshAndReactivation() = runConnectorTest {
        val chat = calendarChat(threadId)
        val id = "30000000-0000-4000-8000-000000000026"
        val request = authorizeRequest("gmail", "Continue")
        val history = MutableStateFlow(ConversationUiState(thread = chat))
        val changes = MutableSharedFlow<ChatChanges>()
        withFixtureModel(
            invalidations = changes,
            history = history,
            configureFixture = { it.denyAccountReads = true },
        ) { _, env ->
            val model = env.stores.authorization
            model.activate(id, request)
            model.entries.awaitEntry(id) { it.phase == Phase.Unavailable }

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

    @Test
    fun reuseAccountBypassesOccupiedAuthorizationOverlay() = runConnectorTest {
        val id = "30000000-0000-4000-8000-000000000027"
        val sent = mutableListOf<SendRequestVariant1>()
        val composer =
            composerService { request ->
                sent += request
                AcceptedInput(threadId)
            }
        withFixtureModel(
            composer = composer,
            configureFixture = { fixture ->
                fixture.authorizeGmail()
                fixture.selectDefaultAccount(CONNECTOR_GMAIL_ACCOUNT)
            },
        ) { _, env ->
            val model = env.stores.authorization
            model.activate(id, authorizeRequest("gmail", "Continue with gmail"))
            val ready = model.entries.awaitEntry(id) { it.phase == Phase.Ready }
            assertTrue(ready.reuseAccount)

            assertTrue(env.overlay.tryAcquire(ConversationAuthorizationOwner.MailDraft, "gmail"))
            assertFalse(model.currentCard(id).canOpenAuthorization)

            assertFalse(model.openAuthorization(id, ready.account))
            model.entries.awaitEntry(id) { it.followup == FollowupState.Sent }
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
            try {
                withModel(service, TestChatComposerService(), Clock.System) { env ->
                    val model = env.stores.authorization
                    val id = "30000000-0000-4000-8000-000000000028"
                    model.activate(id, authorizeRequest("gmail", "Continue"))
                    withContext(Dispatchers.IO) { assertTrue(started.await(5, TimeUnit.SECONDS)) }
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

    private fun runConnectorTest(block: suspend TestScope.() -> Unit) =
        runTest(timeout = 5.seconds, testBody = block)

    private fun TestScope.virtualClock(start: Instant): Clock =
        object : Clock {
            override fun now() = start + testScheduler.currentTime.milliseconds
        }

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

    private fun composerService(send: suspend (SendRequestVariant1) -> AcceptedInput) =
        object : ChatComposerService by TestChatComposerService() {
            override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput =
                send(request)
        }

    private fun unexpectedSendComposer() =
        composerService { error("Unexpected continuation send") }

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

    private fun promptInput(id: String, threadId: String, text: String) =
        HistoryEvent.decode(
            historyEventWire(
                id = id,
                seq = 1,
                thread = threadId,
                type = "input.prompt",
                run = null,
                payload = """{"userMessage":{"version":1,"parts":[{"type":"text","text":"$text"}]}}""",
            ),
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

    private fun json(body: String) =
        MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    private suspend fun <T> StateFlow<Map<String, T>>.awaitEntry(
        id: String,
        predicate: (T) -> Boolean,
    ): T = first { it[id]?.let(predicate) == true }.getValue(id)

    private suspend fun withMockConnectorService(
        configure: (MockWebServer) -> Unit,
        block: suspend (MockWebServer, ConnectorService) -> Unit,
    ) {
        MockWebServer().use { server ->
            configure(server)
            server.start()
            val api =
                ApiClient(
                    server.url("/"),
                    { "fixture-token" },
                    version = "1.0.0",
                    allowLoopbackCleartext = true,
                )
            api.use { block(server, ConnectorService(api)) }
        }
    }

    private suspend fun TestScope.withFixtureModel(
        includeGrantExamples: Boolean = false,
        composer: ChatComposerService = TestChatComposerService(),
        clock: Clock = Clock.System,
        invalidations: Flow<ChatChanges> = emptyFlow(),
        history: MutableStateFlow<ConversationUiState>? = null,
        permissionInvalidations: Flow<ConnectorPermissionInvalidation> = emptyFlow(),
        onPermissionsChanged: (String) -> Unit = {},
        onError: (Throwable) -> Unit = { throw it },
        configureFixture: suspend (ConnectorApiFixture) -> Unit = {},
        verify: suspend (ConnectorApiFixture, ModelEnv) -> Unit,
    ) {
        ConnectorApiFixture(includeGrantExamples = includeGrantExamples).use { fixture ->
            configureFixture(fixture)
            withModel(
                fixture.service,
                composer,
                clock,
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

    private suspend fun TestScope.withModel(
        service: ConnectorService,
        composer: ChatComposerService,
        clock: Clock,
        invalidations: Flow<ChatChanges> = emptyFlow(),
        history: MutableStateFlow<ConversationUiState>? = null,
        permissionInvalidations: Flow<ConnectorPermissionInvalidation> = emptyFlow(),
        onPermissionsChanged: (String) -> Unit = {},
        onError: (Throwable) -> Unit = { throw it },
        verify: suspend (ModelEnv) -> Unit,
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
                                onError,
                                scope = scope,
                                history = history,
                                clock = clock,
                                permissionInvalidations = permissionInvalidations,
                                onPermissionsChanged = onPermissionsChanged,
                            ),
                    )
                }
            store.put("conversation", cards)
            verify(ModelEnv(checkNotNull(cards.connectors), overlay))
        } finally {
            store.close()
        }
    }

    private class ModelEnv(
        val stores: ConnectorCardStores,
        val overlay: ConversationConnectorAuthorization,
    )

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
