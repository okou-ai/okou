package ai.okou.android.screenshots

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.resolvePalette
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.graphics.toArgb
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
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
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

    @Test fun phoneFileCatalogRecoversAfterBrowsingAwayFromTheEdge() = verifyEdge(wide = false)

    @Test fun wideDarkChatResourcesRecoversAfterReturningToTheForeground() = verifyEdge(wide = true)

    private fun verifyEdge(wide: Boolean) {
        val releaseList = CountDownLatch(1)
        val releaseFailure = CountDownLatch(1)
        val requests = AtomicInteger()
        withWorkspace(wide) { api, fixture ->
            val respond = api.commandResponse
            api.commandResponse = response@{ request ->
                val url = checkNotNull(request.requestUrl)
                if (
                    url.encodedPath == "/api/artifacts/catalog" &&
                        url.queryParameter("chatThreadId") == (if (wide) CHAT_PERSONAL else null) &&
                        url.queryParameter("kind") == (if (wide) null else "file") &&
                        url.queryParameter("cursor") == "2"
                ) {
                    when (requests.incrementAndGet()) {
                        1 -> check(releaseList.await(25, TimeUnit.SECONDS))
                        2 -> {
                            check(releaseFailure.await(25, TimeUnit.SECONDS))
                            return@response MockResponse().setResponseCode(400)
                        }
                    }
                }
                respond(request)
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                try {
                    if (wide) {
                        tap(By.text(fixture.sourceTitle))
                        tap(By.desc("Chat actions"))
                        tap(By.text("Chat resources"))
                    } else {
                        node(By.text(fixture.sourceTitle))
                        tap(By.desc("Artifacts"))
                        tap(By.text("Files"))
                    }
                    val original = By.text(fixture.summary.title)
                    node(original)
                    await("list continuation entered the fixture") { requests.get() == 1 }
                    tap(original)
                    val body = By.textContains("help teams move ongoing work forward")
                    val before = node(body).visibleBounds
                    val viewport = node(By.desc(fixture.summary.title)).visibleBounds
                    assertStatus("Loading more artifacts…", viewport, wide)
                    ScreenshotCapture.capture(
                        if (wide) "edge-loading-wide-dark.png" else "edge-loading-phone.png",
                    )
                    releaseFailure.countDown()
                    assertStatus("Temporarily unable to load more", viewport, wide)
                    assertEquals(before, node(body).visibleBounds)
                    assertEquals(2, requests.get())
                    ScreenshotCapture.capture(
                        if (wide) "edge-failed-wide-dark.png" else "edge-failed-phone.png",
                    )

                    if (wide) {
                        scenario.moveToState(Lifecycle.State.CREATED)
                        scenario.moveToState(Lifecycle.State.RESUMED)
                    } else {
                        perform(fixture.summary.title, "Previous item")
                        node(By.textContains("Check the release notes"))
                        perform(fixture.checklist.title, "Next item")
                    }
                    await("the same cursor recovered") { requests.get() == 3 }
                    val next = actionNode(fixture.summary.title, "Next item")
                    assertEquals(before, node(body).visibleBounds)
                    assertFalse(device.hasObject(By.text("Temporarily unable to load more")))
                    assertTrue(
                        next.performAction(next.actionList.single { it.label == "Next item" }.id),
                    )
                    if (wide) {
                        node(By.text(fixture.site.title))
                        node(By.text("Open in browser"))
                        ScreenshotCapture.capture("continued-preview-wide-dark.png")
                    } else {
                        actionNode(fixture.galleryImages.first().title, "Zoom in")
                        ScreenshotCapture.capture("continued-photo-phone.png")
                    }
                    releaseList.countDown()
                    tap(By.desc(if (wide) "Back to chat resources" else "Back to artifacts"))
                    val focused =
                        By.focused(true)
                            .clickable(true)
                            .pkg(app.packageName)
                            .hasDescendant(By.copy(original))
                    await("focus returned to the opening artifact") {
                        device.hasObject(focused) ||
                            device.hasObject(By.copy(original).focused(true).pkg(app.packageName))
                    }
                    if (wide) ScreenshotCapture.capture("chat-resources-return-wide-dark.png")
                    else {
                        val fileRow =
                            By.clickable(true)
                                .pkg(app.packageName)
                                .hasDescendant(By.text(fixture.galleryImages.first().title))
                                .hasDescendant(By.textStartsWith("File ·"))
                        node(fileRow)
                        assertTrue(
                            generateSequence(node(By.text("Files"))) { it.parent }
                                .any { it.isChecked },
                        )
                        ScreenshotCapture.capture("catalog-phone.png")
                    }
                } catch (failure: Throwable) {
                    runCatching {
                        ScreenshotCapture.capture("diagnostic-${if (wide) "wide" else "phone"}.png")
                    }
                    throw failure
                } finally {
                    releaseList.countDown()
                    releaseFailure.countDown()
                }
            }
        }
    }

    private fun assertStatus(text: String, viewport: Rect, dark: Boolean) {
        val status = node(By.text(text))
        val bounds = status.visibleBounds
        assertFalse(status.isClickable)
        assertTrue(
            "Trailing edge: $bounds in $viewport",
            abs(viewport.right - bounds.right - 16) <= 1,
        )
        assertTrue(
            "Bottom edge: $bounds in $viewport",
            abs(viewport.bottom - bounds.bottom - 16) <= 1,
        )
        val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark)
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            assertEquals(
                colors.surfaceContainerHigh.toArgb(),
                bitmap.getPixel(bounds.left + 5, bounds.centerY()),
            )
        } finally {
            bitmap.recycle()
        }
    }

    private fun perform(description: String, label: String) {
        val node = actionNode(description, label)
        assertTrue(node.performAction(node.actionList.single { it.label?.toString() == label }.id))
    }

    private fun actionNode(description: String, action: String): AccessibilityNodeInfo =
        checkNotNull(
            device.wait(
                object : Condition<UiDevice, AccessibilityNodeInfo?> {
                    override fun apply(device: UiDevice) =
                        instrumentation.uiAutomation.rootInActiveWindow?.let {
                            findNode(it, description, action)
                        }
                },
                10_000,
            ),
        ) {
            "Missing $description with $action"
        }

    private fun findNode(
        node: AccessibilityNodeInfo,
        description: String,
        action: String,
    ): AccessibilityNodeInfo? {
        if (
            node.isVisibleToUser &&
                node.contentDescription?.toString() == description &&
                node.actionList.any { it.label?.toString() == action }
        )
            return node
        repeat(node.childCount) { index ->
            node
                .getChild(index)
                ?.let { findNode(it, description, action) }
                ?.let {
                    return it
                }
        }
        return null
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
        val bounds = node(selector).visibleBounds
        assertTrue(device.click(bounds.centerX(), bounds.centerY()))
    }

    private fun withWorkspace(
        wide: Boolean,
        verify: (ChatListApiFixture, ArtifactApiFixture) -> Unit,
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
                val fixture =
                    ArtifactApiFixture(api, imageBody = chart(), includeGalleryImages = true)
                fixture.pageSize = 2
                fixture.install()
                auth.state.value =
                    testAuthenticationState(user = "v493-artifacts-${UUID.randomUUID()}")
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
                verify(api, fixture)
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

    private fun chart(): ByteArray {
        val bitmap = Bitmap.createBitmap(640, 420, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.rgb(250, 246, 237))
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            paint.color = Color.rgb(36, 55, 37)
            paint.textSize = 32f
            canvas.drawText("Launch readiness", 28f, 56f, paint)
            paint.textSize = 19f
            canvas.drawText("Completed checks by week", 28f, 88f, paint)
            paint.color = Color.rgb(89, 124, 71)
            listOf(72f, 119f, 187f, 232f).forEachIndexed { index, value ->
                val x = 52f + index * 150f
                canvas.drawRoundRect(x, 345f - value, x + 86f, 345f, 8f, 8f, paint)
            }
            paint.color = Color.rgb(36, 55, 37)
            repeat(4) { index ->
                canvas.drawText("Week ${index + 1}", 54f + index * 150f, 380f, paint)
            }
            return ByteArrayOutputStream().use { stream ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
                stream.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }
}
