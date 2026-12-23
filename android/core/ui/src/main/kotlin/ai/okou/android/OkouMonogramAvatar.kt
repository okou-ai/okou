package ai.okou.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * A decorative initial over optional artwork, the monogram tile of iOS `OkouAgentAvatar` and the
 * web's `UserAvatar`: round for people, [shape] for other marks (a workspace's rounded square). The
 * containing row or button announces the name.
 */
@Composable
fun OkouMonogramAvatar(
    initial: String?,
    size: Dp,
    contentColor: Color,
    modifier: Modifier = Modifier,
    containerColor: Color = Color.Transparent,
    initialStyle: TextStyle = monogramStyle(size),
    shape: Shape = CircleShape,
    artwork: (@Composable BoxScope.() -> Unit)? = null,
) {
    Box(
        modifier.size(size).clip(shape).background(containerColor).clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        artwork?.invoke(this)
        if (initial != null) {
            Text(
                text = initial,
                color = contentColor,
                style = initialStyle,
                letterSpacing = 0.sp,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun monogramStyle(size: Dp): TextStyle {
    val fontSize = with(LocalDensity.current) { (size * 0.45f).coerceAtLeast(10.dp).toSp() }
    return LocalTextStyle.current.copy(
        fontSize = fontSize,
        lineHeight = fontSize,
        fontWeight = FontWeight.Medium,
    )
}
