package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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
@Config(sdk = [35])
class AblyRealtimeConnectionTest {
    private val threadId = "11111111-1111-4111-8111-111111111111"
    private val runId = "99999999-9999-4999-8999-999999999999"
    private val memberChannel = "user-org:user-a:org-a:member"
    private val orgChannel = "org:org-a"
    private val userOrgChannel = "user-org:user-a:org-a"
    private val outputTarget = RunOutputTarget(threadId, runId, 1)
    private val outputChannel = "run-output:user-a:org-a:$runId"

    @Test
    fun memberChannelRoutesConnectorAndBillingChangesAlongsideMailAndResync() =
        withAblyConnection { remote, sdk ->
            val connected = sdk.state.value
            val customId = "44444444-4444-4444-8444-444444444444"
            remote.output(memberChannel, "connector:changed", """{"connectorSlug":"github"}""")
            remote.output(memberChannel, "connector:changed", """{"connectorSlug":"gmail"}""")
            remote.output(
                memberChannel,
                "connector:changed",
                """{"customConnectorId":"${customId.uppercase()}"}""",
            )
            remote.message(memberChannel, "connectorPermissionUpdated")
            remote.message(memberChannel, "billing:changed")
            sdk.state.first { it.revision >= connected.revision + 5 }

            sdk.assertChanges(
                ChatChanges(
                    resync = true,
                    mailConnectorSlugs = setOf("gmail"),
                    connectorSlugs = setOf("github", "gmail", "custom:$customId"),
                    connectorPermissions = true,
                    billing = true,
                ),
            )
        }

    @Test
    fun workspaceSkillsUseOnlyTheUserOrgChannelAndSurviveBatchedChanges() =
        withAblyConnection { remote, sdk ->
            val revision = sdk.takeObservation().revision
            remote.message(memberChannel, "workspaceSkillsChanged")
            remote.message(orgChannel, "workspaceSkillsChanged")
            remote.message(userOrgChannel, "threadListChanged")
            sdk.state.first { it.revision > revision }
            sdk.assertChanges(ChatChanges(list = true))

            remote.message(userOrgChannel, "workspaceSkillsChanged")
            remote.message(memberChannel, "skillImportChanged")
            sdk.state.first { it.revision >= revision + 3 }
            sdk.assertChanges(ChatChanges(workspaceSkills = true, skillImport = true))
        }

    @Test
    fun skillImportsInvalidateOnlyTheMemberChannelAndSurviveBatchedChanges() =
        withAblyConnection { remote, sdk ->
            val revision = sdk.takeObservation().revision
            remote.message(orgChannel, "skillImportChanged")
            remote.message(memberChannel, "billing:changed")
            sdk.state.first { it.revision > revision }
            assertEquals(ChatChanges(billing = true), sdk.takeObservation().changes)

            remote.message(memberChannel, "skillImportChanged")
            remote.message(memberChannel, "billing:changed")
            sdk.state.first { it.revision >= revision + 3 }
            assertEquals(
                ChatChanges(skillImport = true, billing = true),
                sdk.takeObservation().changes,
            )
        }

    @Test
    fun memberPreferencesAccumulateSupportedKindsAndInstructionsAcrossPayloads() =
        withAblyConnection { remote, sdk ->
            val revision = sdk.takeObservation().revision
            remote.output(
                memberChannel,
                "userPreferenceChanged",
                """{"kinds":["future","defaultModel","defaultModel"]}""",
            )
            remote.message(memberChannel, "personalInstructionsChanged")
            remote.output(
                memberChannel,
                "userPreferenceChanged",
                """{"kinds":["defaultImageModel","future"]}""",
                encoded = false,
            )
            sdk.state.first { it.revision >= revision + 3 }
            sdk.assertChanges(
                ChatChanges(
                    personalInstructions = true,
                    defaultModel = true,
                    defaultImageModel = true,
                ),
            )

            remote.output(
                memberChannel,
                "userPreferenceChanged",
                """{"kinds":["defaultModel","future","defaultImageModel"]}""",
            )
            sdk.state.first { it.revision >= revision + 4 }
            sdk.assertChanges(ChatChanges(defaultModel = true, defaultImageModel = true))
        }

