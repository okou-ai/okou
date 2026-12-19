package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.FixtureHttpsServer
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.connectors.ConnectorBrandIcon
import android.os.Looper
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class MailMarkdownPlacementTest : MailAppPanelFixture() {
    private val mailCard = hasTestTag("mail-review-card")

    @Test
    fun markdownPromotesStandaloneDraftAndBatchCardsWhileKeepingInlineAndListLinksClickable() =
        withMailFixture(batchEnabled = true) {
            compose.waitUntilNodeCount(mailCard, 2, 10_000)
            compose.waitUntilAtLeastOneExists(hasText("Release campaign"), 10_000)
            compose.onAllNodes(mailCard).assertCountEquals(2)

            compose.onNodeWithText("Read the inline draft here.").performFirstLinkClick()
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
            compose.onNodeWithText("Review this email before sending.").assertIsDisplayed()
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithTag("mail-review-panel").assertDoesNotExist()

            compose.onNodeWithText("In a list").performFirstLinkClick()
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
            compose.onNodeWithText("Review this email before sending.").assertIsDisplayed()
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithTag("mail-review-panel").assertDoesNotExist()

            openBatch()
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
            compose.waitUntilAtLeastOneExists(hasText("Quarterly follow-up"), 10_000)
        }

    @Test
    fun disabledBatchFallsBackToClickableMarkdownLink() =
        withMailFixture(batchEnabled = false) { fixture ->
            compose.waitUntilAtLeastOneExists(hasText("Release review"), 10_000)
            compose.waitUntilAtLeastOneExists(hasText("Release campaign"), 10_000)
            compose.onAllNodes(mailCard).assertCountEquals(1)
            compose.onNodeWithText("Release campaign").performFirstLinkClick()
            compose.onNodeWithTag("mail-review-panel").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(
                    listOf(
                        "${BuildConfig.WEB_ORIGIN.trimEnd('/')}/mail/drafts/batch?batch=$mailBatchId",
                    ),
                    fixture.externalLinks,
                )
            }
        }

    @Test
    fun unavailableStoredBatchFallsBackToClickableMarkdownLink() =
        withMailFixture(
            batchEnabled = true,
            batchFailure = ApiFailure.Http(404, null, null, null),
        ) { fixture ->
            compose.waitUntil(10_000) { fixture.model.isBatchUnavailable(mailBatchId) }
            compose.waitUntilAtLeastOneExists(hasText("Release campaign"), 10_000)
            compose.onAllNodes(mailCard).assertCountEquals(1)
            compose.onNodeWithText("Release campaign").performFirstLinkClick()
            compose.onNodeWithTag("mail-review-panel").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(
                    listOf(
                        "${BuildConfig.WEB_ORIGIN.trimEnd('/')}/mail/drafts/batch?batch=$mailBatchId",
                    ),
                    fixture.externalLinks,
                )
            }
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun providerMarkRendersConnectorBrandIconThroughHistoryMarkdown() {
        val paths = CopyOnWriteArrayList<String>()
        FixtureHttpsServer().use { transport ->
            transport.server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        paths += request.path.orEmpty()
                        return MockResponse()
                            .setHeader("Content-Type", "image/png")
                            .setBody(Buffer().write(mailDiagramPng()))
                    }
                }
            transport.server.start()
            val iconUrl = transport.server.url("/gmail-provider-mark.png")
            withMailFixture(
                batchEnabled = false,
                providerMark = {
                    ConnectorMailProviderMark(ConnectorBrandIcon(iconUrl, false, 1f))
                },
            ) {
                compose.waitUntilAtLeastOneExists(hasText("Release review"), 10_000)
                compose.waitUntil(10_000) {
                    compose.runOnIdle {
                        shadowOf(Looper.getMainLooper()).idle()
                        "/gmail-provider-mark.png" in paths
                    }
                }
            }
        }
    }
}
