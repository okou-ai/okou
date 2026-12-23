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
    fun chatChangesParsesCanonicalTopicsAndImplementsArtifactCatalogChanges() {
        assertEquals(ChatChanges(list = true), chatChanges("threadListChanged"))
        assertEquals(ChatChanges(indicators = true), chatChanges("chatIndicatorsChanged"))
        assertEquals(ChatChanges(readCursor = true), chatChanges("chatThreadReadCursorUpdated"))
        assertEquals(ChatChanges(forYou = true), chatChanges("agentSuggestionsChanged"))
        assertEquals(ChatChanges(remoteDevices = true), chatChanges("remoteDevicesChanged"))
        assertEquals(
            ChatChanges(remoteDevices = true, organization = true),
            chatChanges("computerAccessLimitChanged"),
        )
        assertEquals(
            ChatChanges(connectorAccountAccess = true),
            chatChanges("connectorAccountAccessChanged"),
        )
        assertEquals(
            ChatChanges(connectorPermissions = true),
            chatChanges("connectorPermissionUpdated"),
        )
        assertEquals(ChatChanges(billing = true), chatChanges("billing:changed"))
        assertEquals(ChatChanges(runModels = true), chatChanges("runModelsChanged"))
        assertEquals(ChatChanges(bankingAccess = true), chatChanges("bankingAccessChanged"))
        assertEquals(ChatChanges(draftTargets = setOf("new")), chatChanges("draftChanged:new"))
        assertEquals(
            ChatChanges(draftTargets = setOf(threadId)),
            chatChanges("draftChanged:$threadId"),
        )
        assertEquals(
            ChatChanges(messageThreads = setOf(threadId)),
            chatChanges("chatThreadMessageCreated:$threadId"),
        )
        assertEquals(
            ChatChanges(detailThreads = setOf(threadId)),
            chatChanges("chatThreadDetailChanged:$threadId"),
        )
        assertEquals(
            ChatChanges(usageThreads = setOf(threadId)),
            chatChanges("chatThreadUsageChanged:$threadId"),
        )
        assertEquals(
            ChatChanges(artifactThreads = setOf(threadId)),
            chatChanges("chatArtifactCatalogChanged:$threadId"),
        )
        assertEquals(
            ChatChanges(mailDraftIds = setOf(threadId)),
            chatChanges("mailDraftChanged:${threadId.uppercase()}"),
        )
        assertEquals(
            ChatChanges(browserUserActionThreads = setOf(threadId)),
            chatChanges("browserUserActionChanged:${threadId.uppercase()}"),
        )
        for (invalid in
            listOf(
                null,
                "unknownTopic",
                "draftChanged:invalid",
                "chatThreadMessageCreated:not-a-chat",
                "connector:changed",
            )) assertNull(chatChanges(invalid))

        val combined: ArtifactCatalogChanges =
            ChatChanges(resync = true, messageThreads = setOf(threadId)) +
                ChatChanges(list = true, artifactThreads = setOf(otherThreadId))
        assertTrue(combined.resync)
        assertTrue(combined.list)
        assertEquals(setOf(threadId), combined.messageThreads)
        assertEquals(setOf(otherThreadId), combined.artifactThreads)
    }
}
