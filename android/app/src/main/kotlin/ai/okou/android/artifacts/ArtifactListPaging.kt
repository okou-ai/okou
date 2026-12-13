package ai.okou.android.artifacts

import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.R
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first

@Composable
internal fun LoadNextArtifactPage(
    position: LazyListState,
    page: ArtifactPage?,
    onLoadNext: () -> Unit,
) {
    if (page?.nextCursor == null) return
    val loadNext = rememberUpdatedState(onLoadNext)
    LaunchedWhileInteractive(position, page) {
        val lastKey = page.items.lastOrNull()?.id
        snapshotFlow {
            val layout = position.layoutInfo
            if (lastKey == null) layout.visibleItemsInfo.isNotEmpty()
            else {
                layout.visibleItemsInfo.any {
                    it.key == lastKey && it.offset + it.size <= layout.viewportEndOffset
                }
            }
        }
            .first { it }
        loadNext.value()
    }
}

@Composable
internal fun ArtifactPageFailureNotice(modifier: Modifier = Modifier) {
    ArtifactReadNotice(
        R.string.artifact_catalog_page_failed,
        modifier.padding(top = 12.dp),
    )
}
