package ai.okou.android

import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
fun SettingsPage(
    scroll: ScrollState,
    progress: @Composable () -> Unit = {},
    content: @Composable ColumnScope.(viewportHeight: Dp) -> Unit,
) {
    SettingsPageFrame(progress) { sideInset, topPadding, bottomInset ->
        val viewportHeight = bottomInset.viewportHeight(maxHeight, topPadding)
        SettingsPageColumn(
            Modifier.topScrollEdge(LocalOkouColors.current.groupedBackground) { scroll.value }
                .verticalScroll(scroll)
                .pageBottomInset()
                .padding(
                    start = sideInset,
                    end = sideInset,
                    top = topPadding,
                    bottom = SettingsBottomPadding,
                )
                .widthIn(max = SettingsMaxWidth),
        ) {
            content(viewportHeight)
        }
    }
}

@Composable
fun LazySettingsPage(
    state: LazyListState,
    modifier: Modifier = Modifier,
    progress: @Composable () -> Unit = {},
    content: LazyListScope.(viewportHeight: () -> Dp) -> Unit,
) {
    SettingsPageFrame(progress) { sideInset, topPadding, bottomInset ->
        // Only items using the viewport need to recompose as the keyboard or system bars move.
        val height = rememberUpdatedState(maxHeight)
        val cardWidth = (maxWidth - sideInset * 2).coerceIn(0.dp, SettingsMaxWidth)
        ProvideDetailsCardWidth(cardWidth) {
            LazyColumn(
                modifier =
                    modifier
                        .widthIn(max = SettingsMaxWidth + sideInset * 2)
                        .fillMaxSize()
                        .topScrollEdge(LocalOkouColors.current.groupedBackground, state),
                state = state,
                contentPadding =
                    bottomInset.contentPadding(
                        top = topPadding,
                        bottom = SettingsBottomPadding,
                        horizontal = sideInset,
                    ),
            ) {
                content { bottomInset.viewportHeight(height.value, topPadding) }
            }
        }
    }
}

private val SettingsBottomPadding = 32.dp
private val SettingsMaxWidth = 720.dp

private fun PageBottomInset.viewportHeight(maxHeight: Dp, topPadding: Dp) =
    (maxHeight - topPadding - SettingsBottomPadding - height).coerceAtLeast(0.dp)

@Composable
private fun SettingsPageFrame(
    progress: @Composable () -> Unit,
    content: @Composable BoxWithConstraintsScope.(Dp, Dp, PageBottomInset) -> Unit,
) {
    val window = currentWindowSizeDp()
    val wide = supportsWorkspacePanes(window.width, window.height)
    val bottomInset = rememberPageBottomInset()
    Column(Modifier.fillMaxSize().imePadding().then(bottomInset.modifier)) {
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            val topPadding = if (wide) 24.dp else 12.dp
            // iOS inset-grouped cards sit 16 dp from a phone's edges; wider windows keep 24 dp.
            val sideInset = if (wide) OkouControl.pageInsetWide else OkouControl.pageInset
            content(sideInset, topPadding, bottomInset)
            progress()
        }
    }
}

@Composable
fun SettingsPageColumn(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(24.dp),
        content = content,
    )
}
