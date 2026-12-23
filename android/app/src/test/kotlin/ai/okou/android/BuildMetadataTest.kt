package ai.okou.android

import ai.okou.android.chat.composerHorizontalInset
import ai.okou.android.state.SavedStateBudgetExceeded
import ai.okou.android.state.SavedStatePolicy
import android.app.Application
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.res.Resources
import android.os.Bundle
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.FileNotFoundException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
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
        shadowOf(manager).installPackage(installed)
        assertEquals(InstalledVersion(name, code), readInstalledVersion(app))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], qualifiers = "en-rUS", application = TestOkouApplication::class)
class SavedStateBudgetTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun ordinaryNativeStateRemainsRestorable() {
        compose.onNodeWithContentDescription("Chats").assertExists()
        compose.runOnIdle {
            compose.activity.savedStateRegistry.registerSavedStateProvider("restoration-probe") {
                Bundle().apply { putInt("position", 17) }
            }
        }
        compose.activityRule.scenario.recreate()
        compose.onNodeWithContentDescription("Chats").assertExists()
        compose.runOnIdle {
            val restored =
                compose.activity.savedStateRegistry.consumeRestoredStateForKey("restoration-probe")
            assertEquals(17, restored?.getInt("position"))
        }
    }

    @Test
    fun oversizedJetpackProviderIsCheckedAfterTheSuperclassCompletes() {
        compose.onNodeWithContentDescription("Chats").assertExists()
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
