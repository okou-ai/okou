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
import ai.okou.android.auth.SessionModel
import ai.okou.android.chatEventWire
import ai.okou.android.rowEventTail
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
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
        withWorkspace(false) { fixture, _, _ ->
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
            assertTrue(device.pressBack())
            assertFocused(browser)
            assertEquals(before, actionBounds(browser))
            node(By.text(fixture.site.title))
            node(cover)
            ScreenshotCapture.capture("website-browser-return-phone.png")
        }

    @Test
    fun wideDarkKeepsTheCoverlessLayoutAndReturnsToTheSourceAction() =
        withWorkspace(true) { fixture, _, _ ->
            tap(By.text(fixture.sourceTitle))
            tap(By.desc("Chat actions"))
            tap(By.text("Chat resources"))
            tap(By.text(fixture.coverlessSite.title))
            val open = actionBounds(browser)
            assertTrue(
                "The wide action is in the detail pane",
                open.left > 344 && open.height() >= 48,
            )
            assertFalse(device.hasObject(By.copy(cover).pkg(app.packageName)))
            ScreenshotCapture.capture("website-coverless-wide-dark.png")
            tap(By.desc("Back to chat resources"))

            tap(By.text(fixture.site.title))
            assertEquals(704, node(cover).visibleBounds.width())
            val sourceLabel = "View source conversation · ${fixture.sourceTitle}"
            val source = By.desc(sourceLabel)
            val before = scrollPreview(source)
            activate(sourceLabel)
            tap(By.desc("Back to artifact preview"))
            assertFocused(source)
            assertEquals(before, actionBounds(source))
            node(By.text(fixture.site.title))
            node(cover)
            ScreenshotCapture.capture("website-source-return-wide-dark.png")
        }

    @Test
    fun phoneReturnsToTheImageActionsFromItsSource() = withWorkspace(false) { fixture, _, _ ->
        val image = By.desc(fixture.galleryImages.last().title)
        val actions = By.desc("Image actions")
        tap(By.desc("Artifacts"))
        tap(By.text("Images"))
        tap(By.text(fixture.galleryImages.last().title))
        val fitted = node(image).visibleBounds
        tap(actions)
        tap(By.text("View source conversation"))
        tap(By.desc("Back to artifact preview"))
        assertFocused(actions)
        assertEquals(fitted, node(image).visibleBounds)
        ScreenshotCapture.capture("image-source-return-phone.png")
    }

    @Test
    fun phoneCanPageAfterTheImageLosesAccessDuringSourceReturn() =
        withWorkspace(false) { fixture, api, _ ->
            val denied = fixture.galleryImages.last()
            tap(By.desc("Artifacts"))
            tap(By.text("Images"))
            tap(By.text(denied.title))
            node(By.desc(denied.title))
            tap(By.desc("Image actions"))
            tap(By.text("View source conversation"))
            val back = By.desc("Back to artifact preview")
            node(back)
            denyPreview(api, denied.id)
            tap(back)

            val unavailable = By.desc("Image unavailable")
            assertFocused(unavailable)
            assertFalse(device.hasObject(By.desc("Image actions").pkg(app.packageName)))
            ScreenshotCapture.capture("image-denied-source-return-phone.png")
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_DPAD_LEFT))
            node(By.desc(fixture.image.title))
        }

    @Test
    fun phoneCanPageWhenAnAuthorizedImageLosesItsOnlySourceAction() =
        withWorkspace(false) { fixture, api, scenario ->
            val remote = api.rowEventTail()
            val opened = fixture.galleryImages.last()
            val image = By.desc(opened.title)
            val actions = By.desc("Image actions")
            tap(By.desc("Artifacts"))
            tap(By.text("Images"))
            tap(By.text(opened.title))
            node(image)
            tap(actions)
            tap(By.text("View source conversation"))
            node(By.desc("Back to artifact preview"))

            fun setSourceHidden(sequence: Long, hidden: Boolean) {
                remote.add(
                    sequence to chatEventWire(
                        UUID.randomUUID().toString(),
                        sequence,
                        kind = "sort_touched",
                        extra = ",\"hidden\":$hidden",
                    ),
                )
                refreshChats(scenario)
            }
            setSourceHidden(24, true)
            node(image)
            assertFocused(image)
            assertFalse(device.hasObject(By.copy(actions).pkg(app.packageName)))
            ScreenshotCapture.capture("image-hidden-source-return-phone.png")

            setSourceHidden(25, false)
            node(actions)
            assertFocused(image)
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_DPAD_LEFT))
            assertFocused(By.desc(fixture.image.title))
        }

    @Test
    fun phoneCanPageAfterTheWebsiteLosesAccessDuringSourceReturn() =
        withWorkspace(false) { fixture, api, _ ->
            val denied = fixture.site
            tap(By.desc("Artifacts"))
            tap(By.text("Websites"))
            tap(By.text(denied.title))
            val source = By.desc("View source conversation · ${fixture.sourceTitle}")
            tap(source)
            val back = By.desc("Back to artifact preview")
            node(back)
            denyPreview(api, denied.id)
            tap(back)

            node(By.text("You don’t have access to this artifact"))
            assertFocused(By.desc(denied.title))
            assertFalse(device.hasObject(By.copy(source).pkg(app.packageName)))
            assertFalse(device.hasObject(By.copy(browser).pkg(app.packageName)))
            ScreenshotCapture.capture("website-denied-source-return-phone.png")
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_DPAD_RIGHT))
            assertFocused(By.desc(fixture.coverlessSite.title))
        }

    @Test
    fun phoneCanPageAfterTheWebsiteSourceIsHidden() =
        withWorkspace(false) { fixture, api, scenario ->
            val remote = api.rowEventTail()
            fun setSourceHidden(sequence: Long, hidden: Boolean) {
                remote.add(
                    sequence to chatEventWire(
                        UUID.randomUUID().toString(),
                        sequence,
                        kind = "sort_touched",
                        extra = ",\"hidden\":$hidden",
                    ),
                )
                refreshChats(scenario)
            }
            tap(By.desc("Artifacts"))
            tap(By.text("Websites"))
            tap(By.text(fixture.site.title))
            val source = By.desc("View source conversation · ${fixture.sourceTitle}")
            tap(source)
            node(By.desc("Back to artifact preview"))
            setSourceHidden(24, true)

            node(browser)
            node(cover)
            assertFocused(By.desc(fixture.site.title))
            assertFalse(device.hasObject(By.copy(source).pkg(app.packageName)))
            ScreenshotCapture.capture("website-hidden-source-return-phone.png")
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_TAB))
            assertFocused(browser)
            setSourceHidden(25, false)
            node(source)
            assertFocused(browser)
            ScreenshotCapture.capture("website-source-reappears-phone.png")

            setSourceHidden(26, true)
            await("the source row disappears again") {
                !device.hasObject(By.copy(source).pkg(app.packageName))
            }
            assertFocused(browser)
            ScreenshotCapture.capture("website-source-hidden-again-phone.png")

            val root = checkNotNull(instrumentation.uiAutomation.rootInActiveWindow)
            val viewport = checkNotNull(findVisibleNode(root, fixture.site.title))
            assertTrue(viewport.performAction(AccessibilityNodeInfo.ACTION_FOCUS))
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_DPAD_RIGHT))
            assertFocused(By.desc(fixture.coverlessSite.title))
        }

    private fun refreshChats(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity { activity ->
            checkNotNull(ViewModelProvider(activity)[SessionModel::class.java].uiState.value.ready)
                .chats.refresh()
        }
    }

    private fun denyPreview(api: ChatListApiFixture, id: String) {
        val respond = api.commandResponse
        api.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/artifacts/catalog/$id")
                MockResponse().setResponseCode(403)
            else respond(request)
        }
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
        val target = By.copy(selector).pkg(app.packageName).focused(true)
        val parent = By.pkg(app.packageName).focused(true).hasDescendant(By.copy(selector))
        await("the initiating action regains focus") {
            device.hasObject(target) || device.hasObject(parent)
        }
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
        verify: (ArtifactApiFixture, ChatListApiFixture, ActivityScenario<MainActivity>) -> Unit,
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
                auth.state.value =
                    testAuthenticationState(user = "v498-return-${UUID.randomUUID()}")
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
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    node(By.text(fixture.sourceTitle))
                    try {
                        verify(fixture, api, scenario)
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
