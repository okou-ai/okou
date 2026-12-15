package ai.okou.android

import android.app.Application
import android.content.pm.PackageManager
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import java.io.FileNotFoundException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BuildMetadataTest {
    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun packagedCommitShaIsValidAndReused() {
        val commitSha = PackagedBuildCommit.read(app.assets)
        assertTrue(Regex("[0-9a-f]{40}").matches(commitSha))
        assertSame(commitSha, PackagedBuildCommit.read(app.assets))
    }

    @Test
    fun missingPackagedCommitFails() {
        assertThrows(FileNotFoundException::class.java) {
            PackagedBuildCommit.readUncached(Resources.getSystem().assets)
        }
    }

    @Test
    fun installedVersionIncludesTheNameAndMajorVersionCode() {
        val versionCode = 4_294_979_641L
        val manager = app.packageManager
        val installed =
            manager.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(0L))
        installed.versionName = "2.8.10"
        installed.longVersionCode = versionCode
        shadowOf(manager).installPackage(installed)

        assertEquals(InstalledVersion("2.8.10", versionCode), readInstalledVersion(app))
    }

    @Test
    @Config(sdk = [28])
    @Suppress("DEPRECATION")
    fun installedVersionSupportsApi28() {
        val manager = app.packageManager
        val installed = manager.getPackageInfo(app.packageName, 0)
        installed.versionName = "1.10.7"
        installed.longVersionCode = 12_345L
        shadowOf(manager).installPackage(installed)

        assertEquals(InstalledVersion("1.10.7", 12_345L), readInstalledVersion(app))
    }
}
