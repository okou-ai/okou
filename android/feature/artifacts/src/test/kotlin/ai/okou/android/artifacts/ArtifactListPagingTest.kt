package ai.okou.android.artifacts

import ai.okou.android.chat.*
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.*
import org.junit.Assert.*
import org.junit.Test

internal class ArtifactListPagingTest : ArtifactPreviewFixture() {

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
        text("Artifact 0").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, requests) }
    }

    private fun artifactRows(count: Int) =
        List(count) { ArtifactItem("artifact-$it", "Artifact $it", ArtifactKind.File, null) }
}

@Composable private fun PagingTestRow(label: String) = Text(label, Modifier.height(60.dp))
