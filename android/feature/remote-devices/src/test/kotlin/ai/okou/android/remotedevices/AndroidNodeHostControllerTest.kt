package ai.okou.android.remotedevices

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.remotedevices.*
import ai.okou.android.remotedevices.AndroidNodeHostError as HostError
import androidx.lifecycle.viewModelScope
import java.io.*
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidNodeHostControllerTest {
    private inline fun TestScope.settleAfter(action: () -> Unit) {
        action()
        advanceUntilIdle()
    }

    @get:Rule val tempDir = TemporaryFolder()

    internal class FakeHostEngine : EmbeddedNodeHostEngine {
        private val nextHandle = AtomicLong(10L)
        val createdIdentities = CopyOnWriteArrayList<String>()
        val startedParams = CopyOnWriteArrayList<EmbeddedHostStartParams>()
        val closedHandles = CopyOnWriteArrayList<Long>()
        val discardedHandles = CopyOnWriteArrayList<Long>()
        val replies = CopyOnWriteArrayList<Triple<Long, Long, String?>>()
        val relayConfigs = CopyOnWriteArrayList<Pair<List<String>, String?>>()
        val networkWatchersClosed = AtomicInteger(0)
        var watchNetworkChangesError: Throwable? = null
        private val hostEvents = ConcurrentHashMap<Long, Channel<EmbeddedHostEvent?>>()
        @Volatile private var currentHostHandle = 0L
        var configureRelaysReturn = false
        var closeEventsOnNullReply = false
        var emitReadyBeforeCloseOnNullReply = false
        var registrationCounter = AtomicInteger(0)

        suspend fun sendEvent(event: EmbeddedHostEvent) {
            checkNotNull(hostEvents[currentHostHandle]) { "No active fake host handle" }.send(event)
        }

        override suspend fun createIdentity(installationId: String): EmbeddedHostIdentityResult {
            createdIdentities += installationId
            val handle = nextHandle.incrementAndGet()
            return EmbeddedHostIdentityResult(
                handle = handle,
                registration =
                    AndroidHostTransportRegistration(
                        endpointId = "a".repeat(64),
                        endpointProof = "proof-$handle",
                        proofTimestamp = 1_700_000_000L,
                    ),
            )
        }

        override suspend fun startHost(
            identityHandle: Long,
            params: EmbeddedHostStartParams,
        ): EmbeddedHostStarted {
            startedParams += params
            val handle = nextHandle.incrementAndGet()
            hostEvents[handle] = Channel(Channel.UNLIMITED)
            currentHostHandle = handle
            return EmbeddedHostStarted(
                handle = handle,
                registration =
                    AndroidHostTransportRegistration(
                        endpointId = "a".repeat(64),
                        endpointProof = "bound-proof-$handle",
                        proofTimestamp = 1_700_000_001L,
                        relayUrls = params.relayUrls,
                        directAddrs = listOf("192.168.1.5:41234"),
                    ),
            )
        }

        override suspend fun registration(
            hostHandle: Long,
            installationId: String,
        ): AndroidHostTransportRegistration {
            val n = registrationCounter.incrementAndGet()
            return AndroidHostTransportRegistration(
                endpointId = "a".repeat(64),
                endpointProof = "refreshed-proof-$n",
                proofTimestamp = 1_700_000_000L + n,
                relayUrls = listOf("https://relay.example"),
                directAddrs = listOf("192.168.1.$n:41234"),
            )
        }

        override suspend fun configureRelays(
            hostHandle: Long,
            relayUrls: List<String>,
            relayToken: String?,
        ): Boolean {
            relayConfigs += relayUrls to relayToken
            return configureRelaysReturn
        }

        override suspend fun nextEvent(hostHandle: Long): EmbeddedHostEvent? =
            hostEvents[hostHandle]?.receive()

        override fun reply(hostHandle: Long, replyId: Long, payload: ByteArray?) {
            replies += Triple(hostHandle, replyId, payload?.decodeToString())
            if (payload == null && closeEventsOnNullReply) {
                if (emitReadyBeforeCloseOnNullReply) {
                    hostEvents[hostHandle]?.trySend(EmbeddedHostEvent.Ready)
                }
                hostEvents[hostHandle]?.trySend(null)
            }
        }

        override fun watchNetworkChanges(hostHandle: Long): AutoCloseable {
            watchNetworkChangesError?.let { throw it }
            return AutoCloseable { networkWatchersClosed.incrementAndGet() }
        }

        override suspend fun close(handle: Long) {
            closedHandles += handle
            hostEvents[handle]?.trySend(null)
        }

        override fun discard(handle: Long) {
            discardedHandles += handle
            hostEvents[handle]?.trySend(null)
        }
    }

    internal class FakeHostApi : AndroidNodeHostApi {
        val registerCalls = CopyOnWriteArrayList<String>()
        val syncStateCalls = CopyOnWriteArrayList<Pair<String, Long>>()
        val unregisterCalls = CopyOnWriteArrayList<Pair<String, Long>>()
        val deleteCalls = CopyOnWriteArrayList<String>()
        var fetchKeysHandler: suspend () -> List<AndroidHostTicketKey> = {
            listOf(AndroidHostTicketKey(kid = "k1", publicKey = "A".repeat(43)))
        }
        var registerHandler:
            suspend (String, AndroidHostTransportRegistration) -> AndroidHostRegistered =
            { _, _ ->
                AndroidHostRegistered(
                    hostId = "host-1",
                    connectionGeneration = 1L,
                    v3Channel = "computer-use-host:u:o:host-1:1",
                    relayUrls = listOf("https://relay.example"),
                    relayToken = "okr1.token",
                )
            }
        var syncStateHandler:
            suspend (String, Long, AndroidHostTransportRegistration) -> AndroidHostStateSyncResult =
            { hostId, _, _ ->
                AndroidHostStateSyncResult(
                    hostId = hostId,
                    relayUrls = listOf("https://relay.example"),
                    relayToken = "okr1.token",
                )
            }
        var realtimeTokenHandler: suspend (String, Long) -> ByteArray = { _, _ ->
            """{"keyName":"k","timestamp":1700000000000,"capability":"{}","nonce":"n","mac":"m"}"""
                .encodeToByteArray()
        }
        var v3AccessHandler: suspend (String, Long) -> ByteArray = { _, _ ->
            """{"control":1,"network":0,"generation":1}""".encodeToByteArray()
        }
        var unregisterHandler: suspend (String, Long) -> Unit = { _, _ -> }
        var deleteHandler: suspend (String) -> Unit = {}

        override suspend fun fetchTicketKeys(): List<AndroidHostTicketKey> = fetchKeysHandler()

        override suspend fun register(
            installationId: String,
            hostName: String,
            appVersion: String,
            osVersion: String,
            transport: AndroidHostTransportRegistration,
        ): AndroidHostRegistered {
            registerCalls += installationId
            return registerHandler(installationId, transport)
        }

        override suspend fun syncState(
            hostId: String,
            connectionGeneration: Long,
            installationId: String,
            hostName: String,
            appVersion: String,
            osVersion: String,
            transport: AndroidHostTransportRegistration,
        ): AndroidHostStateSyncResult {
            syncStateCalls += hostId to connectionGeneration
            return syncStateHandler(hostId, connectionGeneration, transport)
        }

        override suspend fun realtimeToken(hostId: String, connectionGeneration: Long): ByteArray =
            realtimeTokenHandler(hostId, connectionGeneration)

        override suspend fun v3Access(hostId: String, connectionGeneration: Long): ByteArray =
            v3AccessHandler(hostId, connectionGeneration)

        override suspend fun unregister(hostId: String, connectionGeneration: Long) {
            unregisterCalls += hostId to connectionGeneration
            unregisterHandler(hostId, connectionGeneration)
        }

        override suspend fun deleteHost(hostId: String) {
            deleteCalls += hostId
            deleteHandler(hostId)
        }
    }

    private fun TestScope.newController(
        api: FakeHostApi = FakeHostApi(),
        engine: FakeHostEngine = FakeHostEngine(),
        dir: File = File(tempDir.root, "host-store"),
        userId: String = "user-1",
        workspaceId: String = "org-1",
        identityStore: AndroidHostIdentityStore? = null,
        dispatcher: CoroutineDispatcher = StandardTestDispatcher(testScheduler),
    ): Triple<AndroidNodeHostController, FakeHostApi, FakeHostEngine> {
        val store =
            identityStore
                ?: FileAndroidHostIdentityStore(
                    directoryProvider = { dir },
                    workspaceStorageKey =
                        scopeHash(listOf("https://api.example/", userId, workspaceId)),
                )
        val controller =
            AndroidNodeHostController(
                api = api,
                engine = engine,
                identityStore = store,
                deviceInfo = {
                    AndroidHostDeviceInfo("Pixel 9", "0.197.1", "Android 17")
                },
                dispatcher = dispatcher,
            )
        return Triple(controller, api, engine)
    }

    private fun assertStatus(
        controller: AndroidNodeHostController,
        expected: AndroidNodeHostStatus,
    ) = assertEquals(expected, controller.state.value.status)

    private fun TestScope.awaitStatus(
        controller: AndroidNodeHostController,
        expected: AndroidNodeHostStatus,
    ) {
        advanceUntilIdle()
        assertStatus(controller, expected)
    }

    private suspend fun TestScope.startAndDrain(controller: AndroidNodeHostController) {
        settleAfter { controller.start() }
    }

    @Test
    fun staysCompletelyIdleWithoutTouchingDiskEngineOrNetworkUntilStarted() = runTest {
        val dir = File(tempDir.root, "lazy-store")
        val (controller, api, engine) = newController(dir = dir)
        advanceUntilIdle()

        assertStatus(controller, AndroidNodeHostStatus.Idle)
        assertNull(controller.state.value.hostId)
        assertFalse(dir.exists())
        assertTrue(api.registerCalls.isEmpty())
        assertTrue(engine.createdIdentities.isEmpty())

        // Background notification while idle is a zero-cost no-op.
        val phone = ThisPhone(controller)
        settleAfter { phone.onBackgrounded() }
        assertFalse(dir.exists())
        assertTrue(engine.closedHandles.isEmpty())

        // Pausing while idle must stay Idle instead of fabricating Paused(hostId = null).
        controller.pause()
        awaitStatus(controller, AndroidNodeHostStatus.Idle)
        assertNull(controller.state.value.hostId)
        assertFalse(dir.exists())
        controller.close()
    }

    @Test
    fun startDrivesEventsRepliesRelaysSessionsAndStopUnregistersAfterLocalClose() = runTest {
        val dir = File(tempDir.root, "full-flow")
        val (controller, api, engine) = newController(dir = dir)
        engine.configureRelaysReturn = true

        settleAfter { controller.start(relayOnly = true) }

        assertStatus(controller, AndroidNodeHostStatus.Connecting)
        assertEquals("host-1", controller.state.value.hostId)
        assertTrue(engine.startedParams.single().relayOnly)
        // Initial state sync + follow-up state sync because configureRelays returned true.
        assertEquals(2, api.syncStateCalls.size)

        engine.sendEvent(EmbeddedHostEvent.Ready)
        engine.sendEvent(EmbeddedHostEvent.ActiveSessions(2))
        engine.sendEvent(EmbeddedHostEvent.RealtimeToken(replyId = 101L))
        engine.sendEvent(EmbeddedHostEvent.Access(replyId = 102L))
        settleAfter { engine.sendEvent(EmbeddedHostEvent.TicketKeys(replyId = 103L)) }

        assertStatus(controller, AndroidNodeHostStatus.Online)
        assertEquals(2, controller.state.value.activeSessions)
        assertEquals(3, engine.replies.size)
        assertEquals(101L, engine.replies[0].second)
        assertTrue(engine.replies[0].third!!.contains("\"timestamp\":1700000000000"))
        assertEquals(102L, engine.replies[1].second)
        assertTrue(engine.replies[1].third!!.contains("\"control\":1"))
        assertEquals(103L, engine.replies[2].second)
        assertTrue(engine.replies[2].third!!.contains("\"kid\":\"k1\""))

        engine.sendEvent(EmbeddedHostEvent.Offline)
        awaitStatus(controller, AndroidNodeHostStatus.Offline)

        controller.pause()
        awaitStatus(controller, AndroidNodeHostStatus.Paused)
        assertEquals("host-1", controller.state.value.hostId)
        assertEquals(0, controller.state.value.activeSessions)
        assertEquals(1, engine.networkWatchersClosed.get())
        assertEquals(listOf("host-1" to 1L), api.unregisterCalls)

        // Restarting after pause reuses the same persisted installationId.
        val firstInstallId = api.registerCalls.single()
        startAndDrain(controller)
        assertEquals(2, api.registerCalls.size)
        assertEquals(firstInstallId, api.registerCalls[1])

        // Network failure during unregister must not prevent local stop.
        api.unregisterHandler = { _, _ -> throw ApiFailure.Network(IOException("offline")) }
        controller.stop()
        awaitStatus(controller, AndroidNodeHostStatus.Idle)
        assertEquals(2, engine.closedHandles.size)
        controller.close()
    }

    @Test
    fun lateRegistrationAndLateRepliesFromRetiredGenerationsAreIgnoredAndCleanedUp() = runTest {
        val registerGate = CompletableDeferred<AndroidHostRegistered>()
        val api = FakeHostApi()
        api.registerHandler = { _, _ -> withContext(NonCancellable) { registerGate.await() } }
        val (controller, _, engine) = newController(api = api)

        startAndDrain(controller)
        assertStatus(controller, AndroidNodeHostStatus.Starting)

        // Stop while register is completing in flight.
        val stopJob = launch { controller.stop() }
        advanceUntilIdle()

        // Complete the retired registration; controller must immediately unregister it and NOT
        // start a Rust host.
        registerGate.complete(
            AndroidHostRegistered(
                hostId = "late-host",
                connectionGeneration = 9L,
                v3Channel = "ch",
                relayUrls = emptyList(),
                relayToken = null,
            ),
        )
        advanceUntilIdle()
        stopJob.join()

        assertTrue(engine.startedParams.isEmpty())
        assertEquals(listOf("late-host" to 9L), api.unregisterCalls)
        assertStatus(controller, AndroidNodeHostStatus.Idle)
        val (reopened, coldApi, coldEngine) = newController()
        reopened.restoreLink()
        assertEquals("late-host", reopened.state.value.hostId)
        assertStatus(reopened, AndroidNodeHostStatus.Idle)
        assertTrue(coldApi.registerCalls.isEmpty())
        assertTrue(coldEngine.createdIdentities.isEmpty())
        reopened.close()

        // Also verify a late realtimeToken response from a retired session never calls reply().
        val tokenGate = CompletableDeferred<ByteArray>()
        api.registerHandler = { _, _ ->
            AndroidHostRegistered(
                hostId = "host-2",
                connectionGeneration = 2L,
                v3Channel = "ch-2",
                relayUrls = listOf("https://relay.example"),
                relayToken = "okr1.token",
            )
        }
        api.realtimeTokenHandler = { _, _ -> withContext(NonCancellable) { tokenGate.await() } }
        startAndDrain(controller)
        settleAfter { engine.sendEvent(EmbeddedHostEvent.RealtimeToken(replyId = 55L)) }

        val stopSecond = launch { controller.stop() }
        advanceUntilIdle()
        settleAfter { tokenGate.complete("""{"keyName":"k"}""".encodeToByteArray()) }
        stopSecond.join()

        assertTrue(engine.replies.isEmpty())
        assertStatus(controller, AndroidNodeHostStatus.Idle)
        controller.close()
    }

    @Test
    fun mapsQuotaUpgradeAuthAndAuthorityLossErrorsAndTearsDownLocalHost() = runTest {
        // 1. Workspace quota reached (403 COMPUTER_LIMIT_REACHED)
        run {
            val api = FakeHostApi()
            api.registerHandler = { _, _ ->
                throw httpError(403, "COMPUTER_LIMIT_REACHED", message = "Limit reached")
            }
            val (controller, _, engine) = newController(api = api)
            startAndDrain(controller)
            assertStatus(controller, AndroidNodeHostStatus.Error)
            assertEquals(HostError.QuotaReached, controller.state.value.error)
            assertEquals(1, engine.closedHandles.size)
            controller.close()
        }

        // 2. HTTP 426 Android upgrade required
        run {
            val api = FakeHostApi()
            api.registerHandler = { _, _ ->
                throw ApiFailure.UpdateRequired(RequiredUpdate("0.200.0"))
            }
            val (controller, _, _) = newController(api = api)
            startAndDrain(controller)
            assertStatus(controller, AndroidNodeHostStatus.Error)
            assertEquals(HostError.UpgradeRequired("0.200.0"), controller.state.value.error)
            controller.close()
        }

        // 3. Mid-session 401 on realtimeToken tears down the active local host, preserves Error
        // across backgrounding, and allows an immediate clean retry without handle theft.
        withPhone { phone, api, engine ->
            var failRealtime = true
            api.realtimeTokenHandler = { _, _ ->
                if (failRealtime) throw httpError(401, message = "expired")
                """{"keyName":"k","timestamp":1700000000000,"capability":"{}","nonce":"n","mac":"m"}"""
                    .encodeToByteArray()
            }
            phone.start(null)
            runCurrent()
            engine.sendEvent(EmbeddedHostEvent.RealtimeToken(replyId = 77L))
            runCurrent()
            assertEquals(AndroidNodeHostStatus.Error, phone.state.value.status)
            assertEquals(HostError.Authentication, phone.state.value.error)
            assertEquals(1, engine.closedHandles.size)
            assertEquals(null, engine.replies.single().third)

            // Backgrounding or pausing while already in Error must not wipe the error state.
            phone.onBackgrounded()
            phone.pause()
            runCurrent()
            assertEquals(AndroidNodeHostStatus.Error, phone.state.value.status)
            assertEquals(HostError.Authentication, phone.state.value.error)

            // Immediate retry after terminal failure starts a fresh host cleanly.
            failRealtime = false
            phone.start(null)
            runCurrent()
            assertEquals(AndroidNodeHostStatus.Connecting, phone.state.value.status)
            assertEquals(2, engine.startedParams.size)
        }

        // 4. Mid-session 409 HOST_CONNECTION_INVALID on v3Access tears down without deadlocking.
        run {
            val api = FakeHostApi()
            api.v3AccessHandler = { _, _ ->
                throw httpError(409, "HOST_CONNECTION_INVALID", message = "Superseded")
            }
            val (controller, _, engine) = newController(api = api)
            startAndDrain(controller)
            engine.sendEvent(EmbeddedHostEvent.Access(replyId = 88L))
            awaitStatus(controller, AndroidNodeHostStatus.Error)
            assertEquals(HostError.ConnectionInvalid, controller.state.value.error)
            assertEquals(1, engine.closedHandles.size)
            assertEquals(null, engine.replies.single().third)
            controller.close()
        }

        // 5. Startup failure in watchNetworkChanges closes started Rust host and unregisters.
        run {
            val api = FakeHostApi()
            val engine = FakeHostEngine()
            engine.watchNetworkChangesError = SecurityException("no network callback")
            val (controller, _, _) = newController(api = api, engine = engine)
            startAndDrain(controller)
            assertStatus(controller, AndroidNodeHostStatus.Error)
            assertEquals(HostError.Network, controller.state.value.error)
            assertEquals(1, engine.closedHandles.size)
            assertEquals(listOf("host-1" to 1L), api.unregisterCalls)
            controller.close()
        }

        // 6. Mid-session HTTP 426 on ticketKeys refresh tears down the active host.
        run {
            val api = FakeHostApi()
            var fetchCount = 0
            api.fetchKeysHandler = {
                fetchCount += 1
                if (fetchCount > 1) throw ApiFailure.UpdateRequired(RequiredUpdate("0.201.0"))
                listOf(AndroidHostTicketKey(kid = "k1", publicKey = "A".repeat(43)))
            }
            val (controller, _, engine) = newController(api = api)
            startAndDrain(controller)
            engine.sendEvent(EmbeddedHostEvent.TicketKeys(replyId = 99L))
            awaitStatus(controller, AndroidNodeHostStatus.Error)
            assertEquals(HostError.UpgradeRequired("0.201.0"), controller.state.value.error)
            assertEquals(1, engine.closedHandles.size)
            assertEquals(null, engine.replies.single().third)
            controller.close()
        }
    }

    @Test
    fun terminalRealtimeTokenFailureBeatsPresenceStreamShutdownNetworkError() = runTest {
        // 1. Eager resumption during reply(..., null): proves requestSessionTermination runs
        // before reply(..., null) wakes Rust and closes the presence stream.
        val cases =
            listOf(
                httpError(401, message = "expired") to HostError.Authentication,
                httpError(409, "HOST_CONNECTION_INVALID", message = "superseded") to
                    HostError.ConnectionInvalid,
                ApiFailure.UpdateRequired(RequiredUpdate("0.202.0")) to
                    HostError.UpgradeRequired("0.202.0"),
            )
        for ((failure, expectedError) in cases) {
            val api = FakeHostApi()
            api.realtimeTokenHandler = { _, _ -> throw failure }
            val engine = FakeHostEngine().apply { closeEventsOnNullReply = true }
            val (controller, _, _) =
                newController(api, engine, dispatcher = UnconfinedTestDispatcher(testScheduler))
            startAndDrain(controller)
            settleAfter { engine.sendEvent(EmbeddedHostEvent.RealtimeToken(replyId = 301L)) }

            assertStatus(controller, AndroidNodeHostStatus.Error)
            assertEquals(expectedError, controller.state.value.error)
            assertEquals(1, engine.closedHandles.size)
            assertEquals(null, engine.replies.single().third)
            controller.close()
        }

        // 2. Delayed termination coroutine (simulating multi-threaded Dispatchers.IO): proves the
        // per-generation terminatingGeneration latch suppresses both stale Ready updates and
        // competing nextEvent() == null Network terminations until terminateFromSession runs.
        run {
            val delegate = StandardTestDispatcher(testScheduler)
            var holdNextDispatch = false
            val held = ArrayDeque<Pair<CoroutineContext, Runnable>>()
            val latchingDispatcher =
                object : CoroutineDispatcher() {
                    override fun dispatch(context: CoroutineContext, block: Runnable) {
                        if (holdNextDispatch) {
                            holdNextDispatch = false
                            held.addLast(context to block)
                        } else {
                            delegate.dispatch(context, block)
                        }
                    }
                }
            val accessGate = CompletableDeferred<ByteArray>()
            val api = FakeHostApi()
            api.v3AccessHandler = { _, _ -> accessGate.await() }
            api.realtimeTokenHandler = { _, _ ->
                holdNextDispatch = true
                throw httpError(401, message = "expired")
            }
            val engine =
                FakeHostEngine().apply {
                    closeEventsOnNullReply = true
                    emitReadyBeforeCloseOnNullReply = true
                }
            val (controller, _, _) =
                newController(api = api, engine = engine, dispatcher = latchingDispatcher)
            startAndDrain(controller)
            assertStatus(controller, AndroidNodeHostStatus.Connecting)

            // Start an in-flight v3Access callback before realtimeToken latches termination.
            engine.sendEvent(EmbeddedHostEvent.Access(replyId = 303L))
            runCurrent()
            engine.sendEvent(EmbeddedHostEvent.RealtimeToken(replyId = 302L))
            runCurrent()

            // terminateFromSession(Authentication) is still held while driveEventLoop has already
            // stopped on the latched terminatingGeneration without accepting Ready or Network.
            assertEquals(1, held.size)
            assertStatus(controller, AndroidNodeHostStatus.Connecting)
            assertNull(controller.state.value.error)

            // A 200 v3Access response completing after terminatingGeneration is latched must fail
            // closed with a null reply rather than admitting sessions into a terminating host.
            accessGate.complete("""{"control":1,"network":0,"generation":1}""".encodeToByteArray())
            runCurrent()
            val expected = listOf(302L to null, 303L to null)
            assertEquals(expected, engine.replies.map { it.second to it.third })

            while (held.isNotEmpty()) {
                val (context, block) = held.removeFirst()
                delegate.dispatch(context, block)
            }
            advanceUntilIdle()

            assertStatus(controller, AndroidNodeHostStatus.Error)
            assertEquals(HostError.Authentication, controller.state.value.error)
            assertEquals(1, engine.closedHandles.size)
            val expectedList = listOf(302L to null, 303L to null)
            assertEquals(expectedList, engine.replies.map { it.second to it.third })
            controller.close()
        }
    }

    @Test
    fun cancellingUnlinkAfterDeleteStillClearsLocalIdentityAndHostId() = runTest {
        val backing =
            FileAndroidHostIdentityStore(
                directoryProvider = { File(tempDir.root, "unlink-cancel-store") },
                workspaceStorageKey = scopeHash(listOf("https://api.example/", "user-1", "org-1")),
            )
        var onClear: () -> Unit = {}
        val store =
            object : AndroidHostIdentityStore by backing {
                override fun clear() {
                    backing.clear()
                    onClear()
                }
            }
        val (controller, api, _) = newController(identityStore = store)
        startAndDrain(controller)
        assertEquals("host-1", controller.state.value.hostId)

        var unlinkJob: Job? = null
        onClear = { unlinkJob?.cancel() }
        unlinkJob = launch { controller.unlink() }
        advanceUntilIdle()

        assertEquals(listOf("host-1"), api.deleteCalls)
        assertNull(backing.read())
        assertStatus(controller, AndroidNodeHostStatus.Idle)
        assertNull(controller.state.value.hostId)
        controller.close()
    }

    @Test
    fun startupFailureInUpdateHostIdAndUnlinkDuringRegisterCleanUpServerHost() = runTest {
        // 1. Disk write failure after register still unregisters server generation and closes
        // identity.
        run {
            val backing =
                FileAndroidHostIdentityStore(
                    directoryProvider = { File(tempDir.root, "update-fail-store") },
                    workspaceStorageKey =
                        scopeHash(listOf("https://api.example/", "user-1", "org-1")),
                )
            val failingStore =
                object : AndroidHostIdentityStore by backing {
                    override fun updateHostId(installationId: String, hostId: String) {
                        throw IOException("disk full")
                    }
                }
            val (controller, api, engine) = newController(identityStore = failingStore)
            startAndDrain(controller)
            assertStatus(controller, AndroidNodeHostStatus.Error)
            assertEquals(HostError.Network, controller.state.value.error)
            assertEquals(listOf("host-1" to 1L), api.unregisterCalls)
            assertEquals(1, engine.closedHandles.size)
            controller.close()
        }

        // 2. Unlink racing an in-flight first register still unregisters and deletes the new host.
        run {
            val registerGate = CompletableDeferred<AndroidHostRegistered>()
            val api = FakeHostApi()
            api.registerHandler = { _, _ -> withContext(NonCancellable) { registerGate.await() } }
            val (controller, _, engine) =
                newController(api = api, dir = File(tempDir.root, "unlink-race-store"))

            startAndDrain(controller)
            val unlinkJob = launch { controller.unlink() }
            advanceUntilIdle()
            registerGate.complete(
                AndroidHostRegistered(
                    hostId = "fresh-host",
                    connectionGeneration = 5L,
                    v3Channel = "ch-fresh",
                    relayUrls = emptyList(),
                    relayToken = null,
                ),
            )
            advanceUntilIdle()
            unlinkJob.join()

            assertTrue(engine.startedParams.isEmpty())
            assertEquals(listOf("fresh-host" to 5L), api.unregisterCalls)
            assertEquals(listOf("fresh-host"), api.deleteCalls)
            assertStatus(controller, AndroidNodeHostStatus.Idle)
            assertNull(controller.state.value.hostId)
            controller.close()
        }
    }

    @Test
    fun unlinkDeletesServerHostAndClearsPersistedInstallationId() = runTest {
        val dir = File(tempDir.root, "unlink-store")
        val (controller, api, engine) = newController(dir = dir)
        startAndDrain(controller)
        val firstInstallId = api.registerCalls.single()

        settleAfter { controller.unlink() }

        assertEquals(listOf("host-1"), api.deleteCalls)
        assertStatus(controller, AndroidNodeHostStatus.Idle)
        assertNull(controller.state.value.hostId)
        assertEquals(1, engine.closedHandles.size)

        // Starting again after unlink allocates a brand-new installationId.
        startAndDrain(controller)
        val secondInstallId = api.registerCalls[1]
        assertNotEquals(firstInstallId, secondInstallId)
        UUID.fromString(secondInstallId)
        controller.close()
    }

    @Test
    fun workspacesIsolatePersistedIdentityAndColdReopenUnlinkDeletesPersistedHost() = runTest {
        val sharedDir = File(tempDir.root, "multi-workspace-store")
        fun workspaceApi(host: String, suffix: String) =
            FakeHostApi().apply {
                registerHandler = { _, _ ->
                    AndroidHostRegistered(
                        hostId = host,
                        connectionGeneration = 1L,
                        v3Channel = "ch-$suffix",
                        relayUrls = listOf("https://relay.example"),
                        relayToken = "okr1.$suffix",
                    )
                }
            }
        val apiA = workspaceApi("host-ws-a", "a")
        val apiB = workspaceApi("host-ws-b", "b")
        val apiOtherUser = workspaceApi("host-user-2", "u2")
        val (controllerA, _, _) = newController(api = apiA, dir = sharedDir, workspaceId = "org-a")
        val (controllerB, _, _) = newController(api = apiB, dir = sharedDir, workspaceId = "org-b")
        val (controllerOtherUser, _, _) =
            newController(apiOtherUser, dir = sharedDir, userId = "user-2", workspaceId = "org-a")

        controllerA.start()
        controllerB.start()
        settleAfter { controllerOtherUser.start() }

        val installA = apiA.registerCalls.single()
        val installB = apiB.registerCalls.single()
        val installOtherUser = apiOtherUser.registerCalls.single()
        assertNotEquals(installA, installB)
        assertNotEquals(installA, installOtherUser)
        assertNotEquals(installB, installOtherUser)

        // Unlinking workspace A deletes only workspace A's host and persisted identity.
        settleAfter { controllerA.unlink() }
        assertEquals(listOf("host-ws-a"), apiA.deleteCalls)
        assertTrue(apiB.deleteCalls.isEmpty())
        assertEquals(AndroidNodeHostStatus.Connecting, controllerB.state.value.status)

        controllerA.close()
        controllerB.close()
        controllerOtherUser.close()

        // Cold reopen of workspace B without calling start(): unlink reads persisted hostId from
        // disk, deletes it on the server, and leaves user-2/org-a untouched.
        val coldApiB = FakeHostApi()
        val (coldControllerB, _, _) =
            newController(api = coldApiB, dir = sharedDir, workspaceId = "org-b")
        settleAfter { coldControllerB.unlink() }
        assertEquals(listOf("host-ws-b"), coldApiB.deleteCalls)
        assertEquals(AndroidNodeHostStatus.Idle, coldControllerB.state.value.status)
        assertNull(coldControllerB.state.value.hostId)
        coldControllerB.close()

        // Reopening user-2/org-a still reuses its intact installationId.
        val reopenApiOtherUser = FakeHostApi()
        val (reopenOtherUser, _, _) =
            newController(
                api = reopenApiOtherUser,
                dir = sharedDir,
                userId = "user-2",
                workspaceId = "org-a",
            )
        settleAfter { reopenOtherUser.start() }
        assertEquals(installOtherUser, reopenApiOtherUser.registerCalls.single())
        reopenOtherUser.close()
    }

    @Test
    fun addressChangedAndRefreshCredentialsRetryTransientSyncFailures() = runTest {
        val api = FakeHostApi()
        var failRemaining = 0
        var nextRelayToken = "okr1.initial"
        api.syncStateHandler = { hostId, _, _ ->
            if (failRemaining > 0) {
                failRemaining -= 1
                if (failRemaining % 2 == 0) {
                    throw ApiFailure.Network(IOException("transient drop"))
                } else {
                    throw httpError(503, "UNAVAILABLE", message = "try again")
                }
            }
            AndroidHostStateSyncResult(
                hostId = hostId,
                relayUrls = listOf("https://relay.example"),
                relayToken = nextRelayToken,
            )
        }
        val engine = FakeHostEngine()
        // Fail the very first initial syncState once; retry must recover automatically.
        failRemaining = 1
        val (controller, _, _) = newController(api = api, engine = engine)
        startAndDrain(controller)

        assertEquals(2, api.syncStateCalls.size)
        assertEquals(1, engine.registrationCounter.get())

        // AddressChanged triggers a fresh registration and syncState call.
        engine.sendEvent(EmbeddedHostEvent.Ready)
        engine.sendEvent(EmbeddedHostEvent.AddressChanged)
        awaitStatus(controller, AndroidNodeHostStatus.Online)
        assertEquals(3, api.syncStateCalls.size)
        assertEquals(2, engine.registrationCounter.get())

        // One-shot RefreshCredentials survives transient syncState failures, renews relays,
        // and republishes the refreshed endpoint registration.
        nextRelayToken = "okr1.rotated"
        engine.configureRelaysReturn = true
        failRemaining = 2
        settleAfter { engine.sendEvent(EmbeddedHostEvent.RefreshCredentials) }

        assertEquals(7, api.syncStateCalls.size)
        assertEquals("okr1.rotated", engine.relayConfigs.last().second)

        // Extended outage exhausting all bounded retries terminates cleanly (no infinite spin),
        // then recovers automatically once Ready signals reconnect.
        nextRelayToken = "okr1.after-outage"
        engine.configureRelaysReturn = false
        failRemaining = 6
        settleAfter { engine.sendEvent(EmbeddedHostEvent.RefreshCredentials) }

        // 1 initial attempt + 5 bounded retries = 6 failed syncState calls.
        assertEquals(13, api.syncStateCalls.size)
        assertEquals("okr1.rotated", engine.relayConfigs.last().second)

        settleAfter { engine.sendEvent(EmbeddedHostEvent.Ready) }

        assertEquals(14, api.syncStateCalls.size)
        assertEquals("okr1.after-outage", engine.relayConfigs.last().second)

        // Ready arriving WHILE the final (6th) retry attempt is in flight must not lose its wakeup
        // if that 6th attempt then fails transiently: a 7th sync must immediately run and recover.
        val finalAttemptBarrier = SuspendGate()
        nextRelayToken = "okr1.ready-in-flight"
        failRemaining = 6
        val baseHandler = api.syncStateHandler
        api.syncStateHandler = { hostId, gen, transport ->
            if (failRemaining == 1) finalAttemptBarrier.hold()
            baseHandler(hostId, gen, transport)
        }
        settleAfter { engine.sendEvent(EmbeddedHostEvent.RefreshCredentials) }
        // 5 failures completed; 6th attempt is currently suspended in flight.
        assertTrue(finalAttemptBarrier.started.isCompleted)
        assertEquals(20, api.syncStateCalls.size)
        engine.sendEvent(EmbeddedHostEvent.Ready)
        runCurrent()
        settleAfter { finalAttemptBarrier.release.complete(Unit) }

        assertEquals(21, api.syncStateCalls.size)
        assertEquals("okr1.ready-in-flight", engine.relayConfigs.last().second)
        controller.close()
    }

    @Test
    fun identityStorePropagatesReadErrorsAndRejectsCorruptFilesWithoutOverwriting() = runTest {
        val dir = File(tempDir.root, "corrupt-store")
        dir.mkdirs()
        val storageKey = scopeHash(listOf("https://api.example/", "user-1", "org-1"))
        val store = FileAndroidHostIdentityStore(directoryProvider = { dir }, storageKey)
        val file = File(dir, "$storageKey.json")

        // 1. Corrupt JSON throws IOException and never fabricates/overwrites a new UUID on start().
        val corruptJson = "{not-valid-json"
        file.writeText(corruptJson, Charsets.UTF_8)
        expectFailure<IOException> { store.read() }
        expectFailure<IOException> { store.getOrCreateInstallationId() }
        assertEquals(corruptJson, file.readText(Charsets.UTF_8))

        val (controller, api, engine) = newController(identityStore = store)
        startAndDrain(controller)
        assertStatus(controller, AndroidNodeHostStatus.Error)
        assertEquals(HostError.Network, controller.state.value.error)
        assertTrue(api.registerCalls.isEmpty())
        assertTrue(engine.createdIdentities.isEmpty())
        assertEquals(corruptJson, file.readText(Charsets.UTF_8))

        // Explicit unlink() clears a corrupt identity file cleanly so the user can recover.
        controller.unlink()
        awaitStatus(controller, AndroidNodeHostStatus.Idle)
        assertNull(controller.state.value.hostId)
        assertFalse(file.exists())
        assertTrue(api.deleteCalls.isEmpty())

        startAndDrain(controller)
        assertStatus(controller, AndroidNodeHostStatus.Connecting)
        UUID.fromString(api.registerCalls.single())
        controller.close()

        // 2. Non-UUID installationId is also treated as corrupt and never silently replaced.
        val invalidUuidJson = """{"installationId":"not-a-uuid","hostId":"host-1"}"""
        file.writeText(invalidUuidJson, Charsets.UTF_8)
        expectFailure<IOException> { store.read() }
        assertEquals(invalidUuidJson, file.readText(Charsets.UTF_8))

        // 3. Non-file path (non-empty directory colliding with target path) fails loudly on read()
        // and clear(), and unlink() reports Error instead of throwing or falsely settling to Idle.
        assertTrue(file.delete())
        assertTrue(file.mkdir())
        File(file, "nested").writeText("keep", Charsets.UTF_8)
        expectFailure<IOException> { store.read() }
        expectFailure<IOException> { store.clear() }
        val (blockedUnlinkController, _, _) = newController(identityStore = store)
        settleAfter { blockedUnlinkController.unlink() }
        assertEquals(AndroidNodeHostStatus.Error, blockedUnlinkController.state.value.status)
        assertEquals(HostError.Network, blockedUnlinkController.state.value.error)
        blockedUnlinkController.close()

        // 4. Cancellation on the way back from a failed clear must keep the local retry.
        var cancelOnClear: Job? = null
        val failingClearStore =
            object : AndroidHostIdentityStore {
                override fun read(): StoredAndroidHostIdentity =
                    StoredAndroidHostIdentity(
                        installationId = "11111111-1111-4111-8111-111111111111",
                        hostId = "host-clear-fail",
                    )

                override fun getOrCreateInstallationId(): StoredAndroidHostIdentity = read()

                override fun updateHostId(installationId: String, hostId: String) = Unit

                override fun clear() {
                    cancelOnClear?.cancel()
                    throw IOException("read-only storage")
                }
            }
        val (clearFailController, clearFailApi, _) =
            newController(identityStore = failingClearStore)
        val unlink = launch { clearFailController.unlink() }
        cancelOnClear = unlink
        advanceUntilIdle()
        assertTrue(unlink.isCancelled)
        cancelOnClear = null
        assertEquals(listOf("host-clear-fail"), clearFailApi.deleteCalls)
        assertEquals(AndroidNodeHostStatus.Error, clearFailController.state.value.status)
        assertEquals(
            HostError.LocalCleanup,
            clearFailController.state.value.error,
        )
        assertNull(clearFailController.state.value.hostId)
        settleAfter { clearFailController.unlink() }
        assertEquals(listOf("host-clear-fail"), clearFailApi.deleteCalls)
        assertEquals(
            HostError.LocalCleanup,
            clearFailController.state.value.error,
        )
        clearFailController.close()

        // 5. Invalid workspace storage keys are rejected up front.
        for (badKey in listOf("", "  ", "a/b", "a\\b", "..")) {
            expectFailure<IllegalArgumentException> {
                FileAndroidHostIdentityStore({ dir }, badKey)
            }
        }
    }

    @Test
    fun visibilityTrackerPreservesRotationAndInAppNavigationButStopsOnBackground() = runTest {
        withPhone { phone, _, engine ->
            val tracker = AppHostVisibilityTracker()
            val reg = tracker.attach(phone::onBackgrounded)
            tracker.windowStarted()
            phone.start(null)
            runCurrent()
            engine.sendEvent(EmbeddedHostEvent.Ready)
            runCurrent()
            assertEquals(AndroidNodeHostStatus.Online, phone.state.value.status)

            tracker.windowStopped(changingConfigurations = true)
            tracker.windowStarted()
            runCurrent()
            assertEquals(AndroidNodeHostStatus.Online, phone.state.value.status)
            assertTrue(engine.closedHandles.isEmpty())

            // The second window starts before the first stops.
            tracker.windowStarted()
            tracker.windowStopped(changingConfigurations = false)
            runCurrent()
            assertEquals(AndroidNodeHostStatus.Online, phone.state.value.status)

            tracker.windowStopped(changingConfigurations = false)
            runCurrent()
            assertEquals(AndroidNodeHostStatus.Idle, phone.state.value.status)
            assertEquals(PhoneNotice.LeftApp, phone.notice)
            assertEquals(1, engine.closedHandles.size)
            reg.close()
        }
    }

    @Test
    fun cancellingPauseCallerStillCompletesTeardownAndTransitionsToPaused() = runTest {
        val unregisterBarrier = SuspendGate()
        val api = FakeHostApi()
        api.unregisterHandler = { _, _ ->
            unregisterBarrier.hold()
        }
        val (controller, _, engine) = newController(api = api)

        startAndDrain(controller)
        settleAfter { engine.sendEvent(EmbeddedHostEvent.Ready) }

        val pauseJob = launch { controller.pause() }
        unregisterBarrier.started.await()
        assertStatus(controller, AndroidNodeHostStatus.Paused)
        assertEquals(1, engine.closedHandles.size)

        // A slow unregister must not keep a locally closed session in Stopping.
        pauseJob.cancel()
        runCurrent()
        controller.start()
        runCurrent()
        assertStatus(controller, AndroidNodeHostStatus.Connecting)
        unregisterBarrier.release.complete(Unit)
        pauseJob.join()

        assertStatus(controller, AndroidNodeHostStatus.Connecting)
        assertEquals(listOf("host-1" to 1L), api.unregisterCalls)
        controller.close()
    }

    internal class TestNotification(
        override var visible: Boolean = true,
        val ready: CompletableDeferred<Boolean> = CompletableDeferred(true),
    ) : PhoneNotification {
        var closed = false
        val updates = mutableListOf<Pair<AndroidNodeHostStatus, Long>>()

        override suspend fun promote(phone: ThisPhone) = ready.await()

        override fun update(state: AndroidNodeHostState, deadline: Long) {
            check(!closed)
            updates += state.status to deadline
        }

        override fun close() {
            closed = true
        }
    }

    private suspend fun TestScope.withPhone(
        block: suspend (ThisPhone, FakeHostApi, FakeHostEngine) -> Unit,
    ) {
        val (controller, api, engine) = newController()
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val phone = ThisPhone(controller) { testScheduler.currentTime }
        try {
            phone.prepare()
            runCurrent()
            block(phone, api, engine)
        } finally {
            phone.close()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun explicitPhoneSessionRequiresReadyAndKeepsItsDeadlineAcrossPauseAndResume() = runTest {
        withPhone { phone, api, engine ->
            assertTrue(api.registerCalls.isEmpty())
            assertTrue(engine.createdIdentities.isEmpty())
            assertEquals(60, phone.minutes)
            phone.chooseDuration(30)
            val first = TestNotification()
            phone.start(first)
            phone.start(null)
            runCurrent()
            assertEquals(1, api.registerCalls.size)
            assertEquals(AndroidNodeHostStatus.Connecting, phone.state.value.status)
            engine.sendEvent(EmbeddedHostEvent.Ready)
            engine.sendEvent(EmbeddedHostEvent.ActiveSessions(2))
            runCurrent()
            phone.onBackgrounded()
            assertEquals(2, phone.state.value.activeSessions)
            assertEquals(AndroidNodeHostStatus.Online to 1_800_000L, first.updates.last())
            engine.sendEvent(EmbeddedHostEvent.Offline)
            runCurrent()
            assertEquals(AndroidNodeHostStatus.Offline, first.updates.last().first)
            phone.pause()
            runCurrent()
            assertTrue(first.closed)
            assertEquals(0, phone.state.value.activeSessions)
            phone.onBackgrounded()
            advanceTimeBy(600_000L)
            assertEquals(AndroidNodeHostStatus.Paused, phone.state.value.status)
            phone.start(TestNotification(ready = CompletableDeferred(false)))
            runCurrent()
            assertEquals(PhoneNotice.Background, phone.notice)
            assertEquals(1_800_000L, phone.deadline)
            val next = TestNotification()
            phone.start(next)
            runCurrent()
            assertFalse(phone.owns(first))
            assertTrue(phone.owns(next))
            assertEquals(1_800_000L, phone.deadline)
            advanceTimeBy(1_200_000L)
            runCurrent()
            assertEquals(PhoneNotice.Expired, phone.notice)
            assertEquals(AndroidNodeHostStatus.Idle, phone.state.value.status)
            assertEquals("host-1", phone.state.value.hostId)
            assertTrue(next.closed)
            assertEquals(2, engine.closedHandles.size)
            assertTrue(api.deleteCalls.isEmpty())
        }
    }

    @Test
    fun cancellationOrDenialNeverStartsAnInvisibleHost() = runTest {
        withPhone { phone, api, engine ->
            val pending = TestNotification(ready = CompletableDeferred())
            phone.start(pending)
            runCurrent()
            phone.onBackgrounded()
            pending.ready.complete(true)
            runCurrent()
            assertTrue(pending.closed)
            phone.start(TestNotification(ready = CompletableDeferred(false)))
            runCurrent()
            assertEquals(PhoneNotice.Background, phone.notice)
            assertNull(phone.deadline)
            assertTrue(api.registerCalls.isEmpty())
            phone.start(null)
            runCurrent()
            phone.onBackgrounded()
            runCurrent()
            assertEquals(PhoneNotice.LeftApp, phone.notice)
            assertEquals(1, engine.closedHandles.size)
            val running = TestNotification()
            phone.start(running)
            runCurrent()
            phone.chooseDuration(240)
            assertEquals(14_400_000L, running.updates.last().second)
            running.visible = false
            phone.onBackgrounded()
            runCurrent()
            assertTrue(running.closed)
            assertEquals(AndroidNodeHostStatus.Idle, phone.state.value.status)
            assertEquals(2, engine.closedHandles.size)
        }
    }

    @Test
    fun confirmedRemoteRemovalRetiresTheSessionPendingStartsAndUnlinkRetries() = runTest {
        withPhone { phone, api, engine ->
            val service = RemoteDeviceDirectoryFixture.FakeService()
            val device =
                RemoteDeviceItem("host-1", "Pixel", accessAllowed = false, isAndroidHost = true)
            service.listDevicesHandler = { listOf(device) }
            val model =
                RemoteDeviceDirectoryModel(
                    service,
                    { true },
                    snapshotClock = testScheduler.timeSource,
                    phone = phone,
                ) {
                    throw it
                }
            try {
                val running = TestNotification()
                runStep {
                    model.setOpen(true, catalogOpen = false)
                    phone.start(running)
                }
                runStep { engine.sendEvent(EmbeddedHostEvent.Ready) }
                val original = phone.link.value
                assertEquals(device.id, original.linkedId)
                service.listDevicesHandler = { emptyList() }
                runStep { model.onExternalChange() }
                assertTrue(running.closed)
                assertEquals(AndroidNodeHostStatus.Idle, phone.state.value.status)
                assertEquals(1, engine.closedHandles.size)
                assertNull(phone.deadline)

                service.listDevicesHandler = { listOf(device) }
                runStep { model.onExternalChange() }
                val promotion = TestNotification(ready = CompletableDeferred())
                runStep { model.startPhone(original, promotion) }
                service.listDevicesHandler = { emptyList() }
                runStep { model.onExternalChange() }
                runStep { promotion.ready.complete(true) }
                assertTrue(promotion.closed)
                assertNull(phone.deadline)
                assertEquals(1, api.registerCalls.size)

                // After promotion, the host can still be waiting for keys before registration.
                service.listDevicesHandler = { listOf(device) }
                runStep { model.onExternalChange() }
                val keys = CompletableDeferred<List<AndroidHostTicketKey>>()
                api.fetchKeysHandler = { keys.await() }
                runStep { model.startPhone(original, TestNotification()) }
                assertEquals(AndroidNodeHostStatus.Starting, phone.state.value.status)
                service.listDevicesHandler = { emptyList() }
                runStep { model.onExternalChange() }
                runStep { keys.complete(listOf(AndroidHostTicketKey("k1", "A".repeat(43)))) }
                assertEquals(1, api.registerCalls.size)
                assertEquals(AndroidNodeHostStatus.Idle, phone.state.value.status)
                assertTrue(phone.link.value.needsConfirmation(inApp = false))

                // A second absence during a newly confirmed start is not another removal.
                val replacement = TestNotification(ready = CompletableDeferred())
                runStep { model.startPhone(phone.link.value, replacement) }
                runStep { model.onExternalChange() }
                assertFalse(replacement.closed)
                runStep { phone.stop() }

                service.listDevicesHandler = { listOf(device) }
                runStep { model.onExternalChange() }
                api.deleteHandler = { throw ApiFailure.Network(IOException("offline")) }
                runStep { model.unlinkPhone(phone.link.value) { fail("Deletion failed") } }
                val retry = phone.link.value
                assertTrue(retry.retryUnlink)
                service.listDevicesHandler = { emptyList() }
                runStep { model.onExternalChange() }
                val stale = CompletableDeferred<List<RemoteDeviceItem>>()
                service.listDevicesHandler = { stale.await() }
                runStep { model.onExternalChange() }
                service.listDevicesHandler = { throw httpError(400, message = "Read failed") }
                runStep { model.onExternalChange() }
                runStep { stale.complete(listOf(device)) }
                assertEquals(
                    RemoteDeviceReadFailure.Transient,
                    model.uiState.value.directoryFailure,
                )
                assertNull(model.uiState.value.deviceById(device.id))
                assertTrue(phone.link.value.canStart)
                assertTrue(phone.link.value.needsConfirmation(inApp = false))
                runStep {
                    model.startPhone(original, null)
                    model.unlinkPhone(retry) { fail("Stale retry") }
                }
                assertEquals(listOf(device.id), api.deleteCalls)
                assertEquals(1, api.registerCalls.size)
            } finally {
                model.viewModelScope.cancel()
            }
        }
    }

    @Test
    fun restoringALinkStaysOfflineAndFailedUnlinkPreservesTheSlot() = runTest {
        withPhone { phone, _, _ ->
            phone.start(null)
            runCurrent()
            assertEquals("host-1", phone.state.value.hostId)
        }
        withPhone { phone, api, engine ->
            assertEquals("host-1", phone.state.value.hostId)
            assertEquals(AndroidNodeHostStatus.Idle, phone.state.value.status)
            assertTrue(engine.createdIdentities.isEmpty())
            assertTrue(api.registerCalls.isEmpty())
            api.deleteHandler = { throw ApiFailure.Network(IOException("offline")) }
            phone.unlink { fail("Unconfirmed unlink") }
            runCurrent()
            assertEquals("host-1", phone.state.value.hostId)
            assertTrue(phone.link.value.retryUnlink)
            phone.start(null)
            runCurrent()
            assertTrue(api.registerCalls.isEmpty())
            api.deleteHandler = {}
            var removed: String? = null
            phone.unlink { removed = it }
            runCurrent()
            assertEquals("host-1", removed)
            assertNull(phone.state.value.hostId)
            assertEquals(PhoneLink.Unlinked, phone.link.value)
            assertTrue(phone.link.value.needsConfirmation(inApp = false))
        }
    }

    @Test
    fun closeImmediatelyDiscardsActiveHostWithoutBlocking() = runTest {
        val (controller, _, engine) = newController()
        startAndDrain(controller)

        controller.close()

        assertStatus(controller, AndroidNodeHostStatus.Idle)
        assertEquals(1, engine.discardedHandles.size)
        assertEquals(1, engine.networkWatchersClosed.get())
    }

    @Test
    fun closeRacingUnlinkDoesNotThrowOrClearIdentityPostClose() = runTest {
        // 1. close() + ApiTransport.close() firing mid-deleteHost (hostId != null):
        // unlink() catches the post-close IllegalStateException cleanly and does not wipe disk.
        run {
            val dir = File(tempDir.root, "unlink-close-delete-store")
            val storageKey = scopeHash(listOf("https://api.example/", "user-1", "org-1"))
            val backing = FileAndroidHostIdentityStore(directoryProvider = { dir }, storageKey)
            val clearCalls = AtomicInteger(0)
            val store =
                object : AndroidHostIdentityStore by backing {
                    override fun clear() {
                        clearCalls.incrementAndGet()
                        backing.clear()
                    }
                }
            val api = FakeHostApi()
            val (controller, _, _) = newController(api = api, identityStore = store)
            startAndDrain(controller)

            val deleteBarrier = SuspendGate()
            api.deleteHandler = {
                deleteBarrier.hold()
                throw IllegalStateException("API owner has closed")
            }

            val unlinkJob = launch { controller.unlink() }
            advanceUntilIdle()
            assertTrue(deleteBarrier.started.isCompleted)

            // Simulate CanonicalWorkspaceSession.close() retiring the controller and ApiTransport.
            controller.close()
            settleAfter { deleteBarrier.release.complete(Unit) }
            unlinkJob.join()

            assertEquals(0, clearCalls.get())
            assertEquals("host-1", backing.read()?.hostId)
            assertStatus(controller, AndroidNodeHostStatus.Idle)
            assertNull(controller.state.value.hostId)
        }

        // 2. close() firing during unlink() when hostId == null:
        // unlink() must not enter NonCancellable clear() and delete a workspace's persisted file.
        run {
            val dir = File(tempDir.root, "unlink-close-no-host-store")
            val storageKey = scopeHash(listOf("https://api.example/", "user-1", "org-1"))
            val backing = FileAndroidHostIdentityStore(directoryProvider = { dir }, storageKey)
            val persisted = backing.getOrCreateInstallationId()
            val clearCalls = AtomicInteger(0)
            var onRead: () -> Unit = {}
            val store =
                object : AndroidHostIdentityStore by backing {
                    override fun read(): StoredAndroidHostIdentity? {
                        val value = backing.read()
                        onRead()
                        return value
                    }

                    override fun clear() {
                        clearCalls.incrementAndGet()
                        backing.clear()
                    }
                }
            val (controller, api, _) = newController(identityStore = store)
            onRead = { controller.close() }

            settleAfter { controller.unlink() }

            assertTrue(api.deleteCalls.isEmpty())
            assertEquals(0, clearCalls.get())
            assertEquals(persisted, backing.read())
            assertStatus(controller, AndroidNodeHostStatus.Idle)
        }
    }

    @Test
    fun wireCodecsPreserveIntegerTimestampsForAblyAndCanonicalAndroidRegistrationPayload() =
        runTest {
            val tokenJson =
                encodeRealtimeTokenForRust(
                        NodeHostRealtimeToken(
                            keyName = "app.key",
                            ttl = 3_600_000.0,
                            timestamp = 1_766_412_345_678.0,
                            capability = """{"ch":["presence"]}""",
                            clientId = "host-1",
                            nonce = "nonce-1",
                            mac = "mac-1",
                        ),
                    )
                    .decodeToString()
            val parsedToken = OkouJson.parseToJsonElement(tokenJson).jsonObject
            assertEquals("1766412345678", parsedToken["timestamp"]?.jsonPrimitive?.content)
            assertEquals("3600000", parsedToken["ttl"]?.jsonPrimitive?.content)
            assertFalse(tokenJson.contains("E12"))
            assertFalse(tokenJson.contains(".0"))

            val accessJson =
                encodeV3AccessForRust(
                        NodeHostV3Access(
                            control = 3L,
                            network = 2L,
                            generation = 4L,
                            members =
                                listOf(
                                    NodeHostV3AccessMembersItem("m1", control = 1L, network = 0L),
                                ),
                        ),
                    )
                    .decodeToString()
            val parsedAccess = OkouJson.parseToJsonElement(accessJson).jsonObject
            assertEquals("3", parsedAccess["control"]?.jsonPrimitive?.content)
            assertEquals(1, parsedAccess["members"]?.jsonArray?.size)

            assertTrue(parseConfigureRelaysChanged("""{"changed":true}""".encodeToByteArray()))
            assertFalse(parseConfigureRelaysChanged("""{"changed":false}""".encodeToByteArray()))
            expectFailure<IOException> {
                parseConfigureRelaysChanged("not-json".encodeToByteArray())
            }

            // Exercise all CanonicalAndroidNodeHostApi routes against MockWebServer.
            MockWebServer().use { server ->
                val hostId = "11111111-1111-4111-8111-111111111111"
                server.enqueueBody(
                    """{"keys":[{"kid":"k1","publicKey":"${"B".repeat(43)}"}]}""",
                    """{"hostId":"$hostId","connectionGeneration":1,"rendezvous":false,"v3Channel":"ch-1","irohRelays":["https://relay.example"],"irohRelayToken":"okr1.abc"}""",
                )
                server.enqueueBody(
                    """{"ok":true,"hostId":"$hostId","irohRelays":["https://relay.example"],"irohRelayToken":"okr1.def"}""",
                    """{"keyName":"app.key","ttl":3600000,"timestamp":1766412345678,"capability":"{}","clientId":"$hostId","nonce":"n1","mac":"m1"}""",
                )
                server.enqueueBody(
                    """{"control":2,"network":1,"generation":3,"members":[{"memberId":"u1","control":1,"network":0}]}""",
                    """{"ok":true,"hostId":"$hostId"}""",
                )
                server.enqueue(MockResponse().setResponseCode(204))

                server
                    .testApiTransport("0.197.1") { "tok" }
                    .use { transport ->
                        val api = CanonicalAndroidNodeHostApi(transport)
                        val transportReg =
                            AndroidHostTransportRegistration(
                                endpointId = "c".repeat(64),
                                endpointProof = "proof",
                                proofTimestamp = 1_700_000_000L,
                            )

                        val keys = api.fetchTicketKeys()
                        assertEquals("k1", keys.single().kid)
                        fun assertPath(path: String) =
                            assertEquals(path, server.requireRequest().path)
                        val keysReq = server.requireRequest()
                        assertEquals("/api/node-tunnel/keys", keysReq.path)
                        assertNull(keysReq.getHeader("Authorization"))

                        val reg =
                            api.register(
                                installationId = "22222222-2222-4222-8222-222222222222",
                                hostName = "Pixel 9",
                                appVersion = "0.197.1",
                                osVersion = "Android 17",
                                transport = transportReg,
                            )
                        assertEquals(hostId, reg.hostId)
                        val regReq = server.requireRequest()
                        assertEquals("/api/node-tunnel/v3/register", regReq.path)
                        assertEquals("Bearer tok", regReq.getHeader("Authorization"))
                        val regBody = OkouJson.parseToJsonElement(regReq.body.readUtf8()).jsonObject
                        assertEquals("android", regBody["hostKind"]?.jsonPrimitive?.content)
                        assertEquals(
                            listOf("node.tunnel.v3", "node.v3.presence.v1", "node.service.v1"),
                            regBody["supportedCapabilities"]?.jsonArray?.map {
                                (it as JsonPrimitive).content
                            },
                        )
                        val perms = regBody["permissions"] as JsonObject
                        assertEquals("false", perms["accessibility"]?.jsonPrimitive?.content)
                        assertEquals("false", perms["screenRecording"]?.jsonPrimitive?.content)
                        assertFalse(perms.containsKey("automation"))

                        val synced =
                            api.syncState(
                                hostId = hostId,
                                connectionGeneration = 1L,
                                installationId = "22222222-2222-4222-8222-222222222222",
                                hostName = "Pixel 9",
                                appVersion = "0.197.1",
                                osVersion = "Android 17",
                                transport = transportReg,
                            )
                        assertEquals("okr1.def", synced.relayToken)
                        assertPath("/api/node-tunnel/v3/state")

                        val realtimeBytes = api.realtimeToken(hostId, 1L).decodeToString()
                        assertTrue(realtimeBytes.contains("\"timestamp\":1766412345678"))
                        assertTrue(realtimeBytes.contains("\"ttl\":3600000"))
                        assertPath("/api/node-tunnel/v3/realtime-token")

                        val accessBytes = api.v3Access(hostId, 1L).decodeToString()
                        assertTrue(accessBytes.contains("\"generation\":3"))
                        assertPath("/api/computer-use/hosts/$hostId/v3-access")

                        api.unregister(hostId, 1L)
                        assertPath("/api/node-tunnel/v3/unregister")

                        api.deleteHost(hostId)
                        server.requireRequest("DELETE", "/api/remote-devices/$hostId")
                    }
            }
        }
}
