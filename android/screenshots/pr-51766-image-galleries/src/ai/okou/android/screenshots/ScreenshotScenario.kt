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
import ai.okou.android.chatEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.graphics.Rect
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
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)
    private val matchingChat = "Launch planning conversation"

    @Test
    fun mixedReplyOpensFromEveryOccurrenceAndReturnsToTheOriginalCard() = withFixture(
        install = { api, _ ->
            val fixture = InlineImageFixture(api)
            val first = "/artifacts/${fixture.readyReference}"
            val card = "/artifacts/${fixture.earlierReference}"
            fixture.install(
                latest = "![First inline]($first)\n\n[Center artifact]($card)\n\n![Last inline]($first)",
                earlier = false,
            )
        },
    ) { catalog ->
        tap(By.text(catalog.sourceTitle))
        val first = By.desc("First inline")
        val card = By.text("Center artifact")
        val last = By.desc("Last inline")
        tap(first)
        image(1, 3, "First inline")
        close(By.desc("Back"))
        assertFocus(first)

        val originalCard = Rect(node(card).visibleBounds)
        tap(card)
        image(2, 3, "Center artifact")
        ScreenshotCapture.capture("mixed-reply-middle.png")
        pageAction("Center artifact", "Previous image")
        image(1, 3, "First inline")
        pageAction("First inline", "Next image")
        image(2, 3, "Center artifact")
        pageAction("Center artifact", "Zoom in")
        imageActions("Center artifact", "Fit image")
        val middleY = device.displayHeight / 2
        assertTrue(device.swipe(device.displayWidth - 44, middleY, 44, middleY, 18))
        node(By.desc("Image 2 of 3"))
        pageAction("Center artifact", "Fit image")
        imageActions("Center artifact", excluding = "Fit image")
        assertTrue(device.swipe(device.displayWidth - 44, middleY, 44, middleY, 18))
        image(3, 3, "Last inline")
        instrumentation.setInTouchMode(false)
        assertTrue(device.pressBack())
        assertFocus(card)
        assertEquals(originalCard, node(card).visibleBounds)

        tap(last)
        image(3, 3, "Last inline")
        close(By.desc("Back"))
        assertFocus(last)
    }

    @Test
    fun userAttachmentsStayInTheTappedMessage() = withFixture(
        install = { api, _ -> ChatImageGalleryFixture(api).install() },
    ) { catalog ->
        tap(By.text(catalog.sourceTitle))
        tap(By.desc("Desert dusk.png"))
        image(2, 2, "Desert dusk.png")
        pageAction("Desert dusk.png", "Previous image")
        image(1, 2, "Blue coast.png")
        ScreenshotCapture.capture("user-attachment-group.png")
        close(By.desc("Back"))
        assertFocus(By.desc("Desert dusk.png"))
    }

    @Test
    fun workspaceCatalogUsesLoadedImageOrderAndReturnsToTheTappedResult() = withFixture { catalog ->
        tap(By.desc("Artifacts"))
        tap(By.text("Images"))
        tap(By.text(catalog.image.title))
        image(2, 3, catalog.image.title)
        pageAction(catalog.image.title, "Next image")
        image(3, 3, catalog.galleryImages.last().title)
        ScreenshotCapture.capture("workspace-catalog-group.png")
        tap(By.desc("Image actions"))
        tap(By.text("View source conversation"))
        close(By.desc("Back to artifact preview"))
        image(3, 3, catalog.galleryImages.last().title)
        close(By.desc("Back to artifacts"))
        node(By.text(catalog.image.title))
    }

    @Test
    fun chatResourcesUsesOnlyItsOwnResults() = withFixture { catalog ->
        tap(By.text(catalog.sourceTitle))
        tap(By.desc("Chat actions"))
        tap(By.text("Chat resources"))
        tap(By.text(catalog.galleryImages.first().title))
        image(1, 2, catalog.galleryImages.first().title)
        pageAction(catalog.galleryImages.first().title, "Next image")
        image(2, 2, catalog.galleryImages.last().title)
        ScreenshotCapture.capture("chat-resources-group.png")
        close(By.desc("Back to chat resources"))
        node(By.text(catalog.galleryImages.first().title))
    }

    @Test
    fun workspaceSearchKeepsTheQueryAndLoadedImageResults() = withFixture(
        install = { api, catalog ->
            val previous = api.events
            val original = chatEventWire(title = catalog.sourceTitle)
            val matching = chatEventWire(
                id = "10000000-1000-4000-8000-000000000011",
                seq = 18,
                thread = "10000000-1000-4000-8000-000000000012",
                title = matchingChat,
            )
            api.events = { request ->
                if (request.requestUrl?.queryParameter("sinceSeqId") == null)
                    jsonResponse("""{"events":[$original,$matching],"hasMore":false}""")
                else previous(request)
            }
        },
    ) { catalog ->
        tap(By.desc("Search workspace"))
        val input = By.clazz("android.widget.EditText")
        tap(input)
        // The space commits the active IME word. Search trims the committed text.
        device.executeShellCommand("input text Launch%s")
        node(By.copy(input).textStartsWith("Launch"))
        val unfiltered = By.textContains(matchingChat)
        node(unfiltered)
        val artifactTab = device.findObjects(By.text("Artifacts").pkg(app.packageName))
            .minBy { it.visibleBounds.top }.visibleBounds
        assertTrue(device.click(artifactTab.centerX(), artifactTab.centerY()))
        val origin = By.textContains(catalog.galleryImages.first().title)
        tap(origin)
        image(1, 2, catalog.galleryImages.first().title)
        pageAction(catalog.galleryImages.first().title, "Next image")
        image(2, 2, catalog.image.title)
        ScreenshotCapture.capture("search-result-group.png")
        close(By.desc("Close artifact preview"))
        assertEquals("Launch", node(input).text.trim())
        assertFocus(origin)
        assertTrue(!device.hasObject(By.copy(unfiltered).pkg(app.packageName)))
        ScreenshotCapture.capture("search-restored.png")
    }

    @Test
    fun singleImageOmitsTheCounterAndPagingActions() = withFixture(
        install = { api, _ ->
            val fixture = InlineImageFixture(api)
            fixture.install(
                latest = "![Single chart](/artifacts/${fixture.readyReference})",
                earlier = false,
            )
        },
    ) { catalog ->
        tap(By.text(catalog.sourceTitle))
        val description = "Single chart"
        tap(By.desc(description))
        val actions = imageActions(description).actionList.map { it.label?.toString() }
        assertTrue("Previous image" !in actions && "Next image" !in actions)
        assertTrue(!device.hasObject(By.desc("Image 1 of 1")))
        close(By.desc("Back"))
        assertFocus(By.desc(description))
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
        required: String = "Zoom in",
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

    private fun withFixture(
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
                val catalog = ArtifactApiFixture(api, includeGalleryImages = true)
                catalog.install()
                install(api, catalog)
                auth.state.value = testAuthenticationState(user = "image-gallery-${UUID.randomUUID()}")
                app.chatService = api.service
                app.searchService = api.service
                app.initialPreferences =
                    testPreferences().copy(locale = UserPreferencesLocale.EN_US, theme = UserPreferencesTheme.LIGHT)
                device.executeShellCommand("wm density 160")
                device.executeShellCommand("wm size 412x960")
                ActivityScenario.launch(MainActivity::class.java).use {
                    node(By.text(catalog.sourceTitle))
                    try {
                        verify(catalog)
                    } catch (failure: Throwable) {
                        runCatching { ScreenshotCapture.capture("gallery-failure-${UUID.randomUUID()}.png") }
                        val active = instrumentation.uiAutomation.rootInActiveWindow
                        val focused = active?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                        System.err.println("Input focus on failure: text=${focused?.text}, description=${focused?.contentDescription}")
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

    private fun restoreDisplay(kind: String, output: String) {
        val override = output.lineSequence().firstOrNull { it.startsWith("Override ") }
            ?.substringAfter(": ")?.trim()
        device.executeShellCommand("wm $kind ${override ?: "reset"}")
    }

    private fun tap(selector: BySelector) {
        val bounds = node(selector).visibleBounds
        assertTrue(device.click(bounds.centerX(), bounds.centerY()))
    }

    private fun node(selector: BySelector): UiObject2 =
        checkNotNull(device.wait(Until.findObject(By.copy(selector).pkg(app.packageName)), 8_000)) {
            "Missing $selector"
        }
}
