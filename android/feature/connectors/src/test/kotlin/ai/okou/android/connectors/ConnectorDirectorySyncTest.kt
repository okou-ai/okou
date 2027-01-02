package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.SuspendGate
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.expectFailure
import ai.okou.android.api.generated.connectors.ConnectorSyncPage
import ai.okou.android.api.generated.connectors.ConnectorSyncPageAccounts
import ai.okou.android.api.generated.connectors.ConnectorSyncPagePermissions
import ai.okou.android.api.httpError
import ai.okou.android.cache.AuthorizedSnapshotFile
import ai.okou.android.cache.WorkspaceSnapshot
import ai.okou.android.chat.ChatChanges
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
internal class ConnectorDirectorySyncTest {
    @get:Rule val temporary = TemporaryFolder()
    private val serializer = ConnectorSyncPage.serializer()
    private val initial =
        ConnectorSyncPage(
            "user",
            "org",
            ConnectorSyncPageAccounts(2, true, emptyList(), emptyList()),
            ConnectorSyncPagePermissions(7, true, emptyList(), emptyList()),
        )
    private val changes = MutableSharedFlow<ChatChanges>()
    private val current = ConnectorSyncDecision(accountsCurrent = true, permissionsCurrent = true)
    private val foreground = MutableStateFlow(true)
    private var authorized = true
    private val failures = mutableListOf<Exception>()
    private val reads = mutableListOf<Pair<Long?, Long?>>()
    private val published = mutableListOf<ConnectorSyncPage?>()

    private fun TestScope.cache(directory: File = temporary.newFolder(), lock: Mutex = Mutex()) =
        WorkspaceSnapshot(
            AuthorizedSnapshotFile(directory, "connectors.json", "connectors", "member") {},
            StandardTestDispatcher(testScheduler),
            lock,
        )

    private fun TestScope.start(
        cache: WorkspaceSnapshot,
        takeSyncDecision: suspend () -> ConnectorSyncDecision? = { null },
        read: suspend () -> ConnectorSyncPage,
    ): ConnectorDirectory {
        val directory =
            ConnectorDirectory(takeSyncDecision) { accounts, permissions ->
                reads += accounts to permissions
                read()
            }
        directory.startSync(
            backgroundScope,
            "user",
            "org",
            cache,
            changes,
            foreground,
            authorized = { authorized },
            onFailure = { failures += it },
            onChanged = { published += directory.current },
        )
        return directory
    }

    @Test
    fun onlyACurrentPairSkipsOneRefreshOfTheRestoredDirectory() = runTest {
        val cache = cache()
        cache.write(serializer, initial)
        val decisions =
            listOf(
                    current,
                    null,
                    current.copy(permissionsCurrent = false),
                    current.copy(accountsCurrent = false),
                )
                .iterator()
        val directory =
            start(cache, { decisions.next() }) {
                initial.copy(permissions = initial.permissions.copy(throughSeq = 7L + reads.size))
            }
        runCurrent()
        assertEquals(initial, directory.snapshot())
        assertTrue(reads.isEmpty())

        repeat(3) {
            changes.emit(ChatChanges(connectorPermissions = true))
            runCurrent()
        }
        assertEquals(listOf(2L to 7L, 2L to 8L, 2L to 9L), reads)
        assertEquals(10L, directory.snapshot()?.permissions?.throughSeq)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun eachPermissionBurstDuringSyncRequestsOneMoreDelta() = runTest {
        val cache = cache()
        val updates = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 16)
        ConnectorApiFixture(transportDispatcher = StandardTestDispatcher(testScheduler)).use { api
            ->
            val directory = api.service.directory
            val installed = Channel<Unit>(Channel.UNLIMITED)
            val gates = List(3) { SuspendGate() }
            // Hold each read on the test dispatcher so an extra request is visible before HTTP.
            var attempts = 0
            api.onToken = { gates[attempts++].hold() }
            directory.startSync(
                backgroundScope,
                api.syncUserId,
                api.syncOrgId,
                cache,
                updates,
                foreground,
                authorized = { true },
                onFailure = { throw it },
                onChanged = { installed.trySend(Unit) },
            )
            for ((index, gate) in gates.withIndex()) {
                gate.started.await()
                if (index < 2) {
                    repeat(3) {
                        updates.emit(ChatChanges(connectorPermissions = true))
                        runCurrent()
                    }
                }
                if (index == 1) api.setFirewallGrant(CONNECTOR_CALENDAR, "read", "allow")
                if (index == 2) api.setFirewallGrant(CONNECTOR_CALENDAR, "read", "deny")
                gate.release.complete(Unit)
                installed.receive()
            }
            runCurrent()
            assertEquals(3, attempts)
            assertEquals(listOf(null to null, "3" to "0", "3" to "1"), api.syncReads)
            assertFalse(directory.grants(CONNECTOR_CALENDAR).getValue("read").allowed)
            assertEquals(directory.current, cache.read(serializer))
        }
    }

