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
import ai.okou.android.awaitKeyboardFocus
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.Lifecycle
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
    private val editor = By.clazz("android.widget.EditText")
    private val closePreview = By.desc("Back to artifacts")

    @Test
    fun phoneShowsTheFilteredDirectoryAndTheDocument() = withWorkspace(false) { fixture, _ ->
        tap(By.desc("Artifacts"))
        tap(By.text("Files"))
        node(By.text("Today"))
        node(By.text("Yesterday"))
        node(By.text(fixture.checklist.title))
        ScreenshotCapture.capture("catalog-files-phone-light.png")

        setQuery("launch")
        assertTrue(device.wait(Until.gone(scoped(By.text(fixture.checklist.title))), 10_000))
        val row = By.text(fixture.summary.title)
        val openingBounds = node(row).visibleBounds
        node(By.text("Launch reference 1"))

        tap(row)
        node(By.textContains("Positioning: help teams move ongoing work forward"))
        val backIcon = node(closePreview).visibleBounds
        ScreenshotCapture.capture("document-preview-phone-light.png")

        // Tap outside the glyph, 22 dp from its center in each axis at 160 dpi.
        assertTrue(device.click(backIcon.centerX() + 22, backIcon.centerY() + 22))
        node(By.copy(editor).text("launch"))
        assertEquals(openingBounds, node(row).visibleBounds)
    }

    @Test
    fun wideReturnRestoresTheOpeningScopePositionAndFocus() = withWorkspace(true) { fixture, _ ->
        tap(By.desc("Artifacts"))
        tap(By.text("Files"))
        setQuery("launch")
        val firstResult = node(By.text(fixture.summary.title)).visibleBounds
        val row = By.text("Launch reference 8")
        fun openingRowIsInFrame(): Boolean =
            device.findObject(scoped(row))?.visibleBounds?.let {
                it.top >= firstResult.top && it.bottom <= device.displayHeight - 120
            } == true
        var scrolls = 0
        while (!openingRowIsInFrame() && scrolls < 3) {
            val x = firstResult.centerX()
            assertTrue(device.swipe(x, device.displayHeight - 90, x, firstResult.bottom + 30, 35))
            device.waitForIdle()
            scrolls++
        }
        assertTrue("The opening row is fully visible", openingRowIsInFrame())
        val openingBounds = node(row).visibleBounds
        tap(row)
        node(closePreview)
        node(By.textContains("Positioning: help teams move ongoing work forward"))

        tap(By.text("All"))
        setQuery("release")
        node(By.text(fixture.checklist.title))
        node(By.text(fixture.video.title))
        node(closePreview)
        ScreenshotCapture.capture("catalog-edited-during-preview-wide-dark.png")

        val refresh = CountDownLatch(1)
        val openingItem = fixture.allItems.single { it.title == "Launch reference 8" }
        fixture.removedCatalogIds = setOf(openingItem.id)
        fixture.beforeCatalog = { request ->
            if (request.requestUrl?.queryParameter("keyword") == "launch") {
                check(refresh.await(25, TimeUnit.SECONDS))
            }
        }
        try {
            // Enter keyboard navigation before Back without a touch that would change input mode.
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_TAB))
            activateBack()
            node(By.copy(editor).text("launch"))
            device.awaitKeyboardFocus(scoped(row))
            assertEquals(openingBounds, node(row).visibleBounds)
            node(By.text("Select an artifact to preview it"))
            ScreenshotCapture.capture("catalog-return-wide-dark.png")

            refresh.countDown()
            assertTrue(device.wait(Until.gone(scoped(row)), 10_000))
            device.awaitKeyboardFocus(scoped(By.text("Launch reference 9")))
            ScreenshotCapture.capture("catalog-return-after-removal-wide-dark.png")
        } finally {
            refresh.countDown()
        }
    }

    @Test
    fun wideReturnRevealsTheNeighborOfAnAlreadyRemovedRow() = withWorkspace(true) { fixture, scenario ->
        tap(By.desc("Artifacts"))
        tap(By.text("Files"))
        setQuery("launch")
        val first = node(By.text(fixture.summary.title)).visibleBounds
        val catalogRight = node(editor).visibleBounds.right
        val openingItem = fixture.allItems.single { it.title == "Launch reference 11" }
        val openingRow = By.text(openingItem.title)
        repeat(3) {
            val bounds = device.findObject(scoped(openingRow))?.visibleBounds
            if (bounds == null || bounds.height() < first.height()) {
                val x = first.centerX()
                assertTrue(device.swipe(x, device.displayHeight - 90, x, first.bottom + 30, 35))
                device.waitForIdle()
            }
        }
        tap(openingRow)
        node(closePreview)
        node(By.textContains("Positioning: help teams move ongoing work forward"))

        fixture.removedCatalogIds = setOf(openingItem.id)
        scenario.moveToState(Lifecycle.State.CREATED)
        scenario.moveToState(Lifecycle.State.RESUMED)
        assertTrue(
            "The opening row leaves the catalog while its preview stays open",
            device.wait(
                object : Condition<UiDevice, Boolean> {
                    override fun apply(device: UiDevice): Boolean =
                        device.findObjects(scoped(openingRow)).none {
                            it.visibleBounds.centerX() < catalogRight
                        }
                },
                10_000,
            ),
        )
        node(openingRow)

        setQuery("checklist")
        node(By.text(fixture.checklist.title))
        val cachedNeighbor = fixture.allItems.single { it.title == "Launch reference 12" }
        val refresh = CountDownLatch(1)
        fixture.removedCatalogIds = setOf(openingItem.id, cachedNeighbor.id)
        fixture.beforeCatalog = { request ->
            if (request.requestUrl?.queryParameter("keyword") == "launch") {
                check(refresh.await(20, TimeUnit.SECONDS))
            }
        }
        try {
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_TAB))
            activateBack()
            node(By.copy(editor).text("launch"))
            val neighbor = scoped(By.text(cachedNeighbor.title))
            device.awaitKeyboardFocus(neighbor)
            ScreenshotCapture.capture("catalog-return-after-scope-change-wide-dark.png")
            refresh.countDown()
            assertTrue(device.wait(Until.gone(neighbor), 10_000))
            device.awaitKeyboardFocus(scoped(By.text("Launch reference 13")))
            ScreenshotCapture.capture("catalog-return-after-neighbor-refresh-wide-dark.png")
        } finally {
            refresh.countDown()
        }
    }

    private fun scoped(selector: BySelector) = By.copy(selector).pkg(app.packageName)

    private fun node(selector: BySelector): UiObject2 =
        checkNotNull(device.wait(Until.findObject(scoped(selector)), 10_000)) {
            "Missing $selector"
        }

    private fun tap(selector: BySelector) {
        val bounds = node(selector).visibleBounds
        assertTrue(device.click(bounds.centerX(), bounds.centerY()))
    }

    private fun setQuery(keyword: String) {
        node(editor).setText(keyword)
        node(By.copy(editor).text(keyword))
    }

    private fun activateBack() {
        val root = checkNotNull(instrumentation.uiAutomation.rootInActiveWindow)
        assertEquals(app.packageName, root.packageName.toString())
        val label = checkNotNull(root.findBackButton())
        val button = generateSequence(label) { it.parent }.first { it.isClickable }
        assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun AccessibilityNodeInfo.findBackButton(): AccessibilityNodeInfo? {
        if (isVisibleToUser && contentDescription?.toString() == "Back to artifacts") return this
        return (0 until childCount).firstNotNullOfOrNull { getChild(it)?.findBackButton() }
    }

    private fun withWorkspace(
        wide: Boolean,
        verify: (ArtifactApiFixture, ActivityScenario<MainActivity>) -> Unit,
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
                val fixture = ArtifactApiFixture(api, includeVideo = true, extraFiles = 13)
                fixture.install()
                auth.state.value =
                    testAuthenticationState(user = "catalog-return-${UUID.randomUUID()}")
                app.chatService = api.service
                app.searchService = api.service
                app.initialPreferences = testPreferences().copy(
                    locale = UserPreferencesLocale.EN_US,
                    theme = if (wide) UserPreferencesTheme.DARK else UserPreferencesTheme.LIGHT,
                )
                device.executeShellCommand("wm density 160")
                device.executeShellCommand(if (wide) "wm size 1200x860" else "wm size 412x960")
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    node(By.text(fixture.sourceTitle))
                    try {
                        verify(fixture, scenario)
                    } catch (error: Throwable) {
                        runCatching {
                            ScreenshotCapture.capture(
                                "diagnostic-${if (wide) "wide" else "phone"}.png",
                            )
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

    private fun restoreDisplay(kind: String, snapshot: String) {
        val override = snapshot.lineSequence()
            .firstOrNull { it.startsWith("Override ") }
            ?.substringAfter(": ")
            ?.trim()
        device.executeShellCommand("wm $kind ${override ?: "reset"}")
    }
}
