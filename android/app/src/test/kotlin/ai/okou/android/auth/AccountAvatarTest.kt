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
    @Test
    fun showsGraphemeSafeInitialFallbackWithoutImage() {
        val accounts =
            listOf(
                NativeAccount("u1", "x@okou.test", "𠮷田"),
                NativeAccount("u2", "x@okou.test", "𐐨 Studio"),
                NativeAccount("u3", "x@okou.test", "e\u0301lan"),
                NativeAccount("u4", "x@okou.test", "ßeta"),
                NativeAccount("u5", "  o\u0308zgur@okou.test ", "   "),
            )
        compose.setOkouContent {
            Column {
                for (account in accounts) {
                    AccountAvatar(account, 48.dp)
                }
                AccountAvatar(NativeAccount("u6", "   ", "   "), 48.dp)
            }
        }
        for (expected in listOf("𠮷", "𐐀", "E\u0301", "ß", "O\u0308")) {
            unmergedText(expected).assertIsDisplayed()
        }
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
            fun failingAccount(id: String, email: String, name: String?, path: String) =
                NativeAccount(id, email, name, server.url(path).toString())
            val accounts =
                listOf(
                    failingAccount("u1", "x@okou.test", "𠮷田", "/photo-1.png"),
                    failingAccount("u2", "x@okou.test", "𐐨 Studio", "/photo-2.png"),
                    failingAccount("u3", "x@okou.test", "e\u0301lan", "/photo-3.png"),
                    failingAccount("u4", "x@okou.test", "ßeta", "/photo-4.png"),
                    failingAccount("u5", "  o\u0308zgur@okou.test ", "   ", "/photo-5.png"),
                )
            compose.setOkouContent {
                Column {
                    for (account in accounts) {
                        AccountAvatar(account, 48.dp)
                    }
                }
            }
            val expectedInitials = listOf("𠮷", "𐐀", "E\u0301", "ß", "O\u0308")
            compose.waitUntil(10_000) {
                expectedInitials.all { initial ->
                    compose
                        .onAllNodesWithText(initial, useUnmergedTree = true)
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
            }
            assertTrue(requests.get() >= accounts.size)
            for (expected in expectedInitials) {
                unmergedText(expected).assertIsDisplayed()
            }
        }
    }
}