    @Test
    fun permissionChangeAfterResyncStillReadsTheDelta() = runTest {
        val cache = cache()
        cache.write(serializer, initial)
        val active = CompletableDeferred<ConnectorSyncPage>()
        val updated = initial.copy(permissions = initial.permissions.copy(throughSeq = 8))
        var decision: ConnectorSyncDecision? = null
        val directory =
            start(cache, { decision.also { decision = null } }) {
                if (reads.size == 1) active.await() else updated
            }
        runCurrent()
        assertEquals(listOf(2L to 7L), reads)
        changes.emit(ChatChanges(resync = true))
        runCurrent()
        decision = current
        changes.emit(ChatChanges(connectorPermissions = true))
        runCurrent()
        active.complete(initial)
        runCurrent()

        assertNull(decision)
        assertEquals(listOf(2L to 7L, 2L to 7L), reads)
        assertEquals(updated, directory.snapshot())
        assertEquals(updated, cache.read(serializer))
        assertTrue(failures.isEmpty())
    }

    @Test
    fun denialWhileWaitingForACurrentPairRequiresAFreshRead() = runTest {
        val cache = cache()
        cache.write(serializer, initial)
        val decision = CompletableDeferred<ConnectorSyncDecision>()
        val fresh = CompletableDeferred<ConnectorSyncPage>()
        val directory = start(cache, { decision.await() }) { fresh.await() }
        runCurrent()
        assertEquals(initial, directory.snapshot())
        assertTrue(reads.isEmpty())

        directory.rejectAccounts()
        runCurrent()
        decision.complete(current)
        runCurrent()
        assertEquals(listOf(2L to 7L), reads)
        assertNull(directory.snapshot())
        assertNull(cache.read(serializer))

        fresh.complete(initial)
        runCurrent()
        assertEquals(initial, directory.snapshot())
        assertEquals(initial, cache.read(serializer))
        assertTrue(failures.isEmpty())
    }

    @Test
    fun restoresBeforeForegroundAndReplaysOnlyTheReadAfterAWrite() = runTest {
        val cache = cache()
        cache.write(serializer, initial)
        foreground.value = false
        val stale = CompletableDeferred<ConnectorSyncPage>()
        val followUp = CompletableDeferred<ConnectorSyncPage>()
        val directory =
            start(cache, { if (reads.isEmpty()) null else current }) {
                if (reads.size == 1) stale.await() else followUp.await()
            }
        val opening = async(start = CoroutineStart.UNDISPATCHED) { directory.snapshot() }
        assertFalse(opening.isCompleted)
        runCurrent()
        assertEquals(initial, opening.await())
        changes.emit(ChatChanges(connectorAccountAccess = true))
        runCurrent()
        assertTrue(reads.isEmpty())

        foreground.value = true
        runCurrent()
        assertEquals(listOf(2L to 7L), reads)
        directory.invalidate()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { directory.snapshot() }
        stale.complete(initial.copy(accounts = initial.accounts.copy(throughSeq = 3)))
        runCurrent()
        assertEquals(listOf(2L to 7L, 2L to 7L), reads)
        assertFalse(waiting.isCompleted)
        assertEquals(listOf(initial), published)
        assertEquals(initial, cache.read(serializer))

        followUp.complete(
            initial.copy(
                accounts = initial.accounts.copy(reset = false),
                permissions = initial.permissions.copy(throughSeq = 8, reset = false),
            ),
        )
        runCurrent()
        val confirmed = initial.copy(permissions = initial.permissions.copy(throughSeq = 8))
        assertEquals(confirmed, waiting.await())
        assertEquals(confirmed, cache.read(serializer))
        assertTrue(failures.isEmpty())
    }

    @Test
    fun incompleteOrForeignCheckpointsWaitForAFullRead() = runTest {
        foreground.value = false
        val invalid =
            listOf(
                initial.copy(userId = "other"),
                initial.copy(orgId = "other"),
                initial.copy(accounts = initial.accounts.copy(reset = false)),
                initial.copy(permissions = initial.permissions.copy(reset = false)),
            )
        val waiting = invalid.map { page ->
            val cache = cache()
            cache.write(serializer, page)
            val directory = start(cache, { current }) { initial }
            async(start = CoroutineStart.UNDISPATCHED) { directory.snapshot() }
        }
        runCurrent()
        assertTrue(waiting.none { it.isCompleted })
        assertTrue(published.isEmpty())
        foreground.value = true
        runCurrent()
        assertEquals(invalid.map { null to null }, reads)
        assertEquals(invalid.map { initial }, waiting.awaitAll())
    }

