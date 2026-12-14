package ai.okou.android

import ai.okou.android.auth.Authentication
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], application = TestOkouApplication::class)
class OkouApplicationTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun isolatedProcessSkipsStartupInitializationAndCacheCleanup() {
        val cache = temporary.newFolder("isolated-cache")
        val noBackup = temporary.newFolder("isolated-no-backup")
        val legacyCacheDirs = createLegacyCacheDirs(cache)
        val legacyAnchor = createLegacyReadingAnchor(noBackup)
        val app =
            RecordingOkouApplication(
                isolated = true,
                testCacheDir = cache,
                testNoBackupDir = noBackup,
            )
        app.attach(ApplicationProvider.getApplicationContext())

        app.onCreate()

        assertEquals(0, app.crashReportingStarts.get())
        assertEquals(0, app.authInitializations.get())
        assertEquals(0, app.pushRegistrationStarts.get())
        assertTrue(legacyCacheDirs.all(File::exists))
        assertTrue(legacyAnchor.exists())
    }

    @Test
    fun mainProcessRunsStartupInitializationAndCacheCleanup() {
        val cache = temporary.newFolder("main-cache")
        val noBackup = temporary.newFolder("main-no-backup")
        val legacyCacheDirs = createLegacyCacheDirs(cache)
        val legacyAnchor = createLegacyReadingAnchor(noBackup)
        val app =
            RecordingOkouApplication(
                isolated = false,
                testCacheDir = cache,
                testNoBackupDir = noBackup,
            )
        app.attach(ApplicationProvider.getApplicationContext())

        app.onCreate()

        assertEquals(1, app.crashReportingStarts.get())
        assertEquals(1, app.authInitializations.get())
        assertEquals(1, app.pushRegistrationStarts.get())
        awaitCondition("Expected legacy caches and reading anchors to be removed") {
            legacyCacheDirs.none(File::exists) && !legacyAnchor.exists()
        }
        assertFalse(legacyAnchor.exists())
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

    private fun awaitCondition(message: String, timeoutMillis: Long = 2_000, check: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        while (System.nanoTime() < deadline) {
            if (check()) return
            Thread.sleep(20)
        }
        assertTrue(message, check())
    }

    private class RecordingOkouApplication(
        private val isolated: Boolean,
        private val testCacheDir: File,
        private val testNoBackupDir: File,
    ) : OkouApplication() {
        val crashReportingStarts = AtomicInteger(0)
        val authInitializations = AtomicInteger(0)
        val pushRegistrationStarts = AtomicInteger(0)

        fun attach(base: Context) {
            attachBaseContext(base)
        }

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
