package ai.okou.android.chat

import ai.okou.android.recordingWebOpener
import ai.okou.android.web.LocalAuthenticatedWebOpener
import android.content.Intent
import androidx.compose.ui.test.*
import androidx.compose.ui.text.LinkAnnotation
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = MailTestApplication::class)
class MailDraftBodyTest {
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
        val expected =
            listOf(
                "Email" to "mailto:team%2Bwork@example.org?subject=Release%20notes",
                "Phone" to "tel:+1-202-555-0123;ext=4",
            )
        assertEquals(expected, links)
        for (label in
            listOf("Email credentials", "Phone authority", "Service code", "Unsafe scheme")) {
            assertTrue(rendered.text.text.contains(label))
        }
    }
}

@Config(qualifiers = "en-rUS-w412dp-h892dp")
class MailDraftBodyReviewTest : MailReviewPanelFixture() {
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
        val opener = recordingWebOpener(openedInApp)
        withMailFixture(draft = draft, mount = false) { fixture ->
            val extraProviders = listOf(LocalAuthenticatedWebOpener provides opener)
            content(fixture, standalone = true, extraProviders = extraProviders)
            waitText(draft.subject)
            openDraft()
            val expected = "Open Okou and Read docs"
            val body = awaitNode(hasText(expected, substring = true))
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
}
