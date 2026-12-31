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
import org.junit.Assert.assertNull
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
            if (request.method == "GET" && url.encodedPath == "/api/connector-sync") {
                return """
                {"userId":"user","orgId":"org",
                 "accounts":{"throughSeq":1,"reset":true,"deletes":[],"upserts":[
                   {"id":"work","connectorSlug":"github","displayName":"Work","externalEmail":null,
                    "externalId":null,"externalUsername":null,"authMethod":"oauth","isDefault":true,
                    "chatAccessAllowed":true,"chatAccessExpiresAt":null,"needsReconnect":false,
                    "reconnectReason":null,"createdAt":"2026-01-01","updatedAt":"2026-01-01"},
                   {"id":"chat","connectorSlug":"slack","displayName":"Chat","externalEmail":null,
                    "externalId":null,"externalUsername":null,"authMethod":"oauth","isDefault":true,
                    "chatAccessAllowed":true,"chatAccessExpiresAt":null,"needsReconnect":false,
                    "reconnectReason":null,"createdAt":"2026-01-01","updatedAt":"2026-01-01"}]},
                 "permissions":{"throughSeq":2,"reset":true,"deletes":[],"upserts":[
                   {"id":"rule","connectorSlug":"github","permission":"repo:read","action":"allow",
                    "expiresAt":null}]}}
                """
                    .trimIndent()
                    .toJsonResponse()
            }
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
        val service: ConnectorService,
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
                                service,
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
    fun continuingFromASavedGrantRechecksRevocationWithoutRegranting() = withBatchEnv { env ->
        val id = cardId(21)
        env.service.directory.refresh("user", "org")
        env.policy.activate(id, batchReq(listOf(github)))
        val reviewed = env.policy.awaitPhase(id, Phase.Ready)
        assertEquals(emptySet<Permission>(), reviewed.permissionsNeedingChange)
        assertEquals(0, env.api.grantReads("github"))

        env.api.setGrant("github", "repo:read", "deny")
        env.policy.confirmPolicy(id, reviewed)
        val changed =
            env.policy.entries
                .first {
                    it[id]?.phase == Phase.Ready && it[id]?.needsPolicyChange == true
                }
                .getValue(id)
        assertEquals(setOf(github), changed.permissionsNeedingChange)
        assertEquals(1, env.api.grantReads("github"))
        assertEquals(emptyList<String>(), env.api.writes)
        assertEquals(emptyList<String>(), env.continuation.accepted)
    }

    @Test
    fun batchDoesNotGrantNewlyRevokedOrPartiallySaveReviewedRules() = withBatchEnv { env ->
        val id = cardId(22)
        env.service.directory.refresh("user", "org")
        env.policy.activate(id, batchReq())
        val reviewed = env.policy.awaitPhase(id, Phase.Ready)
        assertEquals(setOf(slack), reviewed.permissionsNeedingChange)

        env.api.setGrant("github", "repo:read", "deny")
        env.policy.confirmPolicy(id, reviewed)
        val changed =
            env.policy.entries
                .first {
                    it[id]?.phase == Phase.Ready &&
                        it[id]?.permissionsNeedingChange == setOf(github, slack)
                }
                .getValue(id)
        assertEquals(setOf(github, slack), changed.permissionsNeedingChange)
        assertEquals(emptyList<String>(), env.api.writes)
        assertEquals(emptyList<String>(), env.continuation.accepted)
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

        env.policy.deactivate(scopedId)
        env.api.setGrant("github", "repo:read", "deny")
        env.policy.onChatChanges(ChatChanges(connectorSlugs = setOf("github")))
        env.policy.activate(scopedId, threeGroupRequest)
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
}
