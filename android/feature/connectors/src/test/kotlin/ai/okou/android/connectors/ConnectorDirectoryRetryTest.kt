package ai.okou.android.connectors

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.DirectorySyncFailure
import ai.okou.android.api.expectFailure
import ai.okou.android.api.generated.connectors.ConnectorSyncPage
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.cache.AuthorizedSnapshotFile
import ai.okou.android.cache.WorkspaceSnapshot
import ai.okou.android.chat.ChatChanges
import ai.okou.android.requireRequest
import ai.okou.android.toJsonResponse
import ai.okou.android.withMockApiTransport
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(ExperimentalCoroutinesApi::class)
internal class ConnectorDirectoryRetryTest {
    @get:Rule val temporary = TemporaryFolder()
    private val changes = MutableSharedFlow<ChatChanges>()
    private val foreground = MutableStateFlow(true)
    private val times = CopyOnWriteArrayList<Long>()
    private val failures = Channel<Exception>(Channel.UNLIMITED)
    private val published = Channel<Unit>(Channel.UNLIMITED)
    private val checked = MutableStateFlow(0)
    private val path = "/api/connector-sync"
    private val serializer = ConnectorSyncPage.serializer()

    private fun limited() = MockResponse().setResponseCode(429).setHeader("Retry-After", "9")

    private fun success() =
        """{"userId":"user","orgId":"org",
           "accounts":{"throughSeq":2,"reset":true,"upserts":[],"deletes":[]},
           "permissions":{"throughSeq":7,"reset":true,"upserts":[],"deletes":[]}}"""
            .toJsonResponse()

