package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.OkouColorPalette as Palette
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.httpError
import ai.okou.android.artifacts.ArtifactImageFiles
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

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
    @OptIn(ExperimentalCoroutinesApi::class)
    fun removingAPausedPreviewReleasesTheOverdueRetry() {
        val clock = TestCoroutineScheduler()
        val attempts = mutableListOf<Long>()
        val service =
            object : BrowserSessionService {
                override suspend fun read(threadId: String): BrowserSessionSummary {
                    attempts += clock.currentTime
                    throw httpError(429, retryAfter = 9)
                }
            }
        withFixtureScope(StandardTestDispatcher(clock)) { scope ->
            val model = BrowserSessionModel(service, { throw it }, scope)
            var mounted by mutableStateOf(true)
            lateinit var owner: TestLifecycleOwner
            compose.setContent {
                owner = remember { TestLifecycleOwner(Lifecycle.State.RESUMED) }
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    OkouTheme {
                        if (mounted)
                            BrowserSessionCard(defaultSessionUrl, BROWSER_TEST_THREAD, model)
                    }
                }
            }
            card().assertIsDisplayed()
            compose.runOnIdle {
                clock.runCurrent()
                owner.currentState = Lifecycle.State.STARTED
                clock.advanceTimeBy(11_000)
                assertEquals(listOf(0L), attempts)
                assertTrue(scope.coroutineContext.job.children.any())
                mounted = false
            }
            card().assertDoesNotExist()
            compose.runOnUiThread {
                clock.runCurrent()
                assertTrue(model.state.value.isEmpty())
                assertTrue(scope.coroutineContext.job.children.none())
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
            withBrowserCard(
                api,
                changes = changes,
                images = images,
                release = release,
                fontScale = 1.6f,
                content = { model ->
                    Column(Modifier.width(320.dp)) {
                        BrowserSessionCard(defaultSessionUrl, BROWSER_TEST_THREAD, model)
                        Spacer(Modifier.size(8.dp).testTag("after-preview"))
                    }
                },
            ) {
                compose.waitUntilAtLeastOneExists(hasText("Unsafe shot", substring = true), 5_000)
                screenshotNodes().assertCountEquals(0)
                assertEquals(0, recordedImages.size)
                val next = compose.onNodeWithTag("after-preview")
                val position = next.getUnclippedBoundsInRoot().top
                val height = card().getUnclippedBoundsInRoot().height
                emitShot("First shot", signedFirst)
                compose.waitUntil(5_000) { screenshotNodes().fetchSemanticsNodes().isNotEmpty() }
                assertEquals(height, card().getUnclippedBoundsInRoot().height)
                assertEquals(position, next.getUnclippedBoundsInRoot().top)
                compose.onNodeWithText("No screenshot yet").assertDoesNotExist()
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
                compose.onNodeWithText("No screenshot yet").assertIsDisplayed()
                screenshotNodes().assertCountEquals(0)
                assertEquals(height, card().getUnclippedBoundsInRoot().height)
                assertEquals(position, next.getUnclippedBoundsInRoot().top)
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

    private fun assertStatusColor(label: String, expected: Color) {
        compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
        compose.assertStatusColor(label, expected)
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
