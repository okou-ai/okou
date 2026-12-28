package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.OkouColorPalette as Palette
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.artifacts.ArtifactImageFiles
import android.graphics.Bitmap
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = BrowserTestApplication::class)
class BrowserSessionCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val defaultSessionUrl = "/browsers/$BROWSER_TEST_THREAD"

    private fun pngResponse(color: Color = Color.Red): MockResponse {
        val bitmap = Bitmap.createBitmap(intArrayOf(color.toArgb()), 1, 1, Bitmap.Config.ARGB_8888)
        val bytes = Buffer()
        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes.outputStream()))
        return MockResponse().setHeader("Content-Type", "image/png").setBody(bytes)
    }

    private fun withImageServer(
        dispatch: (RecordedRequest) -> MockResponse,
        block: (MockWebServer) -> Unit,
    ): Unit =
        MockWebServer().use { imageServer ->
            imageServer.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        dispatch(request)
                }
            imageServer.start()
            block(imageServer)
        }

    private fun withBrowserApi(onBrowser: () -> MockResponse, block: (BrowserHttpFixture) -> Unit) {
        val browserPath = "/api/chat-threads/$BROWSER_TEST_THREAD/browser"
        BrowserHttpFixture { request -> if (request.path == browserPath) onBrowser() else null }
            .use(block)
    }

    private fun withScreenshotFixture(
        dispatchImage: (RecordedRequest) -> MockResponse,
        onBrowser: (MockWebServer) -> MockResponse,
        block:
            (MockWebServer, BrowserHttpFixture, SignedTransferClient, ArtifactImageFiles) -> Unit,
    ): Unit =
        withImageServer(dispatchImage) { imageServer ->
            withBrowserApi({ onBrowser(imageServer) }) { api ->
                SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                    ArtifactImageFiles(::testImageContext, transfers).use { images ->
                        block(imageServer, api, transfers, images)
                    }
                }
            }
        }

    private fun card() = compose.onNodeWithTag("browser-session-card")

    private fun unmergedTag(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true)

    private fun awaitLatch(latch: CountDownLatch, message: String? = null) {
        if (message != null) compose.waitUntil(message, 5_000) { latch.count == 0L }
        else compose.waitUntil(5_000) { latch.count == 0L }
    }

    private fun reenterFromCreated(beforeResume: () -> Unit = {}) {
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        beforeResume()
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
    }

    private fun emitBrowserChange(changes: MutableSharedFlow<ChatChanges>) =
        assertTrue(changes.tryEmit(ChatChanges(browserSessionThreads = setOf(BROWSER_TEST_THREAD))))

    private fun assertOpenableStatus(status: String, expectedColor: Color) {
        assertStatusColor(status, expectedColor)
        card().performClick()
        assertOpenedBrowser()
    }

    private fun renderTimeActions(time: String, secure: Boolean = false): MutableList<String> {
        val picked = mutableListOf<String>()
        compose.setContent {
            OkouTheme(dark = false) {
                ConversationDateTimeActions(
                    date = null,
                    time = time,
                    enabled = true,
                    secure = secure,
                    clear = null,
                    pickDate = {},
                    pickTime = { picked += it },
                )
            }
        }
        return picked
    }

    private fun assertOpenedBrowser() =
        assertEquals(
            "${TrustedPlatformUrls.defaultWebOrigin}/browsers/$BROWSER_TEST_THREAD",
            shadowOf(compose.activity).nextStartedActivity.dataString,
        )

    private fun withBrowserCard(
        api: BrowserHttpFixture,
        dark: Boolean = false,
        changes: MutableSharedFlow<ChatChanges>? = null,
        images: ArtifactImageFiles? = null,
        release: CountDownLatch? = null,
        fontScale: Float? = null,
        platformScale: FloatState? = null,
        mounted: () -> Boolean = { true },
        content: @Composable (BrowserSessionModel) -> Unit = { model ->
            Box(Modifier.fillMaxWidth()) {
                if (mounted()) BrowserSessionCard(defaultSessionUrl, BROWSER_TEST_THREAD, model)
            }
        },
        body: () -> Unit,
    ) {
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        val model =
            BrowserSessionModel(
                api.sessions,
                { throw it },
                scope,
                images = images,
                allowLoopbackCleartext = true,
            )
        if (changes != null) scope.launch { changes.collect(model::onChatChanges) }
        try {
            releaseLatches(*listOfNotNull(release).toTypedArray()) {
                compose.setContent {
                    OkouTheme(dark = dark) {
                        val baseDensity = LocalDensity.current
                        CompositionLocalProvider(
                            LocalDensity provides
                                (fontScale?.let { Density(baseDensity.density, it) }
                                    ?: baseDensity),
                            LocalPlatformAnimationScale provides
                                (platformScale ?: LocalPlatformAnimationScale.current),
                        ) {
                            content(model)
                        }
                    }
                }
                body()
            }
        } finally {
            compose.runOnUiThread { job.cancel() }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w768dp-h720dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun pendingSummaryDoesNotBlockTheNativeFrameAndForegroundRefreshesIt() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reads = AtomicInteger()
        withBrowserApi({
            val first = reads.incrementAndGet() == 1
            if (first) {
                entered.signalAndAwait { assertTrue(release.await(10, TimeUnit.SECONDS)) }
            }
            browserSessionWire(name = if (first) "Old browser" else "Current browser")
                .toJsonResponse()
        }) { api ->
            withBrowserCard(api, release = release) {
                awaitLatch(entered)
                card().assertIsDisplayed()
                compose.onNodeWithText("Cloud Browser").assertIsDisplayed()
                reenterFromCreated { release.countDown() }
                val matcher = hasText("Current browser", substring = true)
                compose.waitUntilAtLeastOneExists(matcher, 5_000)
                val colors = resolvePalette(Palette.DEFAULT, false)
                assertStatusColor("Live · Open viewer · Current browser", colors.onSurfaceVariant)
                // Without a screenshot the card is its heading alone, at the media card's width.
                card().assertWidthIsEqualTo(480.dp).assertHeightIsAtLeast(48.dp)
                compose
                    .onAllNodesWithTag("browser-session-screenshot", useUnmergedTree = true)
                    .assertCountEquals(0)
                compose.onNodeWithText("Old browser", substring = true).assertDoesNotExist()
            }
        }
    }

    @Test
    fun missingSessionRetainsAKeyboardOpenableStoppedCard() = compose.withKeyboardInput {
        withBrowserApi({ MockResponse().setResponseCode(404) }) { api ->
            withBrowserCard(api, dark = true) {
                compose.waitUntilAtLeastOneExists(hasText("Stopped"), 5_000)
                assertStatusColor("Stopped", resolvePalette(Palette.DEFAULT, true).onSurfaceVariant)
                compose.onNodeWithText("Cloud Browser").assertIsDisplayed()
                card().performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
                card().assertIsFocused().performKeyInput { pressKey(Key.Enter) }
                assertOpenedBrowser()
            }
        }
    }

    @Test
    fun screenshotRejectsUnsafeUrlsAndReusesCacheAcrossForegroundAndSignatureRotation() {
        val recordedImages = CopyOnWriteArrayList<RecordedRequest>()
        val secondAttemptEntered = CountDownLatch(1)
        val secondResumeEntered = CountDownLatch(1)
        val secondResumeRelease = CountDownLatch(1)
        val secondAttempts = AtomicInteger(0)
        val currentShot = AtomicReference<String?>("http://cdn.example/insecure.png")
        val currentName = AtomicReference("Unsafe shot")
        withScreenshotFixture(
            dispatchImage = { request ->
                recordedImages.add(request)
                val secondAttempt =
                    if (request.path?.startsWith("/shot-2.png") == true) {
                        secondAttempts.incrementAndGet()
                    } else 0
                when (secondAttempt) {
                    1 -> {
                        secondAttemptEntered.countDown()
                        MockResponse().setResponseCode(503).setHeader("Retry-After", "60")
                    }
                    2 -> {
                        secondResumeEntered.countDown()
                        assertTrue(secondResumeRelease.await(10, TimeUnit.SECONDS))
                        pngResponse()
                    }
                    else -> pngResponse()
                }
            },
            onBrowser = {
                browserSessionWire(name = currentName.get(), screenshotUrl = currentShot.get())
                    .toJsonResponse()
            },
        ) { imageServer, api, transfers, images ->
            val signedFirst = imageServer.url("/shot-1.png?X-Amz-Signature=sig1").toString()
            val rotatedFirst = imageServer.url("/shot-1.png?X-Amz-Signature=sig2").toString()
            val signedSecond = imageServer.url("/shot-2.png?X-Amz-Signature=sig3").toString()
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 4)
            fun screenshotNodes() =
                compose.onAllNodesWithTag("browser-session-screenshot", useUnmergedTree = true)
            fun emitShot(name: String, url: String?) {
                currentName.set(name)
                currentShot.set(url)
                emitBrowserChange(changes)
                compose.waitUntilAtLeastOneExists(hasText(name, substring = true), 5_000)
            }
            val release = secondResumeRelease
            withBrowserCard(api, changes = changes, images = images, release = release) {
                compose.waitUntilAtLeastOneExists(hasText("Unsafe shot", substring = true), 5_000)
                screenshotNodes().assertCountEquals(0)
                assertEquals(0, recordedImages.size)
                emitShot("First shot", signedFirst)
                compose.waitUntil(5_000) { screenshotNodes().fetchSemanticsNodes().isNotEmpty() }
                assertNull(recordedImages.single().getHeader("Authorization"))
                assertNull(recordedImages[0].getHeader("Cookie"))
                currentName.set("Rotated shot")
                currentShot.set(rotatedFirst)
                reenterFromCreated()
                compose.waitUntilAtLeastOneExists(hasText("Rotated shot", substring = true), 5_000)
                unmergedTag("browser-session-screenshot").assertIsDisplayed()
                assertEquals(1, recordedImages.size)
                emitShot("Second shot", signedSecond)
                awaitLatch(secondAttemptEntered)
                // Canceling a transient screenshot retry must retain the prior bitmap.
                reenterFromCreated()
                awaitLatch(secondResumeEntered)
                unmergedTag("browser-session-screenshot").assertIsDisplayed()
                secondResumeRelease.countDown()
                compose.waitUntil(5_000) {
                    recordedImages.size == 3 && screenshotNodes().fetchSemanticsNodes().isNotEmpty()
                }
                assertEquals("/shot-2.png?X-Amz-Signature=sig3", recordedImages[2].path)
                emitShot("Cleared shot", null)
                screenshotNodes().assertCountEquals(0)
                // Closing workspace image/transfer owners during retirement must cancel cleanly.
                images.close()
                transfers.close()
                emitShot(
                    "Third shot",
                    imageServer.url("/shot-3.png?X-Amz-Signature=sig4").toString(),
                )
            }
        }
    }

    @Test
    fun refreshedScreenshotRecoversWhenTheOldSignatureIsRejectedLate() =
        refreshDuringDownload(originalSucceeds = false)

    @Test
    fun refreshedSignatureDoesNotRestartASuccessfulDownload() =
        refreshDuringDownload(originalSucceeds = true)

    private fun refreshDuringDownload(originalSucceeds: Boolean) {
        val original = LatchGate()
        val signature = AtomicReference("old")
        val downloads = CopyOnWriteArrayList<String?>()
        withScreenshotFixture(
            dispatchImage = { request ->
                val value = request.requestUrl?.queryParameter("X-Amz-Signature")
                downloads.add(value)
                if (value == "old") {
                    original.hold(10)
                    if (originalSucceeds) pngResponse() else httpStatusResponse(403)
                } else pngResponse()
            },
            onBrowser = { server ->
                val value = signature.get()
                val url = server.url("/shot.png?X-Amz-Signature=$value")
                browserSessionWire(
                        name = "Shot $value",
                        active = false,
                        screenshotUrl = url.toString(),
                    )
                    .toJsonResponse()
            },
        ) { _, api, _, images ->
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            withBrowserCard(api, changes = changes, images = images, release = original.release) {
                compose.waitUntil("Original summary and pending download", 5_000) {
                    compose.onNodeWithText("Shot old", substring = true).isDisplayed() &&
                        original.started.count == 0L
                }
                signature.set("new")
                emitBrowserChange(changes)
                compose.waitUntilAtLeastOneExists(hasText("Shot new", substring = true), 5_000)
                original.release.countDown()
                compose.waitUntil(5_000) { unmergedTag("browser-session-screenshot").isDisplayed() }
                assertEquals(
                    if (originalSucceeds) listOf("old") else listOf("old", "new"),
                    downloads,
                )
            }
        }
    }

    @Test
    fun rejectedScreenshotWaitsForADifferentSignatureWhenTheRefreshArrivesLater() {
        val rejected = "/shot.png?X-Amz-Signature=old"
        val renewed = "/shot.png?X-Amz-Signature=new"
        val shot = AtomicReference("Previous" to "/previous.png")
        val downloads = CopyOnWriteArrayList<String?>()
        withScreenshotFixture(
            dispatchImage = { request ->
                downloads.add(request.path)
                if (request.path == rejected) httpStatusResponse(403) else pngResponse()
            },
            onBrowser = { server ->
                val (name, path) = shot.get()
                browserSessionWire(name = name, screenshotUrl = server.url(path).toString())
                    .toJsonResponse()
            },
        ) { _, api, _, images ->
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            withBrowserCard(api, changes = changes, images = images) {
                fun refresh(name: String, path: String) {
                    shot.set(name to path)
                    emitBrowserChange(changes)
                    compose.waitUntilAtLeastOneExists(hasText(name, substring = true), 5_000)
                }
                val screenshot = unmergedTag("browser-session-screenshot")
                compose.waitUntil(5_000) { screenshot.isDisplayed() }
                refresh("Expired", rejected)
                // The previous picture disappears only once the replacement has failed.
                compose.waitUntil(5_000) { !screenshot.isDisplayed() }
                refresh("Unchanged", rejected)
                refresh("Renewed", renewed)
                compose.waitUntil(5_000) { screenshot.isDisplayed() }
                assertEquals(listOf("/previous.png", rejected, renewed), downloads)
            }
        }
    }

    @Test
    fun authorizationRequiredAndFirstReadFailureStayOpenableAndReportUnavailableBrowser() {
        val colors = resolvePalette(Palette.DEFAULT, false)
        val phase = AtomicInteger(0)
        val reads = AtomicInteger(0)
        withBrowserApi({
            reads.incrementAndGet()
            when (phase.get()) {
                0 ->
                    MockResponse()
                        .setResponseCode(403)
                        .setBody("""{"error":{"code":"FORBIDDEN","message":"Denied"}}""")
                else ->
                    MockResponse()
                        .setResponseCode(403)
                        .setBody(
                            """{"error":{"code":"BROWSER_AUTHORIZATION_REQUIRED","message":"Enable"}}""",
                        )
            }
        }) { api ->
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 4)
            val unavailableCount = AtomicInteger()
            val provideModel = mutableStateOf(false)
            val sessionUrl = mutableStateOf(defaultSessionUrl)
            withBrowserCard(
                api,
                changes = changes,
                content = { model ->
                    CompositionLocalProvider(
                        LocalConversationBrowserUnavailable provides
                            {
                                unavailableCount.incrementAndGet()
                            },
                    ) {
                        BrowserSessionCard(
                            sessionUrl.value,
                            BROWSER_TEST_THREAD,
                            model.takeIf { provideModel.value },
                        )
                    }
                },
            ) {
                compose.onNodeWithText("Cloud Browser").assertIsDisplayed()
                assertOpenableStatus("Couldn’t load browser details.", colors.onSurfaceVariant)
                compose.runOnIdle { provideModel.value = true }
                compose.waitForIdle()
                compose.waitUntil(5_000) {
                    reads.get() >= 1 &&
                        compose
                            .onAllNodes(hasText("Couldn’t load browser details."))
                            .fetchSemanticsNodes()
                            .isNotEmpty()
                }
                compose.onNodeWithText("Cloud Browser").assertIsDisplayed()
                assertOpenableStatus("Couldn’t load browser details.", colors.onSurfaceVariant)
                phase.set(1)
                emitBrowserChange(changes)
                compose.waitUntilAtLeastOneExists(hasText("Authorization required"), 5_000)
                assertOpenableStatus("Authorization required", colors.onSurfaceVariant)
                // If the link cannot be resolved/opened, notify the conversation Snackbar host.
                compose.runOnIdle {
                    sessionUrl.value = "https://untrusted.example/browsers/$BROWSER_TEST_THREAD"
                }
                card().performClick()
                assertEquals(1, unavailableCount.get())
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w768dp-h720dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun replacementScreenshotFadesInOnceOnTheMountedCard() {
        val shot = AtomicReference("First" to "/first.png")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        withScreenshotFixture(
            dispatchImage = { request ->
                if (request.requestUrl?.encodedPath == "/second.png") {
                    entered.signalAndAwait { assertTrue(release.await(10, TimeUnit.SECONDS)) }
                    pngResponse(Color.Black)
                } else pngResponse(Color.Red)
            },
            onBrowser = { server ->
                val (name, path) = shot.get()
                browserSessionWire(name = name, screenshotUrl = server.url(path).toString())
                    .toJsonResponse()
            },
        ) { _, api, _, images ->
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            withBrowserCard(
                api,
                changes = changes,
                images = images,
                release = release,
                platformScale = mutableFloatStateOf(1f),
            ) {
                val screenshot = unmergedTag("browser-session-screenshot")
                fun center(): Color {
                    val pixels = screenshot.captureToImage().toPixelMap()
                    return pixels[pixels.width / 2, pixels.height / 2]
                }
                compose.waitUntil(5_000) { screenshot.isDisplayed() }
                val bounds = screenshot.getUnclippedBoundsInRoot()
                assertEquals(Color.Red, center())
                shot.set("Second" to "/second.png?X-Amz-Signature=sig1")
                emitBrowserChange(changes)
                compose.waitUntil("Second summary and pending screenshot download", 5_000) {
                    compose.onNodeWithText("Second", substring = true).isDisplayed() &&
                        entered.count == 0L
                }
                assertEquals(Color.Red, center())

                compose.runWithManualClock {
                    release.countDown()
                    compose.waitUntil("Replacement screenshot", 5_000) {
                        compose.mainClock.advanceTimeByFrame()
                        center() != Color.Red
                    }
                    val start = center()
                    compose.mainClock.advanceTimeBy(75)
                    val middle = center()
                    assertTrue(
                        "Expected a fade from $start toward black, got $middle",
                        middle.red > 0f && middle.red < start.red,
                    )
                    assertEquals(bounds, screenshot.getUnclippedBoundsInRoot())
                    compose.mainClock.advanceTimeBy(100)
                    assertEquals(Color.Black, center())

                    shot.set("Refreshed" to "/second.png?X-Amz-Signature=sig2")
                    emitBrowserChange(changes)
                    compose.waitUntil("Refreshed summary", 5_000) {
                        compose.mainClock.advanceTimeByFrame()
                        compose.onNodeWithText("Refreshed", substring = true).isDisplayed()
                    }
                    assertEquals(Color.Black, center())
                }
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w768dp-h720dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun screenshotSnapsOnReducedMotionAndCacheHit() {
        val recordedImages = CopyOnWriteArrayList<RecordedRequest>()
        val downloadEntered = CountDownLatch(1)
        val releaseDownload = CountDownLatch(1)
        withScreenshotFixture(
            dispatchImage = { request ->
                recordedImages.add(request)
                downloadEntered.countDown()
                assertTrue(releaseDownload.await(10, TimeUnit.SECONDS))
                pngResponse()
            },
            onBrowser = { imageServer ->
                val signedShot = imageServer.url("/snap-shot.png?X-Amz-Signature=sig1").toString()
                browserSessionWire(screenshotUrl = signedShot).toJsonResponse()
            },
        ) { _, api, _, images ->
            val platformScale = mutableFloatStateOf(0f)
            val screenshotMatcher = hasTestTag("browser-session-screenshot")
            fun assertFrameOneSnap(message: String, trigger: () -> Unit) =
                compose.runWithManualClock {
                    trigger()
                    compose.waitUntil(5_000) {
                        compose.mainClock.advanceTimeByFrame()
                        compose
                            .onAllNodes(screenshotMatcher, useUnmergedTree = true)
                            .fetchSemanticsNodes()
                            .isNotEmpty()
                    }
                    val firstFrame = card().captureToImage().toPixelMap().buffer.copyOf()
                    compose.mainClock.advanceTimeBy(300)
                    compose.waitForIdle()
                    val settledFrame = card().captureToImage().toPixelMap().buffer
                    assertTrue(message, firstFrame.contentEquals(settledFrame))
                }
            // Reduced motion snaps even when newly downloaded from the network.
            withBrowserCard(
                api,
                images = images,
                release = releaseDownload,
                platformScale = platformScale,
            ) {
                compose.waitUntilAtLeastOneExists(hasText("Live", substring = true), 5_000)
                val description = "Expected screenshot download; recorded=${recordedImages.size}"
                awaitLatch(downloadEntered, description)
                assertFrameOneSnap(
                    "Expected reduced-motion screenshot to snap to full opacity on frame 1",
                ) {
                    releaseDownload.countDown()
                }
            }
            // Disk cache hit snaps on frame 1 even with normal platform motion scale.
            compose.activityRule.scenario.recreate()
            platformScale.floatValue = 1f
            val mounted = mutableStateOf(false)
            withBrowserCard(
                api,
                images = images,
                platformScale = platformScale,
                mounted = { mounted.value },
            ) {
                val reason = "Expected cached screenshot to snap to full opacity on frame 1"
                assertFrameOneSnap(reason) { compose.runOnUiThread { mounted.value = true } }
                assertEquals(1, recordedImages.size)
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp-mdpi")
    fun timePickerUsesOkouConfirmationDialogWithSecureFlagAndEmitsCanonicalTime() {
        val picked = renderTimeActions(time = "09:30", secure = true)
        compose.onNodeWithText("Choose time").performClick()
        compose.onNode(isDialog()).assertIsDisplayed()
        assertTrue(compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty())
        compose.runOnIdle {
            val dialog = checkNotNull(ShadowDialog.getLatestDialog())
            assertTrue(
                checkNotNull(dialog.window).attributes.flags and
                    WindowManager.LayoutParams.FLAG_SECURE != 0,
            )
        }
        compose.onNodeWithText("Select").assertHeightIsAtLeast(48.dp)
        compose.onNodeWithText("Cancel").assertHeightIsAtLeast(48.dp).performClick()
        compose.runOnIdle { assertTrue(picked.isEmpty()) }
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithText("Choose time").performClick()
        compose.onNode(isDialog()).assertIsDisplayed()
        compose.onNodeWithText("Select").performClick()
        compose.runOnIdle { assertEquals(listOf("09:30"), picked) }
        compose.onNode(isDialog()).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h480dp-mdpi")
    fun narrowWindowTimePickerFallsBackToTimeInputAndConfirms() {
        val picked = renderTimeActions(time = "08:15")
        compose.onNodeWithText("Choose time").performClick()
        compose.onNode(isDialog()).assertIsDisplayed()
        assertTrue(compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty())
        compose.onNodeWithText("Select").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf("08:15"), picked) }
        compose.onNode(isDialog()).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp-mdpi")
    fun datetimeLocalPickerPreservesSpaceSeparatedPartsAndNormalizesToT() {
        val field =
            browserInputField(
                "when",
                BrowserUserActionFieldKind.DATE_TIME,
                BrowserUserActionInputType.DATETIME_LOCAL,
            )
        val state = TextFieldState("2026-03-01 10:15")
        val picked = mutableListOf<String>()
        compose.setContent {
            OkouTheme(dark = false) {
                BrowserDateTimeActions(field, state, enabled = true, secure = false) {
                    picked += it
                }
            }
        }
        compose.onNodeWithText("Choose date").performClick()
        compose.onNodeWithText("Select").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals("2026-03-01T10:15", state.text.toString()) }
        compose.onNode(isDialog()).assertDoesNotExist()

        compose.runOnIdle { state.setTextAndPlaceCursorAtEnd("2026-03-02 11:45") }
        compose.onNodeWithText("Choose time").performClick()
        compose.onNodeWithText("Select").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals("2026-03-02T11:45", state.text.toString()) }
        compose.onNode(isDialog()).assertDoesNotExist()

        compose.runOnIdle { state.setTextAndPlaceCursorAtEnd("2026-03-01 bad") }
        compose.onNodeWithText("Choose date").performClick()
        compose.onNodeWithText("Select").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals("2026-03-01T", state.text.toString())
            assertEquals(listOf("2026-03-01T10:15", "2026-03-02T11:45", "2026-03-01T"), picked)
        }
        compose.onNode(isDialog()).assertDoesNotExist()
    }

    private fun assertStatusColor(label: String, expected: Color) {
        compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
        compose.assertStatusColor(label, expected)
    }

    @Test
    @Config(qualifiers = "en-rUS-w768dp-h720dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun cardHeightStaysStableAtDoubleFontScaleBetweenLoadingAndLoadedStatus() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        withBrowserApi({
            entered.signalAndAwait { assertTrue(release.await(10, TimeUnit.SECONDS)) }
            browserSessionWire(name = "Cloud Browser").toJsonResponse()
        }) { api ->
            withBrowserCard(api, release = release, fontScale = 2f) {
                awaitLatch(entered)
                compose.waitUntilAtLeastOneExists(hasText("Loading browser details…"), 5_000)
                val loadingHeight = card().getUnclippedBoundsInRoot().height
                release.countDown()
                compose.waitUntilAtLeastOneExists(hasText("Live", substring = true), 5_000)
                assertEquals(loadingHeight, card().getUnclippedBoundsInRoot().height)
            }
        }
    }

    @Test
    fun accessLossClearsLoadedSummaryAndScreenshotAndStopsQueuedResync() {
        val secondReadEntered = CountDownLatch(1)
        val releaseSecondRead = CountDownLatch(1)
        val reads = AtomicInteger(0)
        withScreenshotFixture(
            dispatchImage = { pngResponse() },
            onBrowser = { imageServer ->
                when (reads.incrementAndGet()) {
                    1 -> {
                        val shot = imageServer.url("/shot.png?X-Amz-Signature=sig1").toString()
                        browserSessionWire(name = "Access", screenshotUrl = shot).toJsonResponse()
                    }
                    else -> {
                        secondReadEntered.signalAndAwait {
                            assertTrue(releaseSecondRead.await(10, TimeUnit.SECONDS))
                        }
                        MockResponse()
                            .setResponseCode(403)
                            .setBody("""{"error":{"code":"FORBIDDEN","message":"Denied"}}""")
                    }
                }
            },
        ) { _, api, _, images ->
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 4)
            fun screenshotNodes() =
                compose.onAllNodesWithTag("browser-session-screenshot", useUnmergedTree = true)
            withBrowserCard(api, changes = changes, images = images, release = releaseSecondRead) {
                compose.waitUntilAtLeastOneExists(hasText("Access", substring = true), 5_000)
                compose.waitUntil(5_000) { screenshotNodes().fetchSemanticsNodes().isNotEmpty() }

                emitBrowserChange(changes)
                awaitLatch(secondReadEntered)
                assertTrue(changes.tryEmit(ChatChanges(resync = true)))
                compose.waitForIdle()
                releaseSecondRead.countDown()

                compose.waitUntilAtLeastOneExists(hasText("Couldn’t load browser details."), 5_000)
                compose.waitForIdle()
                compose.onNodeWithText("Access", substring = true).assertDoesNotExist()
                screenshotNodes().assertCountEquals(0)
                assertEquals(2, reads.get())
            }
        }
    }
}
