package ai.okou.android.chat

import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class AblyRealtimeConnectionTest {
    @Test
    fun userChannelRoutesConnectorAndBillingChangesAlongsideMailAndResync() = runTest {
        AblyProtocolFixture().use { remote ->
            withContext(Dispatchers.IO) {
                AblyRealtimeConnection(
                        "user-a",
                        "org-a",
                        coroutineContext,
                        clientFactory = remote::client,
                        token = remote::jwt,
                    )
                    .use { sdk ->
                        repeat(2) { remote.attach(remote.attachments.receive()) }
                        val connected = sdk.state.first { it.phase == RealtimePhase.Connected }
                        remote.output(
                            "user:user-a",
                            "connector:changed",
                            """{"connectorSlug":"github"}""",
                        )
                        remote.output(
                            "user:user-a",
                            "connector:changed",
                            """{"connectorSlug":"gmail"}""",
                        )
                        remote.message("user:user-a", "connectorPermissionUpdated")
                        remote.message("user:user-a", "billing:changed")
                        sdk.state.first { it.revision >= connected.revision + 4 }

                        assertEquals(
                            ChatChanges(
                                resync = true,
                                mailConnectorSlugs = setOf("gmail"),
                                connectorSlugs = setOf("github", "gmail"),
                                connectorPermissions = true,
                                billing = true,
                            ),
                            sdk.takeObservation().changes,
                        )
                    }
            }
        }
    }

    @Test
    fun slowConsumerReceivesEveryPayloadWithoutBreakingIndependentInvalidations() = runTest {
        AblyProtocolFixture().use { remote ->
            withContext(Dispatchers.IO) {
                AblyRealtimeConnection(
                        "user-a",
                        "org-a",
                        coroutineContext,
                        clientFactory = remote::client,
                        token = remote::jwt,
                    )
                    .use { sdk ->
                        repeat(2) { remote.attach(remote.attachments.receive()) }
                        sdk.state.first { it.phase == RealtimePhase.Connected }
                        val target =
                            RunOutputTarget(
                                "11111111-1111-4111-8111-111111111111",
                                "99999999-9999-4999-8999-999999999999",
                                1,
                            )
                        val name = "run-output:user-a:org-a:${target.runId}"
                        val entered = CompletableDeferred<Unit>()
                        val release = CompletableDeferred<Unit>()
                        val delivered = CompletableDeferred<Unit>()
                        val received = mutableListOf<RunOutputSignal>()
                        val job = launch {
                            sdk.runOutput(target).collect {
                                received += it
                                if (received.size == 1) {
                                    entered.complete(Unit)
                                    release.await()
                                }
                                if (it is RunOutputSignal.Delta && it.value.chunkIndex == 100L)
                                    delivered.complete(Unit)
                            }
                        }
                        assertEquals(name, remote.attachments.receive())
                        remote.attach(name)
                        fun wire(index: Int) =
                            """{"threadId":"${target.threadId}","runId":"${target.runId}","eventId":"cccccccc-cccc-4ccc-8ccc-cccccccccccc","runEventId":"message","createdAt":"2026-11-16T00:00:00Z","chunkIndex":$index,"delta":"prefix"}"""
                        try {
                            remote.output(name, target.runId, wire(0))
                            entered.await()
                            remote.outputBurst(name, target.runId, (1..100).map(::wire))
                            val revision = sdk.state.value.revision
                            remote.message("user:user-a", "threadListChanged")
                            sdk.state.first { it.revision > revision }
                            release.complete(Unit)
                            delivered.await()
                            job.cancelAndJoin()
                            assertEquals(name, remote.detachments.receive())
                            assertEquals(101, received.size)
                            assertEquals(
                                (0L..100L).toList(),
                                received.filterIsInstance<RunOutputSignal.Delta>().map {
                                    it.value.chunkIndex
                                },
                            )
                            assertEquals(RealtimePhase.Connected, sdk.state.value.phase)
                        } finally {
                            release.complete(Unit)
                            job.cancelAndJoin()
                        }
                    }
            }
        }
    }

    @Test
    fun realSdkUsesExistingConnectionForOutputAndDetachesOnlyItsRunChannel() = runTest {
        AblyProtocolFixture().use { remote ->
            withContext(Dispatchers.IO) {
                AblyRealtimeConnection(
                        "user-a",
                        "org-a",
                        coroutineContext,
                        clientFactory = remote::client,
                        token = remote::jwt,
                    )
                    .use { sdk ->
                        repeat(2) { remote.attach(remote.attachments.receive()) }
                        sdk.state.first { it.phase == RealtimePhase.Connected }
                        val target =
                            RunOutputTarget(
                                "11111111-1111-4111-8111-111111111111",
                                "99999999-9999-4999-8999-999999999999",
                                1,
                            )
                        val name = "run-output:user-a:org-a:${target.runId}"
                        val values = Channel<RunOutputSignal>(8)
                        suspend fun next(label: String): RunOutputSignal =
                            try {
                                withTimeout(5_000) { values.receive() }
                            } catch (error: TimeoutCancellationException) {
                                throw AssertionError("No SDK output for $label", error)
                            }
                        val job = launch { sdk.runOutput(target).collect { values.send(it) } }
                        assertEquals(name, remote.attachments.receive())
                        remote.attach(name)
                        val wire =
                            """{"threadId":"${target.threadId}","runId":"${target.runId}","eventId":"cccccccc-cccc-4ccc-8ccc-cccccccccccc","runEventId":"message","createdAt":"2026-11-16T00:00:00Z","chunkIndex":0,"delta":"prefix"}"""
                        remote.output(name, "other-event", wire)
                        remote.output(name, target.runId, wire)
                        assertEquals(
                            "prefix",
                            (next("object payload") as RunOutputSignal.Delta).value.delta,
                        )
                        remote.output(
                            name,
                            target.runId,
                            wire.replace("\"chunkIndex\":0", "\"chunkIndex\":1e0"),
                            encoded = false,
                        )
                        assertEquals(
                            1L,
                            (next("string payload") as RunOutputSignal.Delta).value.chunkIndex,
                        )
                        remote.output(name, target.runId, """{"invalid":true}""")
                        remote.attach(name)
                        assertEquals(RunOutputSignal.Discontinuity, next("reattachment"))
                        job.cancelAndJoin()
                        assertEquals(name, remote.detachments.receive())
                        assertEquals(RealtimePhase.Connected, sdk.state.value.phase)
                        assertEquals(listOf("fixture-jwt-1"), remote.accessTokens)
                        assertTrue(values.tryReceive().isFailure)
                        values.close()
                    }
            }
        }
    }

    @Test
    fun outputDecoderMatchesCanonicalIdentityTimeAndNumericSemantics() {
        val wire =
            """{"threadId":"11111111-1111-4111-8111-111111111111","runId":"99999999-9999-4999-8999-999999999999","eventId":"cccccccc-cccc-4ccc-8ccc-cccccccccccc","runEventId":"message","createdAt":"2026-11-16T00:00:00Z","chunkIndex":0,"delta":""}"""
        assertEquals("", decodeRunOutput(wire).delta)
        assertEquals(
            0L,
            decodeRunOutput(wire.replace("\"chunkIndex\":0", "\"chunkIndex\":0.0")).chunkIndex,
        )
        assertEquals(
            1L,
            decodeRunOutput(wire.replace("\"chunkIndex\":0", "\"chunkIndex\":1e0")).chunkIndex,
        )
        assertEquals("", decodeRunOutput(wire.replace("00:00:00Z", "00:00:00.123456789123Z")).delta)
        for (invalid in
            listOf(
                wire.replace("11111111-1111-4111-8111-111111111111", "invalid"),
                wire.replace("2026-11-16", "2026-02-31"),
                wire.replace("\"message\"", "\"\""),
                wire.replace("\"chunkIndex\":0", "\"chunkIndex\":-1"),
                wire.replace("\"chunkIndex\":0", "\"chunkIndex\":9007199254740992"),
                wire.replace("\"chunkIndex\":0", "\"chunkIndex\":\"0\""),
                wire.replace("\"delta\":\"\"", "\"delta\":7"),
            )) assertThrows(Exception::class.java) { decodeRunOutput(invalid) }
    }

    @Test
    fun realSdkTracksBothAttachmentsInvalidationsRenewalAndOwnedClose() = runTest {
        AblyProtocolFixture().use { remote ->
            withContext(Dispatchers.IO) {
                AblyRealtimeConnection(
                        "user-a",
                        "org-a",
                        coroutineContext,
                        clientFactory = remote::client,
                        token = remote::jwt,
                    )
                    .use { sdk ->
                        val channels =
                            setOf(remote.attachments.receive(), remote.attachments.receive())
                        assertEquals(setOf("user:user-a", "user-org:user-a:org-a"), channels)
                        val connection = sdk.state.first { it.revision > 0 }
                        remote.attach("user:user-a")
                        val partial = sdk.state.first { it.revision > connection.revision }
                        assertEquals(RealtimePhase.Connecting, partial.phase)
                        remote.attach("user-org:user-a:org-a")
                        val ready = sdk.state.first { it.phase == RealtimePhase.Connected }
                        assertEquals(ChatChanges(resync = true), sdk.takeObservation().changes)
                        remote.message(
                            "user-org:user-a:org-a",
                            "chatThreadMessageCreated:11111111-1111-4111-8111-111111111111",
                        )
                        val changed = sdk.state.first { it.revision > ready.revision }
                        assertEquals(RealtimePhase.Connected, changed.phase)
                        assertEquals(
                            ChatChanges(
                                messageThreads = setOf("11111111-1111-4111-8111-111111111111"),
                            ),
                            sdk.takeObservation().changes,
                        )
                        remote.message(
                            "user:user-a",
                            "browserUserActionChanged:11111111-1111-4111-8111-111111111111",
                        )
                        val browserChange = sdk.state.first { it.revision > changed.revision }
                        assertEquals(
                            ChatChanges(
                                browserUserActionThreads =
                                    setOf("11111111-1111-4111-8111-111111111111"),
                            ),
                            sdk.takeObservation().changes,
                        )
                        remote.attach(
                            "user-org:user-a:org-a",
                        ) // ATTACHED without resumed means a continuity gap.
                        val gap = sdk.state.first { it.revision > browserChange.revision }
                        assertEquals(RealtimePhase.Connected, gap.phase)
                        assertEquals(ChatChanges(resync = true), sdk.takeObservation().changes)
                        remote.renew()
                        assertEquals("fixture-jwt-2", remote.authorizations.receive())
                        assertEquals(listOf("fixture-jwt-1"), remote.accessTokens)
                        remote.fail("user-org:user-a:org-a")
                        assertEquals(
                            RealtimePhase.Unavailable,
                            sdk.state.first { it.phase == RealtimePhase.Unavailable }.phase,
                        )
                    }
                remote.closed.await()
            }
        }
    }

    @Test
    fun mixedSdkTopicsSurviveAConflatedWakeupAndDrainWithoutLosingLaterDemand() = runTest {
        AblyProtocolFixture().use { remote ->
            withContext(Dispatchers.IO) {
                AblyRealtimeConnection(
                        "user-a",
                        "org-a",
                        coroutineContext,
                        clientFactory = remote::client,
                        token = remote::jwt,
                    )
                    .use { sdk ->
                        repeat(2) { remote.attach(remote.attachments.receive()) }
                        sdk.state.first { it.phase == RealtimePhase.Connected }
                        val baseline = sdk.takeObservation().revision
                        val first = "11111111-1111-4111-8111-111111111111"
                        val second = "55555555-5555-4555-8555-555555555555"
                        val topics =
                            listOf(
                                "threadListChanged",
                                "chatIndicatorsChanged",
                                "chatThreadReadCursorUpdated",
                                "chatThreadMessageCreated:$first",
                                "chatThreadDetailChanged:$second",
                                "chatThreadDetailChanged:$first",
                                "chatThreadMessageCreated:$first",
                                "mailDraftChanged:$first",
                                "mailDraftChanged:$second",
                            )
                        topics.forEach { remote.message("user-org:user-a:org-a", it) }
                        remote.message("user:user-a", "connectorAccountAccessChanged")
                        remote.message("user:user-a", "connectorPermissionUpdated")
                        remote.message("user:user-a", "runModelsChanged")
                        remote.message("user:user-a", "bankingAccessChanged")
                        remote.output(
                            "user:user-a",
                            "connector:changed",
                            """{"connectorSlug":"gmail"}""",
                        )
                        remote.output(
                            "user:user-a",
                            "browserSessionChanged",
                            """{"threadId":"$first"}""",
                        )
                        val revision = baseline + topics.size + 6
                        sdk.state.first { it.revision >= revision }
                        assertEquals(
                            ChatChanges(
                                list = true,
                                indicators = true,
                                readCursor = true,
                                messageThreads = setOf(first),
                                detailThreads = setOf(first, second),
                                connectorAccountAccess = true,
                                connectorPermissions = true,
                                runModels = true,
                                mailDraftIds = setOf(first, second),
                                mailConnectorSlugs = setOf("gmail"),
                                connectorSlugs = setOf("gmail"),
                                browserSessionThreads = setOf(first),
                                bankingAccess = true,
                            ),
                            sdk.takeObservation().changes,
                        )
                        assertEquals(ChatChanges(), sdk.takeObservation().changes)
                        remote.message("user-org:user-a:org-a", "chatThreadMessageCreated:$second")
                        sdk.state.first { it.revision > revision }
                        assertEquals(
                            ChatChanges(messageThreads = setOf(second)),
                            sdk.takeObservation().changes,
                        )
                    }
                remote.closed.await()
            }
        }
    }

    @Test
    fun canonicalTokenFailureSurvivesLaterSdkStateCallbacksUntilTheObservationCloses() = runTest {
        val denied = ApiFailure.Unauthenticated()
        withContext(Dispatchers.IO) {
            AblyRealtimeConnection("user-a", "org-a", coroutineContext) { throw denied }
                .use { sdk -> assertEquals(denied, sdk.state.first { it.failure != null }.failure) }
        }
    }

    @Test
    fun realAndroidSdkStartsWithoutPushAndClosesWhileCanonicalTokenIsHeld() = runTest {
        val started = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Unit>()
        withContext(Dispatchers.IO) {
            AblyRealtimeConnection("user-a", "org-a", coroutineContext) {
                    started.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        ended.complete(Unit)
                    }
                }
                .use { sdk ->
                    started.await()
                    assertEquals(RealtimePhase.Connecting, sdk.state.value.phase)
                }
            ended.await()
        }
    }
}
