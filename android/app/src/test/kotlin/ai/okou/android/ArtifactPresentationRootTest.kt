package ai.okou.android

import ai.okou.android.CatalogStart.*
import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import ai.okou.android.designsystem.foundations.*
import android.content.Intent
import android.graphics.Color
import android.os.*
import android.view.*
import android.webkit.*
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import java.io.*
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlin.math.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

internal class ArtifactPresentationRootTest : ArtifactCatalogRootTestFixture() {
    private fun assertActionsEnabled(vararg labels: String) {
        browserAction().assertIsEnabled()
        openArtifactActions()
        labels.forEach { text(it).assertIsEnabled() }
        closeArtifactActions()
    }

    private fun assertSurfaceFillsPreviewBelowToolbar() =
        surfaceBounds().also { surfaceBounds ->
            val toolbarBounds = tag("artifact_image_toolbar").bounds()
            val previewBounds = tag("artifact_preview").bounds()
            assertEquals(previewBounds.left, surfaceBounds.left)
            assertEquals(previewBounds.right, surfaceBounds.right)
            assertEquals(toolbarBounds.bottom, surfaceBounds.top)
            assertEquals(previewBounds.bottom, surfaceBounds.bottom)
        }

    @Test
    fun presentationRefreshShowsFeedbackOnlyWhileTheDocumentIsUsable() {
        val failRefresh = AtomicBoolean()
        val fixture = installFixture {
            failPath("/api/artifacts/catalog/${slides.id}", 503, "0", failRefresh)
        }
        openPresentation(fixture)
        val view = commitWebsite(finish = false)
        failRefresh.set(true)
        resumeArtifactRoute()
        awaitPreviewRefreshFailure(fixture.slides.id)
        val refresh = "Couldn’t load preview"
        text(refresh).assertIsDisplayed()
        assertTrue(websiteView() === view)
        failWebsiteDocument(view, 404)
        awaitText("Source unavailable")
        text(refresh).assertDoesNotExist()
    }

    /** Without a grant there is no address to open in a browser. */
    private fun assertOnlySourceAction() {
        browserAction().assertDoesNotExist()
        openArtifactActions()
        text("View source conversation").assertIsEnabled()
        text("Open in browser").assertDoesNotExist()
        closeArtifactActions()
    }

    @Test
    fun missingPresentationGrantKeepsTheFrameAndSourceAcrossForegrounding() {
        val fixture = installFixture { failPath("/api/host/sites/fixture/preview", 404) }
        openFilteredItem(fixture, "Presentations", fixture.slides.title)
        awaitText("Source unavailable")
        val frameBounds = surfaceBounds()
        assertOnlySourceAction()
        resumeArtifactRoute()
        awaitText("Source unavailable")
        assertMissing("Couldn’t load preview")
        assertOnlySourceAction()
        assertEquals(frameBounds, surfaceBounds())
    }

    @Test
    fun missingPresentationDocumentRecoversWhenForegroundRefreshReturnsTheSameUrl() {
        val fixture = installFixture()
        val document = app.fixture.server.url("/artifact-bytes/site").toString()
        val grants = AtomicInteger()
        val releaseRefresh = CountDownLatch(1)
        interceptPath("/api/host/sites/fixture/preview") { _, _ ->
            if (grants.incrementAndGet() > 1) releaseRefresh.waitOrFail()
            """{"url":"$document","expiresAt":null}""".toJsonResponse()
        }
        releaseLatches(releaseRefresh) {
            openPresentation(fixture)
            val view = checkNotNull(websiteView())
            assertEquals(document, loadedWebsiteUrl())
            val frameBounds = surfaceBounds()
            failWebsiteDocument(view, 404)
            awaitText("Source unavailable")
            advanceAndExpect(6_000) { assertNull(websiteView()) }
            assertEquals(1, grants.get())
            assertActionsEnabled()
            resumeArtifactRoute()
            waitMainIdle { grants.get() == 2 }
            assertDisplayed("Source unavailable")
            assertNull(websiteView())
            releaseRefresh.countDown()
            compose.waitUntil(10_000) { loadedWebsiteUrl() == document }
            assertMissing("Source unavailable")
            assertActionsEnabled()
            assertEquals(frameBounds, surfaceBounds())
            val recovered = commitWebsite(scrollToY = 48)
            val preview = artifactModel.observePreview(fixture.slides.id)
            val content = preview.value?.content
            resumeArtifactRoute()
            waitMainIdle { grants.get() == 3 && preview.value?.content !== content }
            assertTrue(websiteView() === recovered)
            compose.runOnIdle { assertEquals(48, recovered.scrollY) }
        }
    }

