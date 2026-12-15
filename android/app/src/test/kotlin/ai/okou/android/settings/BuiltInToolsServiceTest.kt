package ai.okou.android.settings

import ai.okou.android.api.ApiClient
import ai.okou.android.jsonResponse
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Test

class BuiltInToolsServiceTest {
    @Test
    fun expandedImageModelRoundTripsThroughTheCanonicalResponses() = runTest {
        MockWebServer().use { server ->
            val expanded = "bytedance-seed/seedream-5-5"
            val preference =
                """{"selectedModel":null,"serviceTier":null,"modelSettings":{},"updatedAt":null,"selectedImageModel":null,"selectedExpandedImageModel":"$expanded"}"""
            server.enqueue(jsonResponse("""{"preference":$preference,"models":[]}"""))
            server.enqueue(jsonResponse(preference))

            val origin = server.url("/")
            val api =
                ApiClient(
                    origin,
                    { "workspace-token" },
                    version = "0.134.1",
                    allowLoopbackCleartext = true,
                )
            api.use {
                CanonicalBuiltInToolsService(api, origin).use { service ->
                    assertEquals(expanded, service.imageModel())
                    assertEquals(expanded, service.selectImageModel(expanded))
                }
            }
            val read = checkNotNull(server.takeRequest(1, TimeUnit.SECONDS))
            val write = checkNotNull(server.takeRequest(1, TimeUnit.SECONDS))
            assertEquals("/api/v2/models", read.path)
            assertEquals("PATCH", write.method)
            assertEquals("/api/user-model-preference", write.path)
            assertEquals("""{"selectedImageModel":"$expanded"}""", write.body.readUtf8())
        }
    }
}
