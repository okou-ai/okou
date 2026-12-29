package ai.okou.android.chat

import java.net.URLEncoder
import org.junit.Assert.*
import org.junit.Test

class RemoteDeviceConversationLinkTest {
    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val otherThreadId = "01a24a49-3810-796a-a869-67ff8a19c3ff"
    private val deviceId = "abcdef01-2345-4abc-8def-abcdef012345"
    private val actionId = "22222222-2222-4222-8222-22222222abcd"
    private val query = "remoteConnectionApproval=$deviceId&actionId=$actionId&reason=Check+logs"
    private val single = "/chats/$threadId?$query"
    private val control = item("control", "exec")
    private val network = item("network", "forward", reason = "Preview")

    private fun item(
        service: String,
        vararg operations: String,
        id: String = deviceId,
        reason: String = "Build",
    ): String {
        val ops = operations.joinToString(",") { "\"$it\"" }
        return """{"deviceId":"$id","service":"$service","reason":"$reason","operations":[$ops]}"""
    }

    private fun classify(value: String) =
        classifyRemoteDeviceConversationLink(
            value,
            checkNotNull(TrustedPlatformUrls.parseTrustedPlatformUrl(value)),
            threadId,
        )

    private fun assertUnavailable(value: String) =
        assertEquals(value, RemoteDeviceConversationLink.Unavailable, classify(value))

    private fun batch(items: String, prompt: String = "Resume") =
        "/remote/permissions/batch?threadId=$threadId&actionId=$actionId" +
            "&callbackPrompt=${URLEncoder.encode(prompt, "UTF-8")}&items=${URLEncoder.encode(items, "UTF-8")}"

    @Test
    fun unrelatedLinksRemainAvailableToOtherActions() {
        assertNull(classify("/chats/$threadId?from=chat"))
        assertNull(classify("/browsers/$threadId"))
        assertNull(classify("/remote/permissions"))
    }

    @Test
    fun connectionApprovalsAllowAnOmittedServiceAndOptionalSameChatCallback() {
        val request = RemoteDeviceRequest(threadId, deviceId, actionId, "Check logs", null)
        assertEquals(request, classify(single))
        val callback = "threadId=$threadId&callbackPrompt=Resume+%2B+report"
        for (slash in listOf("", "/")) {
            assertEquals(
                request.copy(callbackPrompt = "Resume + report"),
                classify("/chats/$threadId$slash?$query&$callback"),
            )
        }
    }

    @Test
    fun connectionApprovalsMapServicesAndNormalizeIds() {
        val services =
            listOf(
                "control" to RemoteDeviceService.CONTROL,
                "network" to RemoteDeviceService.NETWORK,
                "exec" to RemoteDeviceService.EXEC,
                "fs" to RemoteDeviceService.FS,
                "forward" to RemoteDeviceService.FORWARD,
                "desktop" to RemoteDeviceService.DESKTOP,
                "resources" to RemoteDeviceService.RESOURCES,
            )
        for ((name, service) in services) {
            val url =
                "/chats/${threadId.uppercase()}?remoteConnectionApproval=${deviceId.uppercase()}" +
                    "&remoteService=$name&actionId=${actionId.uppercase()}&reason=Check+logs"
            assertEquals(
                RemoteDeviceRequest(threadId, deviceId, actionId, "Check logs", null, service),
                classify(url),
            )
        }
    }

    @Test
    fun invalidOrAmbiguousConnectionClaimsAreUnavailable() {
        val legacy = single.replace("remoteConnectionApproval", "remoteDeviceApproval")
        val callback = "$single&threadId=$threadId&callbackPrompt=Continue"
        for (url in
            listOf(
                legacy,
                "$legacy&threadId=$threadId&callbackPrompt=Continue",
                "$single&remoteDeviceApproval=$deviceId",
                "$single&remoteService",
                "$single&remoteService=",
                "$single&remoteService=mac",
                "$single&remoteService=EXEC",
                "$single&remoteService=+exec",
                "$single&remoteService=exec&remoteService=fs",
                "$single&remoteConnectionApproval=$deviceId",
                "$single&actionId=$actionId",
                "$callback&%74hreadId=$threadId",
                single.replace(deviceId, "invalid"),
                single.replace(actionId, "invalid"),
                single.replace("&actionId=$actionId", ""),
                single.replace(threadId, otherThreadId),
                "$single&callbackPrompt",
                "$single&callbackPrompt=Continue",
                "$single&threadId=$threadId",
                "$single&threadId=$threadId&callbackPrompt=+",
                "$single&threadId=$otherThreadId&callbackPrompt=Continue",
            )) assertUnavailable(url)
    }