    @Test
    fun unsupportedMalformedAndNonMemberPreferencesLeaveOtherChangesAlone() =
        withAblyConnection { remote, sdk ->
            val revision = sdk.takeObservation().revision
            remote.message(orgChannel, "personalInstructionsChanged")
            remote.output(userOrgChannel, "userPreferenceChanged", """{"kinds":["defaultModel"]}""")
            remote.outputBurst(
                memberChannel,
                "userPreferenceChanged",
                listOf(
                    """{"kinds":["cloudBrowserEnabledByDefault","future"]}""",
                    """{"kinds":"defaultModel"}""",
                    """{"kinds":["defaultImageModel",false]}""",
                ),
            )
            remote.message(memberChannel, "billing:changed")
            sdk.state.first { it.revision > revision }
            sdk.assertChanges(ChatChanges(billing = true))
        }

    @Test
    fun slowConsumerReceivesEveryPayloadWithoutBreakingIndependentInvalidations() =
        withAblyConnection { remote, sdk ->
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val delivered = CompletableDeferred<Unit>()
            val received = mutableListOf<RunOutputSignal>()
            val job = launch {
                sdk.runOutput(outputTarget).collect {
                    received += it
                    if (received.size == 1) {
                        entered.complete(Unit)
                        release.await()
                    }
                    if (it is RunOutputSignal.Delta && it.value.chunkIndex == 100L) {
                        delivered.complete(Unit)
                    }
                }
            }
            assertEquals(outputChannel, remote.attachments.receive())
            remote.attach(outputChannel)
            try {
                remote.output(outputChannel, runId, runOutputWire(0))
                entered.await()
                remote.outputBurst(outputChannel, runId, (1..100).map { runOutputWire(it) })
                val revision = sdk.state.value.revision
                remote.message(userOrgChannel, "threadListChanged")
                sdk.state.first { it.revision > revision }
                release.complete(Unit)
                delivered.await()
                job.cancelAndJoin()
                assertEquals(outputChannel, remote.detachments.receive())
                assertEquals(101, received.size)
                assertEquals(
                    (0L..100L).toList(),
                    received.filterIsInstance<RunOutputSignal.Delta>().map { it.value.chunkIndex },
                )
                assertEquals(RealtimePhase.Connected, sdk.state.value.phase)
            } finally {
                release.complete(Unit)
                job.cancelAndJoin()
            }
        }

    @Test
    fun realSdkUsesExistingConnectionForOutputAndDetachesOnlyItsRunChannel() =
        withAblyConnection { remote, sdk ->
            val values = Channel<RunOutputSignal>(8)
            suspend fun next(label: String): RunOutputSignal =
                try {
                    withTimeout(5_000) { values.receive() }
                } catch (error: TimeoutCancellationException) {
                    throw AssertionError("No SDK output for $label", error)
                }
            val job = launch { sdk.runOutput(outputTarget).collect { values.send(it) } }
            assertEquals(outputChannel, remote.attachments.receive())
            remote.attach(outputChannel)
            val wire = runOutputWire(0)
            remote.output(outputChannel, "other-event", wire)
            remote.output(outputChannel, runId, wire)
            assertEquals("prefix", (next("object payload") as RunOutputSignal.Delta).value.delta)
            remote.output(
                outputChannel,
                runId,
                wire.replace("\"chunkIndex\":0", "\"chunkIndex\":1e0"),
                encoded = false,
            )
            assertEquals(1L, (next("string payload") as RunOutputSignal.Delta).value.chunkIndex)
            remote.output(outputChannel, runId, """{"invalid":true}""")
            remote.attach(outputChannel)
            assertEquals(RunOutputSignal.Discontinuity, next("reattachment"))
            job.cancelAndJoin()
            assertEquals(outputChannel, remote.detachments.receive())
            assertEquals(RealtimePhase.Connected, sdk.state.value.phase)
            assertEquals(listOf("fixture-jwt-1"), remote.accessTokens)
            assertTrue(values.tryReceive().isFailure)
            values.close()
        }

