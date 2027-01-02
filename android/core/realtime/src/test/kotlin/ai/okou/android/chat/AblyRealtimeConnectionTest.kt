package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.RealtimePhase as Phase
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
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
            val jsonText = """{"customConnectorId":"${customId.uppercase()}"}"""
            remote.output(memberChannel, "connector:changed", jsonText)
            remote.message(memberChannel, "connectorPermissionUpdated")
            remote.message(memberChannel, "billing:changed")
            sdk.state.first { it.revision >= connected.revision + 5 }

            val chatChanges =
                ChatChanges(
                    mailConnectorSlugs = setOf("gmail"),
                    connectorSlugs = setOf("github", "gmail", "custom:$customId"),
                    connectorPermissions = true,
                    billing = true,
                )
            sdk.assertChanges(chatChanges)
        }

    @Test
    fun memberResolutionsAccumulateDistinctActionIdsAcrossPayloads() =
        withAblyConnection { remote, sdk ->
            val revision = sdk.takeObservation().revision
            val action = "a8c6b33e-1b2c-41c3-8b45-3fc523c23441"
            val topic = "chatActionResolved"
            val first = """{"actionId":"${action.uppercase()}","status":"approved"}"""
            val second = """{"actionId":"$runId","status":"denied"}"""
            remote.output(memberChannel, topic, first)
            remote.output(memberChannel, topic, second, encoded = false)
            remote.output(memberChannel, topic, first)
            remote.message(memberChannel, "billing:changed")
            sdk.state.first { it.revision >= revision + 4 }
            sdk.assertChanges(ChatChanges(resolvedActionIds = setOf(action, runId), billing = true))
            sdk.assertChanges(ChatChanges())
        }

    @Test
    fun malformedResolutionsAndOtherChannelsLeaveUnrelatedChangesIntact() =
        withAblyConnection { remote, sdk ->
            val revision = sdk.takeObservation().revision
            val topic = "chatActionResolved"
            val payload = """{"actionId":"$runId","status":"approved"}"""
            remote.output(orgChannel, topic, payload)
            remote.output(userOrgChannel, topic, payload)
            remote.output(memberChannel, "chatActionCreated", payload)
            remote.output(memberChannel, topic, "{", encoded = false)
            remote.outputBurst(
                memberChannel,
                topic,
                listOf(
                    """{"actionId":"invalid","status":"denied"}""",
                    """{"actionId":"99999999-9999-0999-8999-999999999999","status":"denied"}""",
                    """{"actionId":"$runId"}""",
                    """{"actionId":"$runId","status":false}""",
                    """{"actionId":"$runId","status":""}""",
                    """{"actionId":"$runId","status":"approved","extra":true}""",
                ),
            )
            remote.message(memberChannel, "billing:changed")
            sdk.state.first { it.revision > revision }
            sdk.assertChanges(ChatChanges(billing = true))
        }

    @Test
    fun walletChangesAreBatchedOnlyForTheActiveMemberAndWorkspace() =
        withAblyConnection { remote, sdk ->
            val revision = sdk.takeObservation().revision
            val payload = """{"orgId":"org-a"}"""
            remote.output(orgChannel, "wallet:changed", payload)
            remote.output(memberChannel, "wallet:changed", """{"orgId":"org-b"}""")
            remote.message(memberChannel, "billing:changed")
            sdk.state.first { it.revision > revision }
            sdk.assertChanges(ChatChanges(billing = true))

            remote.output(memberChannel, "wallet:changed", payload)
            remote.message(memberChannel, "remoteDevicesChanged")
            sdk.state.first { it.revision >= revision + 3 }
            sdk.assertChanges(ChatChanges(wallet = true, remoteDevices = true))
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
            sdk.state.first { it.revision >= revision + 2 }
            sdk.assertChanges(ChatChanges(workspaceSkills = true))
        }

    @Test
    fun memberPreferencesAccumulateSupportedKindsAndInstructionsAcrossPayloads() =
        withAblyConnection { remote, sdk ->
            val revision = sdk.takeObservation().revision
            val jsonText = """{"kinds":["future","defaultModel","defaultModel"]}"""
            remote.output(memberChannel, "userPreferenceChanged", jsonText)
            remote.message(memberChannel, "personalInstructionsChanged")
            val payload = """{"kinds":["defaultImageModel","future"]}"""
            remote.output(memberChannel, "userPreferenceChanged", payload, encoded = false)
            sdk.state.first { it.revision >= revision + 3 }
            val chatChanges =
                ChatChanges(
                    personalInstructions = true,
                    defaultModel = true,
                    defaultImageModel = true,
                )
            sdk.assertChanges(chatChanges)

            val source = """{"kinds":["defaultModel","future","defaultImageModel"]}"""
            remote.output(memberChannel, "userPreferenceChanged", source)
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
                    if (it is RunOutputSignal.Delta && it.value.chunkIndex == 100L)
                        delivered.complete(Unit)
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
                assertEquals(Phase.Connected, sdk.state.value.phase)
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
            assertEquals(Phase.Connected, sdk.state.value.phase)
            assertEquals(listOf("fixture-jwt-1"), remote.accessTokens)
            assertTrue(values.tryReceive().isFailure)
            values.close()
        }

    @Test
    fun outputDecoderMatchesCanonicalIdentityTimeAndNumericSemantics() {
        val wire = runOutputWire(0, delta = "")
        assertEquals("", decodeRunOutput(wire).delta)
        val actual =
            decodeRunOutput(wire.replace("\"chunkIndex\":0", "\"chunkIndex\":0.0")).chunkIndex
        assertEquals(0L, actual)
        val actualValue =
            decodeRunOutput(wire.replace("\"chunkIndex\":0", "\"chunkIndex\":1e0")).chunkIndex
        assertEquals(1L, actualValue)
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
    fun failedInitialAttachmentCatchesUpWithoutWaitingForEveryChannel() =
        withAblyConnection(attachInitial = false, awaitClosed = true) { remote, sdk ->
            repeat(3) { remote.attachments.receive() }
            remote.attach(memberChannel)
            remote.message(memberChannel, "billing:changed")
            sdk.state.first { it.revision > 0 }
            sdk.assertChanges(ChatChanges(billing = true))

            remote.fail(orgChannel)
            val failed = sdk.state.first { it.phase == Phase.Unavailable }
            sdk.assertChanges(ChatChanges())
            remote.attach(userOrgChannel)
            sdk.state.first { it.revision > failed.revision }
            sdk.assertChanges(ChatChanges(resync = true))
        }

    @Test
    fun realSdkTracksInvalidationsRenewalAndOwnedClose() =
        withAblyConnection(awaitClosed = true) { remote, sdk ->
            val ready = sdk.takeObservation()
            remote.message(userOrgChannel, "chatThreadMessageCreated:$threadId")
            val changed = sdk.state.first { it.revision > ready.revision }
            assertEquals(Phase.Connected, changed.phase)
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
            assertEquals(Phase.Connected, gap.phase)
            sdk.assertChanges(ChatChanges(resync = true))
            remote.renew()
            assertEquals("fixture-jwt-2", remote.authorizations.receive())
            assertEquals(listOf("fixture-jwt-1"), remote.accessTokens)
            remote.fail(userOrgChannel)
            assertEquals(Phase.Unavailable, sdk.state.first { it.phase == Phase.Unavailable }.phase)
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
            remote.output(memberChannel, "connector:changed", """{"connectorSlug":"gmail"}""")
            remote.output(memberChannel, "browserSessionChanged", """{"threadId":"$threadId"}""")
            val revision = baseline + topics.size + 5
            sdk.state.first { it.revision >= revision }
            val chatChanges =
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
                )
            sdk.assertChanges(chatChanges)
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
                    assertEquals(Phase.Connecting, sdk.state.value.phase)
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
                val changes = Channel<RealtimeSnapshot>()
                val outputDelta = CompletableDeferred<Pair<RunOutputTarget, RunOutputSignal>>()
                val job = launch {
                    observeAblyRealtime(
                        userId = "user-a",
                        workspaceId = "org-a",
                        target = target,
                        output = { selected, signal -> outputDelta.complete(selected to signal) },
                        observe = {
                            if (it.changes != ChatChanges() || it.phase == Phase.Connected) {
                                changes.send(it)
                            }
                        },
                        clientFactory = remote::client,
                        token = remote::jwt,
                    )
                }
                try {
                    val channels = List(3) { remote.attachments.receive() }
                    assertEquals(setOf(memberChannel, orgChannel, userOrgChannel), channels.toSet())
                    // Drain between acknowledgements so conflation cannot hide an early resync.
                    remote.attach(memberChannel)
                    remote.message(memberChannel, "billing:changed")
                    val member = changes.receive()
                    assertEquals(Phase.Connecting, member.phase)
                    assertEquals(ChatChanges(billing = true), member.changes)
                    remote.attach(orgChannel)
                    remote.message(orgChannel, "runQueueChanged")
                    val org = changes.receive()
                    assertEquals(Phase.Connecting, org.phase)
                    assertEquals(ChatChanges(runQueue = true), org.changes)
                    remote.attach(userOrgChannel)
                    val ready = changes.receive()
                    assertEquals(Phase.Connected, ready.phase)
                    assertEquals(ChatChanges(), ready.changes)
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
                            sdk.state.first { it.phase == Phase.Connected }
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
