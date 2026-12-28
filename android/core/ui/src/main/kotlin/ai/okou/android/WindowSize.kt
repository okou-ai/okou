package ai.okou.android

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

val ChatPaneBottomInset = 16.dp

fun isShortWindowHeight(heightDp: Int): Boolean = heightDp < 480

fun isAtLeastMediumWindowWidth(widthDp: Int): Boolean = widthDp >= 600

fun isWidePanelWindow(widthDp: Int): Boolean = widthDp >= 840

fun supportsWorkspacePanes(widthDp: Int, heightDp: Int): Boolean =
    isWidePanelWindow(widthDp) && !isShortWindowHeight(heightDp)

@Composable fun isShortWindowHeight(): Boolean = isShortWindowHeight(currentWindowSizeDp().height)

@Composable
fun currentWindowSizeDp(): IntSize {
    val size = LocalWindowInfo.current.containerSize
    return with(LocalDensity.current) {
        IntSize(size.width.toDp().value.toInt(), size.height.toDp().value.toInt())
    }
}
