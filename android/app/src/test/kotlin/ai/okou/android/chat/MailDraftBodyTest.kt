package ai.okou.android.chat

import ai.okou.android.TestOkouApplication
import ai.okou.android.core.media.R as MediaR
import android.content.Intent
import android.os.Looper
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.unit.height
import java.io.IOException
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class MailDraftBodyTest {
    @Test
    fun nativeBodyPreservesTableBoundariesAndOrderedListNumbers() {
        val rendered =
            nativeMailBody(
                "",
                """
                <table><thead><tr><th>Stage</th><th>Owner</th></tr></thead>
                <tbody><tr><td><p>Launch</p></td><td><div><a href="https://example.com/">Morgan</a></div></td></tr></tbody></table>
                <ol start="3">
                  <li><p>Plan</p><ul><li>Notes</li></ul></li>
                  <li value="7">Ship<ol reversed><li>Confirm</li><li>Follow up</li></ol></li>
                  <li>Review</li>
                </ol>
                """
                    .trimIndent(),
                emptyList(),
            )
        assertEquals(
            listOf(
                "Stage | Owner",
                "Launch | Morgan",
                "3. Plan",
                "• Notes",
                "7. Ship",
                "2. Confirm",
                "1. Follow up",
                "8. Review",
            ),
            rendered.text.text.lines().map(String::trim).filter(String::isNotEmpty),
        )
        val link = rendered.text.getLinkAnnotations(0, rendered.text.length).single()
        assertEquals("Morgan", rendered.text.text.substring(link.start, link.end))
    }

    @Test
    fun nativeBodyKeepsEmailAndPhoneLinksWithoutActivatingUnsafeDestinations() {
        val rendered =
            nativeMailBody(
                "",
                """
                <a href="MAILTO:team%2Bwork@example.org?subject=Release%20notes">Email</a>
                <a href="TEL:+1-202-555-0123;ext=4">Phone</a>
                <a href="mailto://name:secret@example.org">Email credentials</a>
                <a href="tel:%2f%2fname@example.org">Phone authority</a>
                <a href="tel:%2A%2306%23">Service code</a>
                <a href="intent://example.org/#Intent;end">Unsafe scheme</a>
                """
                    .trimIndent(),
                emptyList(),
            )
        val links =
            rendered.text.getLinkAnnotations(0, rendered.text.length).map { link ->
                rendered.text.text.substring(link.start, link.end) to
                    (link.item as LinkAnnotation.Url).url
            }
        assertEquals(
            listOf(
                "Email" to "mailto:team%2Bwork@example.org?subject=Release%20notes",
                "Phone" to "tel:+1-202-555-0123;ext=4",
            ),
            links,
        )
        for (label in
            listOf("Email credentials", "Phone authority", "Service code", "Unsafe scheme")) {
            assertTrue(rendered.text.text.contains(label))
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class MailDraftBodyReviewTest : MailReviewPanelFixture() {
    @Test
    fun nativeReviewShowsTableAndOrderedLinksAndUsesSystemHandlers() {
        val address = "mailto:team%2Bwork@example.org?subject=Release%20notes"
        val phone = "tel:+1-202-555-0123"
        val draft =
            mailDraft()
                .copy(
                    bodyHtml =
                        """
                    <table><tr><th>Stage</th><th>Owner</th></tr><tr><td>Launch</td><td>Morgan</td></tr></table>
                    <ol><li><a href="$address">Email the team</a></li><li><a href="$phone">Call the team</a></li></ol>
                    """
                            .trimIndent(),
                )
        val fixture = Fixture(batchEnabled = false, draft = draft)
        try {
            content(fixture)
            compose.waitUntilAtLeastOneExists(hasText(draft.subject), 10_000)
            compose.onNodeWithTag("mail-review-card").performClick()
            val text = "Stage | Owner\nLaunch | Morgan\n1. Email the team\n2. Call the team"
            compose.waitUntilAtLeastOneExists(hasText(text, substring = true), 10_000)
            val body = compose.onNodeWithText(text, substring = true)
            body.performScrollTo().assertIsDisplayed()

            body.performFirstLinkClick { (it.item as? LinkAnnotation.Url)?.url == address }
            val emailIntent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
            assertEquals(Intent.ACTION_SENDTO, emailIntent.action)
            assertEquals(address, emailIntent.dataString)

            body.performFirstLinkClick { (it.item as? LinkAnnotation.Url)?.url == phone }
            val dialIntent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
            assertEquals(Intent.ACTION_DIAL, dialIntent.action)
            assertEquals(phone, dialIntent.dataString)
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun outlookReviewReusesTheSameInlinePartAndFetchesAReplacementPart() {
        val draft =
            mailDraft(provider = MailDraftProvider.OUTLOOK)
                .copy(
                    bodyHtml = """<p>Diagram:</p><img src="cid:diagram">""",
                    inlineImages = listOf(MailDraftImage("diagram", "figure", "Mail diagram")),
                )
        val fixture = Fixture(batchEnabled = false, draft = draft)
        fixture.readPart = { mailDiagramPng() }
        try {
            content(fixture)
            compose.waitUntilAtLeastOneExists(hasText(draft.subject), 10_000)
            compose.onNodeWithTag("mail-review-card").performClick()
            val image = compose.onNodeWithContentDescription("Mail diagram")
            compose.waitUntilAtLeastOneExists(hasContentDescription("Mail diagram"), 10_000)
            image.assertIsDisplayed()
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithTag("mail-review-panel").assertDoesNotExist()

            compose.onNodeWithTag("mail-review-card").performClick()
            compose.waitUntilAtLeastOneExists(hasContentDescription("Mail diagram"), 10_000)
            image.assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(listOf("figure"), fixture.partReads)
                fixture.replaceFirstDraft(
                    draft.copy(
                        inlineImages =
                            listOf(MailDraftImage("diagram", "new-figure", "Updated diagram")),
                    ),
                )
            }
            compose.waitUntilAtLeastOneExists(hasContentDescription("Updated diagram"), 10_000)
            compose.runOnIdle { assertEquals(listOf("figure", "new-figure"), fixture.partReads) }
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun inlineImageWaits250msBeforeShowingAccessibleSkeletonWithoutVisibleLoadingCopy() {
        val initialDraft = mailDraft()
        val draftWithImage =
            initialDraft.copy(
                bodyHtml = """<p>Diagram:</p><img src="cid:diagram">""",
                inlineImages = listOf(MailDraftImage("diagram", "figure", "Mail diagram")),
            )
        val pendingPart = CompletableDeferred<ByteArray>()
        val partStarted = CountDownLatch(1)
        val fixture = Fixture(batchEnabled = false, draft = initialDraft)
        fixture.readPart = {
            partStarted.countDown()
            pendingPart.await()
        }
        val loadingLabel = compose.activity.getString(MediaR.string.artifact_image_loading)
        val unavailableLabel = compose.activity.getString(MediaR.string.artifact_image_unavailable)
        try {
            content(fixture)
            compose.waitUntilAtLeastOneExists(hasText(initialDraft.subject), 10_000)
            compose.onNodeWithTag("mail-review-card").performClick()
            compose.waitUntilAtLeastOneExists(hasText(initialDraft.body), 10_000)

            compose.mainClock.autoAdvance = false
            compose.runOnIdle { fixture.replaceFirstDraft(draftWithImage) }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.mainClock.advanceTimeByFrame()
                partStarted.count == 0L &&
                    compose
                        .onAllNodes(hasText("Diagram:", substring = true))
                        .fetchSemanticsNodes()
                        .isNotEmpty()
            }
            compose.waitForIdle()

            compose.mainClock.advanceTimeBy(150L)
            compose.waitForIdle()
            compose.onNodeWithTag("mail_inline_image_loading").assertDoesNotExist()
            compose.onNodeWithText(loadingLabel).assertDoesNotExist()

            compose.mainClock.advanceTimeBy(150L)
            compose.waitForIdle()
            val skeletonNode =
                compose
                    .onNodeWithTag("mail_inline_image_loading")
                    .performScrollTo()
                    .assertIsDisplayed()
                    .assert(hasContentDescription(loadingLabel))
                    .assert(
                        SemanticsMatcher.expectValue(
                            SemanticsProperties.LiveRegion,
                            LiveRegionMode.Polite,
                        ),
                    )
            val skeletonHeight = skeletonNode.getUnclippedBoundsInRoot().height
            compose.onNodeWithText(loadingLabel).assertDoesNotExist()

            compose.mainClock.autoAdvance = true
            pendingPart.completeExceptionally(IOException("part unavailable"))
            compose.waitUntilAtLeastOneExists(hasText(unavailableLabel), 10_000)
            val unavailableHeight =
                compose
                    .onNodeWithTag("mail_inline_image_unavailable")
                    .performScrollTo()
                    .assertIsDisplayed()
                    .getUnclippedBoundsInRoot()
                    .height
            assertEquals(skeletonHeight, unavailableHeight)
            compose
                .onNodeWithText(unavailableLabel)
                .performScrollTo()
                .assertIsDisplayed()
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
        } finally {
            pendingPart.completeExceptionally(IOException("test cleanup"))
            compose.mainClock.autoAdvance = true
            compose.runOnIdle { fixture.close() }
        }
    }
}