    @Test
    fun singleReasonsAreTrimmedBeforeCountingUnicodeCodePoints() {
        val limit = "a".repeat(499) + "🚀"
        val base = single.substringBefore("reason=") + "reason="
        assertEquals(
            RemoteDeviceRequest(threadId, deviceId, actionId, limit, null),
            classify("${base}+${limit}+"),
        )
        assertUnavailable("$base${limit}a")
        assertUnavailable(base)
        assertUnavailable("${base}+")
    }

    @Test
    fun batchPreservesPayloadOrderAndScopesAndUsesTheFirstItemForTheSummary() {
        val reason = " Build "
        val first =
            item(
                "control",
                "fs",
                "desktop",
                "resources",
                "exec",
                id = deviceId.uppercase(),
                reason = reason,
            )
        val items = "[$first, $network]"
        val expected =
            listOf(
                RemoteBatchItem(
                    deviceId,
                    RemoteDeviceService.CONTROL,
                    reason,
                    listOf(
                        RemoteDeviceService.FS,
                        RemoteDeviceService.DESKTOP,
                        RemoteDeviceService.RESOURCES,
                        RemoteDeviceService.EXEC,
                    ),
                ),
                RemoteBatchItem(
                    deviceId,
                    RemoteDeviceService.NETWORK,
                    "Preview",
                    listOf(RemoteDeviceService.FORWARD),
                ),
            )
        assertEquals(
            RemoteDeviceRequest(
                threadId,
                deviceId,
                actionId,
                reason,
                "Resume + report",
                RemoteDeviceService.CONTROL,
                RemoteBatch(items, expected),
            ),
            classify(batch(items, "Resume + report").replace(actionId, actionId.uppercase())),
        )
    }

    @Test
    fun batchRequiresExactlyOneClaimPerFieldAndAMatchingThread() {
        val url = batch("[$control]")
        for (invalid in
            listOf(
                url.replace(threadId, otherThreadId),
                url.replace(actionId, "invalid"),
                url.replace("&actionId=$actionId", ""),
                "$url&actionId=$actionId",
                "$url&extra=1",
                "$url#fragment",
                batch("[$control]", " "),
            )) assertUnavailable(invalid)
    }

    @Test
    fun batchRejectsMalformedDuplicateAndWidenedPermissions() {
        val duplicate = item("control", "fs", id = deviceId.uppercase())
        assertUnavailable(batch("[$control,$duplicate]"))
        assertUnavailable(batch("[$control,${item("network", "forward", id = "invalid")}]"))
        assertUnavailable(batch("["))
        assertUnavailable(batch("{}"))
        for (invalid in
            listOf(
                control.dropLast(1) + ""","extra":true}""",
                item("exec", "exec"),
                item("control", "forward"),
                item("control"),
                item("control", "exec", "exec"),
                item("network", "exec"),
                item("network", "forward", "exec"),
            )) assertUnavailable(batch("[$invalid]"))
    }

    @Test
    fun batchAllowsOneThroughTwentyItems() {
        fun items(count: Int) =
            (1..count).joinToString(",", "[", "]") {
                val id = deviceId.dropLast(2) + it.toString().padStart(2, '0')
                item("control", "exec", id = id)
            }
        for (count in listOf(1, 20)) {
            val request = classify(batch(items(count))) as RemoteDeviceRequest
            assertEquals(count, request.batch?.items?.size)
        }
        assertUnavailable(batch("[]"))
        assertUnavailable(batch(items(21)))
    }

    @Test
    fun batchCountsReasonAndPromptLimitsInCodePoints() {
        val reason = "a".repeat(499) + "🚀"
        val prompt = "b".repeat(199) + "🚀"
        val items = "[${item("control", "exec", reason = reason)},$network]"
        val request = classify(batch(items, prompt)) as RemoteDeviceRequest
        assertEquals(reason, request.reason)
        assertEquals(prompt, request.callbackPrompt)
        assertUnavailable(batch(items, "${prompt}b"))
        assertUnavailable(batch(items.replace("Preview", "${reason}a")))
        assertUnavailable(batch(items.replace(reason, " ")))
    }

    @Test
    fun batchLimitCountsUtf8BytesOfTheOriginalRelativeUrl() {
        val url = batch("[$control]").replace("Resume", "Résumé")
        // Form-encoded trailing JSON whitespace changes only the URL size.
        val atLimit = url + "+".repeat(8192 - url.toByteArray().size)
        val request = classify(atLimit) as RemoteDeviceRequest
        assertEquals("Résumé", request.callbackPrompt)
        assertUnavailable("$atLimit+")
        assertUnavailable("https://app.okou.ai$atLimit")
    }
}
