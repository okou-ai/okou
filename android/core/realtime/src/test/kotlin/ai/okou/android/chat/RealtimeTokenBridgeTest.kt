package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.artifacts.ArtifactCatalogChanges
import com.google.gson.JsonObject as GsonJsonObject
import io.ably.pubsub.types.AblyException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RealtimeTokenBridgeTest {
    @Test
    fun bridgeFetchesFreshJwtStringsAcrossInitialConnectionAndRenewal() = runTest {
        val issued = ArrayDeque(listOf("first-jwt", "renewed-jwt"))
        val errors = mutableListOf<Exception>()
        RealtimeTokenBridge(coroutineContext, { issued.removeFirst() }, errors::add).use { bridge ->
            val first = withContext(Dispatchers.IO) { bridge.getTokenRequest(null) as String }
            val second = withContext(Dispatchers.IO) { bridge.getTokenRequest(null) as String }
            assertEquals("first-jwt", first)
            assertEquals("renewed-jwt", second)
            assertTrue(errors.isEmpty())
        }
    }

    @Test
    fun closingSdkBridgeCancelsHeldRenewalWithoutReportingRetirementAsAnApiFailure() = runTest {
        val started = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Unit>()
        val errors = mutableListOf<Exception>()
        val parent = SupervisorJob()
        val bridge =
            RealtimeTokenBridge(
                parent,
                {
                    started.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        ended.complete(Unit)
                    }
                },
                errors::add,
            )
        try {
            val request = async(Dispatchers.IO) { runCatching { bridge.getTokenRequest(null) } }
            started.await()
            bridge.close()
            assertTrue(request.await().exceptionOrNull() is AblyException)
            ended.await()
            assertTrue(errors.isEmpty())
        } finally {
            bridge.close()
            parent.cancel()
        }
    }

    @Test
    fun emptyTokenOrApiFailureReportsCallbackAndWrapsAblyException() = runTest {
        val emptyErrors = mutableListOf<Exception>()
        RealtimeTokenBridge(coroutineContext, { "" }, emptyErrors::add).use { bridge ->
            val emptyResult =
                withContext(Dispatchers.IO) { runCatching { bridge.getTokenRequest(null) } }
            assertTrue(emptyResult.exceptionOrNull() is AblyException)
            assertTrue(emptyErrors.single() is IllegalArgumentException)
        }

        val denied = ApiFailure.Unauthenticated()
        val apiErrors = mutableListOf<Exception>()
        RealtimeTokenBridge(coroutineContext, { throw denied }, apiErrors::add).use { bridge ->
            val deniedResult =
                withContext(Dispatchers.IO) { runCatching { bridge.getTokenRequest(null) } }
            assertTrue(deniedResult.exceptionOrNull() is AblyException)
            assertEquals(denied, apiErrors.single())
        }
    }

    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val otherThreadId = "11111111-1111-4111-8111-111111111111"

    @Test
    fun workflowAndAutomationInvalidationsCoalesceIndependentlyOfChatHistory() {
        val first = checkNotNull(chatChanges("chatThreadAutomationsChanged:$threadId"))
        val second = checkNotNull(chatChanges("chatThreadAutomationsChanged:$otherThreadId"))
        val created = checkNotNull(chatChanges("chatThreadWorkflowsChanged:$otherThreadId"))
        assertEquals(ChatChanges(workflowThreads = setOf(otherThreadId)), created)
        assertEquals(
            ChatChanges(
                automationThreads = setOf(threadId, otherThreadId),
                workflowThreads = setOf(threadId, otherThreadId),
            ),
            first +
                created +
                second +
                checkNotNull(chatChanges("chatThreadWorkflowsChanged:$threadId")),
        )
        assertNull(chatChanges("chatThreadAutomationsChanged:bad-id"))
        assertNull(chatChanges("chatThreadWorkflowsChanged:$threadId:extra"))
    }

    @Test
    fun walletInvalidationRequiresTheActiveWorkspace() {
        assertEquals(
            ChatChanges(wallet = true),
            walletChange("""{"orgId":"workspace"}""", "workspace"),
        )
        assertEquals(
            ChatChanges(wallet = true),
            walletChange(GsonJsonObject().apply { addProperty("orgId", "workspace") }, "workspace"),
        )
        assertNull(walletChange("""{"orgId":"other"}""", "workspace"))
        assertNull(walletChange("""{"orgId":1}""", "1"))
        assertNull(walletChange(null, "workspace"))
    }

    @Test
    fun browserEventsValidateAndNormalizePayloadThreadIds() {
        assertEquals(
            ChatChanges(browserSessionThreads = setOf(threadId)),
            browserSessionChange(
                """{"threadId":"${threadId.uppercase()}","operationId":"ignored"}""",
            ),
        )
        assertEquals(
            ChatChanges(browserSessionThreads = setOf(threadId)),
            browserSessionChange(
                GsonJsonObject().apply { addProperty("threadId", threadId.uppercase()) },
            ),
        )
        for (data in
            listOf(
                null,
                "{}",
                "not json",
                """{"threadId":42}""",
                """{"threadId":"not-a-chat"}""",
            )) assertNull(browserSessionChange(data))
    }

    @Test
    fun connectorEventsRouteStandardMailAndCustomSlugs() {
        assertEquals(
            ChatChanges(connectorSlugs = setOf("github")),
            connectorChange("""{"connectorSlug":"github"}"""),
        )
        assertEquals(
            ChatChanges(connectorSlugs = setOf("gmail"), mailConnectorSlugs = setOf("gmail")),
            connectorChange("""{"connectorSlug":"gmail"}"""),
        )
        assertEquals(
            ChatChanges(
                connectorSlugs = setOf("outlook-mail"),
                mailConnectorSlugs = setOf("outlook-mail"),
            ),
            connectorChange(
                GsonJsonObject().apply { addProperty("connectorSlug", "outlook-mail") },
            ),
        )
        assertEquals(
            ChatChanges(connectorSlugs = setOf("custom:$threadId")),
            connectorChange("""{"customConnectorId":"${threadId.uppercase()}"}"""),
        )
        for (data in listOf(null, "{}", """{"connectorSlug":"  "}""", "not json")) {
            assertNull(connectorChange(data))
        }
    }

    @Test
    fun chatChangesParsesCanonicalTopics() {
        fun topic(name: String, expected: ChatChanges) =
            assertEquals(name, expected, chatChanges(name))
        topic("threadListChanged", ChatChanges(list = true))
        topic("chatIndicatorsChanged", ChatChanges(indicators = true))
        topic("chatThreadReadCursorUpdated", ChatChanges(readCursor = true))
        topic("agentSuggestionsChanged", ChatChanges(forYou = true))
        topic("remoteDevicesChanged", ChatChanges(remoteDevices = true))
        topic("presentationTemplatesChanged", ChatChanges(templates = true))
        topic("computerUseHostsChanged", ChatChanges(remoteDevices = true))
        topic("computerAccessLimitChanged", ChatChanges(remoteDevices = true, organization = true))
        topic("runQueueChanged", ChatChanges(runQueue = true))
        topic("connectorAccountAccessChanged", ChatChanges(connectorAccountAccess = true))
        topic("connectorPermissionUpdated", ChatChanges(connectorPermissions = true))
        topic("billing:changed", ChatChanges(billing = true))
        topic("runModelsChanged", ChatChanges(runModels = true))
        topic("bankingAccessChanged", ChatChanges(bankingAccess = true))
        topic("draftChanged:new", ChatChanges(draftTargets = setOf("new")))
        val ids = setOf(threadId)
        topic("draftChanged:$threadId", ChatChanges(draftTargets = ids))
        for (id in listOf(threadId, otherThreadId)) {
            topic("chatThreadMessageCreated:$id", ChatChanges(messageThreads = setOf(id)))
            topic("chatThreadDetailChanged:$id", ChatChanges(detailThreads = setOf(id)))
        }
        topic("chatThreadUsageChanged:$threadId", ChatChanges(usageThreads = ids))
        topic("chatArtifactCatalogChanged:$threadId", ChatChanges(artifactThreads = ids))
        val upper = threadId.uppercase()
        topic("mailDraftChanged:$upper", ChatChanges(mailDraftIds = ids))
        topic("browserUserActionChanged:$upper", ChatChanges(browserUserActionThreads = ids))
        for (invalid in
            listOf(
                null,
                "unknownTopic",
                "draftChanged:invalid",
                "chatThreadMessageCreated:not-a-chat",
                "chatThreadMessageCreated:not-a-thread",
                "connector:changed",
            )) assertNull(chatChanges(invalid))
    }

    @Test
    fun mergedChangesPreserveIndependentTargetsAndArtifactInvalidations() {
        val fresh = checkNotNull(chatChanges("draftChanged:new"))
        val thread = checkNotNull(chatChanges("draftChanged:$otherThreadId"))
        assertEquals(ChatChanges(draftTargets = setOf("new", otherThreadId)), fresh + thread)
        val first = ChatChanges(browserSessionThreads = setOf(threadId))
        val second = ChatChanges(browserSessionThreads = setOf(otherThreadId))
        assertEquals(setOf(threadId, otherThreadId), (first + second).browserSessionThreads)
        assertTrue((ChatChanges(bankingAccess = true) + ChatChanges(list = true)).bankingAccess)
        assertTrue((ChatChanges() + checkNotNull(chatChanges("runQueueChanged"))).runQueue)
        assertTrue(
            (ChatChanges() + checkNotNull(chatChanges("presentationTemplatesChanged"))).templates,
        )

        val combined: ArtifactCatalogChanges =
            ChatChanges(resync = true, messageThreads = setOf(threadId)) +
                ChatChanges(list = true, artifactThreads = setOf(otherThreadId))
        assertTrue(combined.resync)
        assertTrue(combined.list)
        assertEquals(setOf(threadId), combined.messageThreads)
        assertEquals(setOf(otherThreadId), combined.artifactThreads)
    }
}
