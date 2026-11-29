package ai.okou.android.screenshots

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.InlineImageFixture
import ai.okou.android.MainActivity
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.view.accessibility.AccessibilityNodeInfo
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
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)

    @Test
    fun phoneFitsTheFileBackedImageAndReturnsToItsFilteredRow() = withFixture { catalog ->
        val file = catalog.galleryImages.first()
        tap(By.desc("Artifacts"))
        tap(By.text("Files"))
        tap(By.text(file.title))
        val image = imageNode(file.title, "Zoom in")
        assertEquals("Fitted to screen", image.stateDescription?.toString())
        assertToolbar(image, "Back to artifacts")
        assertScopeTitle("Files", bounds(image))
        assertFittedPixels(image, FitInset)
        ScreenshotCapture.capture("artifact-image-phone.png")

        action(file.title, "Next item")
        action(catalog.video.title, "Previous item")
        action(file.title, "Zoom in")
        val zoomed = imageNode(file.title, "Pan right")
        assertTrue(zoomed.stateDescription?.toString()?.endsWith("%") == true)
        action(file.title, "Pan right")
        imageNode(file.title, "Pan left")
        action(file.title, "Fit image")
        val fitted = imageNode(file.title, "Zoom in", excluding = "Fit image")
        assertEquals("Fitted to screen", fitted.stateDescription?.toString())
        tap(By.desc("Back to artifacts"))
        assertFocused(By.text(file.title))
    }

    @Test
    fun filesFilterOpensVideoAndRestoresTheSelectedResult() = withFixture { catalog ->
        tap(By.desc("Artifacts"))
        val filter = By.text("Files")
        tap(filter)
        node(By.text(catalog.checklist.title))
        node(By.text(catalog.video.title))
        ScreenshotCapture.capture("artifact-files-phone.png")
        tap(By.text(catalog.video.title))
        node(By.textStartsWith("Video ·"))
        tap(By.desc("Back to artifacts"))
        assertFocused(By.text(catalog.video.title))
        val fileFilter = generateSequence(node(filter)) { it.parent }
        assertTrue("The Files radio button remains checked", fileFilter.any { it.isChecked })
    }

    @Test
    fun wideImageRetainsTheCatalogAndTheToolbarDuringMixedPaging() =
        withFixture(wide = true) { catalog ->
            val file = catalog.galleryImages.first()
            tap(By.desc("Artifacts"))
            tap(By.text(file.title))
            val image = imageNode(file.title, "Zoom in")
            node(By.text("Images"))
            val pane = bounds(image)
            assertTrue(pane.left > 300)
            assertScopeTitle("Artifacts", pane)
            assertToolbar(image, "Back to artifacts")
            assertFittedPixels(image, FitInset)
            ScreenshotCapture.capture("artifact-image-wide.png")

            val back = node(By.desc("Back to artifacts")).visibleBounds
            val y = pane.centerY()
            assertTrue(device.swipe(pane.right - 40, y, pane.left + 40, y, 25))
            node(By.text(catalog.slides.title))
            assertEquals(back, node(By.desc("Back to artifacts")).visibleBounds)
            assertScopeTitle("Artifacts", pane)
            action(catalog.slides.title, "Previous item")
            imageNode(file.title, "Zoom in")
            assertEquals(back, node(By.desc("Back to artifacts")).visibleBounds)
            tap(By.desc("Expand image viewer"))
            node(By.desc("Collapse image viewer"))
            val expanded = imageNode(file.title, "Zoom in")
            assertTrue(bounds(expanded).width() > pane.width())
            assertFittedPixels(expanded, FitInset)
            ScreenshotCapture.capture("artifact-image-expanded.png")
            tap(By.desc("Collapse image viewer"))
            assertEquals(pane, bounds(imageNode(file.title, "Zoom in")))
            tap(By.desc("Back to artifacts"))
            assertFocused(By.text(file.title))
        }

    @Test
    fun anInlineLinkToAnImageOpensTheFullViewerAndRestoresFocus() =
        withFixture(install = { api ->
            val fixture = InlineImageFixture(api)
            fixture.install(
                latest =
                    "[![Open comparison](/artifacts/${fixture.readyReference})]" +
                        "(/artifacts/${fixture.earlierReference})",
                earlier = false,
            )
        }) { catalog ->
            tap(By.text(catalog.sourceTitle))
            val origin = By.desc("Open comparison")
            tap(origin)
            val image = imageNode("staging-baseline.png", "Zoom in")
            assertToolbar(image, "Back")
            val toolbarTop = bounds(image).top - 64
            assertTrue(device.findObjects(By.text(java.util.regex.Pattern.compile(".+")).pkg(app.packageName))
                .none { it.visibleBounds.top >= toolbarTop && it.visibleBounds.bottom <= bounds(image).top })
            ScreenshotCapture.capture("linked-artifact-image-phone.png")
            tap(By.desc("Back"))
            assertFocused(origin)
        }

    @Test
    fun searchUsesTheSearchResultsHeadingAndReturnsToTheQuery() = withFixture { catalog ->
        val file = catalog.galleryImages.first()
        tap(By.desc("Search workspace"))
        val input = By.clazz("android.widget.EditText")
        tap(input)
        device.executeShellCommand("input text Launch%s")
        node(By.copy(input).textStartsWith("Launch"))
        val artifactTab = device.findObjects(By.text("Artifacts").pkg(app.packageName))
            .minBy { it.visibleBounds.top }.visibleBounds
        assertTrue(device.click(artifactTab.centerX(), artifactTab.centerY()))
        val origin = By.textContains(file.title)
        tap(origin)
        val viewport = bounds(imageNode(file.title, "Zoom in"))
        assertScopeTitle("Search results", viewport)
        ScreenshotCapture.capture("artifact-image-search.png")
        tap(By.desc("Close artifact preview"))
        assertEquals("Launch", node(input).text.trim())
        assertFocused(origin)
    }

    @Test
    fun chatResourcesUsesItsScopeHeadingAndReturnsToTheOriginalResult() = withFixture { catalog ->
        val file = catalog.galleryImages.first()
        tap(By.text(catalog.sourceTitle))
        tap(By.desc("Chat actions"))
        tap(By.text("Chat resources"))
        val origin = By.text(file.title)
        tap(origin)
        val viewport = bounds(imageNode(file.title, "Zoom in"))
        assertScopeTitle("Chat resources", viewport)
        ScreenshotCapture.capture("artifact-image-chat-resources.png")
        tap(By.desc("Back to chat resources"))
        assertFocused(origin)
    }

    private fun assertScopeTitle(title: String, viewport: Rect) {
        val heading = checkNotNull(device.wait(
            object : Condition<UiDevice, UiObject2?> {
                override fun apply(device: UiDevice) =
                    device.findObjects(By.text(title).pkg(app.packageName)).firstOrNull {
                        val bounds = it.visibleBounds
                        bounds.left >= viewport.left && bounds.right <= viewport.right &&
                            bounds.bottom <= viewport.top && bounds.top >= viewport.top - 64
                    }
            },
            WaitMillis,
        )) { "Missing scope title $title in the preview toolbar" }
        assertTrue("Scope heading should be centered", abs(heading.visibleBounds.centerX() - viewport.centerX()) <= 2)
    }

    private fun assertToolbar(image: AccessibilityNodeInfo, label: String) {
        val viewport = bounds(image)
        val labeledControl = node(By.desc(label))
        val backButton =
            checkNotNull(generateSequence(labeledControl) { it.parent }.firstOrNull { it.isClickable }) {
                "Missing a clickable Back control for $label"
            }
        val back = backButton.visibleBounds
        assertTrue("Back is enabled in $viewport", backButton.isEnabled)
        assertEquals("Center of Back with the 12 dp side inset: $back", 36, back.centerX() - viewport.left)
        assertEquals("Center of Back in the 64 dp toolbar: $back", 32, viewport.top - back.centerY())
    }

    private fun assertFittedPixels(image: AccessibilityNodeInfo, inset: Int) {
        val viewport = bounds(image)
        val scale =
            minOf(
                (viewport.width() - 2 * inset) / ArtworkWidth.toFloat(),
                (viewport.height() - 2 * inset) / ArtworkHeight.toFloat(),
            )
        val expectedWidth = (ArtworkWidth * scale).roundToInt()
        val expectedLeft = viewport.left + (viewport.width() - expectedWidth) / 2
        val expectedRight = expectedLeft + expectedWidth - 1
        val fitted = device.wait(
            object : Condition<UiDevice, Boolean> {
                override fun apply(device: UiDevice): Boolean {
                    val frame = instrumentation.uiAutomation.takeScreenshot() ?: return false
                    return try {
                        val marker = (viewport.left until viewport.right).filter {
                            frame.getPixel(it, viewport.centerY()) == ArtworkBackground
                        }
                        marker.isNotEmpty() && abs(marker.first() - expectedLeft) <= 2 &&
                            abs(marker.last() - expectedRight) <= 2
                    } finally {
                        frame.recycle()
                    }
                }
            },
            WaitMillis,
        )
        assertTrue("Artwork edges should be fitted in $viewport at $expectedLeft–$expectedRight", fitted == true)
    }

    private fun action(description: String, label: String) {
        val target = imageNode(description, label)
        assertTrue(target.performAction(target.actionList.single { it.label?.toString() == label }.id))
    }

    private fun imageNode(description: String, required: String, excluding: String? = null): AccessibilityNodeInfo =
        checkNotNull(device.wait(
            object : Condition<UiDevice, AccessibilityNodeInfo?> {
                override fun apply(device: UiDevice): AccessibilityNodeInfo? =
                    instrumentation.uiAutomation.rootInActiveWindow?.let {
                        findImage(it, description, required, excluding)
                    }
            },
            WaitMillis,
        )) { "Missing $description with action $required and without $excluding" }

    private fun findImage(
        node: AccessibilityNodeInfo,
        description: String,
        required: String,
        excluding: String?,
    ): AccessibilityNodeInfo? {
        if (node.isVisibleToUser && node.contentDescription?.toString() == description &&
            node.actionList.any { it.label?.toString() == required } &&
            (excluding == null || node.actionList.none { it.label?.toString() == excluding })
        ) return node
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            findImage(child, description, required, excluding)?.let { return it }
        }
        return null
    }

    private fun bounds(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen)

    private fun assertFocused(selector: BySelector) {
        val exact = By.copy(selector).focused(true).pkg(app.packageName)
        val row = By.focused(true).clickable(true).pkg(app.packageName).hasDescendant(By.copy(selector))
        assertTrue("Focus should return to $selector", device.wait(
            object : Condition<UiDevice, Boolean> {
                override fun apply(device: UiDevice) = device.hasObject(exact) || device.hasObject(row)
            },
            WaitMillis,
        ) == true)
    }

    private fun tap(selector: BySelector) {
        val rect = node(selector).visibleBounds
        assertTrue(device.click(rect.centerX(), rect.centerY()))
    }

    private fun node(selector: BySelector): UiObject2 =
        checkNotNull(device.wait(Until.findObject(By.copy(selector).pkg(app.packageName)), WaitMillis)) {
            "Missing $selector"
        }

    private fun withFixture(
        wide: Boolean = false,
        install: (ChatListApiFixture) -> Unit = {},
        verify: (ArtifactApiFixture) -> Unit,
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
                val fixture = ArtifactApiFixture(
                    api,
                    imageBody = artwork(),
                    includeVideo = true,
                    includeGalleryImages = true,
                )
                fixture.install()
                install(api)
                auth.state.value = testAuthenticationState(user = "artifact-geometry-${UUID.randomUUID()}")
                app.chatService = api.service
                app.searchService = api.service
                app.initialPreferences = testPreferences().copy(
                    locale = UserPreferencesLocale.EN_US,
                    theme = UserPreferencesTheme.LIGHT,
                )
                device.executeShellCommand("wm density 160")
                device.executeShellCommand(if (wide) "wm size 1200x860" else "wm size 412x960")
                ActivityScenario.launch(MainActivity::class.java).use {
                    node(By.text(fixture.sourceTitle))
                    try {
                        verify(fixture)
                    } catch (failure: Throwable) {
                        runCatching { ScreenshotCapture.capture("artifact-failure-${UUID.randomUUID()}.png") }
                        throw failure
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

    private fun restoreDisplay(kind: String, snapshot: String) {
        val override = snapshot.lineSequence().firstOrNull { it.startsWith("Override ") }
            ?.substringAfter(": ")?.trim()
        device.executeShellCommand("wm $kind ${override ?: "reset"}")
    }

    private fun artwork(): ByteArray {
        val bitmap = Bitmap.createBitmap(ArtworkWidth, ArtworkHeight, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            canvas.drawColor(ArtworkBackground)
            paint.color = Color.rgb(239, 232, 206)
            paint.textSize = 58f
            paint.typeface = Typeface.create("sans-serif", Typeface.BOLD)
            canvas.drawText("Launch readiness", 80f, 118f, paint)
            paint.textSize = 26f
            paint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            canvas.drawText("Release checklist · Weekly review", 82f, 166f, paint)
            val scores = listOf(252f, 148f, 211f, 177f, 274f, 232f)
            scores.forEachIndexed { index, height ->
                val left = 86f + 178f * index
                paint.color = if (index == 4) Color.rgb(238, 193, 110) else Color.rgb(130, 182, 155)
                canvas.drawRect(left, 506f - height, left + 90f, 506f, paint)
            }
            paint.color = Color.rgb(239, 232, 206)
            canvas.drawRect(82f, 521f, 1116f, 523f, paint)
            paint.textSize = 24f
            canvas.drawText("Review", 82f, 570f, paint)
            canvas.drawText("Release", 1025f, 570f, paint)
            return ByteArrayOutputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private companion object {
        const val WaitMillis = 10_000L
        const val FitInset = 16
        const val ArtworkWidth = 1200
        const val ArtworkHeight = 640
        val ArtworkBackground = Color.rgb(25, 80, 72)
    }
}
