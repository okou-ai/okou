package ai.okou.android.remotedevices

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.remotedevices.RemoteDevicesApi
import ai.okou.android.chat.*
import java.nio.ByteBuffer
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class ChromeProfilesTest {
    private val id = "11111111-1111-4111-8111-111111111111"
    private val second = "22222222-2222-4222-8222-222222222222"

    @Test
    fun denialOnlyRequestsTheProfileListTicketAndNeverGrantsControl() = runTest {
        MockWebServer().use { server ->
            ApiTransport(
                    server.url("/"),
                    WorkspaceTokenProvider { "test" },
                    "1.0.0",
                    allowLoopbackCleartext = true,
                )
                .use { api ->
                    val access = ComputerSessionAccess(api, api.createService<RemoteDevicesApi>())
                    server.enqueue(
                        """{"error":{"code":"REMOTE_DEVICE_ACCESS_REQUIRED","message":"Denied"}}"""
                            .toJsonResponse(403),
                    )
                    val failure = runCatching {
                        access.chromeProfiles(RuntimeEnvironment.getApplication(), id) {}
                    }
                        .exceptionOrNull()
                    assertTrue(failure is ApiFailure.Http && failure.status == 403)
                    val request = server.requireRequest()
                    assertEquals("/api/node-tunnel/v3/connect?service=control", request.path)
                    val expected =
                        json("""{"connectionId":"$id","services":["svc:chrome-profiles"]}""")
                    assertEquals(expected, json(request.body.readUtf8()))
                    assertEquals(1, server.requestCount)
                }
        }
    }

    private suspend fun reply(
        body: String,
        length: Int = body.encodeToByteArray().size,
    ): WireFixture {
        val frames = WireFixture()
        frames.writeFrame(json("""{"type":"opened"}"""))
        frames.write(ByteBuffer.allocate(4).putInt(length).array())
        frames.write(body.encodeToByteArray())
        return WireFixture(frames.sent)
    }

    private fun summary(profileId: String, compatible: Boolean = true, name: String = "工作") =
        """{"profileId":"$profileId","name":"$name","version":"2","active":0,"compatible":$compatible}"""

    @Test
    fun readsOneArraySkippingIncompatibleProfilesWithoutCombiningSameNames() = runTest {
        val jsonText =
            """[${summary(id)},${summary(second)},${summary("33333333-3333-4333-8333-333333333333", false)}]"""
        val stream = reply(jsonText)
        val expected = listOf(ChromeProfile(id, "工作"), ChromeProfile(second, "工作"))
        assertEquals(expected, stream.readChromeProfiles())
        val header = WireFixture()
        header.writeFrame(json("""{"target":"svc:control","operation":"chrome-profiles"}"""))
        assertTrue(header.sent.contentEquals(stream.sent))
    }

    @Test
    fun deduplicatesMixedCaseProfileUuidsWhileKeepingDistinctSameNameProfiles() = runTest {
        val upper = "AABBCCDD-1111-4444-A888-000000000001"
        val lower = "aabbccdd-1111-4444-a888-000000000001"
        val distinct = "ddeeff00-2222-4444-b888-000000000002"
        val items =
            listOf(
                summary(upper, name = "Work"),
                summary(lower, name = "Duplicate"),
                summary(distinct, name = "Work"),
            )
        val stream = reply(items.joinToString(prefix = "[", postfix = "]"))
        val expected = listOf(ChromeProfile(upper, "Work"), ChromeProfile(distinct, "Work"))
        assertEquals(expected, stream.readChromeProfiles())
    }

    @Test
    fun rejectsMalformedAndOversizedFramesInsteadOfPublishingPartialChoices() = runTest {
        for (stream in
            listOf(
                reply("[]", 1048577),
                reply("[]", -1),
                reply("""[${summary(id)},${summary("alias")}]"""),
                reply(List(33) { summary(id) }.joinToString(prefix = "[", postfix = "]")),
                reply("""[${summary(id)}]""".replace("工作", "x".repeat(81))),
            )) {
            assertTrue(
                runCatching { stream.readChromeProfiles() }.exceptionOrNull()
                    is IllegalArgumentException,
            )
        }
    }

    @Test
    fun chromeProfileGrantRequiresEligibleHostAndTracksEarliestControlExpiry() {
        val now = Instant.parse("2026-12-24T12:00:00Z")
        val early = "2026-12-24T12:05:00Z"
        val forwardEarlier = "2026-12-24T12:01:00Z"
        val desktopConnection =
            RemoteDeviceConnectionInfo(
                id = second,
                displayName = "Mac",
                lastSeenAt = null,
                supportsRemoteDesktop = true,
            )
        val terminalOnly =
            RemoteDeviceConnectionInfo(
                id = id,
                displayName = "CLI",
                lastSeenAt = null,
                supportsTerminal = true,
                supportsRemoteDesktop = false,
            )
        val allowed =
            RemoteDeviceItem(
                id = id,
                displayName = "Mac",
                accessAllowed = true,
                connections = listOf(terminalOnly, desktopConnection),
                services =
                    listOf(
                        RemoteDeviceServicePolicy(
                            RemoteDevicePolicyService.DESKTOP,
                            RemoteDevicePolicyAction.ALLOW,
                            "2026-12-24T12:30:00Z",
                        ),
                        RemoteDeviceServicePolicy(
                            RemoteDevicePolicyService.EXEC,
                            RemoteDevicePolicyAction.ALLOW,
                            early,
                        ),
                        RemoteDeviceServicePolicy(
                            RemoteDevicePolicyService.FORWARD,
                            RemoteDevicePolicyAction.ALLOW,
                            forwardEarlier,
                        ),
                    ),
                resourcePolicy = RemoteDeviceResourcePolicy(RemoteDevicePolicyAction.ALLOW),
                supportsTunnelV3 = true,
            )

        val expected = ChromeProfileGrant(second, Instant.parse(early))
        assertEquals(expected, allowed.chromeProfileGrant(now))
        assertNull(allowed.chromeProfileGrant(Instant.parse(early)))
        assertNull(allowed.copy(sharedWithMe = true).chromeProfileGrant(now))
        assertNull(allowed.copy(supportsTunnelV3 = false).chromeProfileGrant(now))
        assertNull(
            allowed
                .copy(
                    isAndroidHost = true,
                    connections = listOf(RemoteDeviceConnectionInfo(id, "Pixel", null)),
                )
                .chromeProfileGrant(now),
        )
        assertNull(allowed.copy(connections = listOf(terminalOnly)).chromeProfileGrant(now))
        assertNull(allowed.copy(services = null).chromeProfileGrant(now))
        assertNull(
            allowed
                .copy(
                    services =
                        listOf(
                            RemoteDeviceServicePolicy(
                                RemoteDevicePolicyService.DESKTOP,
                                RemoteDevicePolicyAction.ASK,
                            ),
                        ),
                )
                .chromeProfileGrant(now),
        )
    }
}
