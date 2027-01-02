package ai.okou.android.auth

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class WorkspaceLogoTest {
    @Test
    fun initialSkipsSymbolsAndGeneratedNamesButAcceptsLettersAndDigits() {
        assertEquals("1", workspaceInitial("   🎉 + 123 Labs"))
        assertEquals("字", workspaceInitial("💬 字节"))
        assertEquals("𠮷", workspaceInitial("𠮷田"))
        assertEquals("한", workspaceInitial("한국 팀"))
        assertEquals("E\u0301", workspaceInitial("e\u0301lan"))
        assertEquals("W", workspaceInitial("workspace-design"))
        for (name in listOf(" workspace-3F9a2c1d ", "👩🏽‍💻 ✦", "  ", "")) {
            assertNull(name, workspaceInitial(name))
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class WorkspaceLogoUploadTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun previewDefersUploadAndFailedRequestRevealsTheInitial() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(404))
            server.start()
            val url = server.url("/logo.png").toString()
            var interactive by mutableStateOf(false)
            compose.setContent {
                OkouTheme {
                    CompositionLocalProvider(LocalDestinationInteractive provides interactive) {
                        WorkspaceLogo("id", "Studio", url, 32.dp)
                    }
                }
            }
            val initial = compose.onNodeWithText("S", useUnmergedTree = true)
            initial.assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(0, server.requestCount)
                interactive = true
            }
            compose.waitUntil(5_000) {
                compose
                    .onAllNodesWithText("S", useUnmergedTree = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            initial.assertIsDisplayed()
            assertEquals(1, server.requestCount)
        }
    }
}