    @Test
    fun presentationDocumentDenialKeepsTheFrameAndSourceAction() {
        openPresentation(installFixture())
        val view = checkNotNull(websiteView())
        val frameBounds = surfaceBounds()
        failWebsiteDocument(view, 403)
        awaitText("You don’t have access to this artifact")
        assertNull(websiteView())
        assertActionsEnabled("View source conversation")
        assertEquals(frameBounds, surfaceBounds())
    }

    @Test
    fun presentationGrantAndInitialDocumentShareTheRetryBudget() {
        val fixture = installFixture()
        val grantAttempts = AtomicInteger()
        interceptPath("/api/host/sites/fixture/preview") { request, respond ->
            if (grantAttempts.incrementAndGet() == 1) httpStatusResponse(503, "0")
            else respond(request)
        }
        openPresentation(fixture)
        val first = checkNotNull(websiteView())
        val originalBounds = surfaceBounds()
        val retry = manualClockResult {
            failWebsiteDocument(first, retryAfter = "1")
            advance(750)
            val waiting = websiteView()
            assertTrue(waiting == null || waiting === first)
            compose.mainClock.advanceTimeUntil(1_250) {
                websiteView()?.let { it !== first } == true
            }
            checkNotNull(websiteView())
        }
        assertEquals(fixture.requestedSiteGrants.single(), loadedWebsiteUrl())
        assertEquals(originalBounds, surfaceBounds())
        failWebsiteDocument(retry)
        awaitText("Couldn’t load preview")
        advanceAndExpect(6_000) { assertNull(websiteView()) }
        assertEquals(2, grantAttempts.get())
        assertEquals(originalBounds, surfaceBounds())
        assertActionsEnabled("View source conversation")
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun presentationFrameStaysBlankWhenAnEarlyGrantIsStillLoadingItsDocument() {
        val fixture = installAndOpen(HUB, awaitItem = { it.slides.title })
        manualClock {
            text(fixture.slides.title).performClick()
            advanceFrame()
            waitMainIdle {
                artifactModel.observePreview(fixture.slides.id).value?.content is
                    ArtifactContent.HostedWeb
            }
            advanceFrame()
            checkNotNull(websiteView())
            advance(176)
            val loading = tag("artifact_preview_loading")
            loading.assertDoesNotExist()
            val preview = tag("artifact_preview")
            val frame = surfaceBounds()
            val viewport = preview.bounds()
            assertEquals(viewport.left, frame.left)
            assertEquals(viewport.right, frame.right)
            assertEquals(viewport.bottom, frame.bottom)
            val theme = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            fun centerPixel(target: DpRect, origin: DpRect) =
                with(compose.density) {
                    val x = ((target.left + target.right) / 2 - origin.left).roundToPx()
                    val y = ((target.top + target.bottom) / 2 - origin.top).roundToPx()
                    preview.pixels()[x, y]
                }
            assertEquals(theme.surface, centerPixel(frame, viewport))
            advanceAndExpect(320) { loading.assertIsDisplayed() }
            val settledFrame = surfaceBounds()
            val settledViewport = preview.bounds()
            val settledLoading = loading.bounds()
            assertEquals(frame.width, settledFrame.width)
            assertEquals(frame.height, settledFrame.height)
            assertEquals(frame.left - viewport.left, settledFrame.left - settledViewport.left)
            assertEquals(frame.top - viewport.top, settledFrame.top - settledViewport.top)
            val base = theme.surfaceContainerHigh
            val peak = lerp(base, theme.surface, OkouMotion.shimmerStrength)
            val baseArgb = base.toArgb()
            val peakArgb = peak.toArgb()
            fun inShimmerRange(argb: Int): Boolean {
                fun channel(actual: Int, low: Int, high: Int) =
                    actual in minOf(low, high)..(maxOf(low, high) + 1)
                return channel(Color.red(argb), Color.red(baseArgb), Color.red(peakArgb)) &&
                    channel(Color.green(argb), Color.green(baseArgb), Color.green(peakArgb)) &&
                    channel(Color.blue(argb), Color.blue(baseArgb), Color.blue(peakArgb))
            }
            val samples =
                List(8) { step ->
                    if (step > 0) {
                        advance(OkouMotion.shimmerMillis / 8L)
                        loading.assertIsDisplayed()
                        assertEquals(settledFrame, surfaceBounds())
                        assertEquals(settledViewport, preview.bounds())
                        assertEquals(settledLoading, loading.bounds())
                    }
                    centerPixel(settledLoading, settledViewport).also { pixel ->
                        assertNotEquals(theme.surface, pixel)
                        val argb = pixel.toArgb()
                        assertEquals(0xFF, Color.alpha(argb))
                        val diagnostic = "Unexpected loading shade $pixel ($base..$peak)"
                        assertTrue(diagnostic, inShimmerRange(argb))
                    }
                }
            assertTrue("Expected unlit $base across shimmer cycle: $samples", base in samples)
        }
    }

    @Test
    fun presentationKeepsLoadingAcrossTheGrantAndStopsRetryingAfterTheFirstDocumentIsVisible() {
        val releaseGrant = CountDownLatch(1)
        val fixture =
            installAndOpen(HUB, filter = "Presentations", awaitItem = { it.slides.title }) {
                beforeSitePreview = { releaseGrant.waitOrFail() }
            }
        val placeholder = tag("artifact_preview_loading")
        val actionsControl = toolbarMore()
        val view =
            manualClockResult(releaseGrant) {
                text(fixture.slides.title).performClick()
                advance(160)
                placeholder.assertDoesNotExist()
                advance(320)
                placeholder.assertIsDisplayed()
                compose.waitUntil(10_000) {
                    advanceFrame()
                    hasAny(actionsControl)
                }
                val bounds = surfaceBounds()
                assertNull(websiteView())
                releaseGrant.countDown()
                compose.waitUntil(10_000) {
                    advanceFrame()
                    loadedWebsiteUrl() != null
                }
                val web = checkNotNull(websiteView())
                placeholder.assertIsDisplayed()
                assertEquals(bounds, surfaceBounds())
                compose.runOnIdle {
                    assertEquals(0f, web.alpha, 0f)
                    val url = checkNotNull(shadowOf(web).lastLoadedUrl)
                    web.webViewClient.onPageCommitVisible(web, url)
                    web.scrollTo(0, 48)
                    web.webViewClient.onPageFinished(web, url)
                    assertEquals(1f, web.alpha, 0f)
                    assertEquals(48, web.scrollY)
                    web.scrollTo(0, 72)
                    web.webViewClient.onPageFinished(web, url)
                    assertEquals(72, web.scrollY)
                }
                compose.mainClock.autoAdvance = true
                waitGone(hasTestTag("artifact_preview_loading"), 5_000)
                assertEquals(bounds, surfaceBounds())
                web
            }
        val bounds = surfaceBounds()
        failWebsiteDocument(view)
        awaitText("Couldn’t load preview")
        assertEquals(bounds, surfaceBounds())
        assertActionsEnabled("View source conversation")
        advanceAndExpect(6_000) { assertNull(websiteView()) }
        assertEquals(1, fixture.requestedSiteGrants.size)
    }

    @Test
    @KeyboardInput
    fun presentationRefreshKeepsItsFrameAndSourceWhileCheckingAccess() {
        val releaseGrant = CountDownLatch(1)
        releaseLatches(releaseGrant) {
            val fixture =
                installAndOpen(HUB, filter = "Presentations", clickItem = { it.slides.title })
            val actionsControl = toolbarMore()
            waitExists(actionsControl)
            waitMainIdle {
                val grant = fixture.requestedSiteGrants.firstOrNull()
                grant != null && loadedWebsiteUrl() == grant
            }
            val actions = node(actionsControl)
            val actionsBounds = actions.bounds()
            val surfaceBounds = assertSurfaceFillsPreviewBelowToolbar()
            val initialUrl = checkNotNull(loadedWebsiteUrl())
            commitWebsite(finish = false, scrollToY = 48)
            actions.focus().assertIsFocused()
            fixture.beforeSitePreview = { releaseGrant.await() }
            val model = artifactModel
            compose.runOnIdle {
                model.setActive(false)
                model.setActive(true)
            }
            // Let the detail response reach the main owner before the grant request begins.
            waitMainIdle { fixture.requestedSiteGrants.size == 2 }
            assertEquals(initialUrl, loadedWebsiteUrl())
            assertEquals(surfaceBounds, surfaceBounds())
            assertEquals(actionsBounds, actions.assertIsFocused().bounds())
            releaseGrant.countDown()
            compose.waitUntil(10_000) { loadedWebsiteUrl() == fixture.requestedSiteGrants.last() }
            commitWebsite(expectedScrollY = 48)
            assertEquals(surfaceBounds, surfaceBounds())
            assertEquals(actionsBounds, actions.assertIsFocused().bounds())
            assertActionsEnabled("View source conversation")
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w720dp-h360dp")
    fun presentationPreviewKeepsTheReadingPositionInAShortWindow() {
        installAndOpen(HUB, filter = "Presentations", clickItem = { it.slides.title })
        awaitUrl(::loadedWebsiteUrl)
        val initialBounds = assertSurfaceFillsPreviewBelowToolbar()
        val initialView = commitWebsite(scrollToY = 48, expectedScrollY = 48)
        failWebsiteDocument(initialView, 404)
        awaitText("Source unavailable")
        assertEquals(initialBounds, surfaceBounds())
        resumeArtifactRoute()
        awaitUrl(::loadedWebsiteUrl)
        commitWebsite(expectedScrollY = 48)
        assertEquals(initialBounds, surfaceBounds())
    }

    private fun openSite(
        cover: ByteArray? = null,
        title: String? = null,
        coverless: Boolean = false,
    ) =
        ArtifactApiFixture(
                app.fixture,
                websiteCover = cover,
                siteTitle = title,
                includeCoverlessSite = coverless,
            )
            .apply { install() }
            .also(::openWebsite)

    @Test
    @KeyboardInput
    fun browserReturnKeepsManualFocusWhenWebsiteAccessIsLost() {
        val release = CountDownLatch(1)
        releaseLatches(release) {
            val fixture = openSite(coverless = true)
            val browser = browserAction()
            browser.clickAndExpect { assertExternalBrowserLaunched() }
            failPath("/api/artifacts/catalog/${fixture.site.id}", 403, latch = release)
            resumeArtifactRoute()
            browser.assertIsFocused()
            val back = desc("Back to artifacts").focus().assertIsFocused()
            release.signalAndAwait { waitGone(hasContentDescription("Open in browser")) }
            awaitText("You don’t have access to this artifact")
            tag("artifact_preview_title").assertTextContains(fixture.site.title)
            back.assertIsFocused()
        }
    }

    @Test
    @KeyboardInput
    fun browserReturnKeepsLinkedWebsiteFocusUntilAccessIsLost() {
        val recheckStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        releaseLatches(release) {
            val fixture = ArtifactApiFixture(app.fixture, websiteCover = testPngBytes(240, 320))
            openLinkedWebsite(fixture)
            val view = commitWebsite()
            val browser = browserAction()
            browser.performClick()
            assertExternalBrowserLaunched("https://fixture.okou.app/")
            failPath("/api/host/sites/fixture/preview", 404, latch = release) {
                recheckStarted.countDown()
            }
            resumeArtifactRoute()
            awaitLatch(recheckStarted, "site recheck started")
            browser.assertIsFocused()
            assertTrue(websiteView() === view)
            release.signalAndAwait { awaitText("Source unavailable") }
            assertMissing(browser)
            assertNull(websiteView())
            tag("artifact_preview_title").assertIsDisplayed()
            desc("Back").focus().assertIsFocused()
        }
    }

    @Test
    fun linkedWebsiteLoadsInWebViewAndKeepsItsActionWhenNoBrowserIsAvailable() {
        val fixture = ArtifactApiFixture(app.fixture)
        openLinkedWebsite(fixture)
        assertNotNull(websiteView())
        assertTrue(fixture.requestedSiteCovers.isEmpty())
        val application = shadowOf(compose.activity.application)
        compose.runOnIdle { application.checkActivities(true) }
        try {
            val browser = browserAction()
            browser.performClick()
            node(hasText("Couldn’t open a browser.") and inTag("artifact_action_feedback"))
                .assertIsDisplayed()
            tag("artifact_preview_title").assertIsDisplayed()
            browser.assertIsEnabled()
        } finally {
            compose.runOnIdle { application.checkActivities(false) }
        }
    }

    private fun openLinkedWebsite(fixture: ArtifactApiFixture) {
        fixture.install()
        app.fixture.historyReply = "[${fixture.site.title}](https://fixture.okou.app/)"
        startChat(fixture)
        clickAfter(fixture.site.title)
        awaitUrl(::loadedWebsiteUrl)
        waitDesc("Open in browser")
    }

    private fun assertExternalBrowserLaunched(expectedUrl: String? = null) {
        val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, launch.action)
        assertTrue(launch.hasExtra(CustomTabsIntent.EXTRA_SESSION))
        if (expectedUrl != null) assertEquals(expectedUrl, launch.dataString)
    }

    @Test
    fun chatResourceSourceReturnsToTheSameWebsiteReadingPosition() {
        val fixture = ArtifactApiFixture(app.fixture)
        installAndOpen(RESOURCES, fixture, clickItem = { it.site.title })
        awaitUrl(::loadedWebsiteUrl)
        commitWebsite(scrollToY = 48, expectedScrollY = 48)
        openSource()
        tag("conversation").assertIsDisplayed()
        backToPreview()
        awaitPreview(fixture.site.title)
        awaitUrl(::loadedWebsiteUrl)
        commitWebsite(expectedScrollY = 48)
        tag("artifact_preview_title").assertTextEquals(fixture.site.title)
    }

    @Test
    @KeyboardInput
    fun websiteDeniedOnSourceReturnKeepsKeyboardPagingAvailable() {
        val fixture = openSite(coverless = true)
        openSource()
        val back = desc("Back to artifact preview").assertIsDisplayed()
        failPath("/api/artifacts/catalog/${fixture.site.id}", 403)
        back.clickAndExpect { awaitText("You don’t have access to this artifact") }
        browserAction().assertDoesNotExist()
        assertMissing("Open in browser")
        desc(fixture.site.title).assertIsFocused()
        tag("image_viewer_pager").press(Key.DirectionRight)
        awaitMatch(hasContentDescription(fixture.coverlessSite.title), 8_000).assertIsFocused()
    }

    @Test
    @KeyboardInput
    fun hiddenSourceKeepsTheAuthorizedWebsiteAndKeyboardPagingAvailable() {
        val fixture = openSite(coverless = true)
        val remote = app.fixture.rowEventTail()
        fun setSourceHidden(sequence: Long, hidden: Boolean) {
            val id = UUID.randomUUID().toString()
            remote.add(
                sequence to
                    chatEventWire(
                        id,
                        sequence,
                        kind = "sort_touched",
                        extra = ",\"hidden\":$hidden",
                    ),
            )
            compose.runOnIdle { ready.chats.refresh() }
        }
        openSource()
        desc("Back to artifact preview").assertIsDisplayed()
        setSourceHidden(24, true)
        waitDesc("Open in browser")
        node(toolbarMore()).assertIsFocused()
        val viewport = desc(fixture.site.title)
        openArtifactActions()
        awaitText("Details")
        val source = hasText("View source conversation")
        node(source).assertDoesNotExist()
        closeArtifactActions()
        val browser = browserAction()
        browser.focus()
        setSourceHidden(25, false)
        awaitSource()
        setSourceHidden(26, true)
        openArtifactActions()
        waitGone(source, 8_000)
        closeArtifactActions()
        browser.assertIsDisplayed()
        viewport.focus()
        tag("image_viewer_pager").press(Key.DirectionRight)
        waitDesc(fixture.coverlessSite.title, 8_000)
    }

    @Test
    fun websitePreviewFillsViewportAndOpensTheCanonicalAddressExternally() {
        val longTitle =
            "A deliberately long website title that keeps its full accessible name in the preview"
        val fixture = openSite(cover = testPngBytes(240, 320), title = longTitle)
        assertSurfaceFillsPreviewBelowToolbar()
        val title = tag("artifact_preview_title").assertTextContains(fixture.site.title)
        val layout = title.textLayoutResult()
        assertEquals(1, layout.lineCount)
        assertEquals(TextOverflow.MiddleEllipsis, layout.layoutInput.overflow)
        assertEquals(64.dp, tag("artifact_image_toolbar").bounds().height)
        assertEquals(fixture.requestedSiteGrants.single(), loadedWebsiteUrl())
        val open = browserAction()
        open.performClick()
        assertExternalBrowserLaunched("https://fixture.okou.app/")
        resumeArtifactRoute()
        open.assertIsNotFocused()
    }

    @Test
    fun websiteIgnoresBrokenCoverAndClearsBrowserActionWhenGrantIsMissing() {
        val fixture =
            ArtifactApiFixture(app.fixture, websiteCover = byteArrayOf(1)).apply {
                siteCoverResponse = { httpStatusResponse(404) }
                install()
            }
        openWebsite(fixture)
        assertEquals(fixture.requestedSiteGrants.single(), loadedWebsiteUrl())
        tag("artifact_preview_title").assertTextContains(fixture.site.title).assertIsDisplayed()
        awaitSource()
        browserAction().assertEnabledAndClick()
        assertExternalBrowserLaunched("https://fixture.okou.app/")
        assertEquals(1, fixture.requestedSiteGrants.size)
        failPath("/api/host/sites/fixture/preview", 404)
        resumeArtifactRoute()
        awaitText("Source unavailable")
        assertNull(websiteView())
        assertOnlySourceAction()
        tag("artifact_preview_title").assertTextContains(fixture.site.title).assertIsDisplayed()
    }

    @Test
    fun failedWebsiteRefreshKeepsTheDocumentAndReadingPosition() {
        val fixture = openSite()
        val view = commitWebsite(scrollToY = 48, expectedScrollY = 48)
        failPath("/api/artifacts/catalog/${fixture.site.id}", 503, "0")
        resumeArtifactRoute()
        // The read has exhausted its retries when the preview reports the failure.
        waitExists(hasText("Couldn’t load preview"))
        assertTrue(websiteView() === view)
        compose.runOnIdle { assertEquals(48, view.scrollY) }
    }
}
