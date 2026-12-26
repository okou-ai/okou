@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.api.ApiTransport
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.connectors.ConnectorPermissionInvalidation
import ai.okou.android.connectors.ConnectorService
import ai.okou.android.connectors.PermissionDuration as Dur
import ai.okou.android.toJsonResponse
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectorPermissionBatchRetryTest {
    private val threadId = "11111111-1111-4111-8111-111111111111"
    private val github = Permission("github", "repo:read")
    private val linear = Permission("linear", "issues:read")
    private val slack = Permission("slack", "messages:read")

    private fun cardId(n: Int) = "30000000-0000-4000-8000-%012d".format(n)

    private fun batchReq(
        permissions: List<Permission> = listOf(github, slack),
    ) =
        ConnectorConversationRequest(
            threadId,
            "Continue",
            ConnectorConversationAction.Permissions(
                permissions,
                allow = true,
                duration = Dur.Day,
                batch = permissions.size > 1,
            ),
        )

    private class TestClock(private val start: Instant, private val elapsed: () -> Long) : Clock {
        override fun now() = start + elapsed().milliseconds
    }

    private class TrackingTransportDispatcher(private val delegate: CoroutineDispatcher) :
        CoroutineDispatcher() {
        private val completedJobs = ConcurrentHashMap.newKeySet<Job>()
        private val completions = MutableStateFlow(0)
        val completed: Int
            get() = completions.value

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            delegate.dispatch(context) {
                try {
                    block.run()
                } finally {
                    val job = context[Job]
                    if (job != null && job.isCompleted && completedJobs.add(job)) {
                        completions.update { it + 1 }
                    }
                }
            }
        }

        suspend fun awaitCompletions(atLeast: Int) {
            completions.first { it >= atLeast }
        }
    }

    private data class StoredGrant(val action: String, val expiresAt: Instant?)

    private data class EndpointCounts(val catalog: Map<String, Int>, val grants: Map<String, Int>) {
        fun catalog(slug: String): Int = catalog[slug] ?: 0

        fun grants(slug: String): Int = grants[slug] ?: 0
    }

    private class BatchPermissionServer(private val clock: Clock) : Dispatcher() {
        private val catalogCounts = ConcurrentHashMap<String, AtomicInteger>()
        private val grantCounts = ConcurrentHashMap<String, AtomicInteger>()
        private val grants = ConcurrentHashMap<String, ConcurrentHashMap<String, StoredGrant>>()
        private val activeReads = AtomicInteger()
        val maxConcurrentReads = AtomicInteger()
        val writes = CopyOnWriteArrayList<String>()

        @Volatile var onCatalog: ((slug: String, attempt: Int) -> MockResponse?)? = null
        @Volatile var onGrants: ((slug: String, attempt: Int) -> MockResponse?)? = null
        @Volatile var onWrite: ((slug: String) -> MockResponse?)? = null

        fun catalogReads(slug: String): Int = catalogCounts[slug]?.get() ?: 0

        fun grantReads(slug: String): Int = grantCounts[slug]?.get() ?: 0

        fun assertReads(slug: String, expected: Int, before: EndpointCounts? = null) {
            assertEquals(
                "$slug catalog",
                expected,
                catalogReads(slug) - (before?.catalog(slug) ?: 0),
            )
            assertEquals("$slug grants", expected, grantReads(slug) - (before?.grants(slug) ?: 0))
        }

        fun assertBatchReads(
            github: Int,
            slack: Int,
            linear: Int? = null,
            before: EndpointCounts? = null,
        ) {
            assertReads("github", github, before)
            if (linear != null) assertReads("linear", linear, before)
            assertReads("slack", slack, before)
        }

        fun snapshot(): EndpointCounts =
            EndpointCounts(
                catalog = catalogCounts.mapValues { it.value.get() },
                grants = grantCounts.mapValues { it.value.get() },
            )

        fun setGrant(
            slug: String,
            permission: String,
            action: String?,
            expiresAt: Instant? = null,
        ) {
            val map = grants.computeIfAbsent(slug) { ConcurrentHashMap() }
            if (action == null) map.remove(permission)
            else map[permission] = StoredGrant(action, expiresAt)
        }

        override fun dispatch(request: RecordedRequest): MockResponse {
            val url = checkNotNull(request.requestUrl)
            val parts = url.pathSegments
            if (
                request.method == "GET" &&
                    parts.size == 4 &&
                    parts[0] == "api" &&
                    parts[1] == "connector-catalog" &&
                    parts[3] == "permissions"
            ) {
                val slug = parts[2]
                val attempt =
                    catalogCounts.computeIfAbsent(slug) { AtomicInteger() }.incrementAndGet()
                return trackRead { onCatalog?.invoke(slug, attempt) ?: catalogResponse(slug) }
            }
            if (request.method == "GET" && url.encodedPath == "/api/connector-permissions") {
                val slug = checkNotNull(url.queryParameter("connectorSlug"))
                val attempt =
                    grantCounts.computeIfAbsent(slug) { AtomicInteger() }.incrementAndGet()
                return trackRead { onGrants?.invoke(slug, attempt) ?: grantsResponse(slug) }
            }
            if (request.method == "PUT" && url.encodedPath == "/api/connector-permissions") {
                val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                val slug =
                    checkNotNull(
                        body
                            .getValue("target")
                            .jsonObject["connectorSlug"]
                            ?.jsonPrimitive
                            ?.contentOrNull,
                    )
                writes += slug
                onWrite?.invoke(slug)?.let {
                    return it
                }
                val now = clock.now()
                for (item in body.getValue("grants").jsonArray) {
                    val rule = item.jsonObject
                    val permission = rule.getValue("permission").jsonPrimitive.content
                    val action = rule.getValue("action").jsonPrimitive.content
                    val expiresAt =
                        when (rule["expiresIn"]?.jsonPrimitive?.contentOrNull) {
                            "1h" -> now + 1.hours
                            "24h" -> now + 24.hours
                            "7d" -> now + 168.hours
                            else -> null
                        }
                    setGrant(slug, permission, action, expiresAt)
                }
                return grantsResponse(slug)
            }
            return MockResponse().setResponseCode(404)
        }

        private inline fun trackRead(block: () -> MockResponse): MockResponse {
            val current = activeReads.incrementAndGet()
            maxConcurrentReads.accumulateAndGet(current, ::maxOf)
            return try {
                block()
            } finally {
                activeReads.decrementAndGet()
            }
        }

        private fun catalogResponse(slug: String): MockResponse {
            val permission =
                when (slug) {
                    "github" -> "repo:read"
                    "linear" -> "issues:read"
                    "slack" -> "messages:read"
                    else -> "items:read"
                }
            return """{"permissions":{"connectorSlug":"$slug","label":"$slug","icon":{"url":"https://example.test/$slug.svg","invertInDarkMode":false},"permissionCount":1,"permissions":[{"name":"$permission","description":"Permission $permission"}],"categories":null,"defaultPolicy":{"permissionDefault":"ask","unknownPolicy":"deny"}}}"""
                .toJsonResponse()
        }

        fun grantsResponse(slug: String): MockResponse {
            val now = clock.now()
            val stored = grants[slug].orEmpty()
            val active =
                stored.entries
                    .filter { (_, grant) -> grant.expiresAt == null || grant.expiresAt > now }
                    .map { (permission, grant) ->
                        buildJsonObject {
                            put("permission", permission)
                            put("action", grant.action)
                            put("expiresAt", grant.expiresAt?.toString())
                        }
                    }
            val payload = buildJsonObject {
                put(
                    "target",
                    buildJsonObject {
                        put("kind", JsonPrimitive("builtin"))
                        put("connectorSlug", JsonPrimitive(slug))
                    },
                )
                put("grants", JsonArray(active))
            }
            return payload.toString().toJsonResponse()
        }
    }

    private class BatchEnv(
        val api: BatchPermissionServer,
        val transportDispatcher: TrackingTransportDispatcher,
        val continuation: ConnectorTestContinuation,
        val invalidations: MutableSharedFlow<ConnectorPermissionInvalidation>,
        val policy: ConnectorPolicyApprovalStore,
        val clock: TestClock,
    )

    private fun withBatchEnv(
        block: suspend TestScope.(BatchEnv) -> Unit,
    ) =
        runTest(timeout = 10.seconds) {
            val clock =
                TestClock(Instant.parse("2026-12-25T10:00:00Z")) { testScheduler.currentTime }
            val api = BatchPermissionServer(clock)
            val transportDispatcher =
                TrackingTransportDispatcher(StandardTestDispatcher(testScheduler))
            val continuation = ConnectorTestContinuation()
            val invalidations =
                MutableSharedFlow<ConnectorPermissionInvalidation>(extraBufferCapacity = 4)
            MockWebServer().use { server ->
                server.dispatcher = api
                server.start()
                ApiTransport(
                        origin = server.url("/"),
                        tokens = WorkspaceTokenProvider { "token" },
                        version = "1.0.0",
                        dispatcher = transportDispatcher,
                        allowLoopbackCleartext = true,
                    )
                    .use { transport ->
                        val service = ConnectorService(transport) {}
                        val policy =
                            ConnectorPolicyApprovalStore(
                                service = service,
                                continuation = continuation,
                                onAccepted = {},
                                onSessionFailure = { throw it },
                                scope = backgroundScope,
                                clock = clock,
                                permissionInvalidations = invalidations,
                            )
                        block(
                            BatchEnv(
                                api,
                                transportDispatcher,
                                continuation,
                                invalidations,
                                policy,
                                clock,
                            ),
                        )
                    }
            }
        }

    private fun TestScope.advanceAndRun(millis: Long) {
        advanceTimeBy(millis)
        runCurrent()
    }

    private fun statusResponse(code: Int, retryAfterSeconds: Long? = null): MockResponse =
        MockResponse().setResponseCode(code).apply {
            retryAfterSeconds?.let { setHeader("Retry-After", it) }
        }

    private fun retryImmediately() = statusResponse(503, retryAfterSeconds = 0)

    private suspend fun ConnectorPolicyApprovalStore.awaitPhase(id: String, phase: Phase) =
        entries.first { it[id]?.phase == phase }.getValue(id)

    private suspend fun TestScope.holdSlack(
        env: BatchEnv,
        slackResponse: MockResponse,
        completedGroups: List<String> = listOf("github"),
        after: EndpointCounts? = null,
        whileHeld: () -> Unit = {},
        trigger: suspend () -> Unit,
    ) {
        val before = env.transportDispatcher.completed
        val seenGroups = completedGroups.associateWith { CompletableDeferred<Unit>() }
        val slackArrived = CompletableDeferred<Unit>()
        val releaseSlack = CountDownLatch(1)
        val previousGrants = env.api.onGrants
        env.api.onGrants = { slug, attempt ->
            seenGroups[slug]?.complete(Unit)
            if (slug == "slack" && attempt == (after?.grants("slack") ?: 0) + 1) {
                slackArrived.complete(Unit)
                if (!releaseSlack.await(5, TimeUnit.SECONDS)) {
                    MockResponse().setResponseCode(504)
                } else {
                    slackResponse
                }
            } else {
                previousGrants?.invoke(slug, attempt)
            }
        }
        try {
            trigger()
            for (signal in seenGroups.values) signal.await()
            slackArrived.await()
            // Each completed group finishes catalog + grants (2 requests);
            // slack finishes catalog (1 request) before blocking in grants on releaseSlack.
            env.transportDispatcher.awaitCompletions(before + completedGroups.size * 2 + 1)
            runCurrent()
            whileHeld()
        } finally {
            env.api.onGrants = previousGrants
            releaseSlack.countDown()
        }
        env.transportDispatcher.awaitCompletions(before + completedGroups.size * 2 + 2)
        runCurrent()
    }

    @Test
    fun lateTransientFailureOnSecondGroupDoesNotRereadCompletedFirstGroup() = withBatchEnv { env ->
        val id = cardId(1)
        val request = batchReq()
        env.api.onGrants = { slug, attempt ->
            if (slug == "slack" && attempt == 2) retryImmediately() else null
        }

        holdSlack(
            env,
            retryImmediately(),
            trigger = { env.policy.activate(id, request) },
            whileHeld = {
                val reading = env.policy.entries.value.getValue(id)
                assertEquals(Phase.Reading, reading.phase)
                assertNull(reading.review)
                env.policy.confirmPolicy(id, reading)
            },
        )

        val ready = env.policy.awaitPhase(id, Phase.Ready)
        assertEquals(listOf(github, slack), ready.permissions.map { it.permission })
        assertEquals(setOf(github, slack), ready.permissionsNeedingChange)
        assertTrue(env.api.writes.isEmpty())
        assertTrue(env.continuation.accepted.isEmpty())

        env.api.assertBatchReads(github = 1, slack = 3)
    }

    @Test
    fun repeated503sExhaustSingleBoundedRetryBudgetAndHonorRetryAfter() = withBatchEnv { env ->
        val id = cardId(2)
        val request = batchReq()
        val slackAttempt2Arrived = CompletableDeferred<Unit>()
        val slackAttempt3Arrived = CompletableDeferred<Unit>()
        env.api.onGrants = { slug, attempt ->
            if (slug == "slack") {
                when (attempt) {
                    2 -> slackAttempt2Arrived.complete(Unit)
                    3 -> slackAttempt3Arrived.complete(Unit)
                }
                statusResponse(503)
            } else null
        }

        holdSlack(env, statusResponse(503, retryAfterSeconds = 5)) {
            env.policy.activate(id, request)
        }

        assertEquals(Phase.Reading, env.policy.entries.value[id]?.phase)
        assertNull(env.policy.entries.value[id]?.review)

        // Retry-After: 5s governs the first retry delay.
        advanceAndRun(4_999)
        assertEquals(1, env.api.grantReads("slack"))

        val beforeAttempt2 = env.transportDispatcher.completed
        advanceAndRun(1)
        slackAttempt2Arrived.await()
        // Attempt 2 retries only slack: catalog + grants (2 requests).
        env.transportDispatcher.awaitCompletions(beforeAttempt2 + 2)
        runCurrent()
        assertEquals(Phase.Reading, env.policy.entries.value[id]?.phase)
        assertNull(env.policy.entries.value[id]?.review)
        env.api.assertBatchReads(github = 1, slack = 2)

        // Second retry uses default 3s backoff when Retry-After is absent.
        advanceAndRun(2_999)
        assertEquals(2, env.api.grantReads("slack"))

        advanceAndRun(1)
        slackAttempt3Arrived.await()
        val failed = env.policy.awaitPhase(id, Phase.ReadFailed)
        assertNull(failed.review)
        env.policy.confirmPolicy(id, failed)
        runCurrent()

        env.api.assertBatchReads(github = 1, slack = 3)
        assertTrue(env.api.writes.isEmpty())
        assertTrue(env.continuation.accepted.isEmpty())
    }

    @Test
    fun terminal404MakesBatchUnavailableWithoutRetrying() = withBatchEnv { env ->
        val immediateId = cardId(3)
        holdSlack(env, statusResponse(404)) { env.policy.activate(immediateId, batchReq()) }
        val immediate = env.policy.awaitPhase(immediateId, Phase.Unavailable)
        assertNull(immediate.review)
        assertNull(immediate.chosenDuration)
        env.api.assertBatchReads(github = 1, slack = 1)
        env.policy.deactivate(immediateId)
        runCurrent()

        // Transient 503 followed by terminal 404 stops without consuming the remaining retry.
        val retry404Id = cardId(4)
        val before = env.api.snapshot()
        env.api.onGrants = { slug, attempt ->
            if (slug == "slack" && attempt == before.grants("slack") + 2) statusResponse(404)
            else null
        }
        holdSlack(env, retryImmediately(), after = before) {
            env.policy.activate(retry404Id, batchReq())
        }
        val retry404 = env.policy.awaitPhase(retry404Id, Phase.Unavailable)
        assertNull(retry404.review)
        env.api.assertBatchReads(github = 1, slack = 2, before = before)
    }

    @Test
    fun deactivatingDuringBackoffCancelsRetryAndNextOperationReadsFresh() = withBatchEnv { env ->
        val id = cardId(5)
        val request = batchReq()
        env.api.setGrant("github", "repo:read", "allow")

        holdSlack(env, statusResponse(503)) { env.policy.activate(id, request) }
        assertEquals(Phase.Reading, env.policy.entries.value[id]?.phase)

        env.policy.deactivate(id)
        runCurrent()
        assertNull(env.policy.entries.value[id])

        // Cancelled read does not retry even after backoff elapses.
        advanceAndRun(10_000)
        env.api.assertBatchReads(github = 1, slack = 1)

        // Revoke github without notification; a fresh operation must not reuse cancelled state.
        env.api.setGrant("github", "repo:read", "deny")
        env.policy.activate(id, request)
        val ready = env.policy.awaitPhase(id, Phase.Ready)
        assertEquals(setOf(github, slack), ready.permissionsNeedingChange)
        assertEquals(false, ready.permissions.single { it.permission == github }.allowed)
        env.api.assertBatchReads(github = 2, slack = 2)
    }

    @Test
    fun grantRevocationDuringBackoffRevalidatesAffectedGroups() = withBatchEnv { env ->
        // Slug-scoped invalidation revalidates github while preserving unaffected linear.
        val scopedId = cardId(6)
        val threeGroupRequest = batchReq(listOf(github, linear, slack))
        env.api.setGrant("github", "repo:read", "allow")
        env.api.setGrant("linear", "issues:read", "allow")

        holdSlack(
            env,
            statusResponse(503, retryAfterSeconds = 5),
            completedGroups = listOf("github", "linear"),
        ) {
            env.policy.activate(scopedId, threeGroupRequest)
        }

        env.api.setGrant("github", "repo:read", "deny")
        env.policy.onChatChanges(ChatChanges(connectorSlugs = setOf("github")))
        runCurrent()

        advanceAndRun(4_999)
        assertEquals(1, env.api.grantReads("slack"))

        advanceAndRun(1)
        val scopedReady = env.policy.awaitPhase(scopedId, Phase.Ready)
        assertEquals(setOf(github, slack), scopedReady.permissionsNeedingChange)
        assertEquals(false, scopedReady.permissions.single { it.permission == github }.allowed)
        assertEquals(true, scopedReady.permissions.single { it.permission == linear }.allowed)
        env.api.assertBatchReads(github = 2, slack = 2, linear = 1)
        env.policy.deactivate(scopedId)
        runCurrent()

        // Broad permission invalidation during backoff revalidates all completed groups.
        val broadId = cardId(7)
        val beforeBroad = env.api.snapshot()
        env.api.setGrant("github", "repo:read", "allow")
        env.api.setGrant("linear", "issues:read", "allow")
        holdSlack(
            env,
            statusResponse(503, retryAfterSeconds = 5),
            completedGroups = listOf("github", "linear"),
            after = beforeBroad,
        ) {
            env.policy.activate(broadId, threeGroupRequest)
        }

        env.api.setGrant("github", "repo:read", "deny")
        env.api.setGrant("linear", "issues:read", "deny")
        env.invalidations.emit(ConnectorPermissionInvalidation.EditorSaved)
        runCurrent()

        advanceAndRun(5_000)
        val broadReady = env.policy.awaitPhase(broadId, Phase.Ready)
        assertEquals(setOf(github, linear, slack), broadReady.permissionsNeedingChange)
        env.api.assertBatchReads(github = 2, slack = 2, linear = 2, before = beforeBroad)
    }

    @Test
    fun timedGrantExpiringDuringBackoffRevalidatesWithoutNotification() = withBatchEnv { env ->
        val expiredId = cardId(8)
        val start = env.clock.now()
        env.api.setGrant("github", "repo:read", "allow", expiresAt = start + 1.seconds)
        env.api.setGrant("slack", "messages:read", "allow", expiresAt = null)

        holdSlack(env, statusResponse(503)) { env.policy.activate(expiredId, batchReq()) }

        advanceAndRun(2_999)
        assertEquals(1, env.api.grantReads("slack"))

        // Clock is now past start + 1s expiry; retry must revalidate github without a notification.
        advanceAndRun(1)
        val expiredReady = env.policy.awaitPhase(expiredId, Phase.Ready)
        assertEquals(setOf(github), expiredReady.permissionsNeedingChange)
        assertNull(expiredReady.permissions.single { it.permission == github }.grant)
        env.api.assertBatchReads(github = 2, slack = 2)
        env.policy.deactivate(expiredId)
        runCurrent()

        // If the expired grant was renewed on the server before retry, revalidation observes it.
        val renewedId = cardId(9)
        val beforeRenewed = env.api.snapshot()
        val now2 = env.clock.now()
        val renewedExpiry = now2 + 1.hours
        env.api.setGrant("github", "repo:read", "allow", expiresAt = now2 + 1.seconds)
        holdSlack(env, statusResponse(503), after = beforeRenewed) {
            env.policy.activate(renewedId, batchReq())
        }
        env.api.setGrant("github", "repo:read", "allow", expiresAt = renewedExpiry)

        advanceAndRun(3_000)
        val renewedReady = env.policy.awaitPhase(renewedId, Phase.Ready)
        assertFalse(renewedReady.needsPolicyChange)
        assertEquals(
            renewedExpiry,
            renewedReady.permissions.single { it.permission == github }.grant?.expiresAt,
        )
        env.api.assertBatchReads(github = 2, slack = 2, before = beforeRenewed)
    }

    @Test
    fun concurrencyLimitOfFourIsPreservedAcrossLargeBatchRetry() = withBatchEnv { env ->
        val id = cardId(10)
        val completedSlugs = (0..4).map { "svc-$it" }
        val permissions = completedSlugs.map { Permission(it, "items:read") } + slack
        val releaseFirstFour = CountDownLatch(1)
        val firstFourCount = AtomicInteger()
        val allFourInFlight = CompletableDeferred<Unit>()
        env.api.onCatalog = { _, _ ->
            val index = firstFourCount.incrementAndGet()
            if (index <= 4) {
                if (index == 4) allFourInFlight.complete(Unit)
                if (!releaseFirstFour.await(5, TimeUnit.SECONDS)) {
                    MockResponse().setResponseCode(504)
                } else null
            } else null
        }

        try {
            holdSlack(env, retryImmediately(), completedSlugs) {
                env.policy.activate(id, batchReq(permissions))
                allFourInFlight.await()
                assertEquals(4, env.api.maxConcurrentReads.get())
                releaseFirstFour.countDown()
            }
        } finally {
            releaseFirstFour.countDown()
        }

        val ready = env.policy.awaitPhase(id, Phase.Ready)
        assertEquals(permissions, ready.permissions.map { it.permission })
        assertEquals(4, env.api.maxConcurrentReads.get())
        for (slug in completedSlugs) {
            env.api.assertReads(slug, 1)
        }
        env.api.assertReads("slack", 2)
    }

    @Test
    fun partialWriteRecheckAndRetryFollowupStartFreshAndReuseOnRetry() = withBatchEnv { env ->
        val id = cardId(11)
        val request = batchReq()
        env.policy.activate(id, request)
        val ready = env.policy.awaitPhase(id, Phase.Ready)
        env.api.assertBatchReads(github = 1, slack = 1)

        // First confirm writes github, fails slack write, and locks selectedDuration.
        env.api.onWrite = { slug -> if (slug == "slack") statusResponse(503) else null }
        env.continuation.rejectSend = true
        env.policy.confirmPolicy(id, ready, Dur.Day)
        val applyFailed = env.policy.awaitPhase(id, Phase.ApplyFailed)
        runCurrent()
        assertEquals(Dur.Day, applyFailed.selectedDuration)
        assertEquals(listOf("github", "slack"), env.api.writes.toList())

        // Partial-write recovery recheck starts fresh (reads github again) and avoids replaying
        // github when slack hits a late 503 during the recheck itself.
        env.api.onWrite = null
        val beforeRecheck = env.api.snapshot()
        holdSlack(env, retryImmediately(), after = beforeRecheck) {
            env.policy.confirmPolicy(id, applyFailed)
        }
        val followupFailed =
            env.policy.entries.first { it[id]?.followup == FollowupState.Failed }.getValue(id)
        runCurrent()
        assertEquals(Phase.Applied, followupFailed.phase)
        env.api.assertBatchReads(github = 1, slack = 2, before = beforeRecheck)
        assertEquals(listOf("github", "slack", "slack"), env.api.writes.toList())

        // Follow-up retry also starts fresh and avoids replaying github on its own late 503.
        env.continuation.rejectSend = false
        val beforeFollowup = env.api.snapshot()
        holdSlack(env, retryImmediately(), after = beforeFollowup) {
            env.policy.retryFollowup(id)
        }
        val sent = env.policy.entries.first { it[id]?.followup == FollowupState.Sent }.getValue(id)
        assertEquals(Phase.Applied, sent.phase)
        env.api.assertBatchReads(github = 1, slack = 2, before = beforeFollowup)
        assertEquals(listOf("github", "slack", "slack"), env.api.writes.toList())
        assertEquals(listOf(id), env.continuation.accepted)
    }

    @Test
    fun deniedPartialSaveRecheckDropsTheLockedDurationAndPendingRefresh() = withBatchEnv { env ->
        val id = cardId(13)
        env.policy.activate(id, batchReq())
        val _ = env.policy.awaitPhase(id, Phase.Ready)
        env.api.onWrite = { slug -> if (slug == "slack") statusResponse(503) else null }
        env.policy.selectDuration(id, Dur.Week)
        env.policy.confirmPolicy(id, env.policy.entries.value.getValue(id))
        val failed = env.policy.awaitPhase(id, Phase.ApplyFailed)
        assertEquals(Dur.Week, failed.selectedDuration)
        assertEquals(Dur.Week, failed.chosenDuration)

        val before = env.api.snapshot()
        holdSlack(
            env,
            statusResponse(403),
            after = before,
            whileHeld = { env.policy.onChatChanges(ChatChanges(resync = true)) },
        ) {
            env.policy.confirmPolicy(id, failed)
        }
        val denied = env.policy.awaitPhase(id, Phase.Unavailable)
        assertNull(denied.review)
        assertNull(denied.selectedDuration)
        assertNull(denied.chosenDuration)
        env.api.assertBatchReads(github = 1, slack = 1, before = before)
        assertEquals(listOf("github", "slack"), env.api.writes.toList())
    }

    @Test
    fun midAttemptInvalidationRejectsStaleInFlightGroupCompletionOnRetry() = withBatchEnv { env ->
        val id = cardId(12)
        val request = batchReq(listOf(github, linear, slack))
        env.api.setGrant("github", "repo:read", "allow")
        env.api.setGrant("linear", "issues:read", "allow")

        val linearSeen = CompletableDeferred<Unit>()
        val githubArrived = CompletableDeferred<Unit>()
        val releaseGithub = CountDownLatch(1)
        val slackArrived = CompletableDeferred<Unit>()
        val releaseSlack = CountDownLatch(1)
        env.api.onGrants = { slug, attempt ->
            when {
                slug == "linear" -> {
                    linearSeen.complete(Unit)
                    null
                }
                slug == "github" && attempt == 1 -> {
                    val staleAllow = env.api.grantsResponse(slug)
                    githubArrived.complete(Unit)
                    if (!releaseGithub.await(5, TimeUnit.SECONDS)) {
                        MockResponse().setResponseCode(504)
                    } else {
                        staleAllow
                    }
                }
                slug == "slack" && attempt == 1 -> {
                    slackArrived.complete(Unit)
                    if (!releaseSlack.await(5, TimeUnit.SECONDS)) {
                        MockResponse().setResponseCode(504)
                    } else {
                        retryImmediately()
                    }
                }
                else -> null
            }
        }
        try {
            env.policy.activate(id, request)
            linearSeen.await()
            githubArrived.await()
            slackArrived.await()
            // linear finishes catalog + grants (2); github and slack finish catalog (1 each) and
            // block in grants.
            env.transportDispatcher.awaitCompletions(4)
            runCurrent()

            // Revoke github while its attempt-1 grants call is still in flight.
            env.api.setGrant("github", "repo:read", "deny")
            env.policy.onChatChanges(ChatChanges(connectorSlugs = setOf("github")))
            runCurrent()

            // Let github finish its stale allow response before slack fails with 503.
            releaseGithub.countDown()
            env.transportDispatcher.awaitCompletions(5)
            runCurrent()
        } finally {
            env.api.onGrants = null
            releaseGithub.countDown()
            releaseSlack.countDown()
        }

        val ready = env.policy.awaitPhase(id, Phase.Ready)
        assertEquals(setOf(github, slack), ready.permissionsNeedingChange)
        assertEquals(false, ready.permissions.single { it.permission == github }.allowed)
        assertEquals(true, ready.permissions.single { it.permission == linear }.allowed)
        env.api.assertBatchReads(github = 2, slack = 2, linear = 1)
    }
}
