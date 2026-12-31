package ai.okou.android

import ai.okou.android.chat.composerHorizontalInset
import ai.okou.android.state.*
import android.app.Application
import android.content.pm.*
import android.os.Bundle
import androidx.compose.ui.unit.*
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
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
    fun installedVersionIncludesTheNameAndMajorVersionCode() =
        assertInstalledVersion("2.8.10", 4_294_979_641L) {
            getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(0L))
        }

    @Test
    @Config(sdk = [28])
    @Suppress("DEPRECATION")
    fun installedVersionSupportsApi28() =
        assertInstalledVersion("1.10.7", 12_345L) { getPackageInfo(app.packageName, 0) }

    private fun assertInstalledVersion(
        name: String,
        code: Long,
        readPackage: PackageManager.() -> PackageInfo,
    ) {
        val manager = app.packageManager
        val installed = manager.readPackage()
        installed.versionName = name
        installed.longVersionCode = code
        installed.firstInstallTime = 1_000L
        installed.lastUpdateTime = installed.firstInstallTime
        shadowOf(manager).installPackage(installed)
        assertEquals(
            InstalledVersion(name, code, updatedAtMillis = null),
            readInstalledVersion(app),
        )

        installed.lastUpdateTime = 2_000L
        shadowOf(manager).installPackage(installed)
        assertEquals(
            InstalledVersion(name, code, updatedAtMillis = 2_000L),
            readInstalledVersion(app),
        )
    }
}

@Config(sdk = [28, 35], qualifiers = "en-rUS")
internal class SavedStateBudgetTest : MainActivityFixture() {

    @Test
    fun ordinaryNativeStateRemainsRestorable() {
        desc("Chats").assertExists()
        compose.runOnIdle {
            compose.activity.savedStateRegistry.registerSavedStateProvider("restoration-probe") {
                Bundle().apply { putInt("position", 17) }
            }
        }
        compose.activityRule.scenario.recreate()
        desc("Chats").assertExists()
        compose.runOnIdle {
            val restored =
                compose.activity.savedStateRegistry.consumeRestoredStateForKey("restoration-probe")
            assertEquals(17, restored?.getInt("position"))
        }
    }

    @Test
    fun oversizedJetpackProviderIsCheckedAfterTheSuperclassCompletes() {
        desc("Chats").assertExists()
        compose.runOnIdle {
            val registry = compose.activity.savedStateRegistry
            registry.registerSavedStateProvider("oversized-probe") {
                Bundle().apply { putString("document", "synthetic input".repeat(5_000)) }
            }
            try {
                val exceeded =
                    assertThrows(SavedStateBudgetExceeded::class.java) {
                        InstrumentationRegistry.getInstrumentation()
                            .callActivityOnSaveInstanceState(compose.activity, Bundle())
                    }
                assertTrue(exceeded.bytes >= SavedStatePolicy.ACTIVITY_BYTES)
            } finally {
                registry.unregisterSavedStateProvider("oversized-probe")
            }
        }
    }
}

class WindowSizeTest {
    @Test
    fun composerInsetsHonorWidthAndShortHeightBoundaries() {
        assertEquals(12.dp, composerHorizontalInset(IntSize(600, 479)))
        // The composer keeps the iOS chat page's 24 dp inset at every regular width.
        assertEquals(24.dp, composerHorizontalInset(IntSize(599, 480)))
        assertEquals(24.dp, composerHorizontalInset(IntSize(600, 480)))
    }
}
