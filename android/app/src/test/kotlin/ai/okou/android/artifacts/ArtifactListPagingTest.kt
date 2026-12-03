package ai.okou.android.artifacts

import ai.okou.android.TestOkouApplication
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class ArtifactListPagingTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun headingsAndFollowingSectionsDoNotAdvanceTheArtifactPage() {
        var grouped by mutableStateOf(false)
        val page = ArtifactPage(artifactRows(8), "next")
        var requests by mutableIntStateOf(0)
        compose.setContent {
            val position = rememberLazyListState()
            LoadNextArtifactPage(position, page) { requests++ }
            LazyColumn(Modifier.height(60.dp).testTag("list"), state = position) {
                page.items.forEachIndexed { index, artifact ->
                    if (grouped) {
                        item(key = "heading-$index") {
                            Text("Heading $index", Modifier.height(30.dp))
                        }
                    }
                    item(key = artifact.id) { PagingTestRow(artifact.title) }
                }
                items(4, key = { "related-$it" }) { PagingTestRow("Related $it") }
            }
        }

        val list = compose.onNodeWithTag("list")
        list.performScrollToKey("artifact-6")
        compose.onNodeWithText("Artifact 6").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(0, requests)
            grouped = true
        }
        list.performScrollToKey("heading-7")
        compose.onNodeWithText("Artifact 7").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, requests) }
        list.performScrollToKey("related-0")
        compose.onNodeWithText("Related 0").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, requests) }

        list.performScrollToKey("artifact-7")
        compose.waitUntil(5_000) { requests == 1 }
        list.performScrollToKey("artifact-0")
        list.performScrollToKey("artifact-7")
        compose.runOnIdle { assertEquals(1, requests) }
    }

    @Test
    fun emptyPageContinuesAndAShortPageWithoutACursorStops() {
        var page by mutableStateOf(ArtifactPage(emptyList(), "next"))
        var requests by mutableIntStateOf(0)
        compose.setContent {
            val position = rememberLazyListState()
            LoadNextArtifactPage(position, page) { requests++ }
            LazyColumn(Modifier.height(60.dp), state = position) {
                if (page.items.isEmpty()) item(key = "empty") { PagingTestRow("No artifacts yet") }
                items(page.items, key = { it.id }) { PagingTestRow(it.title) }
            }
        }

        compose.waitUntil(5_000) { requests == 1 }
        compose.runOnIdle { page = ArtifactPage(artifactRows(1), null) }
        compose.onNodeWithText("Artifact 0").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, requests) }
    }

    private fun artifactRows(count: Int) =
        List(count) { ArtifactItem("artifact-$it", "Artifact $it", ArtifactKind.File, null) }
}

@Composable
private fun PagingTestRow(label: String) {
    Text(label, Modifier.height(60.dp))
}
