package ai.okou.android.remotedevices

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.OkouJson
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.remotedevices.NodeHostRealtimeToken
import ai.okou.android.api.generated.remotedevices.NodeHostV3Access
import ai.okou.android.api.generated.remotedevices.NodeHostV3AccessMembersItem
import ai.okou.android.api.scopeHash
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidNodeHostControllerTest {
    @get:Rule val tempDir = TemporaryFolder()

    private class FakeHostEngine : EmbeddedNodeHostEngine {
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

    private class FakeHostApi : AndroidNodeHostApi {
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
                    AndroidHostDeviceInfo(
                        hostName = "Pixel 9",
                        appVersion = "0.197.1",
                        osVersion = "Android 17",
                    )
                },
                dispatcher = dispatcher,
            )
        return Triple(controller, api, engine)
    }

    @Test
    fun staysCompletelyIdleWithoutTouchingDiskEngineOrNetworkUntilStarted() = runTest {
        val dir = File(tempDir.root, "lazy-store")
        val (controller, api, engine) = newController(dir = dir)
        advanceUntilIdle()

        assertEquals(AndroidNodeHostStatus.Idle, controller.state.value.status)
        assertNull(controller.state.value.hostId)
        assertFalse(dir.exists())
        assertTrue(api.registerCalls.isEmpty())
        assertTrue(engine.createdIdentities.isEmpty())

        // Background notification while idle is a zero-cost no-op.
        controller.requestBackgroundStop()
        advanceUntilIdle()
        assertFalse(dir.exists())
        assertTrue(engine.closedHandles.isEmpty())

        // Pausing while idle must stay Idle instead of fabricating Paused(hostId = null).
        controller.pause()
        advanceUntilIdle()
        assertEquals(AndroidNodeHostStatus.Idle, controller.state.value.status)
        assertNull(controller.state.value.hostId)
        assertFalse(dir.exists())
        controller.close()
    }

    @Test
    fun startDrivesEventsRepliesRelaysSessionsAndStopUnregistersAfterLocalClose() = runTest {
        val dir = File(tempDir.root, "full-flow")
        val (controller, api, engine) = newController(dir = dir)
        engine.configureRelaysReturn = true

        controller.start(relayOnly = true)
        advanceUntilIdle()

        assertEquals(AndroidNodeHostStatus.Connecting, controller.state.value.status)
        assertEquals("host-1", controller.state.value.hostId)
        assertEquals(1, engine.startedParams.size)
        assertTrue(engine.startedParams.single().relayOnly)
        // Initial state sync + follow-up state sync because configureRelays returned true.
        assertEquals(2, api.syncStateCalls.size)

        engine.sendEvent(EmbeddedHostEvent.Ready)
        engine.sendEvent(EmbeddedHostEvent.ActiveSessions(2))
        engine.sendEvent(EmbeddedHostEvent.RealtimeToken(replyId = 101L))
        engine.sendEvent(EmbeddedHostEvent.Access(replyId = 102L))
        engine.sendEvent(EmbeddedHostEvent.TicketKeys(replyId = 103L))
        advanceUntilIdle()

        assertEquals(AndroidNodeHostStatus.Online, controller.state.value.status)
        assertEquals(2, controller.state.value.activeSessions)
        assertEquals(3, engine.replies.size)
        assertEquals(101L, engine.replies[0].second)
        assertTrue(engine.replies[0].third!!.contains("\"timestamp\":1700000000000"))
        assertEquals(102L, engine.replies[1].second)
        assertTrue(engine.replies[1].third!!.contains("\"control\":1"))
        assertEquals(103L, engine.replies[2].second)
        assertTrue(engine.replies[2].third!!.contains("\"kid\":\"k1\""))

        engine.sendEvent(EmbeddedHostEvent.Offline)
        advanceUntilIdle()
        assertEquals(AndroidNodeHostStatus.Offline, controller.state.value.status)

        controller.pause()
        advanceUntilIdle()
        assertEquals(AndroidNodeHostStatus.Paused, controller.state.value.status)
        assertEquals("host-1", controller.state.value.hostId)
        assertEquals(0, controller.state.value.activeSessions)
        assertEquals(1, engine.networkWatchersClosed.get())
        assertEquals(listOf("host-1" to 1L), api.unregisterCalls)

        // Backgrounding while already paused must preserve Paused.
        controller.onAppBackgrounded()
        advanceUntilIdle()
        assertEquals(AndroidNodeHostStatus.Paused, controller.state.value.status)

        // Restarting after pause reuses the same persisted installationId.
        val firstInstallId = api.registerCalls.single()
        controller.start()
        advanceUntilIdle()
        assertEquals(2, api.registerCalls.size)
        assertEquals(firstInstallId, api.registerCalls[1])

        // Network failure during unregister must not prevent local stop.
        api.unregisterHandler = { _, _ -> throw ApiFailure.Network(IOException("offline")) }
        controller.stop()
        advanceUntilIdle()
        assertEquals(AndroidNodeHostStatus.Idle, controller.state.value.status)
        assertEquals(2, engine.closedHandles.size)
        controller.close()
    }

    @Test
    fun lateRegistrationAndLateRepliesFromRetiredGenerationsAreIgnoredAndCleanedUp() = runTest {
        val registerGate = CompletableDeferred<AndroidHostRegistered>()
        val api = FakeHostApi()
        api.registerHandler = { _, _ -> withContext(NonCancellable) { registerGate.await() } }
        val (controller, _, engine) = newController(api = api)

        controller.start()
        advanceUntilIdle()
        assertEquals(AndroidNodeHostStatus.Starting, controller.state.value.status)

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
        assertEquals(AndroidNodeHostStatus.Idle, controller.state.value.status)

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
        controller.start()
        advanceUntilIdle()
        engine.sendEvent(EmbeddedHostEvent.RealtimeToken(replyId = 55L))
        advanceUntilIdle()

        val stopSecond = launch { controller.stop() }
        advanceUntilIdle()
        tokenGate.complete("""{"keyName":"k"}""".encodeToByteArray())
        advanceUntilIdle()
        stopSecond.join()

        assertTrue(engine.replies.isEmpty())
        assertEquals(AndroidNodeHostStatus.Idle, controller.state.value.status)
        controller.close()
    }

    @Test
    fun mapsQuotaUpgradeAuthAndAuthorityLossErrorsAndTearsDownLocalHost() = runTest {
        // 1. Workspace quota reached (403 COMPUTER_LIMIT_REACHED)
        run {
            val api = FakeHostApi()
            api.registerHandler = { _, _ ->
                throw ApiFailure.Http(403, "COMPUTER_LIMIT_REACHED", "Limit reached", null)
            }
            val (controller, _, engine) = newController(api = api)
            controller.start()
            advanceUntilIdle()
            assertEquals(AndroidNodeHostStatus.Error, controller.state.value.status)
            assertEquals(AndroidNodeHostError.QuotaReached, controller.state.value.error)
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
            controller.start()
            advanceUntilIdle()
            assertEquals(AndroidNodeHostStatus.Error, controller.state.value.status)
            assertEquals(
                AndroidNodeHostError.UpgradeRequired("0.200.0"),
                controller.state.value.error,
            )
            controller.close()
        }

        // 3. Mid-session 401 on realtimeToken tears down the active local host, preserves Error
        // across backgrounding, and allows an immediate clean retry without handle theft.
        run {
            val api = FakeHostApi()
            var failRealtime = true
            api.realtimeTokenHandler = { _, _ ->
                if (failRealtime) {
                    throw ApiFailure.Http(401, null, "expired", null)
                }
                """{"keyName":"k","timestamp":1700000000000,"capability":"{}","nonce":"n","mac":"m"}"""
                    .encodeToByteArray()
            }
            val (controller, _, engine) = newController(api = api)
            controller.start()
            advanceUntilIdle()
            engine.sendEvent(EmbeddedHostEvent.RealtimeToken(replyId = 77L))
            advanceUntilIdle()
            assertEquals(AndroidNodeHostStatus.Error, controller.state.value.status)
            assertEquals(AndroidNodeHostError.Authentication, controller.state.value.error)
            assertEquals(1, engine.closedHandles.size)
            assertEquals(null, engine.replies.single().third)

            // Backgrounding or pausing while already in Error must not wipe the error state.
            controller.onAppBackgrounded()
            controller.pause()
            advanceUntilIdle()
            assertEquals(AndroidNodeHostStatus.Error, controller.state.value.status)
            assertEquals(AndroidNodeHostError.Authentication, controller.state.value.error)

            // Immediate retry after terminal failure starts a fresh host cleanly.
            failRealtime = false
            controller.start()
            advanceUntilIdle()
            assertEquals(AndroidNodeHostStatus.Connecting, controller.state.value.status)
            assertEquals(2, engine.startedParams.size)
            controller.close()
        }

        // 4. Mid-session 409 HOST_CONNECTION_INVALID on v3Access tears down without deadlocking.
        run {
            val api = FakeHostApi()
            api.v3AccessHandler = { _, _ ->
                throw ApiFailure.Http(409, "HOST_CONNECTION_INVALID", "Superseded", null)
            }
            val (controller, _, engine) = newController(api = api)
            controller.start()
            advanceUntilIdle()
            engine.sendEvent(EmbeddedHostEvent.Access(replyId = 88L))
            advanceUntilIdle()
            assertEquals(AndroidNodeHostStatus.Error, controller.state.value.status)
            assertEquals(AndroidNodeHostError.ConnectionInvalid, controller.state.value.error)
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
            controller.start()
            advanceUntilIdle()
            assertEquals(AndroidNodeHostStatus.Error, controller.state.value.status)
            assertEquals(AndroidNodeHostError.Network, controller.state.value.error)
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
                if (fetchCount > 1) {
                    throw ApiFailure.UpdateRequired(RequiredUpdate("0.201.0"))
                }
                listOf(AndroidHostTicketKey(kid = "k1", publicKey = "A".repeat(43)))
            }
            val (controller, _, engine) = newController(api = api)
            controller.start()
            advanceUntilIdle()
            engine.sendEvent(EmbeddedHostEvent.TicketKeys(replyId = 99L))
            advanceUntilIdle()
            assertEquals(AndroidNodeHostStatus.Error, controller.state.value.status)
            assertEquals(
                AndroidNodeHostError.UpgradeRequired("0.201.0"),
                controller.state.value.error,
            )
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
                ApiFailure.Http(401, null, "expired", null) to AndroidNodeHostError.Authentication,
                ApiFailure.Http(409, "HOST_CONNECTION_INVALID", "superseded", null) to
                    AndroidNodeHostError.ConnectionInvalid,
                ApiFailure.UpdateRequired(RequiredUpdate("0.202.0")) to
                    AndroidNodeHostError.UpgradeRequired("0.202.0"),
            )
        for ((failure, expectedError) in cases) {
            val api = FakeHostApi()
            api.realtimeTokenHandler = { _, _ -> throw failure }
            val engine = FakeHostEngine().apply { closeEventsOnNullReply = true }
            val (controller, _, _) =
                newController(
                    api = api,
                    engine = engine,
                    dispatcher = UnconfinedTestDispatcher(testScheduler),
                )
            controller.start()
            advanceUntilIdle()
            engine.sendEvent(EmbeddedHostEvent.RealtimeToken(replyId = 301L))
            advanceUntilIdle()

            assertEquals(AndroidNodeHostStatus.Error, controller.state.value.status)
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
                throw ApiFailure.Http(401, null, "expired", null)
            }
            val engine =
                FakeHostEngine().apply {
                    closeEventsOnNullReply = true
                    emitReadyBeforeCloseOnNullReply = true
                }
            val (controller, _, _) =
                newController(api = api, engine = engine, dispatcher = latchingDispatcher)
            controller.start()
            advanceUntilIdle()
            assertEquals(AndroidNodeHostStatus.Connecting, controller.state.value.status)

            // Start an in-flight v3Access callback before realtimeToken latches termination.
            engine.sendEvent(EmbeddedHostEvent.Access(replyId = 303L))
            runCurrent()
            engine.sendEvent(EmbeddedHostEvent.RealtimeToken(replyId = 302L))
            runCurrent()

            // terminateFromSession(Authentication) is still held while driveEventLoop has already
            // stopped on the latched terminatingGeneration without accepting Ready or Network.
            assertEquals(1, held.size)
            assertEquals(AndroidNodeHostStatus.Connecting, controller.state.value.status)
            assertNull(controller.state.value.error)

            // A 200 v3Access response completing after terminatingGeneration is latched must fail
            // closed with a null reply rather than admitting sessions into a terminating host.
            accessGate.complete("""{"control":1,"network":0,"generation":1}""".encodeToByteArray())
            runCurrent()
            assertEquals(
                listOf(302L to null, 303L to null),
                engine.replies.map { it.second to it.third },
            )

            while (held.isNotEmpty()) {
                val (context, block) = held.removeFirst()
                delegate.dispatch(context, block)
            }
            advanceUntilIdle()

            assertEquals(AndroidNodeHostStatus.Error, controller.state.value.status)
            assertEquals(AndroidNodeHostError.Authentication, controller.state.value.error)
            assertEquals(1, engine.closedHandles.size)
            assertEquals(
                listOf(302L to null, 303L to null),
                engine.replies.map { it.second to it.third },
            )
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
        controller.start()
        advanceUntilIdle()
        assertEquals("host-1", controller.state.value.hostId)

        var unlinkJob: Job? = null
        onClear = { unlinkJob?.cancel() }
        unlinkJob = launch { controller.unlink() }
        advanceUntilIdle()

        assertEquals(listOf("host-1"), api.deleteCalls)
        assertNull(backing.read())
        assertEquals(AndroidNodeHostStatus.Idle, controller.state.value.status)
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
            controller.start()
            advanceUntilIdle()
            assertEquals(AndroidNodeHostStatus.Error, controller.state.value.status)
            assertEquals(AndroidNodeHostError.Network, controller.state.value.error)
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

            controller.start()
            advanceUntilIdle()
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
            assertEquals(AndroidNodeHostStatus.Idle, controller.state.value.status)
            assertNull(controller.state.value.hostId)
            controller.close()
        }
    }

    @Test
    fun unlinkDeletesServerHostAndClearsPersistedInstallationId() = runTest {
        val dir = File(tempDir.root, "unlink-store")
        val (controller, api, engine) = newController(dir = dir)
        controller.start()
        advanceUntilIdle()
        val firstInstallId = api.registerCalls.single()

        controller.unlink()
        advanceUntilIdle()

        assertEquals(listOf("host-1"), api.deleteCalls)
        assertEquals(AndroidNodeHostStatus.Idle, controller.state.value.status)
        assertNull(controller.state.value.hostId)
        assertEquals(1, engine.closedHandles.size)

        // Starting again after unlink allocates a brand-new installationId.
        controller.start()
        advanceUntilIdle()
        val secondInstallId = api.registerCalls[1]
        assertNotEquals(firstInstallId, secondInstallId)
        UUID.fromString(secondInstallId)
        controller.close()
    }

    @Test
    fun workspacesIsolatePersistedIdentityAndColdReopenUnlinkDeletesPersistedHost() = runTest {
        val sharedDir = File(tempDir.root, "multi-workspace-store")
        val apiA =
            FakeHostApi().apply {
                registerHandler = { _, _ ->
                    AndroidHostRegistered(
                        hostId = "host-ws-a",
                        connectionGeneration = 1L,
                        v3Channel = "ch-a",
                        relayUrls = listOf("https://relay.example"),
                        relayToken = "okr1.a",
                    )
                }
            }
        val apiB =
            FakeHostApi().apply {
                registerHandler = { _, _ ->
                    AndroidHostRegistered(
                        hostId = "host-ws-b",
                        connectionGeneration = 1L,
                        v3Channel = "ch-b",
                        relayUrls = listOf("https://relay.example"),
                        relayToken = "okr1.b",
                    )
                }
            }
        val apiOtherUser =
            FakeHostApi().apply {
                registerHandler = { _, _ ->
                    AndroidHostRegistered(
                        hostId = "host-user-2",
                        connectionGeneration = 1L,
                        v3Channel = "ch-u2",
                        relayUrls = listOf("https://relay.example"),
                        relayToken = "okr1.u2",
                    )
                }
            }
        val (controllerA, _, _) =
            newController(api = apiA, dir = sharedDir, userId = "user-1", workspaceId = "org-a")
        val (controllerB, _, _) =
            newController(api = apiB, dir = sharedDir, userId = "user-1", workspaceId = "org-b")
        val (controllerOtherUser, _, _) =
            newController(
                api = apiOtherUser,
                dir = sharedDir,
                userId = "user-2",
                workspaceId = "org-a",
            )

        controllerA.start()
        controllerB.start()
        controllerOtherUser.start()
        advanceUntilIdle()

        val installA = apiA.registerCalls.single()
        val installB = apiB.registerCalls.single()
        val installOtherUser = apiOtherUser.registerCalls.single()
        assertNotEquals(installA, installB)
        assertNotEquals(installA, installOtherUser)
        assertNotEquals(installB, installOtherUser)

        // Unlinking workspace A deletes only workspace A's host and persisted identity.
        controllerA.unlink()
        advanceUntilIdle()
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
            newController(api = coldApiB, dir = sharedDir, userId = "user-1", workspaceId = "org-b")
        coldControllerB.unlink()
        advanceUntilIdle()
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
        reopenOtherUser.start()
        advanceUntilIdle()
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
                    throw ApiFailure.Http(503, "UNAVAILABLE", "try again", null)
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
        controller.start()
        advanceUntilIdle()

        assertEquals(2, api.syncStateCalls.size)
        assertEquals(1, engine.registrationCounter.get())

        // AddressChanged triggers a fresh registration and syncState call.
        engine.sendEvent(EmbeddedHostEvent.Ready)
        engine.sendEvent(EmbeddedHostEvent.AddressChanged)
        advanceUntilIdle()
        assertEquals(AndroidNodeHostStatus.Online, controller.state.value.status)
        assertEquals(3, api.syncStateCalls.size)
        assertEquals(2, engine.registrationCounter.get())

        // One-shot RefreshCredentials survives transient syncState failures, renews relays,
        // and republishes the refreshed endpoint registration.
        nextRelayToken = "okr1.rotated"
        engine.configureRelaysReturn = true
        failRemaining = 2
        engine.sendEvent(EmbeddedHostEvent.RefreshCredentials)
        advanceUntilIdle()

        assertEquals(7, api.syncStateCalls.size)
        assertEquals("okr1.rotated", engine.relayConfigs.last().second)

        // Extended outage exhausting all bounded retries terminates cleanly (no infinite spin),
        // then recovers automatically once Ready signals reconnect.
        nextRelayToken = "okr1.after-outage"
        engine.configureRelaysReturn = false
        failRemaining = 6
        engine.sendEvent(EmbeddedHostEvent.RefreshCredentials)
        advanceUntilIdle()

        // 1 initial attempt + 5 bounded retries = 6 failed syncState calls.
        assertEquals(13, api.syncStateCalls.size)
        assertEquals("okr1.rotated", engine.relayConfigs.last().second)

        engine.sendEvent(EmbeddedHostEvent.Ready)
        advanceUntilIdle()

        assertEquals(14, api.syncStateCalls.size)
        assertEquals("okr1.after-outage", engine.relayConfigs.last().second)

        // Ready arriving WHILE the final (6th) retry attempt is in flight must not lose its wakeup
        // if that 6th attempt then fails transiently: a 7th sync must immediately run and recover.
        val finalAttemptStarted = CompletableDeferred<Unit>()
        val finalAttemptGate = CompletableDeferred<Unit>()
        nextRelayToken = "okr1.ready-in-flight"
        failRemaining = 6
        val baseHandler = api.syncStateHandler
        api.syncStateHandler = { hostId, gen, transport ->
            if (failRemaining == 1) {
                finalAttemptStarted.complete(Unit)
                finalAttemptGate.await()
            }
            baseHandler(hostId, gen, transport)
        }
        engine.sendEvent(EmbeddedHostEvent.RefreshCredentials)
        advanceUntilIdle()
        // 5 failures completed; 6th attempt is currently suspended in flight.
        assertTrue(finalAttemptStarted.isCompleted)
        assertEquals(20, api.syncStateCalls.size)
        engine.sendEvent(EmbeddedHostEvent.Ready)
        runCurrent()
        finalAttemptGate.complete(Unit)
        advanceUntilIdle()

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
        assertTrue(runCatching { store.read() }.exceptionOrNull() is IOException)
        assertTrue(
            runCatching { store.getOrCreateInstallationId() }.exceptionOrNull() is IOException,
        )
        assertEquals(corruptJson, file.readText(Charsets.UTF_8))

        val (controller, api, engine) = newController(identityStore = store)
        controller.start()
        advanceUntilIdle()
        assertEquals(AndroidNodeHostStatus.Error, controller.state.value.status)
        assertEquals(AndroidNodeHostError.Network, controller.state.value.error)
        assertTrue(api.registerCalls.isEmpty())
        assertTrue(engine.createdIdentities.isEmpty())
        assertEquals(corruptJson, file.readText(Charsets.UTF_8))

        // Explicit unlink() clears a corrupt identity file cleanly so the user can recover.
        controller.unlink()
        advanceUntilIdle()
        assertEquals(AndroidNodeHostStatus.Idle, controller.state.value.status)
        assertNull(controller.state.value.hostId)
        assertFalse(file.exists())
        assertTrue(api.deleteCalls.isEmpty())

        controller.start()
        advanceUntilIdle()
        assertEquals(AndroidNodeHostStatus.Connecting, controller.state.value.status)
        assertEquals(1, api.registerCalls.size)
        UUID.fromString(api.registerCalls.single())
        controller.close()

        // 2. Non-UUID installationId is also treated as corrupt and never silently replaced.
        val invalidUuidJson = """{"installationId":"not-a-uuid","hostId":"host-1"}"""
        file.writeText(invalidUuidJson, Charsets.UTF_8)
        assertTrue(runCatching { store.read() }.exceptionOrNull() is IOException)
        assertEquals(invalidUuidJson, file.readText(Charsets.UTF_8))

        // 3. Non-file path (non-empty directory colliding with target path) fails loudly on read()
        // and clear(), and unlink() reports Error instead of throwing or falsely settling to Idle.
        assertTrue(file.delete())
        assertTrue(file.mkdir())
        File(file, "nested").writeText("keep", Charsets.UTF_8)
        assertTrue(runCatching { store.read() }.exceptionOrNull() is IOException)
        assertTrue(runCatching { store.clear() }.exceptionOrNull() is IOException)
        val (blockedUnlinkController, _, _) = newController(identityStore = store)
        blockedUnlinkController.unlink()
        advanceUntilIdle()
        assertEquals(AndroidNodeHostStatus.Error, blockedUnlinkController.state.value.status)
        assertEquals(AndroidNodeHostError.Network, blockedUnlinkController.state.value.error)
        blockedUnlinkController.close()

        // 4. clear() IOException after server delete still surfaces Error (not Idle).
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
                    throw IOException("read-only storage")
                }
            }
        val (clearFailController, clearFailApi, _) =
            newController(identityStore = failingClearStore)
        clearFailController.unlink()
        advanceUntilIdle()
        assertEquals(listOf("host-clear-fail"), clearFailApi.deleteCalls)
        assertEquals(AndroidNodeHostStatus.Error, clearFailController.state.value.status)
        assertEquals(AndroidNodeHostError.Network, clearFailController.state.value.error)
        assertNull(clearFailController.state.value.hostId)
        clearFailController.close()

        // 5. Invalid workspace storage keys are rejected up front.
        for (badKey in listOf("", "  ", "a/b", "a\\b", "..")) {
            assertTrue(
                runCatching { FileAndroidHostIdentityStore({ dir }, badKey) }.exceptionOrNull()
                    is IllegalArgumentException,
            )
        }
    }

    @Test
    fun visibilityTrackerPreservesRotationAndInAppNavigationButStopsOnBackground() = runTest {
        val tracker = AppHostVisibilityTracker()
        val (controller, _, engine) = newController()
        val reg = tracker.attach { controller.requestBackgroundStop() }

        tracker.windowStarted()
        controller.start()
        advanceUntilIdle()
        engine.sendEvent(EmbeddedHostEvent.Ready)
        advanceUntilIdle()
        assertEquals(AndroidNodeHostStatus.Online, controller.state.value.status)

        // Rotation: onStop(changingConfigurations = true) -> onStart() preserves host.
        tracker.windowStopped(changingConfigurations = true)
        tracker.windowStarted()
        advanceUntilIdle()
        assertEquals(AndroidNodeHostStatus.Online, controller.state.value.status)
        assertTrue(engine.closedHandles.isEmpty())

        // Opening in-app AuthenticatedWebActivity: second window starts before first stops.
        tracker.windowStarted()
        tracker.windowStopped(changingConfigurations = false)
        advanceUntilIdle()
        assertEquals(AndroidNodeHostStatus.Online, controller.state.value.status)

        // Backgrounding / locking screen: last visible window stops without config change.
        tracker.windowStopped(changingConfigurations = false)
        advanceUntilIdle()
        assertEquals(AndroidNodeHostStatus.Idle, controller.state.value.status)
        assertEquals(1, engine.closedHandles.size)

        reg.close()
        controller.close()
    }

    @Test
    fun cancellingPauseCallerStillCompletesTeardownAndTransitionsToPaused() = runTest {
        val unregisterStarted = CompletableDeferred<Unit>()
        val unregisterGate = CompletableDeferred<Unit>()
        val api = FakeHostApi()
        api.unregisterHandler = { _, _ ->
            unregisterStarted.complete(Unit)
            unregisterGate.await()
        }
        val (controller, _, engine) = newController(api = api)

        controller.start()
        advanceUntilIdle()
        engine.sendEvent(EmbeddedHostEvent.Ready)
        advanceUntilIdle()

        val pauseJob = launch { controller.pause() }
        unregisterStarted.await()
        assertEquals(AndroidNodeHostStatus.Stopping, controller.state.value.status)
        assertEquals(1, engine.closedHandles.size)

        // Cancelling the caller while bestEffortUnregister is in flight must still settle on
        // Paused rather than stranding state in Stopping.
        pauseJob.cancel()
        runCurrent()
        unregisterGate.complete(Unit)
        advanceUntilIdle()

        assertEquals(AndroidNodeHostStatus.Paused, controller.state.value.status)
        assertEquals(listOf("host-1" to 1L), api.unregisterCalls)
        controller.close()
    }

    @Test
    fun closeImmediatelyDiscardsActiveHostWithoutBlocking() = runTest {
        val (controller, _, engine) = newController()
        controller.start()
        advanceUntilIdle()

        controller.close()

        assertEquals(AndroidNodeHostStatus.Idle, controller.state.value.status)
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
            controller.start()
            advanceUntilIdle()

            val deleteStarted = CompletableDeferred<Unit>()
            val deleteGate = CompletableDeferred<Unit>()
            api.deleteHandler = {
                deleteStarted.complete(Unit)
                deleteGate.await()
                throw IllegalStateException("API owner has closed")
            }

            val unlinkJob = launch { controller.unlink() }
            advanceUntilIdle()
            assertTrue(deleteStarted.isCompleted)

            // Simulate CanonicalWorkspaceSession.close() retiring the controller and ApiTransport.
            controller.close()
            deleteGate.complete(Unit)
            advanceUntilIdle()
            unlinkJob.join()

            assertEquals(0, clearCalls.get())
            assertEquals("host-1", backing.read()?.hostId)
            assertEquals(AndroidNodeHostStatus.Idle, controller.state.value.status)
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

            controller.unlink()
            advanceUntilIdle()

            assertTrue(api.deleteCalls.isEmpty())
            assertEquals(0, clearCalls.get())
            assertEquals(persisted, backing.read())
            assertEquals(AndroidNodeHostStatus.Idle, controller.state.value.status)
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
                                    NodeHostV3AccessMembersItem(
                                        memberId = "m1",
                                        control = 1L,
                                        network = 0L,
                                    ),
                                ),
                        ),
                    )
                    .decodeToString()
            val parsedAccess = OkouJson.parseToJsonElement(accessJson).jsonObject
            assertEquals("3", parsedAccess["control"]?.jsonPrimitive?.content)
            assertEquals(1, parsedAccess["members"]?.jsonArray?.size)

            assertTrue(parseConfigureRelaysChanged("""{"changed":true}""".encodeToByteArray()))
            assertFalse(parseConfigureRelaysChanged("""{"changed":false}""".encodeToByteArray()))
            assertTrue(
                runCatching { parseConfigureRelaysChanged("not-json".encodeToByteArray()) }
                    .exceptionOrNull() is IOException,
            )

            // Exercise all CanonicalAndroidNodeHostApi routes against MockWebServer.
            MockWebServer().use { server ->
                val hostId = "11111111-1111-4111-8111-111111111111"
                server.enqueue(
                    MockResponse()
                        .setBody("""{"keys":[{"kid":"k1","publicKey":"${"B".repeat(43)}"}]}"""),
                )
                server.enqueue(
                    MockResponse()
                        .setBody(
                            """{"hostId":"$hostId","connectionGeneration":1,"rendezvous":false,"v3Channel":"ch-1","irohRelays":["https://relay.example"],"irohRelayToken":"okr1.abc"}""",
                        ),
                )
                server.enqueue(
                    MockResponse()
                        .setBody(
                            """{"ok":true,"hostId":"$hostId","irohRelays":["https://relay.example"],"irohRelayToken":"okr1.def"}""",
                        ),
                )
                server.enqueue(
                    MockResponse()
                        .setBody(
                            """{"keyName":"app.key","ttl":3600000,"timestamp":1766412345678,"capability":"{}","clientId":"$hostId","nonce":"n1","mac":"m1"}""",
                        ),
                )
                server.enqueue(
                    MockResponse()
                        .setBody(
                            """{"control":2,"network":1,"generation":3,"members":[{"memberId":"u1","control":1,"network":0}]}""",
                        ),
                )
                server.enqueue(MockResponse().setBody("""{"ok":true,"hostId":"$hostId"}"""))
                server.enqueue(MockResponse().setResponseCode(204))

                ApiTransport(
                        origin = server.url("/"),
                        tokens = WorkspaceTokenProvider { "tok" },
                        version = "0.197.1",
                        allowLoopbackCleartext = true,
                    )
                    .use { transport ->
                        val api = CanonicalAndroidNodeHostApi(transport)
                        val transportReg =
                            AndroidHostTransportRegistration(
                                endpointId = "c".repeat(64),
                                endpointProof = "proof",
                                proofTimestamp = 1_700_000_000L,
                            )

                        val keys = api.fetchTicketKeys()
                        assertEquals(1, keys.size)
                        assertEquals("k1", keys.single().kid)
                        val keysReq = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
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
                        val regReq = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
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
                        assertEquals(
                            "/api/node-tunnel/v3/state",
                            checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)).path,
                        )

                        val realtimeBytes = api.realtimeToken(hostId, 1L).decodeToString()
                        assertTrue(realtimeBytes.contains("\"timestamp\":1766412345678"))
                        assertTrue(realtimeBytes.contains("\"ttl\":3600000"))
                        assertEquals(
                            "/api/node-tunnel/v3/realtime-token",
                            checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)).path,
                        )

                        val accessBytes = api.v3Access(hostId, 1L).decodeToString()
                        assertTrue(accessBytes.contains("\"generation\":3"))
                        assertEquals(
                            "/api/computer-use/hosts/$hostId/v3-access",
                            checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)).path,
                        )

                        api.unregister(hostId, 1L)
                        assertEquals(
                            "/api/node-tunnel/v3/unregister",
                            checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)).path,
                        )

                        api.deleteHost(hostId)
                        val deleteReq = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                        assertEquals("DELETE", deleteReq.method)
                        assertEquals("/api/remote-devices/$hostId", deleteReq.path)
                    }
            }
        }
}
