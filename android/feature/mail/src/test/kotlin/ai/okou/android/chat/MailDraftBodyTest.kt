package ai.okou.android.chat

import ai.okou.android.core.media.R as MediaR
import ai.okou.android.web.AuthenticatedWebOpener
import ai.okou.android.web.LocalAuthenticatedWebOpener
import android.content.Intent
import android.os.Looper
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.unit.height
import java.io.IOException
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CompletableDeferred
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = MailTestApplication::class)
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

    @Test
    fun nativeBodyStripsNonBodyMarkupAndKeepsFormattingAndAuthorizedCidParts() {
        val known = MailDraftImage("known", "part-1", "Inline diagram")
        val rendered =
            nativeMailBody(
                "Plain fallback",
                """
                <!DOCTYPE html><html><head><title>Hidden title</title>
                <style>p { color: red; }</style></head><body>
                <h2>Important</h2><style type="text/css">Hidden style</style>
                <script>Hidden script</script><template>Hidden template</template>
                <blockquote><p>Quoted line</p><ul><li>A bullet</li></ul></blockquote>
                <p><strong>Bold</strong> <a href="https://example.com/path?a=1&amp;b=2">Safe link</a>
                <a href="javascript:void(0)">Unsupported link</a>
                <a href="https://accounts.google.com@evil.example/">Credential link</a>
                <a href="https://:%70ass@evil.example/">Password-only link</a>
                <img src="cid:known"><img src="cid:unknown"><img src="https://example.com/pixel"></p>
                </body></html>
                """
                    .trimIndent(),
                listOf(known),
            )
        val body = rendered.text.text
        assertTrue(body.startsWith("Important"))
        listOf("Hidden", "color: red").forEach { assertFalse(it, it in body) }
        listOf("│ Quoted line", "• A bullet", "Credential link", "Password-only link").forEach {
            assertTrue(it, it in body)
        }
        assertTrue(rendered.text.spanStyles.any { it.start == 0 && it.item.fontSize.value > 1f })
        val link = rendered.text.getLinkAnnotations(0, rendered.text.length).single()
        assertEquals("Safe link", body.substring(link.start, link.end))
        assertEquals("https://example.com/path?a=1&b=2", (link.item as LinkAnnotation.Url).url)
        assertEquals(listOf(known), rendered.images.values.toList())
        assertTrue(
            nativeMailBody(
                    "Untrusted title from HTML conversion",
                    "<title>Untrusted title from HTML conversion</title><body></body>",
                    emptyList(),
                )
                .text
                .text
                .isBlank(),
        )
    }

    @Test
    fun providerHandoffUsesTheGmailAccountAndMessageOrTheOutlookWebLink() {
        val draft =
            mailDraft()
                .copy(
                    from = "sender+work@example.com",
                    gmailDraftId = "draft-id",
                    gmailMessageId = "message/id",
                    gmailThreadId = "thread/id",
                )
        val gmail = checkNotNull(draft.providerReviewUrl(MailDraftStatus.DRAFT))
        assertEquals("mail.google.com", gmail.host)
        assertEquals(draft.from, gmail.queryParameter("authuser"))
        assertEquals("drafts?compose=message%2Fid", gmail.encodedFragment)
        assertEquals(
            "all/thread%2Fid",
            draft.providerReviewUrl(MailDraftStatus.SENT)?.encodedFragment,
        )
        assertNull(draft.providerReviewUrl(MailDraftStatus.DELETED))
        val link = "https://outlook.office.com/mail/deeplink/read/2?itemId=message%2Fid"
        val outlook = mailDraft(provider = MailDraftProvider.OUTLOOK)
        assertEquals(
            link,
            outlook.copy(outlookWebLink = link).providerReviewUrl(MailDraftStatus.SENT).toString(),
        )
        assertNull(
            outlook.copy(outlookWebLink = "file:///mail").providerReviewUrl(MailDraftStatus.DRAFT),
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = MailTestApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class MailDraftBodyReviewTest : MailReviewPanelFixture() {
    @Test
    fun missingLinkHandlersReportEachFailureInsideTheOpenReview() {
        val links =
            listOf(
                "https://example.org/" to "Couldn’t open a browser.",
                "mailto:team@example.org" to "Couldn’t open an email app.",
                "tel:+1-202-555-0123" to "Couldn’t open a phone app.",
            )
        val html =
            links
                .mapIndexed { index, (url, _) ->
                    """<a href="$url">Link $index</a>"""
                }
                .joinToString(" ")
        val draft = mailDraft().copy(bodyHtml = html)
        withMailFixture(standalone = true, draft = draft) {
            waitText(draft.subject)
            openDraft()
            val body = text("Link 0", substring = true)
            waitNode(hasText("Link 0", substring = true))
            body.performScrollTo()
            val application = shadowOf(compose.activity.application)
            application.checkActivities(true)
            try {
                links.forEach { (url, _) ->
                    body.performFirstLinkClick { (it.item as? LinkAnnotation.Url)?.url == url }
                }
                links.forEach { (_, failure) ->
                    panelText(failure).assertIsDisplayed()
                    compose.mainClock.advanceTimeBy(5_200)
                    text(failure).assertDoesNotExist()
                }
                assertPanelVisible()
            } finally {
                application.checkActivities(false)
            }
        }
    }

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
        withMailFixture(standalone = true, draft = draft) {
            waitText(draft.subject)
            openDraft()
            val expected = "Stage | Owner\nLaunch | Morgan\n1. Email the team\n2. Call the team"
            waitNode(hasText(expected, substring = true))
            val body = text(expected, substring = true)
            body.performScrollTo().assertIsDisplayed()

            body.performFirstLinkClick { (it.item as? LinkAnnotation.Url)?.url == address }
            val emailIntent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
            assertEquals(Intent.ACTION_SENDTO, emailIntent.action)
            assertEquals(address, emailIntent.dataString)

            body.performFirstLinkClick { (it.item as? LinkAnnotation.Url)?.url == phone }
            val dialIntent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
            assertEquals(Intent.ACTION_DIAL, dialIntent.action)
            assertEquals(phone, dialIntent.dataString)
        }
    }

    @Test
    fun nativeReviewRoutesFirstPartyLinksToAuthenticatedWebAndThirdPartyToCustomTabs() {
        val firstPartyUrl = "https://app.okou.ai/workflows"
        val externalUrl = "https://example.com/docs"
        val draft =
            mailDraft()
                .copy(
                    bodyHtml =
                        """
                    <p><a href="$firstPartyUrl">Open Okou</a> and <a href="$externalUrl">Read docs</a></p>
                    """
                            .trimIndent(),
                )
        val openedInApp = mutableListOf<Pair<HttpUrl, String>>()
        val opener =
            AuthenticatedWebOpener(
                canOpen = { it.host == "app.okou.ai" },
                open = { target, title -> openedInApp += target to title },
            )
        withMailFixture(draft = draft, mount = false) { fixture ->
            content(
                fixture,
                standalone = true,
                extraProviders = listOf(LocalAuthenticatedWebOpener provides opener),
            )
            waitText(draft.subject)
            openDraft()
            val expected = "Open Okou and Read docs"
            waitNode(hasText(expected, substring = true))
            val body = text(expected, substring = true)
            body.performScrollTo().assertIsDisplayed()

            val activity = shadowOf(compose.activity)
            body.performFirstLinkClick { (it.item as? LinkAnnotation.Url)?.url == firstPartyUrl }
            assertEquals(listOf(firstPartyUrl.toHttpUrl() to ""), openedInApp)
            assertNull(activity.nextStartedActivity)

            body.performFirstLinkClick { (it.item as? LinkAnnotation.Url)?.url == externalUrl }
            val intent = checkNotNull(activity.nextStartedActivity)
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals(externalUrl, intent.dataString)
            assertTrue(intent.hasExtra("android.support.customtabs.extra.SESSION"))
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
        withMailFixture(
            standalone = true,
            draft = draft,
            configure = { it.readPart = { mailDiagramPng() } },
        ) { fixture ->
            waitText(draft.subject)
            openDraft()
            val image = compose.onNodeWithContentDescription("Mail diagram")
            waitNode(hasContentDescription("Mail diagram"))
            image.assertIsDisplayed()
            clickBack()
            assertPanelClosed()

            openDraft()
            waitNode(hasContentDescription("Mail diagram"))
            image.assertIsDisplayed()
            onIdle {
                assertEquals(listOf("figure"), fixture.partReads)
                fixture.replaceFirstDraft(
                    draft.copy(
                        inlineImages =
                            listOf(MailDraftImage("diagram", "new-figure", "Updated diagram")),
                    ),
                )
            }
            waitNode(hasContentDescription("Updated diagram"))
            onIdle { assertEquals(listOf("figure", "new-figure"), fixture.partReads) }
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
        val loadingLabel = compose.activity.getString(MediaR.string.artifact_image_loading)
        val unavailableLabel = compose.activity.getString(MediaR.string.artifact_image_unavailable)
        withMailFixture(
            standalone = true,
            draft = initialDraft,
            configure = {
                it.readPart = {
                    partStarted.countDown()
                    pendingPart.await()
                }
            },
            onFinally = { pendingPart.completeExceptionally(IOException("test cleanup")) },
        ) { fixture ->
            waitText(initialDraft.subject)
            openDraft()
            waitText(initialDraft.body)

            val skeletonHeight = compose.runWithManualClock {
                onIdle { fixture.replaceFirstDraft(draftWithImage) }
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
                assertTextNotShown(loadingLabel)

                compose.mainClock.advanceTimeBy(150L)
                compose.waitForIdle()
                val skeletonNode =
                    compose
                        .onNodeWithTag("mail_inline_image_loading")
                        .performScrollTo()
                        .assertIsDisplayed()
                        .assert(hasContentDescription(loadingLabel))
                        .assert(politeLiveRegion)
                assertTextNotShown(loadingLabel)
                skeletonNode.getUnclippedBoundsInRoot().height
            }

            pendingPart.completeExceptionally(IOException("part unavailable"))
            waitText(unavailableLabel)
            val unavailableHeight =
                compose
                    .onNodeWithTag("mail_inline_image_unavailable")
                    .performScrollTo()
                    .assertIsDisplayed()
                    .getUnclippedBoundsInRoot()
                    .height
            assertEquals(skeletonHeight, unavailableHeight)
            scrollDisplayedText(unavailableLabel).assert(politeLiveRegion)
        }
    }
}
