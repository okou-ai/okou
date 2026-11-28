package ai.okou.android.screenshots

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatImageGalleryFixture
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
    fun mixedReplyInterleavesFileAndImageCardsAtEachEntry() = withFixture(
        install = { api, _ ->
            val fixture = InlineImageFixture(api)
            val first = "/artifacts/${fixture.readyReference}"
            val card = "/artifacts/${fixture.earlierReference}"
            fixture.install(
                latest = "![First inline]($first)\n\n[Launch notes](/artifacts/artifacts2.md)\n\n[Center image]($card)\n\n![Last inline]($first)",
                earlier = false,
            )
        },
    ) { catalog ->
        tap(By.text(catalog.sourceTitle))
        val first = By.desc("First inline")
        val file = By.text("Launch notes")
        val image = By.text("Center image")
        val last = By.desc("Last inline")
        tap(first)
        node(By.desc("Item 1 of 4"))
        pageAction("First inline", "Next item")
        node(By.desc("Item 2 of 4"))
        node(By.textContains("Positioning:"))
        close(By.desc("Back"))
        assertFocus(first)
        val fileBounds = Rect(node(file).visibleBounds)
        tap(file)
        node(By.desc("Item 2 of 4"))
        node(By.textContains("Positioning:"))
        ScreenshotCapture.capture("mixed-reply-document.png")
        pageAction("summary.md", "Previous item")
        node(By.desc("Item 1 of 4"))
        close(By.desc("Back"))
        assertFocus(file)
        assertEquals(fileBounds, node(file).visibleBounds)
        tap(image)
        node(By.desc("Item 3 of 4"))
        pageAction("Center image", "Next item")
        node(By.desc("Item 4 of 4"))
        close(By.desc("Back"))
        assertFocus(image)
        tap(last)
        node(By.desc("Item 4 of 4"))
        pageAction("Last inline", "Previous item")
        node(By.desc("Item 3 of 4"))
        close(By.desc("Back"))
        assertFocus(last)
    }

    @Test
    fun sentAttachmentsUseTheirDisplayedOrderIncludingTheFile() = withFixture(
        install = { api, _ -> ChatImageGalleryFixture(api).install() },
    ) { catalog ->
        tap(By.text(catalog.sourceTitle))
        tap(By.text("Notes.txt"))
        node(By.desc("Item 3 of 3"))
        node(By.textContains("Use the coastal palette"))
        pageAction("Notes.txt", "Previous item")
        node(By.desc("Item 2 of 3"))
        imageActions("Desert dusk.png")
        pageAction("Desert dusk.png", "Previous item")
        node(By.desc("Item 1 of 3"))
        imageActions("Blue coast.png")
        close(By.desc("Back"))
        assertFocus(By.text("Notes.txt"))
    }

    @Test
    fun phoneWebsiteShowsItsCoverAndRestoresSourceAndCatalogPositions() = withFixture(
        create = { api -> ArtifactApiFixture(
            api, includeGalleryImages = true, websiteCover = siteCover(), includeCoverlessSite = true,
            siteTitle = "Product launch site with the complete positioning and rollout plan for the international launch team",
        ) },
    ) { catalog ->
        tap(By.desc("Artifacts"))
        val original = By.text(catalog.site.title)
        tap(original)
        node(By.desc("Item 3 of 8"))
        node(By.text(catalog.site.title))
        node(By.text("Open in browser"))
        node(By.desc("Website cover"))
        val description = "View source conversation · ${catalog.sourceTitle}"
        val source = By.desc(description)
        val initialSource = Rect(sourceControl(source).visibleBounds)
        ScreenshotCapture.capture("website-cover-phone.png")
        val center = device.displayWidth / 2
        assertTrue(device.swipe(center, 557, center, 501, 22))
        device.waitForIdle(2_000)
        val positioned = Rect(sourceControl(source).visibleBounds)
        assertTrue("The cover must leave a vertical reading range", positioned.top < initialSource.top)
        val action = findSourceAction(instrumentation.uiAutomation.rootInActiveWindow, description)
        checkNotNull(action) { "Source row has no Android accessibility click action" }
        assertTrue(action.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        node(By.desc("Back to artifact preview"))
        close(By.desc("Back to artifact preview"))
        node(By.desc("Item 3 of 8"))
        val restored = sourceControl(source).visibleBounds
        assertEquals(positioned.left, restored.left)
        assertEquals(positioned.width(), restored.width())
        assertEquals(positioned.height(), restored.height())
        assertTrue("Expected $positioned after returning from source, got $restored", kotlin.math.abs(positioned.top - restored.top) <= 1)
        assertTrue(device.swipe(device.displayWidth - 52, 440, 52, 440, 24))
        node(By.desc("Item 4 of 8"))
        node(By.text(catalog.coverlessSite.title))
        node(By.text("Open in browser"))
        assertTrue(!device.hasObject(By.desc("Website cover").pkg(app.packageName)))
        ScreenshotCapture.capture("website-no-cover-phone.png")
        close(By.desc("Back to artifacts"))
        assertFocus(original)
    }

    @Test
    fun wideWorkspaceCatalogRetainsItsListWhilePagingAndFiltering() = withFixture(
        wide = true,
        create = { api -> ArtifactApiFixture(api, includeGalleryImages = true, websiteCover = siteCover(), includeCoverlessSite = true) },
    ) { catalog ->
        tap(By.desc("Artifacts"))
        tap(By.text(catalog.site.title))
        node(By.desc("Item 3 of 8"))
        node(By.desc("Website cover"))
        node(By.text("Images"))
        ScreenshotCapture.capture("website-cover-wide.png")
        pageAction(catalog.site.title, "Previous item")
        node(By.desc("Item 2 of 8"))
        node(By.textContains("Positioning:"))
        pageAction(catalog.summary.title, "Next item")
        node(By.desc("Item 3 of 8"))
        close(By.desc("Back to artifacts"))
        tap(By.text("Images"))
        tap(By.text(catalog.image.title))
        image(2, 3, catalog.image.title)
        pageAction(catalog.image.title, "Next image")
        image(3, 3, catalog.galleryImages.last().title)
        close(By.desc("Back to artifacts"))
        assertFocus(By.text(catalog.image.title))
    }

    @Test
    fun catalogAppendsAtTheEdgeWithoutMovingTheSettledPreview() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        withFixture(
            create = { api -> ArtifactApiFixture(api, extraFiles = 12) },
            install = { _, catalog ->
                catalog.pageSize = 12
                catalog.beforeCatalog = { request ->
                    if (request.requestUrl?.queryParameter("cursor") == "12") {
                        entered.countDown()
                        check(release.await(12, TimeUnit.SECONDS))
                    }
                }
            },
        ) { catalog ->
            try {
                tap(By.desc("Artifacts"))
                tap(By.text(catalog.checklist.title))
                val titles = catalog.allItems.map { it.title }
                for (index in 0 until 11) {
                    node(By.desc("Item ${index + 1}"))
                    pageAction(titles[index], "Next item")
                }
                node(By.desc("Item 12"))
                check(entered.await(4, TimeUnit.SECONDS))
                val settled = Rect(node(By.text(titles[11])).visibleBounds)
                node(By.desc("Loading preview…"))
                release.countDown()
                node(By.desc("Item 12 of ${titles.size}"))
                assertEquals(settled, node(By.text(titles[11])).visibleBounds)
                pageAction(titles[11], "Next item")
                node(By.desc("Item 13 of ${titles.size}"))
                node(By.text(titles[12]))
                pageAction(titles[12], "Previous item")
                node(By.desc("Item 12 of ${titles.size}"))
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun chatResourcesUseTheirOwnMixedResultsAndRestoreTheEntry() = withFixture { catalog ->
        tap(By.text(catalog.sourceTitle))
        tap(By.desc("Chat actions"))
        tap(By.text("Chat resources"))
        tap(By.text(catalog.site.title))
        node(By.desc("Item 3 of 6"))
        pageAction(catalog.site.title, "Previous item")
        node(By.desc("Item 2 of 6"))
        val source = By.desc("View source conversation · ${catalog.sourceTitle}")
        tap(source)
        node(By.desc("Back to artifact preview"))
        close(By.desc("Back to artifact preview"))
        node(By.desc("Item 2 of 6"))
        close(By.desc("Back to chat resources"))
        assertFocus(By.text(catalog.site.title))
    }

    @Test
    fun workspaceSearchKeepsItsMixedBatchAndTheOriginalSearchFocus() = withFixture { catalog ->
        tap(By.desc("Search workspace"))
        val input = By.clazz("android.widget.EditText")
        tap(input)
        device.executeShellCommand("input text Launch%s")
        node(By.copy(input).textStartsWith("Launch"))
        val artifactTab = device.findObjects(By.text("Artifacts").pkg(app.packageName))
            .minBy { it.visibleBounds.top }.visibleBounds
        assertTrue(device.click(artifactTab.centerX(), artifactTab.centerY()))
        val origin = By.textContains(catalog.site.title)
        tap(origin)
        node(By.desc("Item 2 of 5"))
        pageAction(catalog.site.title, "Next item")
        node(By.desc("Item 3 of 5"))
        imageActions(catalog.galleryImages.first().title)
        close(By.desc("Close artifact preview"))
        assertEquals("Launch", node(input).text.trim())
        assertFocus(origin)
        ScreenshotCapture.capture("workspace-search-restored.png")
    }

    private fun siteCover(): ByteArray {
        val bitmap = Bitmap.createBitmap(612, 1350, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.scale(0.9f, 0.9f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        fun fill(hex: String) { paint.color = Color.parseColor(hex) }
        fun text(value: String, x: Float, y: Float, size: Float, color: String, bold: Boolean = false) {
            fill(color)
            paint.textSize = size
            paint.typeface = Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
            canvas.drawText(value, x, y, paint)
        }
        canvas.drawColor(Color.parseColor("#F2ECDD"))
        text("LAUNCH STUDIO", 48f, 72f, 22f, "#26352F", true)
        fill("#D7D3C3")
        canvas.drawRect(48f, 100f, 632f, 102f, paint)
        text("THE RELEASE PLAYBOOK", 48f, 156f, 16f, "#485E51", true)
        text("A clearer way", 48f, 228f, 64f, "#26352F", true)
        text("to launch.", 48f, 302f, 64f, "#26352F", true)
        text("A shared plan for the work that matters.", 50f, 350f, 23f, "#485E51")
        fill("#245640")
        canvas.drawRoundRect(48f, 390f, 632f, 765f, 20f, 20f, paint)
        fill("#F0C46E")
        canvas.drawCircle(459f, 551f, 108f, paint)
        fill("#83AD91")
        canvas.drawOval(123f, 585f, 550f, 719f, paint)
        fill("#C1D6B0")
        canvas.drawOval(199f, 597f, 422f, 714f, paint)
        fill("#385D48")
        canvas.drawOval(115f, 660f, 552f, 737f, paint)
        text("01    Positioning", 48f, 841f, 32f, "#26352F", true)
        text("Focus the story on a single customer outcome.", 48f, 883f, 20f, "#485E51")
        text("02    Rollout", 48f, 963f, 32f, "#26352F", true)
        text("Keep ownership and the launch window visible.", 48f, 1005f, 20f, "#485E51")
        text("03    Assets", 48f, 1107f, 32f, "#26352F", true)
        text("Review customer stories and visual proofs together.", 48f, 1149f, 20f, "#485E51")
        fill("#245640")
        canvas.drawRoundRect(48f, 1232f, 632f, 1436f, 20f, 20f, paint)
        text("Ready for the next review", 76f, 1312f, 35f, "#F2ECDD", true)
        text("LAUNCH STUDIO", 78f, 1373f, 18f, "#F0C46E", true)
        return ByteArrayOutputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            bitmap.recycle()
            it.toByteArray()
        }
    }

    private fun image(page: Int, count: Int, description: String) {
        node(By.desc("Image $page of $count"))
        val actions = imageActions(description).actionList.map { it.label?.toString() }
        assertEquals(page > 1, "Previous image" in actions)
        assertEquals(page < count, "Next image" in actions)
    }

    private fun close(button: BySelector) = tap(button)

    private fun assertFocus(selector: BySelector) {
        val exact = By.copy(selector).focused(true).pkg(app.packageName)
        val ancestor = By.focused(true).clickable(true).pkg(app.packageName).hasDescendant(By.copy(selector))
        check(device.wait(object : Condition<UiDevice, Boolean> {
            override fun apply(device: UiDevice): Boolean =
                device.hasObject(exact) || device.hasObject(ancestor)
        }, 8_000) == true) { "Input focus did not return to $selector" }
    }

    private fun pageAction(description: String, label: String) {
        val target = imageActions(description, label)
        assertTrue(target.performAction(target.actionList.single { it.label?.toString() == label }.id))
    }

    private fun imageActions(
        description: String,
        required: String? = "Zoom in",
        excluding: String? = null,
    ): AccessibilityNodeInfo =
        checkNotNull(
            device.wait(
                object : Condition<UiDevice, AccessibilityNodeInfo?> {
                    override fun apply(device: UiDevice): AccessibilityNodeInfo? =
                        instrumentation.uiAutomation.rootInActiveWindow?.let {
                            findImage(it, description, required, excluding)
                        }
                },
                8_000,
            ),
        ) { "Missing image $description with action $required and without $excluding" }

    private fun findImage(
        node: AccessibilityNodeInfo,
        description: String,
        required: String?,
        excluding: String?,
    ): AccessibilityNodeInfo? {
        if (node.isVisibleToUser && node.contentDescription?.toString() == description &&
            (if (required == null) node.isClickable else node.actionList.any { it.label?.toString() == required }) &&
            (excluding == null || node.actionList.none { it.label?.toString() == excluding })
        ) return node
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            findImage(child, description, required, excluding)?.let { return it }
        }
        return null
    }

    private fun withFixture(
        wide: Boolean = false,
        create: (ChatListApiFixture) -> ArtifactApiFixture = { ArtifactApiFixture(it, includeGalleryImages = true) },
        install: (ChatListApiFixture, ArtifactApiFixture) -> Unit = { _, _ -> },
        verify: (ArtifactApiFixture) -> Unit,
    ) {
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldService = app.chatService
        val oldSearchService = app.searchService
        val oldPreferences = app.initialPreferences
        val oldApiPreferences = app.snapshotApiPreferences()
        val oldSize = device.executeShellCommand("wm size")
        val oldDensity = device.executeShellCommand("wm density")
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        ChatListApiFixture().use { api ->
            try {
                val catalog = create(api)
                catalog.install()
                install(api, catalog)
                auth.state.value = testAuthenticationState(user = "image-gallery-${UUID.randomUUID()}")
                app.chatService = api.service
                app.searchService = api.service
                app.initialPreferences =
                    testPreferences().copy(locale = UserPreferencesLocale.EN_US, theme = UserPreferencesTheme.LIGHT)
                device.executeShellCommand("wm density 160")
                device.executeShellCommand(if (wide) "wm size 1200x860" else "wm size 412x960")
                ActivityScenario.launch(MainActivity::class.java).use {
                    node(By.text(catalog.sourceTitle))
                    try {
                        verify(catalog)
                    } catch (failure: Throwable) {
                        runCatching { ScreenshotCapture.capture("gallery-failure-${UUID.randomUUID()}.png") }
                        val active = instrumentation.uiAutomation.rootInActiveWindow
                        val focused = active?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                        System.err.println("Input focus on failure: text=${focused?.text}, description=${focused?.contentDescription}")
                        reportSourceNodes(active)
                        throw failure
                    }
                }
            } finally {
                instrumentation.resetInTouchMode()
                restoreDisplay("size", oldSize)
                restoreDisplay("density", oldDensity)
                auth.state.value = oldAuth
                app.chatService = oldService
                app.searchService = oldSearchService
                app.initialPreferences = oldPreferences
                app.restoreApiPreferences(oldApiPreferences)
                cache.restore()
            }
        }
    }

    private fun reportSourceNodes(node: AccessibilityNodeInfo?) {
        if (node == null) return
        if (node.contentDescription?.contains("View source conversation") == true) {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            System.err.println(
                "Source node ${node.contentDescription}: bounds=$bounds visible=${node.isVisibleToUser} " +
                    "clickable=${node.isClickable} enabled=${node.isEnabled} actions=${node.actionList.map { it.id }}",
            )
        }
        for (index in 0 until node.childCount) reportSourceNodes(node.getChild(index))
    }

    private fun restoreDisplay(kind: String, output: String) {
        val override = output.lineSequence().firstOrNull { it.startsWith("Override ") }
            ?.substringAfter(": ")?.trim()
        device.executeShellCommand("wm $kind ${override ?: "reset"}")
    }

    private fun tap(selector: BySelector) {
        val bounds = node(selector).visibleBounds
        assertTrue(device.click(bounds.centerX(), bounds.centerY()))
    }

    private fun sourceControl(label: BySelector): UiObject2 {
        var control = node(label)
        val ancestry = mutableListOf<String>()
        while (!control.isClickable || !control.isEnabled) {
            ancestry.add("${control.className}:${control.visibleBounds}")
            control = checkNotNull(control.parent) { "Source action for $label has no clickable ancestor: $ancestry" }
        }
        return control
    }

    private fun findSourceAction(node: AccessibilityNodeInfo?, label: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.contentDescription?.toString() == label && node.isVisibleToUser) {
            var current: AccessibilityNodeInfo? = node
            while (current != null) {
                if (current.isEnabled && current.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }) return current
                current = current.parent
            }
        }
        for (index in 0 until node.childCount) {
            findSourceAction(node.getChild(index), label)?.let { return it }
        }
        return null
    }

    private fun node(selector: BySelector): UiObject2 =
        checkNotNull(device.wait(Until.findObject(By.copy(selector).pkg(app.packageName)), 8_000)) {
            "Missing $selector"
        }
}
