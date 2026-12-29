package ai.okou.android

import ai.okou.android.CatalogStart.*
import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import ai.okou.android.designsystem.foundations.*
import android.content.Intent
import android.os.*
import android.view.*
import android.webkit.*
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.unit.*
import java.io.*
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
    fun websiteIgnoresBrokenCoverAndClearsBrowserActionWhenGrantIsMissing() {
        val fixture =
            ArtifactApiFixture(app.fixture, websiteCover = byteArrayOf(1)).apply {
                siteCoverResponse = { httpStatusResponse(404) }
                install()
            }
        openWebsite(fixture)
        awaitSource()
        browserAction().assertIsEnabled()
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
