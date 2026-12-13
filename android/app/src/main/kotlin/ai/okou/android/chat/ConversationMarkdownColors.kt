package ai.okou.android.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em

internal const val ConversationColorAnnotation = "conversation-color"

private val hexRgbColor = Regex("#[0-9A-Fa-f]{6}")

private fun Char.isColorTokenCharacter() =
    this in '0'..'9' || this in 'A'..'Z' || this in 'a'..'z' || this == '_'

internal fun findHexRgbColors(text: String): Sequence<MatchResult> =
    hexRgbColor.findAll(text).filter { match ->
        text.getOrNull(match.range.first - 1)?.isColorTokenCharacter() != true &&
            text.getOrNull(match.range.last + 1)?.isColorTokenCharacter() != true
    }

internal fun isExactHexRgbColor(text: String): Boolean =
    text.length == 7 && hexRgbColor.matches(text)

private val SwatchShape = RoundedCornerShape(3.dp)
internal val MarkdownSwatchPlaceholder =
    Placeholder(1.175.em, 0.875.em, PlaceholderVerticalAlign.TextCenter)

internal fun markdownColorSwatch(hex: String, border: Color): InlineTextContent {
    val color = Color(0xFF000000.toInt() or hex.substring(1).toInt(16))
    return InlineTextContent(MarkdownSwatchPlaceholder) {
        // These decorative boxes expose no additional accessibility label.
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterEnd) {
            Box(
                Modifier.fillMaxHeight()
                    .aspectRatio(1f)
                    .background(color, SwatchShape)
                    .border(1.dp, border, SwatchShape),
            )
        }
    }
}
