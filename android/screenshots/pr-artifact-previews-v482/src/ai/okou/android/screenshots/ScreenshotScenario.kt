package ai.okou.android.screenshots

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.InlineImageFixture
import ai.okou.android.MainActivity
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.jsonResponse
import ai.okou.android.resolvePalette
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.ColorUtils
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.intercept.Interceptor
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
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

    @Test
    fun phoneFitAndAccessibilityActionsAcrossMixedPages() = withWorkspace { _, fixture ->
        val photo = fixture.galleryImages.first()
        tap(By.desc("Artifacts"))
        tap(By.text("Files"))
        tap(By.text(photo.title))
        val image = actionNode(photo.title, "Zoom in")
        assertEquals("Fitted to screen", image.stateDescription?.toString())
        assertFit(image)
        ScreenshotCapture.capture("image-fit-phone.png")

        perform(photo.title, "Zoom in")
        val zoomed = actionNode(photo.title, "Pan right")
        assertTrue(zoomed.stateDescription?.toString()?.endsWith("%") == true)
        perform(photo.title, "Pan right")
        actionNode(photo.title, "Pan left")
        perform(photo.title, "Fit image")
        await("fitted caption") {
            actionNode(photo.title, "Next item").stateDescription?.toString() == "Fitted to screen"
        }
        perform(photo.title, "Next item")
        perform(fixture.video.title, "Previous item")
        actionNode(photo.title, "Zoom in")
        tap(By.desc("Back to artifacts"))
        assertFocused(By.text(photo.title))
        val filter = generateSequence(node(By.text("Files"))) { it.parent }
        assertTrue(filter.any { it.isChecked })
    }

    @Test
    fun wideFitAndExpandedFitUseTheSameUninsetViewport() =
        withWorkspace(wide = true, dark = true) { _, fixture ->
            val photo = fixture.galleryImages.first()
            tap(By.desc("Artifacts"))
            tap(By.text(photo.title))
            val pane = actionNode(photo.title, "Zoom in")
            val original = bounds(pane)
            assertTrue(original.left > 300)
            assertFit(pane)
            await("dark pane uses light status bar glyphs", ::hasLightStatusBarGlyphs)
            ScreenshotCapture.capture("image-fit-wide.png")
            tap(By.desc("Expand image viewer"))
            node(By.desc("Collapse image viewer"))
            val expanded = actionNode(photo.title, "Zoom in")
            assertTrue(bounds(expanded).width() > original.width())
            assertFit(expanded)
            await("dark expanded viewer uses light status bar glyphs", ::hasLightStatusBarGlyphs)
            ScreenshotCapture.capture("image-fit-expanded.png")
            tap(By.desc("Collapse image viewer"))
            assertEquals(original, bounds(actionNode(photo.title, "Zoom in")))
            tap(By.desc("Back to artifacts"))
            assertFocused(By.text(photo.title))
        }

    @Test fun coldImageSkeletonPulsesAndFailureKeepsItsPage() = imageLoading(dark = false)

    @Test fun darkReducedMotionSkeletonUsesTheSameGeometry() =
        imageLoading(dark = true, reducedMotion = true)

    @Test fun darkImageSkeletonUsesTheSameOpacityCycle() = imageLoading(dark = true)

    private fun imageLoading(dark: Boolean, reducedMotion: Boolean = false) {
        val release = CountDownLatch(1)
        try {
            withWorkspace(
                dark = dark,
                install = { _, fixture ->
                    fixture.imageThumbnailUrl = null
                    fixture.imageResponse = {
                        check(release.await(20, TimeUnit.SECONDS))
                        if (dark) MockResponse().setResponseCode(403)
                        else MockResponse().setBody("Corrupt PNG")
                    }
                },
            ) { _, fixture ->
                tap(By.desc("Artifacts"))
                tap(By.text("Images"))
                tap(By.text(fixture.image.title))
                val label = By.desc("Loading image…")
                val skeleton = loadingSkeleton()
                val solid = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark)
                    .surfaceContainerHigh.toArgb()
                awaitShade(skeleton, solid, "initial solid skeleton matches the theme")
                if (reducedMotion) {
                    val observedUntil = SystemClock.uptimeMillis() + 1_700
                    await("reduced-motion skeleton stays solid") {
                        assertEquals(solid, colorAt(skeleton.centerX(), skeleton.centerY()))
                        SystemClock.uptimeMillis() >= observedUntil
                    }
                    ScreenshotCapture.capture("image-loading-dark-static.png")
                } else {
                    captureSkeletonPulse(skeleton, solid, dark)
                }
                assertEquals(skeleton, node(label).visibleBounds)
                release.countDown()
                node(By.text(if (dark) "Image unavailable" else "Temporarily unable to load image"))
                assertFalse(device.hasObject(By.copy(label).pkg(app.packageName)))
                if (dark) {
                    if (reducedMotion) ScreenshotCapture.capture("image-access-unavailable.png")
                    perform("Image unavailable", "Next image")
                    actionNode(fixture.galleryImages.last().title, "Zoom in")
                } else ScreenshotCapture.capture("image-failure.png")
                tap(By.desc("Back to artifacts"))
                assertFocused(By.text(fixture.image.title))
            }
        } finally {
            release.countDown()
        }
    }

    @Test
    fun wideSkeletonKeepsItsCenteredGeometryWhenExpanded() {
        val release = CountDownLatch(1)
        try {
            withWorkspace(
                wide = true,
                dark = true,
                install = { _, fixture ->
                    fixture.imageThumbnailUrl = null
                    fixture.imageResponse = {
                        check(release.await(20, TimeUnit.SECONDS))
                        MockResponse().setResponseCode(403)
                    }
                },
            ) { _, fixture ->
                tap(By.desc("Artifacts"))
                tap(By.text("Images"))
                tap(By.text(fixture.image.title))
                val pane = loadingSkeleton()
                assertTrue(pane.centerX() > 600)
                ScreenshotCapture.capture("image-loading-wide.png")

                tap(By.desc("Expand image viewer"))
                node(By.desc("Collapse image viewer"))
                val expanded = loadingSkeleton()
                assertEquals(600, expanded.centerX())
                assertEquals(pane.centerY(), expanded.centerY())
                ScreenshotCapture.capture("image-loading-expanded.png")

                tap(By.desc("Collapse image viewer"))
                assertEquals(pane, loadingSkeleton())
                release.countDown()
                node(By.text("Image unavailable"))
            }
        } finally {
            release.countDown()
        }
    }

    @Test
    fun neighborSkeletonStaysSolidDuringDragAndPulsesAfterSettling() {
        val release = CountDownLatch(1)
        try {
            withWorkspace(
                install = { _, fixture ->
                    fixture.imageThumbnailUrl = null
                    fixture.imageResponse = {
                        check(release.await(25, TimeUnit.SECONDS))
                        MockResponse().setResponseCode(403)
                    }
                },
            ) { _, fixture ->
                tap(By.desc("Artifacts"))
                tap(By.text("Images"))
                val start = fixture.galleryImages.last().title
                tap(By.text(start))
                val viewport = bounds(actionNode(start, "Zoom in"))
                val y = viewport.centerY()
                val solid = resolvePalette(UserPreferencesColorTheme.DEFAULT, false)
                    .surfaceContainerHigh.toArgb()
                val x = viewport.left + viewport.width() / 8
                await("the fitted image is visible before dragging") { colorAt(x, y) == ArtworkColor }
                setAnimatorScale(1f)
                assertAnimatorScale(1f)

                val gestureStart = SystemClock.uptimeMillis()
                val from = viewport.left + viewport.width() / 6f
                val to = viewport.right - viewport.width() / 6f
                var released = false
                sendTouch(gestureStart, MotionEvent.ACTION_DOWN, from, y.toFloat())
                try {
                    for (step in 1..10) {
                        sendTouch(gestureStart, MotionEvent.ACTION_MOVE, from + (to - from) * step / 10, y.toFloat())
                    }
                    await("the neighboring page shows a solid skeleton") { colorAt(x, y) == solid }
                    val heldUntil = SystemClock.uptimeMillis() + 1_700
                    await("the neighboring skeleton stays solid over a full cycle") {
                        assertEquals(solid, colorAt(x, y))
                        assertFalse(device.hasObject(By.desc("Loading image…").pkg(app.packageName)))
                        SystemClock.uptimeMillis() >= heldUntil
                    }
                    ScreenshotCapture.capture("image-loading-neighbor.png")
                    sendTouch(gestureStart, MotionEvent.ACTION_UP, to, y.toFloat())
                    released = true
                } finally {
                    if (!released) sendTouch(gestureStart, MotionEvent.ACTION_CANCEL, to, y.toFloat())
                }
                val skeleton = loadingSkeleton()
                assertEquals(viewport.centerX(), skeleton.centerX())
                val surface = colorAt(skeleton.left - 4, y)
                awaitShade(skeleton, ColorUtils.blendARGB(surface, solid, .6f), "settled page pulses")
                release.countDown()
                node(By.text("Image unavailable"))
            }
        } finally {
            release.countDown()
        }
    }

    private fun sendTouch(gestureStart: Long, action: Int, x: Float, y: Float) {
        val event = MotionEvent.obtain(gestureStart, SystemClock.uptimeMillis(), action, x, y, 0)
        try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true))
        } finally {
            event.recycle()
        }
    }

    @Test
    @OptIn(DelicateCoilApi::class)
    fun theSkeletonUsesTheKnownExifOrientedRatioWhileDecodeIsPending() {
        val encoded = orientedArtwork()
        val decodeEntered = CountDownLatch(1)
        val releaseDecode = CompletableDeferred<Unit>()
        val originalLoader = SingletonImageLoader.get(app)
        val captureLoader =
            originalLoader.newBuilder()
                .memoryCache(null)
                .diskCache(null)
                .components {
                    add(Interceptor { chain ->
                        if ((chain.request.data as? ByteArray)?.contentEquals(encoded) == true) {
                            decodeEntered.countDown()
                            releaseDecode.await()
                        }
                        chain.proceed()
                    })
                }
                .build()
        SingletonImageLoader.setUnsafe(captureLoader)
        try {
            withWorkspace(
                install = { _, fixture ->
                    fixture.imageThumbnailUrl = null
                    fixture.imageResponse = {
                        MockResponse().setHeader("Content-Type", "image/jpeg")
                            .setBody(Buffer().write(encoded))
                    }
                },
            ) { _, fixture ->
                tap(By.desc("Artifacts"))
                tap(By.text("Images"))
                tap(By.text(fixture.image.title))
                val label = By.desc("Loading image…")
                await("the real image enters the decode pipeline") { decodeEntered.count == 0L }
                await("orientation turns the 2:1 file into a 1:2 skeleton") {
                    val skeleton = node(label).visibleBounds
                    skeleton.width() == 260 && skeleton.height() == 520
                }
                assertFalse(device.hasObject(By.text("Loading image…").pkg(app.packageName)))
                ScreenshotCapture.capture("image-loading-exif-ratio.png")
                releaseDecode.complete(Unit)
                actionNode(fixture.image.title, "Zoom in")
                assertFalse(device.hasObject(By.copy(label).pkg(app.packageName)))
            }
        } finally {
            releaseDecode.complete(Unit)
            SingletonImageLoader.setUnsafe(originalLoader)
            captureLoader.shutdown()
        }
    }

    private fun orientedArtwork(): ByteArray {
        val file = File.createTempFile("artifact-preview-portrait", ".jpg", app.cacheDir)
        val bitmap = Bitmap.createBitmap(360, 180, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(ArtworkColor)
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
            ExifInterface(file).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
                saveAttributes()
            }
            file.readBytes()
        } finally {
            bitmap.recycle()
            file.delete()
        }
    }

    private fun loadingSkeleton(): Rect {
        val skeleton = node(By.desc("Loading image…")).visibleBounds
        assertEquals(260, skeleton.width())
        assertEquals(195, skeleton.height())
        assertFalse(device.hasObject(By.text("Loading image…").pkg(app.packageName)))
        return skeleton
    }

    private fun captureSkeletonPulse(skeleton: Rect, solid: Int, dark: Boolean) {
        val theme = if (dark) "dark" else "light"
        val surface = colorAt(skeleton.left - 4, skeleton.centerY())
        val dim = ColorUtils.blendARGB(surface, solid, .6f)
        assertTrue(colorDelta(solid, dim) > 3)

        setAnimatorScale(1f)
        assertAnimatorScale(1f)
        val firstDim = awaitShade(skeleton, dim, "$theme 60% opacity")
        awaitShade(skeleton, solid, "$theme 100% opacity")
        ScreenshotCapture.capture("image-loading-$theme-bright.png")
        val nextDim = awaitShade(skeleton, dim, "$theme next 60% opacity")
        val period = nextDim - firstDim
        assertTrue("$theme skeleton period was ${period}ms", period in 1_150..2_050)
        Log.i("PreviewSkeleton", "$theme pulse sampled over ${period}ms")
        ScreenshotCapture.capture(if (dark) "image-loading-dark-dim.png" else "image-loading-light.png")
    }

    private fun setAnimatorScale(scale: Float) {
        instrumentation.uiAutomation.setAnimationScale(scale)
        // Compose reads and observes Settings.Global independently of ValueAnimator.
        device.executeShellCommand("settings put global animator_duration_scale $scale")
    }

    private fun awaitShade(skeleton: Rect, expected: Int, label: String): Long {
        val observed = mutableSetOf<Int>()
        try {
            await(label) {
                val color = colorAt(skeleton.centerX(), skeleton.centerY())
                observed.add(color)
                colorDelta(color, expected) <= 2
            }
        } catch (failure: AssertionError) {
            val sample = observed.joinToString { it.toUInt().toString(16) }
            throw AssertionError("$label expected ${expected.toUInt().toString(16)}, saw $sample", failure)
        }
        return SystemClock.uptimeMillis()
    }

    private fun colorDelta(first: Int, second: Int): Int =
        maxOf(
            abs(Color.red(first) - Color.red(second)),
            abs(Color.green(first) - Color.green(second)),
            abs(Color.blue(first) - Color.blue(second)),
        )

    @Test
    fun authorizedThumbnailSurvivesMissingOriginal() {
        val release = CountDownLatch(1)
        try {
            withWorkspace(
                install = { api, fixture ->
                    fixture.imageThumbnailUrl = api.server.url("/artifact-bytes/image").toString()
                    fixture.imageResponse = {
                        check(release.await(20, TimeUnit.SECONDS))
                        MockResponse().setResponseCode(404)
                    }
                },
            ) { _, fixture ->
                tap(By.desc("Artifacts"))
                tap(By.text("Images"))
                tap(By.text(fixture.image.title))
                assertFit(actionNode(fixture.image.title, "Zoom in"))
                assertFalse(device.hasObject(By.desc("Loading image…").pkg(app.packageName)))
                release.countDown()
                node(By.text("Original image unavailable"))
                assertFit(actionNode(fixture.image.title, "Zoom in"))
                assertFalse(device.hasObject(By.desc("Image actions").pkg(app.packageName)))
                ScreenshotCapture.capture("image-original-unavailable.png")
            }
        } finally {
            release.countDown()
        }
    }

    @Test
    fun documentLoadsOpensEmbeddedImagesAndReturnsToItsReadingPosition() {
        val release = CountDownLatch(1)
        try {
            withWorkspace(
                install = { api, fixture ->
                    val images = InlineImageFixture(api)
                    images.install(earlier = false)
                    val respond = api.commandResponse
                    api.commandResponse = { request ->
                        when (request.requestUrl?.encodedPath) {
                            "/artifact-bytes/summary" -> {
                                check(release.await(20, TimeUnit.SECONDS))
                                MockResponse()
                                    .setBody(
                                        """# Launch review
                                    |
                                    |Check launch readiness with the findings below.
                                    |
                                    |![Launch measurement](/artifacts/${images.readyReference})
                                    |
                                    |![Comparison image](/artifacts/${images.earlierReference})
                                """
                                            .trimMargin(),
                                    )
                            }
                            "/api/artifacts/catalog/${fixture.checklist.id}" ->
                                fileDetail(
                                    fixture.checklist,
                                    "launch-plan.pdf",
                                    "application/pdf",
                                    "/artifacts/checklist1.md",
                                )
                            "/api/artifact-references/checklist1.md" ->
                                fileGrant(
                                    api,
                                    fixture.checklist,
                                    "launch-plan.pdf",
                                    "application/pdf",
                                    "unused.pdf",
                                )
                            else -> respond(request)
                        }
                    }
                },
            ) { _, fixture ->
                tap(By.desc("Artifacts"))
                tap(By.text(fixture.summary.title))
                node(By.desc("Loading preview…"))
                ScreenshotCapture.capture("document-loading.png")
                release.countDown()
                node(By.textContains("Launch review"))
                val first = By.desc("Launch measurement")
                val anchor = node(first).visibleBounds
                await("the document shows both decoded thumbnails") {
                    val root = instrumentation.uiAutomation.rootInActiveWindow ?: return@await false
                    listOf("Launch measurement", "Comparison image").all { description ->
                        findAccessibilityNode(root) { candidate ->
                            candidate.contentDescription?.toString() == description &&
                                candidate.stateDescription == null
                        } != null
                    }
                }
                ScreenshotCapture.capture("document-ready.png")
                tap(first)
                perform("Launch measurement", "Next image")
                actionNode("Comparison image", "Previous image")
                actionNode("Comparison image", "Zoom in")
                ScreenshotCapture.capture("document-embedded-image.png")
                tap(By.desc("Back to artifact preview"))
                assertFocused(first)
                assertEquals(anchor, node(first).visibleBounds)

                tap(By.desc("Back to artifacts"))
                tap(By.text(fixture.checklist.title))
                node(By.text("No preview is available for this file"))
                ScreenshotCapture.capture("file-unsupported.png")
                tap(By.desc("More actions"))
                node(By.text("Save file"))
            }
        } finally {
            release.countDown()
        }
    }

    @Test
    fun coveredAndCoverlessWebsitesAndPresentationInTheWidePane() =
        withWorkspace(wide = true) { _, fixture ->
            tap(By.desc("Artifacts"))
            tap(By.text("Websites"))
            tap(By.text(fixture.site.title))
            node(By.desc("Website cover"))
            node(By.text("Open in browser"))
            ScreenshotCapture.capture("website-covered-wide.png")
            tap(By.desc("Back to artifacts"))
            tap(By.text(fixture.coverlessSite.title))
            node(By.text("Open in browser"))
            assertFalse(device.hasObject(By.desc("Website cover").pkg(app.packageName)))
            ScreenshotCapture.capture("website-coverless-wide.png")
            tap(By.desc("Back to artifacts"))
            tap(By.text("Presentations"))
            tap(By.text(fixture.slides.title))
            node(By.clazz("android.webkit.WebView"))
            node(By.text(fixture.site.title))
            ScreenshotCapture.capture("presentation-wide.png")
        }

    @Test
    fun presentationSkeletonRemainsWhileTheGrantedDocumentIsPending() {
        val requestedDocument = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            withWorkspace(
                wide = true,
                dark = true,
                install = { api, _ ->
                    val respond = api.commandResponse
                    api.commandResponse = { request ->
                        if (request.requestUrl?.encodedPath == "/artifact-bytes/site") {
                            requestedDocument.countDown()
                            check(release.await(20, TimeUnit.SECONDS))
                        }
                        respond(request)
                    }
                },
            ) { _, fixture ->
                tap(By.desc("Artifacts"))
                tap(By.text("Presentations"))
                tap(By.text(fixture.slides.title))
                assertTrue(requestedDocument.await(10, TimeUnit.SECONDS))
                val label = By.desc("Loading preview…")
                val skeleton = node(label).visibleBounds
                assertFalse(device.hasObject(By.text("Loading preview…").pkg(app.packageName)))
                val expected = resolvePalette(UserPreferencesColorTheme.DEFAULT, true)
                    .surfaceContainerHigh.toArgb()
                await("presentation frame and skeleton use the theme fill") {
                    colorAt(skeleton.left - 8, skeleton.centerY()) == expected &&
                        colorAt(skeleton.centerX(), skeleton.centerY()) == expected
                }
                ScreenshotCapture.capture("presentation-loading-wide.png")
                release.countDown()
                node(By.text(fixture.site.title))
                await("the fully loaded presentation clears its skeleton") {
                    !device.hasObject(By.copy(label).pkg(app.packageName))
                }
            }
        } finally {
            release.countDown()
        }
    }

    @Test
    fun fileBackedVideoAndAudioUseTheirOwnBodies() =
        withWorkspace(
            install = { api, fixture ->
                val respond = api.commandResponse
                api.commandResponse = { request ->
                    when (request.requestUrl?.encodedPath) {
                        "/api/artifacts/catalog/${fixture.checklist.id}" ->
                            fileDetail(
                                fixture.checklist,
                                "launch-briefing.wav",
                                "audio/wav",
                                "/artifacts/checklist1.md",
                            )
                        "/api/artifact-references/checklist1.md" ->
                            fileGrant(
                                api,
                                fixture.checklist,
                                "launch-briefing.wav",
                                "audio/wav",
                                "briefing.wav",
                            )
                        "/native-fixture/briefing.wav" ->
                            mediaBody(audioBody(), "audio/wav", request.getHeader("Range"))
                        "/artifact-bytes/video" ->
                            mediaBody(fixtureVideo(), "video/mp4", request.getHeader("Range"))
                        else -> respond(request)
                    }
                }
            },
        ) { _, fixture ->
            tap(By.desc("Artifacts"))
            tap(By.text("Files"))
            tap(By.text(fixture.video.title))
            node(By.textStartsWith("Video ·"))
            val play = node(By.text("Play")).visibleBounds
            val fill = resolvePalette(UserPreferencesColorTheme.DEFAULT, false)
                .surfaceContainerHigh.toArgb()
            await("the unopened video uses the theme fill") {
                colorAt(device.displayWidth / 4, play.centerY()) == fill
            }
            assertTrue(device.click(play.centerX(), play.centerY()))
            val video = node(By.desc("Media playback")).visibleBounds
            await("visible native video frame") {
                val pixel = colorAt(video.centerX(), video.centerY())
                Color.green(pixel) > 90 && Color.green(pixel) > 2 * Color.red(pixel)
            }
            ScreenshotCapture.capture("video-preview.png")
            tap(By.desc("Back to artifacts"))
            tap(By.text(fixture.checklist.title))
            node(By.textStartsWith("Audio ·"))
            tap(By.desc("Play"))
            node(By.desc("Pause"))
            tap(By.desc("Pause"))
            node(By.desc("Play"))
            ScreenshotCapture.capture("audio-preview.png")
        }

    private fun fileDetail(item: ArtifactApiFixture.Item, name: String, type: String, url: String) =
        jsonResponse(
            """{"id":"${item.id}","title":${JsonPrimitive(item.title)},"kind":"file","createdAt":"${item.date}","updatedAt":"${item.date}","thumbnail":null,"file":{"id":"${item.id}","filename":"$name","contentType":"$type","size":400,"url":"$url","previewImageUrl":null}}""",
        )

    private fun fileGrant(
        api: ChatListApiFixture,
        item: ArtifactApiFixture.Item,
        name: String,
        type: String,
        path: String,
    ): MockResponse {
        val url = api.server.url("/native-fixture/$path")
        return jsonResponse(
            """{"artifactId":"${item.id}","url":"$url","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$url","downloadAllowed":true,"filename":"$name","contentType":"$type","target":{"kind":"file","id":"${item.id}"}}""",
        )
    }

    private fun mediaBody(bytes: ByteArray, type: String, range: String?): MockResponse {
        val offset = range?.substringAfter("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
        if (offset !in bytes.indices) return MockResponse().setResponseCode(416)
        return MockResponse()
            .setHeader("Content-Type", type)
            .setHeader("Accept-Ranges", "bytes")
            .setBody(Buffer().write(bytes, offset, bytes.size - offset))
            .apply {
                if (offset > 0) {
                    setResponseCode(206)
                    setHeader("Content-Range", "bytes $offset-${bytes.lastIndex}/${bytes.size}")
                }
            }
    }

    private fun audioBody(): ByteArray {
        val rate = 8_000
        val samples = rate * 6
        return ByteBuffer.allocate(44 + samples * 2)
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply {
                put("RIFF".encodeToByteArray())
                putInt(36 + samples * 2)
                put("WAVEfmt ".encodeToByteArray())
                putInt(16)
                putShort(1)
                putShort(1)
                putInt(rate)
                putInt(rate * 2)
                putShort(2)
                putShort(16)
                put("data".encodeToByteArray())
                putInt(samples * 2)
                repeat(samples) {
                    putShort((sin(2 * PI * 240 * it / rate) * 180).toInt().toShort())
                }
            }
            .array()
    }

    private fun assertFit(image: AccessibilityNodeInfo) {
        val viewport = bounds(image)
        val scale =
            minOf(
                viewport.width() / ArtworkWidth.toFloat(),
                viewport.height() / ArtworkHeight.toFloat(),
            )
        val width = (ArtworkWidth * scale).roundToInt()
        val height = (ArtworkHeight * scale).roundToInt()
        val left = viewport.left + (viewport.width() - width) / 2
        val top = viewport.top + (viewport.height() - height) / 2
        await("full fitted pixels at $left,$top in $viewport") {
            val screenshot = instrumentation.uiAutomation.takeScreenshot() ?: return@await false
            try {
                val row =
                    (viewport.left until viewport.right).filter {
                        screenshot.getPixel(it, viewport.centerY()) == ArtworkColor
                    }
                val column =
                    (viewport.top until viewport.bottom).filter {
                        screenshot.getPixel(viewport.centerX(), it) == ArtworkColor
                    }
                row.isNotEmpty() &&
                    column.isNotEmpty() &&
                    abs(row.first() - left) <= 2 &&
                    abs(row.last() - (left + width - 1)) <= 2 &&
                    abs(column.first() - top) <= 2 &&
                    abs(column.last() - (top + height - 1)) <= 2
            } finally {
                screenshot.recycle()
            }
        }
    }

    private fun artwork(
        color: Int = ArtworkColor,
        width: Int = ArtworkWidth,
        height: Int = ArtworkHeight,
    ): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(color)
            val paint =
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    this.color = Color.rgb(255, 245, 222)
                    textSize = width / 12f
                    typeface = Typeface.create("sans-serif", Typeface.BOLD)
                }
            canvas.drawText("Launch readiness", width / 12f, height / 5f, paint)
            canvas.drawRoundRect(
                width / 12f,
                height * .72f,
                width * .7f,
                height * .78f,
                12f,
                12f,
                paint,
            )
            return ByteArrayOutputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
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
                        instrumentation.uiAutomation.rootInActiveWindow?.let { root ->
                            findAccessibilityNode(root) { candidate ->
                                candidate.contentDescription?.toString() == description &&
                                    candidate.actionList.any { it.label?.toString() == action }
                            }
                        }
                },
                WaitMillis,
            ),
        ) {
            "Missing $description with $action"
        }

    private fun findAccessibilityNode(
        node: AccessibilityNodeInfo,
        matches: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo? {
        if (node.isVisibleToUser && matches(node)) return node
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            findAccessibilityNode(child, matches)?.let {
                return it
            }
        }
        return null
    }

    private fun colorAt(x: Int, y: Int): Int {
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        return try {
            bitmap.getPixel(x, y)
        } finally {
            bitmap.recycle()
        }
    }

    private fun hasLightStatusBarGlyphs(): Boolean {
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        return try {
            val crop = IntArray(80 * 24)
            bitmap.getPixels(crop, 0, 80, 0, 0, 80, 24)
            crop.count { Color.red(it) > 200 && Color.green(it) > 200 && Color.blue(it) > 200 } > 20
        } finally {
            bitmap.recycle()
        }
    }

    private fun assertAnimatorScale(scale: Float) {
        var current = Float.NaN
        var persisted = Float.NaN
        try {
            await("the emulator applies animator scale $scale") {
                instrumentation.runOnMainSync { current = ValueAnimator.getDurationScale() }
                persisted = Settings.Global.getFloat(
                    app.contentResolver,
                    Settings.Global.ANIMATOR_DURATION_SCALE,
                    1f,
                )
                current == scale && persisted == scale
            }
        } catch (error: AssertionError) {
            throw AssertionError("Requested $scale, framework $current, persisted $persisted", error)
        }
    }

    private fun bounds(node: AccessibilityNodeInfo): Rect = Rect().also(node::getBoundsInScreen)

    private fun assertFocused(selector: BySelector) {
        val node = By.copy(selector).focused(true).pkg(app.packageName)
        val owner = By.focused(true).clickable(true).pkg(app.packageName)
            .hasDescendant(By.copy(selector))
        await("focus returns to $selector") { device.hasObject(node) || device.hasObject(owner) }
    }

    private fun await(label: String, condition: () -> Boolean) {
        assertTrue(
            label,
            device.wait(
                object : Condition<UiDevice, Boolean> {
                    override fun apply(device: UiDevice) = condition()
                },
                WaitMillis,
            ) == true,
        )
    }

    private fun tap(selector: BySelector) {
        val rect = node(selector).visibleBounds
        assertTrue(device.click(rect.centerX(), rect.centerY()))
    }

    private fun node(selector: BySelector): UiObject2 =
        checkNotNull(
            device.wait(Until.findObject(By.copy(selector).pkg(app.packageName)), WaitMillis),
        ) {
            "Missing $selector"
        }

    private fun withWorkspace(
        wide: Boolean = false,
        dark: Boolean = false,
        install: (ChatListApiFixture, ArtifactApiFixture) -> Unit = { _, _ -> },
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
        val animationSettings = listOf("window_animation_scale", "transition_animation_scale", "animator_duration_scale")
            .associateWith { device.executeShellCommand("settings get global $it").trim() }
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        ChatListApiFixture().use { api ->
            try {
                val fixture =
                    ArtifactApiFixture(
                        api,
                        imageBody = artwork(),
                        includeVideo = true,
                        includeGalleryImages = true,
                        imageDownloadAllowed = true,
                        websiteCover = artwork(Color.rgb(56, 100, 86), 800, 420),
                        includeCoverlessSite = true,
                    )
                fixture.install()
                install(api, fixture)
                auth.state.value =
                    testAuthenticationState(user = "v482-preview-${UUID.randomUUID()}")
                app.chatService = api.service
                app.searchService = api.service
                app.initialPreferences =
                    testPreferences()
                        .copy(
                            locale = UserPreferencesLocale.EN_US,
                            theme =
                                if (dark) UserPreferencesTheme.DARK else UserPreferencesTheme.LIGHT,
                        )
                device.executeShellCommand("wm density 160")
                device.executeShellCommand(if (wide) "wm size 1200x860" else "wm size 412x960")
                setAnimatorScale(0f)
                ActivityScenario.launch(MainActivity::class.java).use {
                    node(By.text(fixture.sourceTitle))
                    assertAnimatorScale(0f)
                    try {
                        verify(api, fixture)
                    } catch (failure: Throwable) {
                        runCatching {
                            ScreenshotCapture.capture("v482-diagnostic-${UUID.randomUUID()}.png")
                        }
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
                animationSettings.forEach { (name, previous) ->
                    val command = if (previous.toFloatOrNull() != null) "put global $name $previous"
                    else "delete global $name"
                    device.executeShellCommand("settings $command")
                }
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

    private companion object {
        const val WaitMillis = 10_000L
        const val ArtworkWidth = 540
        const val ArtworkHeight = 820
        val ArtworkColor = Color.rgb(34, 93, 175)
    }
}