    @Test
    fun accountDenialEvictsBeforeAnOlderSyncReturnsAndWaitsForAFreshCheckpoint() = runTest {
        val cache = cache()
        cache.write(serializer, initial)
        val old = CompletableDeferred<ConnectorSyncPage>()
        val next = initial.copy(accounts = initial.accounts.copy(throughSeq = 3))
        val directory = start(cache) { if (reads.size == 1) old.await() else next }
        runCurrent()
        assertEquals(initial, directory.snapshot())
        directory.rejectAccounts()
        runCurrent()
        assertNull(directory.snapshot())
        assertNull(cache.read(serializer))

        old.complete(next)
        runCurrent()
        assertNull(directory.snapshot())
        assertNull(cache.read(serializer))
        assertEquals(listOf(initial, null), published)

        changes.emit(ChatChanges(resync = true))
        runCurrent()
        assertEquals(listOf(2L to 7L, 3L to 7L), reads)
        assertEquals(next, directory.snapshot())
        assertEquals(next, cache.read(serializer))
        assertTrue(failures.isEmpty())
    }

    @Test fun unauthorizedEvictsAndReportsSessionFailure() = checkEviction(401)

    @Test fun forbiddenEvictsAndReportsAccessFailure() = checkEviction(403)

    @Test fun missingDirectoryEvictsWithoutReportingSessionFailure() = checkEviction(404)

    private fun checkEviction(status: Int) = runTest {
        val cache = cache()
        cache.write(serializer, initial)
        foreground.value = false
        val denial = httpError(status)
        val directory =
            start(cache) {
                if (reads.size == 1) throw denial
                initial
            }
        runCurrent()
        directory.invalidate()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { directory.snapshot() }
        assertFalse(waiting.isCompleted)
        runCurrent()
        foreground.value = true
        runCurrent()
        assertNull(waiting.await())
        assertEquals(listOf(initial, null), published)
        assertNull(cache.read(serializer))
        assertEquals(if (status == 404) emptyList() else listOf(denial), failures)

        changes.emit(ChatChanges(connectorPermissions = true))
        runCurrent()
        assertEquals(listOf(2L to 7L, null to null), reads)
        assertEquals(initial, directory.snapshot())
        assertEquals(initial, cache.read(serializer))
    }

    @Test
    fun syncDenialWithdrawsDirectlyReadAccountsWithoutACheckpoint() = runTest {
        val denial = httpError(403)
        val directory = start(cache()) { if (reads.size == 2) initial else throw denial }
        runCurrent()
        assertEquals(initial, directory.requireSnapshot())
        assertNull(directory.current)
        published.clear()

        changes.emit(ChatChanges(connectorPermissions = true))
        runCurrent()
        assertEquals(listOf<ConnectorSyncPage?>(null), published)
        assertEquals(listOf(denial, denial), failures)
    }

    @Test
    fun failedEvictionStillRoutesTheDenialAndAllowsRecovery() = runTest {
        val folder = temporary.newFolder()
        val cache = cache(folder)
        val blocked = folder.resolve("connectors.json")
        assertTrue(blocked.mkdir())
        val child = blocked.resolve("child")
        child.writeText("occupied")
        val denial = httpError(401)
        val directory =
            start(cache) {
                if (reads.size == 1) throw denial
                initial
            }
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { directory.snapshot() }
        runCurrent()
        assertNull(waiting.await())
        assertTrue(failures.first() is IOException)
        assertSame(denial, failures.last())

        assertTrue(child.delete())
        assertTrue(blocked.delete())
        changes.emit(ChatChanges(resync = true))
        runCurrent()
        assertEquals(initial, directory.snapshot())
        assertEquals(initial, cache.read(serializer))
    }

    @Test
    fun failedPersistenceCannotFailReadersWaitingForANewerWrite() = runTest {
        val lock = Mutex()
        val cache = cache(temporary.newFile(), lock)
        val first = CompletableDeferred<ConnectorSyncPage>()
        val followUp = CompletableDeferred<ConnectorSyncPage>()
        val directory = start(cache) { if (reads.size == 1) first.await() else followUp.await() }
        runCurrent()
        lock.lock()
        first.complete(initial)
        runCurrent()
        assertEquals(initial, directory.snapshot())
        directory.invalidate()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { directory.snapshot() }
        lock.unlock()
        runCurrent()
        assertTrue(failures.single() is IOException)
        assertFalse(waiting.isCompleted)

        val updated = initial.copy(permissions = initial.permissions.copy(throughSeq = 8))
        followUp.complete(updated)
        runCurrent()
        assertEquals(updated, waiting.await())
        assertEquals(listOf(null to null, 2L to 7L), reads)
    }

