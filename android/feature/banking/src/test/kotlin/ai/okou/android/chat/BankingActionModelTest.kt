package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.BankingWrite.*
import ai.okou.android.chat.FollowupState.*
import ai.okou.android.jsonResponse
import ai.okou.android.requireRequest
import ai.okou.android.withMockApiTransport
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BankingActionModelTest {
    private val key = cardKey("message")

    private fun cardKey(id: String) = BankingCardKey.forCard(bankingRequest, id, bankingUrl)

    private fun granted() = bankingStatusFixture(granted = true)

    private fun testClock(get: () -> Instant) =
        object : Clock {
            override fun now() = get()
        }

    private inner class Env(
        val api: BankingTestServer,
        val model: BankingActionModel,
        val accepted: AtomicInteger,
        val recreate: () -> Env,
        val clearOwner: () -> Unit,
    ) {
        fun st() = model.state.value

        fun count(method: String) = api.requests.count { it.method == method }

        fun followup(card: BankingCardKey = key) = model.currentCard(card, bankingRequest).followup

        fun sortEventId() = api.continuation.inputs.getValue(key.clientEventId).sortEventId

        suspend fun awaitState(pred: (BankingState) -> Boolean) {
            val _ = model.state.first(pred)
        }

        suspend fun awaitIdle() = awaitState { !it.busy }

        suspend fun awaitFollowup(expected: FollowupState, card: BankingCardKey = key) =
            awaitState {
                !it.busy && it.continuations[card.clientEventId] == expected
            }

        suspend fun activateAndAwait(card: BankingCardKey) {
            model.activate(card)
            awaitState { !it.reading }
        }

        suspend fun refresh(pred: (BankingState) -> Boolean) {
            model.refresh()
            awaitState { !it.reading && pred(it) }
        }

        suspend fun save(
            accounts: Set<String> = setOf(BANK_ACCOUNT),
            duration: BankingGrantDuration = BankingGrantDuration.VALUE_7D,
        ) {
            model.saveGrant(bankingRequest, accounts, duration)
            awaitIdle()
        }

        suspend fun cont(card: BankingCardKey = key) {
            model.continueRequest(card, bankingRequest)
            awaitIdle()
        }

        suspend fun revoke() {
            model.revokeGrant(checkNotNull(st().activeGrant))
            awaitIdle()
        }

        suspend fun consumeConnect(institutionId: String? = null): String {
            if (institutionId != null) model.startConnect(key, institutionId)
            else model.startConnect(key)
            val id =
                checkNotNull(model.state.first { it.connectLaunch != null }.connectLaunch).sessionId
            assertEquals(
                "https://connect.finicity.com/fixture",
                model.consumeConnectLaunch(id)?.url.toString(),
            )
            return id
        }
    }

    private fun bankingTest(
        status: BankingWorkspaceSnapshot? = null,
        changes: Flow<ChatChanges> = emptyFlow(),
        clock: Clock = Clock.System,
        onFail: (ApiFailure) -> Unit = { throw it },
        activate: BankingCardKey? = key,
        configure: (BankingTestServer) -> Unit = {},
        block: suspend Env.() -> Unit,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val ownerJobs = mutableListOf<Job>()
        val accepted = AtomicInteger()
        try {
            BankingTestServer().use { api ->
                fun makeEnv(): Env {
                    ownerJobs.forEach { it.cancel() }
                    val ownerJob = SupervisorJob()
                    ownerJobs += ownerJob
                    val scope = CoroutineScope(ownerJob + Dispatchers.Main)
                    val m =
                        BankingActionModel(
                            api.service,
                            api.continuation,
                            {
                                val _ = accepted.incrementAndGet()
                            },
                            onFail,
                            scope,
                            clock = clock,
                        )
                    scope.launch { changes.collect(m::onChatChanges) }
                    return Env(api, m, accepted, ::makeEnv) { ownerJob.cancel() }
                }
                try {
                    if (status != null) api.status = status
                    configure(api)
                    val env = makeEnv()
                    if (activate != null) env.activateAndAwait(activate)
                    env.block()
                } finally {
                    ownerJobs.forEach { it.cancel() }
                }
            }
        } finally {
            ownerJobs.forEach { it.cancel() }
            runCurrent()
            ownerJobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun savesAndRevokesUseCanonicalStatusAndDistinctFollowupIdsOnceAcrossRecreation() {
        bankingTest {
            save()
            assertTrue(st().matches(bankingRequest))
            assertEquals(
                "POST",
                api.requests.single { it.path == "/api/banking/workspace/grant" }.method,
            )
            model.continueRequest(key, bankingRequest)
            model.continueRequest(key, bankingRequest)
            awaitState { it.continuations[key.clientEventId] == Sent }
            assertEquals(1, api.continuation.inputs.size)
            assertEquals(key.sortEventId, sortEventId())
            assertNotEquals(key.clientEventId, key.sortEventId)

            api.continuation.record(
                bankingRequest.threadId,
                key.clientEventId,
                FollowupDelivery.Sent,
            )
            val next = recreate()
            next.model.activate(key)
            val _ =
                next.model.observe(key, bankingRequest).first {
                    it.followup == Sent && !it.workspace.reading
                }
            next.model.continueRequest(key, bankingRequest)
            assertEquals(1, api.continuation.inputs.size)
            assertEquals(1, accepted.get())
            next.revoke()
            assertNull(next.st().activeGrant)
            assertFalse(next.st().writeFailed)
        }
    }

    @Test
    fun failedRevokeAndConnectReportWriteFailedAndRemainRetryable() {
        bankingTest(granted()) {
            api.mutationStatus = 502
            revoke()
            assertTrue(st().writeFailed)
            assertEquals(api.status.grant, st().activeGrant)
            assertEquals(1, count("POST"))
            api.mutationStatus = 200
            revoke()
            assertNull(st().activeGrant)
            assertFalse(st().writeFailed)
            assertEquals(2, count("POST"))
        }
        bankingTest(bankingStatusFixture(connected = false)) {
            api.mutationStatus = 503
            model.startConnect(key)
            awaitIdle()
            assertTrue(st().writeFailed)
            assertFalse(st().pendingConnection)
            assertEquals(1, count("POST"))
            api.mutationStatus = 200
            val _ = consumeConnect()
            awaitIdle()
            assertEquals(2, count("POST"))
        }
    }

    @Test
    fun featureDisabledIsLocalWhileAuthenticationLossRetiresSensitiveContent() {
        val errors = mutableListOf<ApiFailure>()
        bankingTest(onFail = { errors += it }) {
            api.readStatus = 403
            model.refresh()
            awaitState { it.disabled }
            assertTrue(errors.isEmpty())
            assertNull(st().status)
            api.readStatus = 200
            refresh { it.status != null }
            api.readStatus = 401
            model.refresh()
            awaitState { it.failed }
            assertNull(st().status)
            assertEquals(1, errors.size)
        }
    }

    @Test
    fun connectsConsumeOneValidatedUrlAndRejectRepairAccounts() {
        val broken = bankingStatusFixture(repair = true)
        val initial = bankingStatusFixture()
        val healthy = broken.connection!!.accounts.map { it.copy(repairRequired = false) }
        bankingTest(initial.copy(connection = initial.connection!!.copy(accounts = healthy))) {
            api.status = broken
            refresh { it.status == broken }
            save(setOf(BANK_REPAIR_ACCOUNT))
            assertEquals(0, count("POST"))
            assertNull(model.consumeConnectLaunch(consumeConnect("institution-login")))
            awaitIdle()
            assertTrue(
                api.requests
                    .single { it.method == "POST" }
                    .body
                    .clone()
                    .readUtf8()
                    .contains("\"fix\""),
            )
        }
    }

    @Test
    fun failedFollowupRemainsRetryableWithSameIdempotentId() =
        bankingTest(granted()) {
            api.continuation.failWithUnavailable()
            cont()
            assertEquals(Failed, st().continuations[key.clientEventId])
            assertFalse(st().writeFailed)
            assertFalse(st().failed)
            assertEquals(0, accepted.get())

            api.continuation.failWith = null
            model.continueRequest(key, bankingRequest)
            awaitFollowup(Sent)
            assertEquals(1, accepted.get())
            assertEquals(setOf(key.clientEventId), api.continuation.inputs.keys)
            assertEquals(key.sortEventId, sortEventId())
        }

    @Test
    fun disabledOrUnauthenticatedWritesStopFollowupReadsAnd429DoesNotLock() {
        val errors = mutableListOf<ApiFailure>()
        bankingTest(onFail = { errors += it }) {
            val readsBefore = count("GET")
            api.mutationStatus = 429
            save()
            assertTrue(st().writeFailed)

            api.mutationStatus = 403
            val before403 = count("GET")
            save()
            assertTrue(st().disabled)
            assertTrue(errors.isEmpty())
            assertEquals(before403, count("GET"))

            api.readStatus = 200
            refresh { it.status != null }
            api.mutationStatus = 401
            val before401 = count("GET")
            save()
            assertEquals(1, errors.size)
            assertEquals(before401, count("GET"))
            assertTrue(readsBefore >= 1)
        }
    }

    @Test
    fun grantCountExcludesRepairAccountsAndRequiresMatchingPurpose() {
        val base = bankingStatusFixture(granted = true, repair = true)
        bankingTest(
            base.copy(
                grant = base.grant!!.copy(accountIds = listOf(BANK_ACCOUNT, BANK_REPAIR_ACCOUNT)),
            ),
        ) {
            assertFalse(st().disabled)
            assertEquals(setOf(BANK_ACCOUNT), st().activeGrantAccountIds)
            assertTrue(st().matches(bankingRequest))
            assertFalse(st().matches(bankingRequest.copy(reason = "Review tax records")))
        }
    }

    @Test
    fun successfulWritesSkipDuplicateReadsAndLaterRefreshClearsWriteFailed() {
        val changes = MutableSharedFlow<ChatChanges>()
        bankingTest(changes = changes) {
            val readsAfterInit = count("GET")
            save()
            assertTrue(st().matches(bankingRequest))
            assertEquals(readsAfterInit, count("GET"))
            api.mutationStatus = 400
            save()
            assertTrue(st().writeFailed)
            api.mutationStatus = 200
            changes.emit(ChatChanges(bankingAccess = true))
            awaitState { !it.writeFailed && !it.reading }
            assertFalse(st().writeFailed)
        }
    }

    @Test
    fun failedFollowupClearsWhenGrantChangesOrExpiresWhilePreservingReceipts() {
        var now = Clock.System.now()
        val other = cardKey("other-message")
        bankingTest(granted(), clock = testClock { now }, activate = null) {
            fun assertFollowups(expectedKey: FollowupState) {
                assertEquals(expectedKey, followup(key))
                assertEquals(Sent, followup(other))
            }
            model.activate(key)
            model.activate(other)
            awaitState { !it.reading && it.status != null }
            model.continueRequest(other, bankingRequest)
            awaitFollowup(Sent, other)

            api.continuation.failWithUnavailable()
            cont()
            assertFollowups(Failed)

            val refreshRead = CompletableDeferred<Unit>()
            api.beforeRead = { refreshRead.complete(Unit) }
            model.refresh()
            refreshRead.await()
            awaitState { !it.reading }
            api.beforeRead = {}
            assertFollowups(Failed)

            val postsBefore = count("POST")
            api.mutationStatus = 400
            save(duration = BankingGrantDuration.VALUE_1H)
            assertTrue(st().writeFailed)
            api.mutationStatus = 200
            save(duration = BankingGrantDuration.VALUE_1H)
            assertTrue(st().matches(bankingRequest))
            assertFalse(st().writeFailed)
            assertEquals(postsBefore + 2, count("POST"))
            assertFollowups(Idle)

            cont()
            assertEquals(Failed, followup())
            now = Instant.parse(checkNotNull(st().activeGrant?.expiresAt))
            val followupRequestsBefore = api.continuation.attempts.get()
            cont()
            assertTrue(st().grantExpired)
            assertFalse(st().matches(bankingRequest))
            assertEquals(followupRequestsBefore, api.continuation.attempts.get())
            assertFollowups(Idle)

            api.status = granted()
            now = Clock.System.now()
            refresh { it.matches(bankingRequest) }
            cont()
            assertEquals(Failed, followup())
            api.status =
                api.status.copy(
                    grant = api.status.grant!!.copy(status = BankingGrantStatus.EXPIRED),
                )
            refresh { it.grantExpired }
            assertFollowups(Idle)
        }
    }

    @Test
    fun failedFollowupWithRecordedReceiptPersistsRevocationAcrossHistorySwitch() {
        bankingTest(granted()) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            try {
                api.continuation.failWithUnavailable()
                api.continuation.onSend = {
                    entered.complete(Unit)
                    release.await()
                }
                model.continueRequest(key, bankingRequest)
                entered.await()
                api.continuation.record(
                    bankingRequest.threadId,
                    key.clientEventId,
                    FollowupDelivery.Revoked,
                )
                release.complete(Unit)
                awaitIdle()

                api.continuation.clearRecorded()
                model.deactivate(key)
                activateAndAwait(cardKey("other-card"))
                assertEquals(Revoked, st().continuations[key.clientEventId])
                assertEquals(Revoked, followup())
            } finally {
                release.complete(Unit)
            }
        }
    }

    @Test
    fun offscreenContinuationFailuresAndReceiptsSurviveOtherCardsWithinRetentionBound() {
        val sentKey = cardKey("sent-card")
        val failedKey = cardKey("failed-card")
        bankingTest(granted(), activate = sentKey) {
            model.continueRequest(sentKey, bankingRequest)
            awaitFollowup(Sent, sentKey)
            api.continuation.failWithUnavailable()
            model.activate(failedKey)
            model.continueRequest(failedKey, bankingRequest)
            awaitFollowup(Failed, failedKey)

            model.deactivate(sentKey)
            model.deactivate(failedKey)
            activateAndAwait(cardKey("other-card"))
            assertEquals(Sent, followup(sentKey))
            assertEquals(Failed, followup(failedKey))

            val overflow =
                (1..ConversationCardTracker.DEFAULT_MAX_RETAINED).map { cardKey("overflow-$it") }
            for (card in overflow) cont(card)
            assertNull(st().continuations[sentKey.clientEventId])
            assertNull(st().continuations[failedKey.clientEventId])
            assertEquals(ConversationCardTracker.DEFAULT_MAX_RETAINED, st().continuations.size)
            assertEquals(Failed, st().continuations[overflow.last().clientEventId])
        }
    }

    @Test
    fun activeWriteAndFailedWriteDistinguishSaveConnectAndRevoke() =
        bankingTest(bankingStatusFixture(connected = false)) {
            fun assertFailedWrite(write: BankingWrite) {
                assertNull(st().activeWrite)
                assertEquals(write, st().failedWrite)
            }
            withBankingGate { gate ->
                api.mutationStatus = 503
                api.beforeWrite = { gate.hold() }
                model.startConnect(key)
                gate.awaitEntered()
                assertEquals(Connect, st().activeWrite)
                assertTrue(st().busy)
            }
            awaitIdle()
            assertFailedWrite(Connect)

            api.beforeWrite = {}
            api.status = bankingStatusFixture(connected = true)
            refresh { it.status?.connection != null }
            api.mutationStatus = 400
            save()
            assertFailedWrite(Save)

            api.status = granted()
            refresh { it.activeGrant != null }
            api.mutationStatus = 502
            revoke()
            assertFailedWrite(Revoke)
        }

    @Test
    fun revokeConfirmationHoistsInEditorAndClearsOnDismissChangeReplacementOrExpiry() {
        var now = Clock.System.now()
        bankingTest(granted(), clock = testClock { now }) {
            fun confirming() = st().editor?.confirmingRevoke
            fun openAndBegin(g: BankingGrant) {
                assertTrue(model.openEditor(key, bankingRequest))
                model.beginRevoke(key, g)
                assertEquals(g, confirming())
            }
            val grant = checkNotNull(st().activeGrant)
            assertTrue(model.openEditor(key, bankingRequest))
            assertNull(confirming())
            model.beginRevoke(key, grant)
            assertEquals(grant, confirming())
            model.dismissRevoke(key)
            assertNull(confirming())
            model.beginRevoke(key, grant)
            model.beginChange(key, grant)
            assertNull(confirming())

            // Server grant replacement clears confirmingRevoke on refresh.
            model.closeEditor(key)
            openAndBegin(grant)
            val replaced = grant.copy(purpose = "Review tax records")
            api.status = api.status.copy(grant = replaced)
            refresh { it.activeGrant == replaced }
            assertNull(confirming())

            // Deadline expiry clears confirmingRevoke and blocks confirmRevoke from posting.
            api.status = granted()
            model.closeEditor(key)
            refresh { it.matches(bankingRequest) }
            val expiring = checkNotNull(st().activeGrant)
            openAndBegin(expiring)
            now = Instant.parse(checkNotNull(expiring.expiresAt))
            model.confirmRevoke(key, expiring)
            assertNull(confirming())
            assertTrue(st().grantExpired)
            assertEquals(0, count("POST"))
        }
    }

    @Test
    fun nonForbidden403EvictsCachedStatusAndEditorWithoutMarkingDisabled() =
        bankingTest(granted()) {
            assertNotNull(st().status)
            assertTrue(model.openEditor(key, bankingRequest))
            assertNotNull(st().editor)

            api.readStatus = 403
            api.readErrorCode = "ACCESS_DENIED"
            refresh { it.failed && it.status == null }

            assertNull(st().status)
            assertNull(st().editor)
            assertFalse(st().disabled)
            assertTrue(st().failed)
        }

    private suspend fun withHeldWrite(
        api: BankingTestServer,
        block: suspend (BankingTestGate) -> Unit,
    ) = withBankingGate { gate ->
        api.beforeWrite = { gate.hold() }
        block(gate)
    }

    @Test
    fun expiryRechecksOnInteractionAndOnReturn() {
        var now = Instant.parse("2026-12-01T00:00:00Z")
        val initial = granted()
        bankingTest(clock = testClock { now }, activate = null) {
            fun renew(lifetime: Int) {
                api.status =
                    initial.copy(
                        grant =
                            initial.grant!!.copy(expiresAt = (now + lifetime.seconds).toString()),
                    )
            }
            renew(5)
            model.activate(key)
            val original =
                checkNotNull(model.state.first { it.matches(bankingRequest) }.activeGrant)
            renew(15)
            model.refresh()
            val renewed = checkNotNull(model.state.first { it.status == api.status }.activeGrant)
            now += 6.seconds
            assertTrue(model.recheckGrant(renewed))
            assertTrue(st().matches(bankingRequest))
            // An old confirmation must not revoke the renewed grant.
            model.revokeGrant(original)
            awaitIdle()
            assertTrue(api.requests.none { it.method == "POST" })
            now += 9.seconds
            assertFalse(model.recheckGrant(renewed))
            assertTrue(st().grantExpired)
            assertFalse(st().matches(bankingRequest))
            assertEquals(2, api.requests.size)
            assertTrue(api.continuation.inputs.isEmpty())

            renew(5)
            model.refresh()
            awaitState { it.matches(bankingRequest) }
            model.deactivate(key)
            now += 6.seconds
            api.readStatus = 400
            model.activate(key)
            assertFalse(st().matches(bankingRequest))
            awaitState { it.failed }
            assertTrue(st().grantExpired)
        }
    }

    @Test
    fun mountedCardsShareReadsAndDemandDuringAReadIsNotLost() {
        val changes = MutableSharedFlow<ChatChanges>()
        val other = cardKey("other-message")
        bankingTest(changes = changes, activate = null) {
            val secondRead = CompletableDeferred<Unit>()
            val reads = AtomicInteger()
            withBankingGate { gate ->
                api.beforeRead = {
                    when (reads.incrementAndGet()) {
                        1 -> gate.hold()
                        2 -> secondRead.complete(Unit)
                    }
                }
                model.activate(key)
                model.activate(other)
                gate.awaitEntered()
                changes.emit(ChatChanges(bankingAccess = true))
                api.status = granted()
                gate.open()
                awaitState { it.matches(bankingRequest) && !it.reading }
                // Wait for the invalidation read, not just the first response's publication.
                secondRead.await()
                awaitState { !it.reading }
                assertEquals(2, reads.get())
                model.deactivate(key)
                api.status = bankingStatusFixture(connected = false)
                changes.emit(ChatChanges(bankingAccess = true))
                awaitState { it.status?.connection == null && !it.reading }
                assertEquals(3, reads.get())
                clearOwner()
            }
        }
    }

    @Test
    fun overlappingCardsCannotWriteTwice() {
        val changes = MutableSharedFlow<ChatChanges>()
        val other = cardKey("other-message")
        bankingTest(status = granted(), changes = changes, activate = null) {
            withHeldWrite(api) { gate ->
                model.activate(key)
                model.activate(other)
                val grant = checkNotNull(model.state.first { !it.reading }.activeGrant)
                model.saveGrant(
                    bankingRequest,
                    setOf(BANK_ACCOUNT),
                    BankingGrantDuration.VALUE_7D,
                )
                gate.awaitEntered()
                model.revokeGrant(grant)
                model.startConnect(other)
                model.continueRequest(other, bankingRequest)
                assertEquals(1, count("POST"))
                model.deactivate(key)
                model.deactivate(other)
                gate.open()
                awaitIdle()
                assertTrue(st().matches(bankingRequest))
                assertNotEquals(grant, st().activeGrant)
                clearOwner()
            }
        }
    }

    @Test
    fun backgroundedUnsafeConnectDoesNotRetainStaleWriteFailedOnReturn() =
        bankingTest(
            activate = null,
            configure = {
                it.status = bankingStatusFixture(connected = false)
                it.connectUrl = "https://credential@connect.finicity.com/fixture"
            },
        ) {
            withHeldWrite(api) { gate ->
                activateAndAwait(key)
                model.startConnect(key)
                gate.awaitEntered()
                model.deactivate(key)
                gate.open()
                awaitIdle()
                assertTrue(st().writeFailed)
                assertNull(st().connectLaunch)

                model.activate(key)
                awaitState { !it.reading && !it.writeFailed }
                assertFalse(st().writeFailed)
                clearOwner()
            }
        }

    @Test
    fun serviceStatusAndConnectDecodePayloadsAndVerifyHeaders() = runTest {
        val snapshot =
            bankingStatusFixture(connected = true, granted = true, repair = true, pending = true)
        withBankingService(
            jsonResponse(snapshot.toWireJson()),
            jsonResponse(
                """{"sessionId":"$BANK_SESSION","url":"https://connect.finicity.com/one"}""",
            ),
            jsonResponse(
                """{"sessionId":"$BANK_SESSION","url":"https://connect.finicity.com/two"}""",
            ),
        ) { server, service ->
            assertEquals(snapshot, service.status())
            server.assertAuthorizedRequest("GET", "/api/banking/access-requests/current")

            assertEquals(
                BankingConnectSessionResult(BANK_SESSION, "https://connect.finicity.com/one"),
                service.connect(BankingConnectMode.CONNECT),
            )
            val connectReq =
                server.assertAuthorizedRequest("POST", "/api/banking/workspace/connect-sessions")
            val connectBody = Json.parseToJsonElement(connectReq.body.readUtf8()).jsonObject
            assertEquals(setOf("mode"), connectBody.keys)
            assertEquals("connect", connectBody.getValue("mode").jsonPrimitive.content)

            assertEquals(
                BankingConnectSessionResult(BANK_SESSION, "https://connect.finicity.com/two"),
                service.connect(BankingConnectMode.FIX, institutionLoginId = "login-7"),
            )
            val fixReq =
                server.assertAuthorizedRequest("POST", "/api/banking/workspace/connect-sessions")
            val fixBody = Json.parseToJsonElement(fixReq.body.readUtf8()).jsonObject
            assertEquals("fix", fixBody.getValue("mode").jsonPrimitive.content)
            assertEquals("login-7", fixBody.getValue("institutionLoginId").jsonPrimitive.content)
        }
    }

    @Test
    fun serviceSaveReverifiesBeforePostingAndRevokeSkipsReverification() = runTest {
        var declinedCalls = 0
        withBankingService(
            reverify = {
                declinedCalls++
                throw IllegalArgumentException("cancelled")
            },
        ) { server, service ->
            val result = runCatching {
                service.save(listOf(BANK_ACCOUNT), BankingGrantDuration.VALUE_7D, BANK_REASON)
            }
            assertEquals("cancelled", result.exceptionOrNull()?.message)
            assertEquals(1, declinedCalls)
            assertEquals(0, server.requestCount)
        }

        val cases =
            listOf(
                BankingGrantDuration.VALUE_1H to "1h",
                BankingGrantDuration.VALUE_24H to "24h",
                BankingGrantDuration.VALUE_7D to "7d",
                BankingGrantDuration.VALUE_30D to "30d",
            )
        val granted = bankingStatusFixture(granted = true)
        val revoked =
            granted.copy(grant = granted.grant!!.copy(status = BankingGrantStatus.REVOKED))
        var reverifyCalls = 0
        withBankingService(
            *(Array(cases.size) { jsonResponse(granted.toWireJson()) } +
                jsonResponse(revoked.toWireJson())),
            reverify = { reverifyCalls++ },
        ) { server, service ->
            for ((index, pair) in cases.withIndex()) {
                val (duration, wire) = pair
                assertEquals(index, server.requestCount)
                val result = service.save(listOf(BANK_ACCOUNT), duration, BANK_REASON)
                assertEquals(granted, result)
                assertEquals(index + 1, reverifyCalls)
                val recorded =
                    server.assertAuthorizedRequest("POST", "/api/banking/workspace/grant")
                val body = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
                assertEquals(
                    listOf(BANK_ACCOUNT),
                    body.getValue("accountIds").jsonArray.map { it.jsonPrimitive.content },
                )
                assertEquals(wire, body.getValue("duration").jsonPrimitive.content)
                assertEquals(BANK_REASON, body.getValue("purpose").jsonPrimitive.content)
            }

            val revokeResult = service.revoke()
            assertEquals(revoked, revokeResult)
            assertEquals(cases.size, reverifyCalls)
            val revokeReq =
                server.assertAuthorizedRequest("POST", "/api/banking/workspace/grant/revoke")
            assertEquals("{}", revokeReq.body.readUtf8())
            assertFalse(revokeResult.grant?.status == BankingGrantStatus.ACTIVE)
            assertTrue(revokeResult.grant?.status == BankingGrantStatus.REVOKED)
            assertNull(revokeResult.session)
        }
    }

    private suspend fun withBankingService(
        vararg responses: MockResponse,
        reverify: suspend () -> Unit = {},
        block: suspend (MockWebServer, CanonicalBankingActionService) -> Unit,
    ) {
        withMockApiTransport(tokens = { "test-token" }, version = "0.1.0") { server, transport ->
            responses.forEach(server::enqueue)
            block(server, CanonicalBankingActionService(transport, reverify))
        }
    }

    private fun MockWebServer.assertAuthorizedRequest(method: String, path: String) =
        requireRequest().also { recorded ->
            assertEquals(method, recorded.method)
            assertEquals(path, recorded.path)
            assertEquals("Bearer test-token", recorded.getHeader("Authorization"))
        }
}
