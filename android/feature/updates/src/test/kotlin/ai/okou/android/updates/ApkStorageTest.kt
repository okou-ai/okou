package ai.okou.android.updates

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ApkStorageTest {
    @get:Rule val files = TemporaryFolder()
    @get:Rule val server = MockWebServer()

    private val directory by lazy { files.newFolder() }
    private val body = "apk"

    @Test
    fun losingTheCacheDirectoryBeforeOpeningTheApkReportsStorageFailure() {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    directory.delete()
                    return MockResponse().setBody(body)
                }
            }
        assertFailure(UpdateProblem.Storage)
        assertFalse(directory.exists())
    }

    @Test
    fun losingTheStagedApkBeforeVerificationReportsStorageFailure() {
        server.enqueue(MockResponse().setBody(body))
        assertFailure(UpdateProblem.Storage) { bytes ->
            if (bytes == body.length.toLong()) assertTrue(directory.listFiles()!!.single().delete())
        }
    }

    @Test
    fun losingTheStagedApkAfterHashingReportsStorageFailure() {
        server.enqueue(MockResponse().setBody(body))
        val context =
            object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
                override fun getPackageManager(): PackageManager {
                    // Simulate eviction between reading the bytes and parsing the archive by path.
                    directory.listFiles()!!.singleOrNull()?.let { assertTrue(it.delete()) }
                    return super.getPackageManager()
                }
            }
        assertFailure(UpdateProblem.Storage, context)
    }

    @Test
    fun unreadablePackageMetadataWithTheFileStillPresentReportsIdentityFailure() {
        server.enqueue(MockResponse().setBody(body))
        assertFailure(UpdateProblem.Identity)
    }

    private fun assertFailure(
        expected: UpdateProblem,
        context: Context = ApplicationProvider.getApplicationContext(),
        progress: (Long) -> Unit = {},
    ) {
        val digest = body.encodeUtf8().sha256().hex()
        val release =
            updateRelease()
                .copy(
                    size = body.length.toLong(),
                    sha256 = digest,
                    url = server.url("/android-updates/releases/0.13.0/$digest.apk").toString(),
                )
        AndroidUpdateClient(
                context,
                server.url("/"),
                "0.12.0",
                directory,
                artifactOrigin = server.url("/"),
                allowLoopbackCleartext = true,
            )
            .use { client ->
                val error =
                    assertThrows(UpdateException::class.java) {
                        runBlocking { client.download(release, progress) }
                    }
                assertEquals(expected, error.problem)
                assertEquals(1, server.requestCount)
                assertTrue(directory.listFiles().isNullOrEmpty())
            }
    }
}
