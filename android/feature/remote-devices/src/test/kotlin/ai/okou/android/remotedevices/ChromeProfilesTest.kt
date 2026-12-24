package ai.okou.android.remotedevices

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.remotedevices.RemoteDevicesApi
import ai.okou.android.jsonResponse
import ai.okou.android.requireRequest
import java.nio.ByteBuffer
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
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
                        jsonResponse(
                                """{"error":{"code":"REMOTE_DEVICE_ACCESS_REQUIRED","message":"Denied"}}""",
                            )
                            .setResponseCode(403),
                    )
                    val failure = runCatching {
                        access.chromeProfiles(RuntimeEnvironment.getApplication(), id) {}
                    }
                        .exceptionOrNull()
                    assertTrue(failure is ApiFailure.Http && failure.status == 403)
                    val request = server.requireRequest()
                    assertEquals("/api/node-tunnel/v3/connect?service=control", request.path)
                    assertEquals(
                        json("""{"connectionId":"$id","services":["svc:chrome-profiles"]}"""),
                        json(request.body.readUtf8()),
                    )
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

    private fun summary(profileId: String, compatible: Boolean = true) =
        """{"profileId":"$profileId","name":"工作","version":"2","active":0,"compatible":$compatible}"""

    @Test
    fun readsOneArraySkippingIncompatibleProfilesWithoutCombiningSameNames() = runTest {
        val stream =
            reply(
                """[${summary(id)},${summary(second)},${summary("33333333-3333-4333-8333-333333333333", false)}]""",
            )
        assertEquals(
            listOf(ChromeProfile(id, "工作"), ChromeProfile(second, "工作")),
            stream.readChromeProfiles(),
        )
        val header = WireFixture()
        header.writeFrame(json("""{"target":"svc:control","operation":"chrome-profiles"}"""))
        assertTrue(header.sent.contentEquals(stream.sent))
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
}
