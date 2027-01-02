package ai.okou.android.foryou

import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.foryou.R
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
internal fun ForYouLetter(text: String, modifier: Modifier = Modifier) {
    val paper = RoundedCornerShape(OkouRadius.card)
    val colors = LocalOkouColors.current
    BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
        val largeText = LocalDensity.current.fontScale >= 1.5f
        val compact = maxHeight < 260.dp || largeText
        val fold = if (compact) 36.dp else 84.dp
        Column(
            Modifier.fillMaxSize()
                .padding(horizontal = OkouSpace.sm)
                .padding(bottom = fold * .3f)
                .background(forYouCardGround(), paper)
                .border(OkouSpace.hairline, colors.tokens.surfaceBorder, paper)
                .padding(horizontal = OkouSpace.lg)
                .padding(top = if (compact) OkouSpace.sm else OkouSpace.lg, bottom = fold * .7f),
            verticalArrangement = Arrangement.spacedBy(OkouSpace.md),
        ) {
            if (!compact) LetterHeading(showStamp = true)
            key(text) {
                Column(
                    Modifier.fillMaxWidth()
                        .weight(1f)
                        .testTag("for_you_letter_body")
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(OkouSpace.md),
                ) {
                    if (compact) LetterHeading(showStamp = !largeText)
                    Text(
                        text,
                        color = colors.tokens.foreground,
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            }
        }
        LetterFold(compact, Modifier.fillMaxWidth().height(fold))
    }
}

@Composable
private fun LetterHeading(showStamp: Boolean) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
    ) {
        Text(
            stringResource(R.string.for_you_reflection),
            Modifier.weight(1f).semantics { heading() },
            color = LocalOkouColors.current.tokens.foreground,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.SemiBold,
        )
        if (showStamp) LetterStamp()
    }
}

@Composable
private fun LetterStamp() {
    val ink = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .6f)
    Box(Modifier.padding(start = 30.dp), contentAlignment = Alignment.CenterStart) {
        Image(
            painterResource(R.drawable.okou_for_you_stamp),
            contentDescription = null,
            modifier =
                Modifier.rotate(7f)
                    .size(54.dp, 42.dp)
                    .background(Color(0xFFFFDAA1))
                    .padding(OkouSpace.xs)
                    .background(Color(0xFFFFF4DF)),
        )
        Canvas(Modifier.offset(x = (-30).dp, y = 4.dp).size(40.dp, 20.dp)) {
            val waves = Path()
            repeat(4) { line ->
                val y = (line + .5f) * size.height / 4
                waves.moveTo(0f, y)
                repeat(2) { segment ->
                    val x = segment * size.width / 2
                    waves.cubicTo(
                        x + 8.dp.toPx(),
                        y - 6.dp.toPx(),
                        x + 12.dp.toPx(),
                        y + 6.dp.toPx(),
                        x + 20.dp.toPx(),
                        y,
                    )
                }
            }
            drawPath(waves, ink, style = Stroke(1.dp.toPx()))
        }
    }
}

@Composable
private fun LetterFold(compact: Boolean, modifier: Modifier) {
    val dark = LocalOkouColors.current.dark
    val shape = RoundedCornerShape(bottomStart = OkouRadius.card, bottomEnd = OkouRadius.card)
    Box(modifier.clip(shape), contentAlignment = Alignment.BottomCenter) {
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val sides =
                Path().apply {
                    moveTo(0f, 0f)
                    lineTo(w * .5f, h * .56f)
                    lineTo(w, 0f)
                    lineTo(w, h)
                    lineTo(0f, h)
                    close()
                }
            val front =
                Path().apply {
                    moveTo(0f, h)
                    lineTo(w * .338f, h * .38f)
                    lineTo(w * .5f, h * .56f)
                    lineTo(w * .662f, h * .38f)
                    lineTo(w, h)
                    close()
                }
            drawPath(sides, if (dark) Color(0xFF91622B) else Color(0xFFFFD498))
            drawPath(front, if (dark) Color(0xFFAF7636) else Color(0xFFFFEAC9))
        }
        Icon(
            painterResource(UiR.drawable.okou_logomark),
            contentDescription = null,
            modifier =
                if (compact) Modifier.padding(bottom = OkouSpace.two).size(OkouSpace.ten)
                else Modifier.padding(bottom = OkouSpace.sm).size(OkouSpace.xl),
            tint = if (dark) Color(0xFFFFE0AF) else Color(0xFFAE711D),
        )
    }
}
