package ai.okou.android.screenshots

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.app.UiModeManager
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.io.ByteArrayOutputStream
import java.util.UUID
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)

    @Test
    fun darkAppWithLightSystem() =
        withViewer(UserPreferencesTheme.DARK) {
            ScreenshotCapture.capture("phone-three-button-dark-app.png")
        }

    @Test
    fun lightAppWithDarkSystem() =
        withViewer(UserPreferencesTheme.LIGHT) {
            ScreenshotCapture.capture("phone-three-button-light-app.png")
        }

    @Test
    fun gestureHandleWithDarkApp() =
        withViewer(UserPreferencesTheme.DARK, gesture = true) {
            ScreenshotCapture.capture("phone-gesture-dark-app.png")
        }

    @Test
    fun gestureHandleWithLightApp() =
        withViewer(UserPreferencesTheme.LIGHT, gesture = true) {
            ScreenshotCapture.capture("phone-gesture-light-app.png")
        }

    @Test
    fun widePaneAndExpandedViewer() =
        withViewer(UserPreferencesTheme.DARK, wide = true) {
            ScreenshotCapture.capture("wide-three-button-dark-app.png")
            node(By.desc("Expand image viewer")).click()
            node(By.desc("Collapse image viewer"))
            ScreenshotCapture.capture("expanded-three-button-dark-app.png")
        }

    private fun withViewer(
        theme: UserPreferencesTheme,
        gesture: Boolean = false,
        wide: Boolean = false,
        capture: () -> Unit,
    ) {
        val auth = app.authentication as TestAuthentication
        val previousAuth = auth.state.value
        val previousChat = app.chatService
        val previousSearch = app.searchService
        val previousPreferences = app.initialPreferences
        val previousApiPreferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val mode = requireNotNull(app.getSystemService(UiModeManager::class.java))
        val previousNight = mode.nightMode
        val previousSize = displayOverride("size")
        val previousDensity = displayOverride("density")
        val previousOverlay = activeNavigationOverlay()
        val overlay = NavigationOverlayPrefix + if (gesture) "gestural" else "threebutton"
        val failures = mutableListOf<Throwable>()
        instrumentation.uiAutomation.adoptShellPermissionIdentity(
            "android.permission.MODIFY_DAY_NIGHT_MODE",
        )
        try {
            mode.nightMode =
                if (theme == UserPreferencesTheme.DARK) UiModeManager.MODE_NIGHT_NO
                else UiModeManager.MODE_NIGHT_YES
            check(
                device
                    .executeShellCommand(
                        "cmd overlay enable-exclusive --category --user 0 $overlay",
                    )
                    .isBlank(),
            )
            check(activeNavigationOverlay() == overlay)
            device.executeShellCommand("wm density 160")
            device.executeShellCommand(if (wide) "wm size 1200x860" else "wm size 412x960")
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api, imageBody = artwork())
                fixture.install()
                auth.state.value =
                    testAuthenticationState(user = "navigation-contrast-${UUID.randomUUID()}")
                app.chatService = api.service
                app.searchService = api.service
                app.initialPreferences =
                    testPreferences().copy(theme = theme, locale = UserPreferencesLocale.EN_US)
                ActivityScenario.launch(MainActivity::class.java).use {
                    try {
                        node(By.text(fixture.sourceTitle))
                        node(By.desc("Artifacts")).click()
                        node(By.text(fixture.image.title)).click()
                        node(By.desc(fixture.image.title))
                        capture()
                    } catch (failure: Throwable) {
                        runCatching {
                                ScreenshotCapture.capture(
                                    "navigation-diagnostic-$theme-$gesture-$wide.png",
                                )
                            }
                            .exceptionOrNull()
                            ?.let(failure::addSuppressed)
                        throw failure
                    }
                }
            }
        } catch (failure: Throwable) {
            failures += failure
        } finally {
            fun restore(action: () -> Unit) {
                runCatching(action).exceptionOrNull()?.let(failures::add)
            }
            restore { auth.state.value = previousAuth }
            restore { app.chatService = previousChat }
            restore { app.searchService = previousSearch }
            restore { app.initialPreferences = previousPreferences }
            restore { app.restoreApiPreferences(previousApiPreferences) }
            restore { cache.restore() }
            restore { device.executeShellCommand("wm size ${previousSize ?: "reset"}") }
            restore { device.executeShellCommand("wm density ${previousDensity ?: "reset"}") }
            restore {
                val command =
                    if (previousOverlay == null) "disable --user 0 $overlay"
                    else "enable-exclusive --category --user 0 $previousOverlay"
                device.executeShellCommand("cmd overlay $command")
            }
            restore { mode.nightMode = previousNight }
            restore { instrumentation.uiAutomation.dropShellPermissionIdentity() }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun displayOverride(kind: String) =
        device
            .executeShellCommand("wm $kind")
            .lineSequence()
            .firstOrNull { it.startsWith("Override ") }
            ?.substringAfter(": ")
            ?.trim()

    private fun activeNavigationOverlay() =
        device
            .executeShellCommand("cmd overlay list --user 0 android")
            .lineSequence()
            .firstOrNull { it.startsWith("[x] $NavigationOverlayPrefix") }
            ?.removePrefix("[x] ")
            ?.trim()

    private fun node(selector: BySelector) =
        checkNotNull(
            device.wait(Until.findObject(By.copy(selector).pkg(app.packageName)), 10_000L),
        ) {
            "Missing $selector"
        }

    private fun artwork(): ByteArray {
        val bitmap = Bitmap.createBitmap(540, 820, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.rgb(34, 93, 175))
            return ByteArrayOutputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private companion object {
        const val NavigationOverlayPrefix = "com.android.internal.systemui.navbar."
    }
}
