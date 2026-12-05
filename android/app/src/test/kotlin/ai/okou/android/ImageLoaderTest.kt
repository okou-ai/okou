package ai.okou.android

import ai.okou.android.chat.draftVideoFrameRequest
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import coil3.BitmapImage
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaMetadataRetriever

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class ImageLoaderTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    @Config(shadows = [DraftVideoMetadataRetriever::class])
    fun draftVideoFramesDecodeExtensionlessStagedFiles() = runBlocking {
        val file = temporary.newFile("extensionless-staged-attachment")
        file.writeText("platform video fixture")
        val context = testImageContext()
        val result = context.imageLoader.execute(draftVideoFrameRequest(context, file))
        assertTrue("Expected a decoded frame, got $result", result is SuccessResult)
        val bitmap = ((result as SuccessResult).image as BitmapImage).bitmap
        assertEquals(40, bitmap.width)
        assertEquals(40, bitmap.height)
    }

    @Test
    fun applicationImagesFollowRedirectsWithoutPlatformCredentialsOrCookies() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", server.url("/redirected.svg"))
                    .setHeader("Set-Cookie", "session=must-not-return; Path=/"),
            )
            repeat(2) {
                server.enqueue(
                    MockResponse()
                        .setHeader("Content-Type", "image/svg+xml")
                        .setHeader("Set-Cookie", "session=must-not-return; Path=/")
                        .setBody(
                            """<svg xmlns="http://www.w3.org/2000/svg" width="10" height="10"><rect width="10" height="10" fill="red"/></svg>""",
                        ),
                )
            }
            val context = testImageContext()
            repeat(2) { index ->
                val result =
                    context.imageLoader.execute(
                        ImageRequest.Builder(context)
                            .data(server.url("/icon-$index.svg").toString())
                            .size(10)
                            .build(),
                    )
                assertTrue(result.toString(), result is SuccessResult)
            }
            repeat(3) {
                val request = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                assertNull(request.getHeader("Authorization"))
                assertNull(request.getHeader("Cookie"))
                assertFalse(
                    request.headers.names().any { it.startsWith("X-Client-", ignoreCase = true) },
                )
            }
        }
    }
}

/** Host-side platform codec fixture; the real Coil request/decoder consumes this frame. */
@Implements(MediaMetadataRetriever::class)
class DraftVideoMetadataRetriever : ShadowMediaMetadataRetriever() {
    @Implementation
    public override fun getFrameAtTime(timeUs: Long, option: Int): Bitmap =
        Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888)
}
