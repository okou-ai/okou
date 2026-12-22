package ai.okou.android

import ai.okou.android.auth.Authentication
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.draftVideoFrameRequest
import ai.okou.android.settings.DefaultModelRecord
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import coil3.BitmapImage
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaMetadataRetriever

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class OkouApplicationTest {
    @get:Rule val temporary = TemporaryFolder()

    private val app
        get() = ApplicationProvider.getApplicationContext<TestOkouApplication>()

    private val identity = WorkspaceIdentity("https://api.okou.ai", "user", "session", "workspace")

    @Test
    fun isolatedProcessSkipsStartupInitializationAndCacheCleanup() = runTest {
        verifyStartup("isolated", isolated = true)
    }

    @Test
    fun mainProcessRunsStartupInitializationAndCacheCleanup() = runTest {
        verifyStartup("main", isolated = false)
    }

    @Test
    fun fileProvidersIsolateCacheDirectoriesAcrossTestsFirst() {
        verifyManifestFileProviders("first")
    }

    @Test
    fun fileProvidersIsolateCacheDirectoriesAcrossTestsSecond() {
        verifyManifestFileProviders("second")
    }

    @Test
    fun deleteZipExtractDirsRemovesDirectoriesOnApplicationScope() = runTest {
        val app = createRecordingApp("zip-cleanup", isolated = true)
        val dirA =
            app.createZipExtractDir(1L).apply {
                assertTrue(mkdirs())
                resolve("entry.txt").writeText("one")
            }
        val dirB =
            app.createZipExtractDir(2L).apply {
                assertTrue(mkdirs())
                resolve("entry.txt").writeText("two")
            }

        app.deleteZipExtractDirs(listOf(dirA, dirB))
        assertTrue(dirA.exists())
        assertTrue(dirB.exists())

        advanceUntilIdle()
        assertFalse(dirA.exists())
        assertFalse(dirB.exists())
    }

    @Test
    fun projectExpansionAcceptsEditsAfterCorruption() = runBlocking {
        seedCorruptPreferences("project-expansion")
        val store = app.projectExpansionStore

        assertEquals(emptySet<String>(), store.observe(identity).first())
        store.setExpanded(identity, "project", expanded = true)
        assertEquals(setOf("project"), store.observe(identity).first())
    }

    @Test
    fun recentSearchesAcceptNewEntriesAfterCorruption() = runBlocking {
        seedCorruptPreferences("workspace-search-recents")
        val store = app.searchRecents

        assertEquals(emptyList<String>(), store.observe(identity).first())
        store.record(identity, "thread")
        assertEquals(listOf("thread"), store.observe(identity).first())
    }

    @Test
    fun defaultModelCacheAcceptsNewRecordsAfterCorruption() = runBlocking {
        seedCorruptPreferences("default-model")
        val store = app.defaultModelStore

        assertEquals(DefaultModelRecord(), store.load(identity))
        val record = DefaultModelRecord(lastRefreshMillis = 1234)
        store.save(identity, record)
        assertEquals(record, store.load(identity))
    }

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

    private fun TestScope.createRecordingApp(
        prefix: String,
        isolated: Boolean,
        cache: File = temporary.newFolder("$prefix-cache"),
        noBackup: File = temporary.newFolder("$prefix-no-backup"),
    ): RecordingOkouApplication =
        RecordingOkouApplication(
                isolated = isolated,
                testCacheDir = cache,
                testNoBackupDir = noBackup,
                dispatcher = StandardTestDispatcher(testScheduler),
            )
            .apply { attach(ApplicationProvider.getApplicationContext()) }

    private fun TestScope.verifyStartup(prefix: String, isolated: Boolean) {
        val cache = temporary.newFolder("$prefix-cache")
        val noBackup = temporary.newFolder("$prefix-no-backup")
        val legacyCacheDirs = createLegacyCacheDirs(cache)
        val legacyAnchor = createLegacyReadingAnchor(noBackup)
        val app = createRecordingApp(prefix, isolated, cache, noBackup)

        app.onCreate()
        advanceUntilIdle()

        val expectedStarts = if (isolated) 0 else 1
        assertEquals(expectedStarts, app.crashReportingStarts.get())
        assertEquals(expectedStarts, app.authInitializations.get())
        assertEquals(expectedStarts, app.pushRegistrationStarts.get())
        assertTrue(
            if (isolated) legacyCacheDirs.all(File::exists) else legacyCacheDirs.none(File::exists),
        )
        assertEquals(isolated, legacyAnchor.exists())
    }

    private fun seedCorruptPreferences(name: String) {
        // A protobuf map entry whose declared size exceeds the available bytes.
        app.noBackupFilesDir.resolve("$name.preferences_pb").writeBytes(byteArrayOf(10, 5, 10))
    }

    private fun verifyManifestFileProviders(label: String) {
        val app = this.app
        for (suffix in FILE_PROVIDER_SUFFIXES) {
            val directory = File(app.cacheDir, suffix).apply { mkdirs() }
            val file = File(directory, "$label.txt").apply { writeText("$suffix:$label") }
            try {
                val authority = "${app.packageName}.$suffix"
                val uri = FileProvider.getUriForFile(app, authority, file)
                assertEquals(authority, uri.authority)
                val stream = checkNotNull(app.contentResolver.openInputStream(uri))
                val content = stream.use { it.bufferedReader().readText() }
                assertEquals("$suffix:$label", content)
            } finally {
                file.delete()
            }
        }
    }

    private fun createLegacyCacheDirs(cache: File): List<File> =
        listOf("chat-thumbnails-v1", "artifact-image-reads", "coil3_disk_cache").map { name ->
            cache.resolve(name).apply {
                assertTrue(mkdirs())
                resolve("marker").writeText("stale")
            }
        }

    private fun createLegacyReadingAnchor(noBackup: File): File {
        val chatDir = noBackup.resolve("chat-list").apply { assertTrue(mkdirs()) }
        return chatDir.resolve("${"a".repeat(64)}-reading.json").apply { writeText("{}") }
    }

    private class RecordingOkouApplication(
        private val isolated: Boolean,
        private val testCacheDir: File,
        private val testNoBackupDir: File,
        private val dispatcher: CoroutineDispatcher,
    ) : OkouApplication() {
        val crashReportingStarts = AtomicInteger(0)
        val authInitializations = AtomicInteger(0)
        val pushRegistrationStarts = AtomicInteger(0)

        fun attach(base: Context) {
            attachBaseContext(base)
        }

        override fun applicationDispatcher(): CoroutineDispatcher = dispatcher

        override fun getCacheDir(): File = testCacheDir

        override fun getNoBackupFilesDir(): File = testNoBackupDir

        override fun isIsolatedProcess(): Boolean = isolated

        override fun createAuthentication(): Authentication =
            TestAuthentication().apply {
                initializeAction = { authInitializations.incrementAndGet() }
            }

        override fun startCrashReporting() {
            crashReportingStarts.incrementAndGet()
        }

        override fun startPushRegistration() {
            pushRegistrationStarts.incrementAndGet()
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