    private fun checkSync(
        response: (Int) -> MockResponse,
        takeSyncDecision: suspend () -> ConnectorSyncDecision? = { null },
        check: suspend TestScope.(ConnectorDirectory, WorkspaceSnapshot, MockWebServer) -> Unit,
    ) = runTest {
        val cache =
            WorkspaceSnapshot(
                AuthorizedSnapshotFile(
                    temporary.root,
                    "connectors.json",
                    "connectors",
                    "member",
                ) {},
                StandardTestDispatcher(testScheduler),
                Mutex(),
            )
        val dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    times += testScheduler.currentTime
                    return response(times.size)
                }
            }
        withMockApiTransport(dispatcher = dispatcher) { server, transport ->
            val directory = ConnectorService(transport, {}, takeSyncDecision).directory
            directory.startSync(
                backgroundScope,
                "user",
                "org",
                cache,
                changes,
                foreground,
                authorized = {
                    // Advance virtual time only after the response has reached the observer.
                    checked.value = times.size
                    true
                },
                onFailure = { failures.trySend(it) },
                onChanged = { published.trySend(Unit) },
            )
            check(directory, cache, server)
        }
    }

    @Test
    fun coldSyncRecoversWithoutANewSignal() =
        checkSync({ if (it == 1) limited() else success() }) { directory, cache, server ->
            val snapshot = directory.requireSnapshot()
            assertEquals(7L, snapshot.permissions.throughSeq)
            assertEquals(snapshot, cache.read(serializer))
            repeat(2) { server.requireRequest("GET", path) }
            assertEquals(listOf(0L, 9_000L), times)
        }

    @Test
    fun coldDenialStopsJoinedReadersWithoutDirectRetries() =
        checkSync({ MockResponse().setResponseCode(403) }) { directory, cache, server ->
            val permissions =
                async(start = CoroutineStart.UNDISPATCHED) {
                    expectFailure<ApiFailure.Http> { directory.grants("gitlab") }
                }
            val accounts = expectFailure<ApiFailure.Http> { directory.requireSnapshot() }
            assertEquals(403, accounts.status)
            assertEquals(403, permissions.await().status)
            assertEquals(403, (failures.receive() as ApiFailure.Http).status)
            assertNull(cache.read(serializer))
            server.requireRequest("GET", path)
            assertEquals(listOf(0L), times)
        }

    @Test
    fun coldRetryRecoversBeforeAQueuedPermissionChangeEvictsWithoutRetry() =
        checkSync({
            when (it) {
                1 -> limited()
                2 -> success()
                else -> MockResponse().setResponseCode(403)
            }
        }) { directory, cache, server ->
            checked.first { it == 1 }
            changes.emit(ChatChanges(connectorPermissions = true))
            val snapshot = directory.requireSnapshot()
            published.receive()
            assertEquals(7L, snapshot.permissions.throughSeq)
            assertEquals(snapshot, cache.read(serializer))
            repeat(2) { server.requireRequest("GET", path) }
            assertEquals(403, (failures.receive() as ApiFailure.Http).status)
            server.requireRequest("GET", "$path?accountsSince=2&permissionsSince=7")
            assertEquals(listOf(0L, 9_000L, 9_000L), times)
            assertNull(directory.snapshot())
            assertNull(cache.read(serializer))
        }

    @Test
    fun exhaustedSyncReleasesAllReadersOnceAndResyncRecovers() =
        checkSync({ if (it <= 3) limited() else success() }) { directory, cache, server ->
            val permissions = async {
                expectFailure<DirectorySyncFailure> {
                    readWithBoundedRetry({ true }) { directory.grants("gitlab") }
                }
            }
            val accounts =
                expectFailure<DirectorySyncFailure> {
                    readWithBoundedRetry({ true }) { directory.requireSnapshot() }
                }
            val failure = failures.receive() as ApiFailure.Http
            assertEquals(429, failure.status)
            assertSame(failure, accounts.cause)
            assertSame(failure, permissions.await().cause)
            repeat(3) { server.requireRequest("GET", path) }
            assertEquals(listOf(0L, 9_000L, 18_000L), times)
            assertEquals(18_000L, testScheduler.currentTime)
            assertNull(cache.read(serializer))

            changes.emit(ChatChanges(resync = true))
            published.receive()
            assertEquals(2L, directory.requireSnapshot().accounts.throughSeq)
            assertEquals(directory.current, cache.read(serializer))
            assertEquals(4, server.requestCount)
        }

    @Test fun earlyReturnPreservesTheDeadline() = checkPause(1, 2, listOf(0L, 9_000L, 18_000L))

    @Test fun overdueFirstRetryResumesOnce() = checkPause(1, 11, listOf(0L, 11_000L, 20_000L))

    @Test
    fun overdueFinalRetryDoesNotRestartTheBudget() = checkPause(10, 20, listOf(0L, 9_000L, 20_000L))

    private fun checkPause(pauseAt: Long, resumeAt: Long, expected: List<Long>) =
        checkSync({ limited() }) { _, _, server ->
            val dispatched = expected.count { it < pauseAt * 1_000 }
            checked.first { it == dispatched }
            advanceTimeBy(pauseAt * 1_000 - testScheduler.currentTime)
            foreground.value = false
            advanceTimeBy((resumeAt - pauseAt) * 1_000)
            assertEquals(dispatched, server.requestCount)
            foreground.value = true
            assertEquals(429, (failures.receive() as ApiFailure.Http).status)
            runCurrent()
            assertEquals(expected, times)
            assertEquals(3, server.requestCount)
        }

    @Test
    fun pendingFrontierCannotHideTheNextPauseAndReturn() {
        val frontier = CompletableDeferred<ConnectorSyncDecision>()
        checkSync({ limited() }, { if (times.size == 1) frontier.await() else null }) { _, _, server
            ->
            checked.first { it == 1 }
            advanceTimeBy(1_000)
            foreground.value = false
            advanceTimeBy(1_000)
            foreground.value = true
            checked.first { it == 2 }
            advanceTimeBy(1_000)
            foreground.value = false
            advanceTimeBy(10_000)
            assertEquals(2, server.requestCount)
            foreground.value = true
            runCurrent()
            frontier.complete(ConnectorSyncDecision(true, true))
            assertEquals(429, (failures.receive() as ApiFailure.Http).status)
            assertEquals(listOf(0L, 9_000L, 20_000L), times)
            repeat(3) { server.requireRequest("GET", path) }
        }
    }

    @Test
    fun teardownCancelsAParkedReadWithoutPublishingFailure() =
        checkSync({ limited() }) { directory, _, server ->
            val reader = async(start = CoroutineStart.UNDISPATCHED) { directory.requireSnapshot() }
            checked.first { it == 1 }
            foreground.value = false
            advanceTimeBy(10_000)
            backgroundScope.cancel()
            foreground.value = true
            runCurrent()
            assertTrue(reader.isCancelled)
            assertEquals(1, server.requestCount)
            assertTrue(failures.tryReceive().isFailure)
        }
}
