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
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.KeyEvent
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
import okhttp3.mockwebserver.MockResponse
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
    private val browser = By.text("Open in browser")
    private val cover = By.desc("Website cover")

    @Test
    fun phoneReturnsFromTheSystemBrowserToTheSameWebsiteAndPosition() =
        withWorkspace(false) { fixture, _ ->
            tap(By.desc("Artifacts"))
            tap(By.text("Websites"))
            tap(By.text(fixture.site.title))
            assertEquals(372, node(cover).visibleBounds.width())
            val initial = actionBounds(browser)
            assertTrue(
                "Phone website action uses the body column",
                initial.left == 20 && initial.height() >= 48,
            )
            ScreenshotCapture.capture("website-covered-phone.png")

            val before = scrollPreview(browser)
            launchBrowser()
            returnFromBrowser()
            assertEquals(before, actionBounds(browser))
            node(By.text(fixture.site.title))
            node(cover)
            ScreenshotCapture.capture("website-browser-return-phone.png")
        }

    @Test
    fun wideReturnsToTheWebsiteTitleWhenBrowserAccessIsLost() =
        withWorkspace(true) { fixture, api ->
            tap(By.desc("Artifacts"))
            tap(By.text("Websites"))
            tap(By.text(fixture.site.title))
            assertEquals(704, node(cover).visibleBounds.width())
            val open = actionBounds(browser)
            assertEquals(420, open.left)
            assertTrue(open.height() >= 48)
            val back = actionBounds(By.desc("Back to artifacts"))
            assertTrue(back.width() >= 48 && back.height() >= 48)
            ScreenshotCapture.capture("website-covered-wide-dark.png")

            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_TAB))
            launchBrowser()
            val release = CountDownLatch(1)
            val respond = api.commandResponse
            api.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/api/artifacts/catalog/${fixture.site.id}") {
                    check(release.await(15, TimeUnit.SECONDS))
                    MockResponse().setResponseCode(403)
                } else respond(request)
            }
            try {
                returnFromBrowser()
                release.countDown()
                node(By.text("You don’t have access to this artifact"))
                assertFalse(device.hasObject(By.copy(browser).pkg(app.packageName)))
                assertFalse(device.hasObject(By.copy(cover).pkg(app.packageName)))
                val title = By.text(fixture.site.title).pkg(app.packageName).focused(true)
                await("the website title has keyboard focus") { device.hasObject(title) }
                ScreenshotCapture.capture("website-browser-denied-wide-dark.png")
                assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_DPAD_RIGHT))
                node(browser)
                node(By.desc(fixture.coverlessSite.title))
            } finally {
                release.countDown()
            }
        }

    @Test
    fun linkedWebsiteKeepsBrowserFocusUntilTheRecheckDeniesAccess() =
        withWorkspace(wide = false, linkInReply = true) { fixture, api ->
            tap(By.text(fixture.sourceTitle))
            tap(By.text(fixture.site.title))
            node(browser)
            launchBrowser()

            val recheckStarted = CountDownLatch(1)
            val release = CountDownLatch(1)
            val respond = api.commandResponse
            api.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/api/host/sites/fixture/preview") {
                    recheckStarted.countDown()
                    check(release.await(15, TimeUnit.SECONDS))
                    MockResponse().setResponseCode(404)
                } else respond(request)
            }
            try {
                returnFromBrowser()
                await("the linked website is rechecking access") { recheckStarted.count == 0L }
                assertFocused(browser)
                ScreenshotCapture.capture("linked-website-rechecking-phone.png")

                release.countDown()
                node(By.text("Source unavailable"))
                assertFalse(device.hasObject(By.copy(browser).pkg(app.packageName)))
                assertFocused(By.text("fixture.okou.app"))
                ScreenshotCapture.capture("linked-website-unavailable-phone.png")
            } finally {
                release.countDown()
            }
        }

    private fun launchBrowser() {
        val browserPackage =
            device
                .executeShellCommand(
                    "cmd package resolve-activity --brief -a android.intent.action.VIEW " +
                        "-c android.intent.category.BROWSABLE -d https://fixture.okou.app/",
                )
                .lineSequence()
                .map(String::trim)
                .lastOrNull { it.contains('/') }
                ?.substringBefore('/')
        check(
            !browserPackage.isNullOrBlank() &&
                browserPackage != app.packageName &&
                browserPackage != "android",
        ) {
            "The API 35 device did not resolve a browser package: $browserPackage"
        }
        activate("Open in browser")
        await("Android opened $browserPackage from the website action") {
            device.currentPackageName == browserPackage
        }
    }

    private fun returnFromBrowser() {
        // A successful return can outlive UiAutomator's window-event timeout.
        device.pressBack()
        assertFocused(browser)
    }

    private fun scrollPreview(selector: BySelector): android.graphics.Rect {
        val original = actionBounds(selector)
        val image = node(cover).visibleBounds
        val x = image.centerX()
        val start = image.centerY()
        assertTrue(device.swipe(x, start, x, start - 30, 36))
        await("the preview is scrolled") { actionBounds(selector).top < original.top }
        device.waitForIdle()
        return actionBounds(selector)
    }

    private fun actionBounds(selector: BySelector): android.graphics.Rect =
        generateSequence(node(selector)) { it.parent }.first { it.isClickable }.visibleBounds

    private fun assertFocused(selector: BySelector) {
        device.awaitKeyboardFocus(By.copy(selector).pkg(app.packageName))
    }

    private fun await(label: String, condition: () -> Boolean) {
        assertTrue(
            label,
            device.wait(
                object : Condition<UiDevice, Boolean> {
                    override fun apply(device: UiDevice) = condition()
                },
                10_000,
            ) == true,
        )
    }

    private fun node(selector: BySelector): UiObject2 =
        checkNotNull(
            device.wait(Until.findObject(By.copy(selector).pkg(app.packageName)), 10_000),
        ) {
            "Missing $selector"
        }

    private fun tap(selector: BySelector) {
        val rect = node(selector).visibleBounds
        assertTrue(device.click(rect.centerX(), rect.centerY()))
    }

    private fun activate(label: String) {
        val root = checkNotNull(instrumentation.uiAutomation.rootInActiveWindow)
        assertEquals(app.packageName, root.packageName.toString())
        val node = checkNotNull(findVisibleNode(root, label)) { "Missing accessible action $label" }
        val action = generateSequence(node) { it.parent }.first { it.isClickable }
        assertTrue(action.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun findVisibleNode(node: AccessibilityNodeInfo, label: String): AccessibilityNodeInfo? {
        if (
            node.isVisibleToUser &&
                (node.text?.toString() == label || node.contentDescription?.toString() == label)
        ) return node
        return (0 until node.childCount).firstNotNullOfOrNull { index ->
            node.getChild(index)?.let { findVisibleNode(it, label) }
        }
    }

    private fun withWorkspace(
        wide: Boolean,
        linkInReply: Boolean = false,
        verify: (ArtifactApiFixture, ChatListApiFixture) -> Unit,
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
                        imageBody = cover,
                        includeGalleryImages = true,
                        websiteCover = cover,
                        includeCoverlessSite = true,
                    )
                fixture.install()
                if (linkInReply) api.historyReply = "[${fixture.site.title}](https://fixture.okou.app/)"
                auth.state.value =
                    testAuthenticationState(user = "v514-browser-return-${UUID.randomUUID()}")
                app.chatService = api.service
                app.searchService = api.service
                app.initialPreferences =
                    testPreferences()
                        .copy(
                            locale = UserPreferencesLocale.EN_US,
                            theme =
                                if (wide) UserPreferencesTheme.DARK else UserPreferencesTheme.LIGHT,
                        )
                device.executeShellCommand("wm density 160")
                device.executeShellCommand(if (wide) "wm size 1200x860" else "wm size 412x960")
                ActivityScenario.launch(MainActivity::class.java).use {
                    node(By.text(fixture.sourceTitle))
                    try {
                        verify(fixture, api)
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
        val override =
            snapshot
                .lineSequence()
                .firstOrNull { it.startsWith("Override ") }
                ?.substringAfter(": ")
                ?.trim()
        device.executeShellCommand("wm $kind ${override ?: "reset"}")
    }

    private fun sampleCover(): ByteArray {
        val image = Bitmap.createBitmap(480, 1040, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(image)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            canvas.drawColor(Color.rgb(240, 239, 226))
            paint.color = Color.rgb(34, 57, 39)
            paint.textSize = 18f
            canvas.drawText("NORTHLINE STUDIO", 32f, 58f, paint)
            paint.textSize = 52f
            canvas.drawText("A clearer", 32f, 145f, paint)
            canvas.drawText("launch plan", 32f, 205f, paint)
            paint.textSize = 21f
            canvas.drawText("Notes and milestones for the release.", 32f, 257f, paint)
            paint.color = Color.rgb(68, 100, 76)
            canvas.drawRoundRect(32f, 298f, 448f, 624f, 22f, 22f, paint)
            paint.color = Color.rgb(201, 214, 161)
            canvas.drawCircle(242f, 460f, 105f, paint)
            paint.color = Color.rgb(34, 57, 39)
            paint.textSize = 32f
            canvas.drawText("Release notes", 32f, 695f, paint)
            paint.textSize = 20f
            listOf("Design review", "Pilot feedback", "Launch checklist").forEachIndexed { i, text
                ->
                canvas.drawText(text, 32f, 758f + (i * 68f), paint)
            }
            return ByteArrayOutputStream().use {
                check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
        } finally {
            image.recycle()
        }
    }
}