    @Test
    fun outputDecoderMatchesCanonicalIdentityTimeAndNumericSemantics() {
        val wire = runOutputWire(0, delta = "")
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
                wire.replace(threadId, "invalid"),
                wire.replace("2026-11-16", "2026-02-31"),
                wire.replace("\"message\"", "\"\""),
                wire.replace("\"chunkIndex\":0", "\"chunkIndex\":-1"),
                wire.replace("\"chunkIndex\":0", "\"chunkIndex\":9007199254740992"),
                wire.replace("\"chunkIndex\":0", "\"chunkIndex\":\"0\""),
                wire.replace("\"delta\":\"\"", "\"delta\":7"),
            )) assertThrows(Exception::class.java) { decodeRunOutput(invalid) }
    }

    @Test
    fun realSdkTracksBothAttachmentsInvalidationsRenewalAndOwnedClose() =
        withAblyConnection(attachInitial = false, awaitClosed = true) { remote, sdk ->
            val channels =
                setOf(
                    remote.attachments.receive(),
                    remote.attachments.receive(),
                    remote.attachments.receive(),
                )
            assertEquals(setOf(memberChannel, orgChannel, userOrgChannel), channels)
            val connection = sdk.state.first { it.revision > 0 }
            remote.attach(memberChannel)
            val partial = sdk.state.first { it.revision > connection.revision }
            assertEquals(RealtimePhase.Connecting, partial.phase)
            remote.attach(orgChannel)
            val secondPartial = sdk.state.first { it.revision > partial.revision }
            assertEquals(RealtimePhase.Connecting, secondPartial.phase)
            remote.attach(userOrgChannel)
            val ready = sdk.state.first { it.phase == RealtimePhase.Connected }
            sdk.assertChanges(ChatChanges(resync = true))
            remote.message(userOrgChannel, "chatThreadMessageCreated:$threadId")
            val changed = sdk.state.first { it.revision > ready.revision }
            assertEquals(RealtimePhase.Connected, changed.phase)
            sdk.assertChanges(ChatChanges(messageThreads = setOf(threadId)))
            remote.message(memberChannel, "browserUserActionChanged:$threadId")
            val browserChange = sdk.state.first { it.revision > changed.revision }
            sdk.assertChanges(ChatChanges(browserUserActionThreads = setOf(threadId)))
            remote.message(orgChannel, "runQueueChanged")
            val queueChange = sdk.state.first { it.revision > browserChange.revision }
            sdk.assertChanges(ChatChanges(runQueue = true))
            remote.message(orgChannel, "computerAccessLimitChanged")
            val limitChange = sdk.state.first { it.revision > queueChange.revision }
            sdk.assertChanges(ChatChanges(remoteDevices = true, organization = true))
            remote.attach(userOrgChannel) // ATTACHED without resumed means a continuity gap.
            val gap = sdk.state.first { it.revision > limitChange.revision }
            assertEquals(RealtimePhase.Connected, gap.phase)
            sdk.assertChanges(ChatChanges(resync = true))
            remote.renew()
            assertEquals("fixture-jwt-2", remote.authorizations.receive())
            assertEquals(listOf("fixture-jwt-1"), remote.accessTokens)
            remote.fail(userOrgChannel)
            assertEquals(
                RealtimePhase.Unavailable,
                sdk.state.first { it.phase == RealtimePhase.Unavailable }.phase,
            )
        }

    @Test
    fun mixedSdkTopicsSurviveAConflatedWakeupAndDrainWithoutLosingLaterDemand() =
        withAblyConnection(awaitClosed = true) { remote, sdk ->
            val baseline = sdk.takeObservation().revision
            val second = "55555555-5555-4555-8555-555555555555"
            val topics =
                listOf(
                    "threadListChanged",
                    "chatIndicatorsChanged",
                    "chatThreadReadCursorUpdated",
                    "chatThreadMessageCreated:$threadId",
                    "chatThreadDetailChanged:$second",
                    "chatThreadDetailChanged:$threadId",
                    "chatThreadMessageCreated:$threadId",
                    "mailDraftChanged:$threadId",
                    "mailDraftChanged:$second",
                )
            topics.forEach { remote.message(userOrgChannel, it) }
            remote.message(memberChannel, "connectorAccountAccessChanged")
            remote.message(memberChannel, "connectorPermissionUpdated")
            remote.message(memberChannel, "runModelsChanged")
            remote.message(memberChannel, "bankingAccessChanged")
            remote.output(memberChannel, "connector:changed", """{"connectorSlug":"gmail"}""")
            remote.output(memberChannel, "browserSessionChanged", """{"threadId":"$threadId"}""")
            val revision = baseline + topics.size + 6
            sdk.state.first { it.revision >= revision }
            sdk.assertChanges(
                ChatChanges(
                    list = true,
                    indicators = true,
                    readCursor = true,
                    messageThreads = setOf(threadId),
                    detailThreads = setOf(threadId, second),
                    connectorAccountAccess = true,
                    connectorPermissions = true,
                    runModels = true,
                    mailDraftIds = setOf(threadId, second),
                    mailConnectorSlugs = setOf("gmail"),
                    connectorSlugs = setOf("gmail"),
                    browserSessionThreads = setOf(threadId),
                    bankingAccess = true,
                ),
            )
            sdk.assertChanges(ChatChanges())
            remote.message(userOrgChannel, "chatThreadMessageCreated:$second")
            sdk.state.first { it.revision > revision }
            sdk.assertChanges(ChatChanges(messageThreads = setOf(second)))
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

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun observeAblyRealtimeStreamsSnapshotsOutputAndPropagatesTokenFailures() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            AblyProtocolFixture().use { remote ->
                val target = MutableStateFlow<RunOutputTarget?>(null)
                val connected = CompletableDeferred<RealtimeSnapshot>()
                val outputDelta = CompletableDeferred<Pair<RunOutputTarget, RunOutputSignal>>()
                val job = launch {
                    observeAblyRealtime(
                        userId = "user-a",
                        workspaceId = "org-a",
                        target = target,
                        output = { selected, signal -> outputDelta.complete(selected to signal) },
                        observe = { snapshot ->
                            if (snapshot.phase == RealtimePhase.Connected) {
                                connected.complete(snapshot)
                            }
                        },
                        clientFactory = remote::client,
                        token = remote::jwt,
                    )
                }
                try {
                    repeat(3) { remote.attach(remote.attachments.receive()) }
                    val snapshot = connected.await()
                    assertEquals(RealtimePhase.Connected, snapshot.phase)
                    target.value = outputTarget
                    assertEquals(outputChannel, remote.attachments.receive())
                    remote.attach(outputChannel)
                    remote.output(outputChannel, runId, runOutputWire(0, delta = "streamed"))
                    val (selected, signal) = outputDelta.await()
                    assertEquals(outputTarget, selected)
                    assertEquals("streamed", (signal as RunOutputSignal.Delta).value.delta)
                } finally {
                    job.cancelAndJoin()
                }
                remote.closed.await()
            }

            val denied = ApiFailure.Unauthenticated()
            val thrown = runCatching {
                observeAblyRealtime(
                    userId = "user-a",
                    workspaceId = "org-a",
                    target = MutableStateFlow(null),
                    output = { _, _ -> },
                    observe = {},
                    token = { throw denied },
                )
            }
            assertEquals(denied, thrown.exceptionOrNull())
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun AblyRealtimeConnection.assertChanges(expected: ChatChanges) =
        assertEquals(expected, takeObservation().changes)

    private fun withAblyConnection(
        attachInitial: Boolean = true,
        awaitClosed: Boolean = false,
        block: suspend CoroutineScope.(AblyProtocolFixture, AblyRealtimeConnection) -> Unit,
    ) = runTest {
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
                        if (attachInitial) {
                            repeat(3) { remote.attach(remote.attachments.receive()) }
                            sdk.state.first { it.phase == RealtimePhase.Connected }
                        }
                        block(remote, sdk)
                    }
                if (awaitClosed) remote.closed.await()
            }
        }
    }

    private fun runOutputWire(chunkIndex: Int, delta: String = "prefix") =
        """{"threadId":"$threadId","runId":"$runId","eventId":"cccccccc-cccc-4ccc-8ccc-cccccccccccc","runEventId":"message","createdAt":"2026-11-16T00:00:00Z","chunkIndex":$chunkIndex,"delta":"$delta"}"""
}
