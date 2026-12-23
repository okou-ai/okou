package ai.okou.android.designsystem.catalog

import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouColors
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.createBitmap

/** The pictures the catalog's result samples show, drawn as iOS `ResultStylesGallery` draws its. */
internal enum class CatalogCover(val width: Int, val height: Int) {
    Slide(960, 540),
    ClassicSlide(768, 576),
    Document(595, 842),
    Website(960, 1_200),
}

@Composable
internal fun rememberCatalogCover(cover: CatalogCover): Painter {
    val okou = LocalOkouColors.current
    val context = LocalContext.current
    return remember(cover, okou) {
        val face = checkNotNull(ResourcesCompat.getFont(context, UiR.font.geist))
        val bitmap = createBitmap(cover.width, cover.height)
        CoverPen(Canvas(bitmap), face, okou).draw(cover)
        BitmapPainter(bitmap.asImageBitmap())
    }
}

private class CoverPen(
    private val canvas: Canvas,
    private val face: Typeface,
    private val okou: OkouColors,
) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun draw(cover: CatalogCover) =
        when (cover) {
            CatalogCover.Slide,
            CatalogCover.ClassicSlide -> slide(cover.width.toFloat(), cover.height.toFloat())
            CatalogCover.Document -> document()
            CatalogCover.Website -> website(cover.width.toFloat())
        }

    private fun slide(width: Float, height: Float) {
        fill(okou.primaryAction)
        val inset = width * 0.067f
        text("Quarterly review", inset, height * 0.45f, 64f, 700, okou.onPrimaryAction)
        text(
            "Q3 results, the plan for Q4, and what we need",
            inset,
            height * 0.57f,
            26f,
            400,
            okou.onPrimaryAction,
        )
    }

    private fun document() {
        val tokens = okou.tokens
        fill(tokens.card)
        text("Launch plan", 56f, 94f, 30f, 700, tokens.foreground)
        text(
            "Goals, owners and dates for the November launch.",
            56f,
            132f,
            14f,
            400,
            tokens.mutedForeground,
        )
        for (line in 0 until 14) {
            val top = 168f + line * 22f
            bar(56f, top, if (line % 4 == 3) 280f else 483f, 9f, tokens.border)
        }
    }

    /** A landing page's first screen: its bar, a headline, one action and a row of cards. */
    private fun website(width: Float) {
        val tokens = okou.tokens
        fill(tokens.background)
        text("Okou", 64f, 78f, 32f, 700, tokens.foreground)
        for (item in 0 until 3) bar(width - 320f + item * 92f, 58f, 64f, 14f, tokens.border)
        text("Page not found,", 64f, 250f, 76f, 700, tokens.foreground)
        text("but here is a map", 64f, 336f, 76f, 700, tokens.foreground)
        bar(64f, 384f, 560f, 16f, tokens.border)
        bar(64f, 444f, 208f, 60f, okou.primaryAction)
        for (card in 0 until 3) {
            bar(64f + card * 288f, 580f, 264f, 320f, okou.tokens.brandSubtle)
        }
    }

    private fun fill(color: Color) = canvas.drawColor(color.toArgb())

    private fun bar(x: Float, y: Float, width: Float, height: Float, color: Color) {
        paint.color = color.toArgb()
        val radius = minOf(height / 2, 20f)
        canvas.drawRoundRect(RectF(x, y, x + width, y + height), radius, radius, paint)
    }

    private fun text(
        text: String,
        x: Float,
        baseline: Float,
        size: Float,
        weight: Int,
        color: Color,
    ) {
        paint.color = color.toArgb()
        paint.textSize = size
        paint.typeface = Typeface.create(face, weight, false)
        canvas.drawText(text, x, baseline, paint)
    }
}
