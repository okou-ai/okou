package ai.okou.android.screenshots

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.EmptyWorkspaceSearchService
import ai.okou.android.MainActivity
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.chat.SearchArtifactHit
import ai.okou.android.chat.SearchArtifactPage
import ai.okou.android.chat.WorkspaceSearchService
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)
    private val loading = By.desc("Loading preview…")

    @Test
    fun phoneSearchKeepsItsScopeAcrossWorkspaceStartup() =
        withWorkspace(wide = false) { fixture, auth, scenario ->
            tap(By.desc("Search workspace"))
            node(By.clazz("android.widget.EditText")).text = "launch"
            tap(By.text(fixture.summary.title))
            val body = By.textContains("Positioning: help teams move ongoing work forward")
            val back = By.desc("Close artifact preview")
            val title = By.text("Search results")
            node(body)
            val titleBounds = node(title).visibleBounds
            val backBounds = node(back).visibleBounds
            assertTrue(abs(titleBounds.centerX() - device.displayWidth / 2) <= 1)

            awaitWorkspaceRestart(auth, scenario) {
                node(loading)
                assertEquals(titleBounds, node(title).visibleBounds)
                assertEquals(backBounds, node(back).visibleBounds)
                assertFalse(present(By.desc("Expand preview")))
                ScreenshotCapture.capture("search-preview-loading-phone.png")
            }
            node(body)
            assertEquals(titleBounds, node(title).visibleBounds)
            assertEquals(backBounds, node(back).visibleBounds)
            ScreenshotCapture.capture("search-preview-ready-phone.png")
            tap(back)
            node(By.clazz("android.widget.EditText"))
            node(By.text(fixture.summary.title))
        }

    @Test
    fun wideCatalogKeepsItsOpeningScopeAndReturnsToItsFilter() =
        withWorkspace(wide = true) { fixture, auth, scenario ->
            tap(By.desc("Artifacts"))
            tap(By.text("Websites"))
            tap(By.text(fixture.site.title))
            val back = By.desc("Back to artifacts")
            val cover = By.desc("Website cover")
            node(cover)
            tap(By.text("All"))
            node(By.text(fixture.checklist.title))
            val titleBounds = wideScopeTitleBounds("Websites")
            val backBounds = node(back).visibleBounds
            assertTrue(abs(titleBounds.centerX() - (344 + device.displayWidth) / 2) <= 1)

            awaitWorkspaceRestart(auth, scenario) {
                node(loading)
                assertEquals(titleBounds, wideScopeTitleBounds("Websites"))
                assertEquals(backBounds, node(back).visibleBounds)
                assertFalse(present(By.desc("Expand preview")))
                ScreenshotCapture.capture("catalog-preview-loading-wide.png")
            }
            node(cover)
            assertEquals(titleBounds, wideScopeTitleBounds("Websites"))
            assertEquals(backBounds, node(back).visibleBounds)
            node(By.desc("Expand preview"))
            ScreenshotCapture.capture("catalog-preview-ready-wide.png")
            tap(back)
            node(By.text("Select an artifact to preview it"))
            node(By.text(fixture.site.title))
            assertFalse(present(By.text(fixture.checklist.title)))
            ScreenshotCapture.capture("catalog-return-wide.png")
        }

    @Test
    fun wideFileImageKeepsTheImageViewerInsetBeforeDetailReloads() =
        withWorkspace(wide = true, fileImage = true) { fixture, auth, scenario ->
            tap(By.desc("Artifacts"))
            tap(By.text("Files"))
            val file = fixture.galleryImages.first()
            tap(By.text(file.title))
            val back = By.desc("Back to artifacts")
            val expand = By.desc("Expand image viewer")
            node(expand)
            awaitPaintedFileImage()
            val backBounds = node(back).visibleBounds
            val titleBounds = wideScopeTitleBounds("Files")

            awaitWorkspaceRestart(auth, scenario) {
                node(loading)
                assertEquals(backBounds, node(back).visibleBounds)
                assertEquals(titleBounds, wideScopeTitleBounds("Files"))
                assertFalse(present(expand))
            }
            node(expand)
            awaitPaintedFileImage()
            assertEquals(backBounds, node(back).visibleBounds)
            assertEquals(titleBounds, wideScopeTitleBounds("Files"))
            ScreenshotCapture.capture("catalog-file-image-ready-wide.png")
        }

    private fun awaitPaintedFileImage() {
        val color = Color.rgb(239, 240, 228)
        val ready = object : Condition<UiDevice, Boolean> {
            override fun apply(device: UiDevice): Boolean {
                val frame = instrumentation.uiAutomation.takeScreenshot() ?: return false
                try {
                    return frame.getPixel(frame.width - 64, frame.height / 3) == color
                } finally {
                    frame.recycle()
                }
            }
        }
        assertTrue("The file image is painted in the wide preview", device.wait(ready, 10_000) == true)
    }

    private fun wideScopeTitleBounds(label: String): Rect =
        device.findObjects(By.text(label).pkg(app.packageName))
            .single { it.visibleBounds.left >= 344 }
            .visibleBounds

    private fun awaitWorkspaceRestart(
        auth: TestAuthentication,
        scenario: ActivityScenario<MainActivity>,
        verifyLoading: () -> Unit,
    ) {
        val requested = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val oldRefresh = auth.refreshAction
        auth.refreshAction = {
            requested.complete(Unit)
            release.await()
        }
        try {
            // Keep the Activity's real saved state and recreate with fresh workspace ViewModels.
            scenario.onActivity { it.viewModelStore.clear() }
            scenario.recreate()
            runBlocking { withTimeout(10_000) { requested.await() } }
            verifyLoading()
        } finally {
            auth.refreshAction = oldRefresh
            release.complete(Unit)
        }
    }

    private fun withWorkspace(
        wide: Boolean,
        fileImage: Boolean = false,
        verify: (ArtifactApiFixture, TestAuthentication, ActivityScenario<MainActivity>) -> Unit,
    ) {
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldService = app.chatService
        val oldSearch = app.searchService
        val oldPreferences = app.initialPreferences
        val oldApiPreferences = app.snapshotApiPreferences()
        val oldSize = device.executeShellCommand("wm size")
        val oldDensity = device.executeShellCommand("wm density")
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        ChatListApiFixture().use { api ->
            try {
                val cover = sampleCover()
                val fixture =
                    ArtifactApiFixture(
                        api,
                        imageBody = cover.takeIf { fileImage },
                        websiteCover = cover,
                        includeGalleryImages = fileImage,
                    )
                fixture.install()
                auth.state.value =
                    testAuthenticationState(user = "artifact-preview-startup-${UUID.randomUUID()}")
                app.chatService = api.service
                app.searchService =
                    object : WorkspaceSearchService by EmptyWorkspaceSearchService {
                        override suspend fun searchArtifacts(keyword: String, cursor: String?) =
                            SearchArtifactPage(
                                listOf(SearchArtifactHit(fixture.summary.id, fixture.summary.title, ArtifactKind.File)),
                                null,
                            )
                    }
                app.initialPreferences =
                    testPreferences()
                        .copy(
                            locale = UserPreferencesLocale.EN_US,
                            theme = if (wide) UserPreferencesTheme.DARK else UserPreferencesTheme.LIGHT,
                        )
                device.executeShellCommand("wm density 160")
                device.executeShellCommand(if (wide) "wm size 1200x860" else "wm size 412x960")
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    node(By.text(fixture.sourceTitle))
                    try {
                        verify(fixture, auth, scenario)
                    } catch (error: Throwable) {
                        runCatching {
                            ScreenshotCapture.capture("diagnostic-${if (wide) "wide" else "phone"}.png")
                        }
                        throw error
                    }
                }
            } finally {
                auth.state.value = oldAuth
                app.chatService = oldService
                app.searchService = oldSearch
                app.initialPreferences = oldPreferences
                app.restoreApiPreferences(oldApiPreferences)
                restoreDisplay("size", oldSize)
                restoreDisplay("density", oldDensity)
                cache.restore()
            }
        }
    }

    private fun node(selector: BySelector): UiObject2 =
        checkNotNull(device.wait(Until.findObject(By.copy(selector).pkg(app.packageName)), 10_000)) {
            "Missing $selector"
        }

    private fun present(selector: BySelector): Boolean =
        device.hasObject(By.copy(selector).pkg(app.packageName))

    private fun tap(selector: BySelector) {
        val bounds = node(selector).visibleBounds
        assertTrue(device.click(bounds.centerX(), bounds.centerY()))
    }

    private fun restoreDisplay(kind: String, snapshot: String) {
        val override =
            snapshot.lineSequence().firstOrNull { it.startsWith("Override ") }?.substringAfter(": ")
        device.executeShellCommand("wm $kind ${override?.trim() ?: "reset"}")
    }

    private fun sampleCover(): ByteArray {
        val bitmap = Bitmap.createBitmap(800, 440, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            canvas.drawColor(Color.rgb(239, 240, 228))
            paint.color = Color.rgb(33, 57, 43)
            paint.textSize = 21f
            canvas.drawText("NORTHLINE STUDIO", 36f, 63f, paint)
            paint.textSize = 57f
            canvas.drawText("A clearer launch plan", 36f, 168f, paint)
            paint.textSize = 26f
            canvas.drawText("A shared overview for the release team", 36f, 228f, paint)
            paint.color = Color.rgb(108, 133, 103)
            canvas.drawRect(36f, 288f, 764f, 390f, paint)
            return ByteArrayOutputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }
}
