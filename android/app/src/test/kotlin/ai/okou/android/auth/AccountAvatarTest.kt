package ai.okou.android.auth

import ai.okou.android.ActivityComposeFixture
import ai.okou.android.httpStatusResponse
import ai.okou.android.setOkouContent
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.unit.dp
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
internal class AccountAvatarTest : ActivityComposeFixture() {
    private val accounts =
        listOf(
            NativeAccount("u1", "x@okou.test", "𠮷田"),
            NativeAccount("u2", "x@okou.test", "𐐨 Studio"),
            NativeAccount("u3", "x@okou.test", "e\u0301lan"),
            NativeAccount("u4", "x@okou.test", "ßeta"),
            NativeAccount("u5", "  o\u0308zgur@okou.test ", "   "),
        )
    private val expectedInitials = listOf("𠮷", "𐐀", "E\u0301", "ß", "O\u0308")

    private fun render(accounts: List<NativeAccount>) {
        compose.setOkouContent {
            Column {
                for (account in accounts) AccountAvatar(account, 48.dp)
            }
        }
    }

    private fun assertInitials() {
        for (expected in expectedInitials) unmergedText(expected).assertIsDisplayed()
    }

    @Test
    fun showsGraphemeSafeInitialFallbackWithoutImage() {
        render(accounts + NativeAccount("u6", "   ", "   "))
        assertInitials()
        val hasText = SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)
        compose.onAllNodes(hasText, useUnmergedTree = true).assertCountEquals(accounts.size)
    }

    @Test
    fun showsGraphemeSafeInitialFallbackAfterImageLoadFailure() {
        MockWebServer().use { server ->
            val requests = AtomicInteger(0)
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        requests.incrementAndGet()
                        return httpStatusResponse(404)
                    }
                }
            server.start()
            render(
                accounts.mapIndexed { index, account ->
                    account.copy(imageUrl = server.url("/photo-${index + 1}.png").toString())
                },
            )
            compose.waitUntil(10_000) {
                expectedInitials.all { initial ->
                    compose
                        .onAllNodesWithText(initial, useUnmergedTree = true)
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
            }
            assertTrue(requests.get() >= accounts.size)
            assertInitials()
        }
    }
}