    @Test
    fun supersededReadFailureLeavesReadersWaitingForThePostWriteRefresh() = runTest {
        val cache = cache()
        cache.write(serializer, initial)
        val stale = CompletableDeferred<ConnectorSyncPage>()
        val followUp = CompletableDeferred<ConnectorSyncPage>()
        val directory = start(cache) { if (reads.size == 1) stale.await() else followUp.await() }
        runCurrent()
        assertEquals(listOf(2L to 7L), reads)

        directory.invalidate()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { directory.snapshot() }
        stale.completeExceptionally(httpError(500))
        runCurrent()
        assertEquals(500, (failures.single() as ApiFailure.Http).status)
        assertEquals(listOf(2L to 7L, 2L to 7L), reads)
        assertFalse(waiting.isCompleted)

        val updated = initial.copy(permissions = initial.permissions.copy(throughSeq = 8))
        followUp.complete(updated)
        runCurrent()
        assertEquals(updated, waiting.await())
        assertEquals(updated, cache.read(serializer))
    }

    @Test
    fun twoWritesShareAnUnchangedRefreshAfterTheOldReadFails() = runTest {
        val folder = temporary.newFolder()
        val cache = cache(folder)
        cache.write(serializer, initial)
        val checkpoint = folder.resolve("connectors.json")
        // Give the file a distinct timestamp so an identical rewrite is observable.
        assertTrue(checkpoint.setLastModified(1_000L))
        val stale = CompletableDeferred<ConnectorSyncPage>()
        val followUp = CompletableDeferred<ConnectorSyncPage>()
        val directory = start(cache) { if (reads.size == 1) stale.await() else followUp.await() }
        runCurrent()

        val readers =
            List(2) {
                directory.invalidate()
                async(start = CoroutineStart.UNDISPATCHED) { directory.snapshot() }
            }
        stale.completeExceptionally(httpError(500))
        runCurrent()
        assertTrue(readers.none { it.isCompleted })
        assertEquals(500, (failures.single() as ApiFailure.Http).status)

        followUp.complete(
            initial.copy(
                accounts = initial.accounts.copy(reset = false),
                permissions = initial.permissions.copy(reset = false),
            ),
        )
        runCurrent()
        assertTrue(readers.all { it.isCompleted })
        assertEquals(listOf(initial, initial), readers.awaitAll())
        assertEquals(listOf(2L to 7L, 2L to 7L), reads)
        assertEquals(listOf(initial), published)
        assertEquals(1_000L, checkpoint.lastModified())
    }

    @Test
    fun aWriteCannotSupersedeAccessLoss() = runTest {
        val cache = cache()
        cache.write(serializer, initial)
        val stale = CompletableDeferred<ConnectorSyncPage>()
        val recovery = CompletableDeferred<ConnectorSyncPage>()
        val directory = start(cache) { if (reads.size == 1) stale.await() else recovery.await() }
        runCurrent()
        directory.invalidate()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { directory.snapshot() }
        val denial = httpError(403)
        stale.completeExceptionally(denial)
        runCurrent()
        assertTrue(waiting.isCompleted)
        assertNull(waiting.await())
        assertNull(cache.read(serializer))
        assertEquals(listOf(initial, null), published)
        assertSame(denial, failures.single())
        assertEquals(listOf(2L to 7L, null to null), reads)

        recovery.complete(initial)
        runCurrent()
        assertEquals(initial, directory.snapshot())
    }

    @Test
    fun transientFailureReleasesWaitingReadersAndResyncRecovers() = runTest {
        val cache = cache()
        val directory =
            start(cache) {
                if (reads.size == 1) throw httpError(500)
                initial
            }
        val waiting =
            async(start = CoroutineStart.UNDISPATCHED) {
                expectFailure<ApiFailure.Http> { directory.snapshot() }
            }
        runCurrent()
        assertEquals(500, waiting.await().status)
        assertEquals(500, (failures.single() as ApiFailure.Http).status)
        changes.emit(ChatChanges(resync = true))
        runCurrent()
        assertEquals(initial, directory.snapshot())
        assertEquals(initial, cache.read(serializer))
    }

    @Test
    fun retiredOwnerCannotPublishThePendingResponse() = runTest {
        val cache = cache()
        val response = CompletableDeferred<ConnectorSyncPage>()
        val directory = start(cache) { response.await() }
        runCurrent()
        assertEquals(listOf(null to null), reads)
        authorized = false
        response.complete(initial)
        runCurrent()
        assertNull(directory.current)
        assertNull(cache.read(serializer))
        assertTrue(published.isEmpty())
        assertTrue(failures.isEmpty())
    }

    @Test
    fun cancellationStopsTheReadWithoutReportingFailure() = runTest {
        val stopped = CompletableDeferred<Unit>()
        val cache = cache()
        start(cache) {
            try {
                awaitCancellation()
            } finally {
                stopped.complete(Unit)
            }
        }
        runCurrent()
        backgroundScope.cancel()
        runCurrent()
        assertTrue(stopped.isCompleted)
        assertTrue(failures.isEmpty())
    }
}
