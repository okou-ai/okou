package ai.okou.android

import ai.okou.android.auth.Authentication
import android.content.Context
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], application = TestOkouApplication::class)
class OkouApplicationTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun isolatedProcessSkipsStartupInitializationAndCacheCleanup() = runTest {
        val cache = temporary.newFolder("isolated-cache")
        val noBackup = temporary.newFolder("isolated-no-backup")
        val legacyCacheDirs = createLegacyCacheDirs(cache)
        val legacyAnchor = createLegacyReadingAnchor(noBackup)
        val app =
            RecordingOkouApplication(
                isolated = true,
                testCacheDir = cache,
                testNoBackupDir = noBackup,
                dispatcher = StandardTestDispatcher(testScheduler),
            )
        app.attach(ApplicationProvider.getApplicationContext())

        app.onCreate()
        advanceUntilIdle()

        assertEquals(0, app.crashReportingStarts.get())
        assertEquals(0, app.authInitializations.get())
        assertEquals(0, app.pushRegistrationStarts.get())
        assertTrue(legacyCacheDirs.all(File::exists))
        assertTrue(legacyAnchor.exists())
    }

    @Test
    fun mainProcessRunsStartupInitializationAndCacheCleanup() = runTest {
        val cache = temporary.newFolder("main-cache")
        val noBackup = temporary.newFolder("main-no-backup")
        val legacyCacheDirs = createLegacyCacheDirs(cache)
        val legacyAnchor = createLegacyReadingAnchor(noBackup)
        val app =
            RecordingOkouApplication(
                isolated = false,
                testCacheDir = cache,
                testNoBackupDir = noBackup,
                dispatcher = StandardTestDispatcher(testScheduler),
            )
        app.attach(ApplicationProvider.getApplicationContext())

        app.onCreate()
        advanceUntilIdle()

        assertEquals(1, app.crashReportingStarts.get())
        assertEquals(1, app.authInitializations.get())
        assertEquals(1, app.pushRegistrationStarts.get())
        assertTrue(legacyCacheDirs.none(File::exists))
        assertFalse(legacyAnchor.exists())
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
        val cache = temporary.newFolder("zip-cleanup-cache")
        val noBackup = temporary.newFolder("zip-cleanup-no-backup")
        val app =
            RecordingOkouApplication(
                isolated = true,
                testCacheDir = cache,
                testNoBackupDir = noBackup,
                dispatcher = StandardTestDispatcher(testScheduler),
            )
        app.attach(ApplicationProvider.getApplicationContext())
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

    private fun verifyManifestFileProviders(label: String) {
        val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        for (suffix in listOf("updates", "chat-attachments", "artifact-shares")) {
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
