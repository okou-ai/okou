package ai.okou.android

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import kotlin.math.abs

/**
 * Shared 12-color categorical palette registered in `android/design/shared/foundations.md`.
 *
 * Every light swatch maintains >= 4.5:1 contrast with white foreground text and >= 3:1 contrast
 * against light surfaces across all 8 palettes; every dark swatch maintains >= 4.5:1 contrast with
 * the dark scheme's surface color and >= 3:1 contrast against dark surfaces across all 8 palettes.
 */
object OkouCategoricalPalette {
    val light: List<Color> =
        listOf(
            Color(0xFF2563EB),
            Color(0xFFC2410C),
            Color(0xFF047857),
            Color(0xFF7C3AED),
            Color(0xFFBE185D),
            Color(0xFF0E7490),
            Color(0xFFA16207),
            Color(0xFF4338CA),
            Color(0xFFBE123C),
            Color(0xFF0F766E),
            Color(0xFF7E22CE),
            Color(0xFF0369A1),
        )

    val dark: List<Color> =
        listOf(
            Color(0xFF60A5FA),
            Color(0xFFFB923C),
            Color(0xFF34D399),
            Color(0xFFA78BFA),
            Color(0xFFF472B6),
            Color(0xFF22D3EE),
            Color(0xFFFBBF24),
            Color(0xFF818CF8),
            Color(0xFFFB7185),
            Color(0xFF2DD4BF),
            Color(0xFFC084FC),
            Color(0xFF38BDF8),
        )

    val size: Int = light.size

    fun colorForIndex(index: Int, dark: Boolean): Color {
        val palette = if (dark) this.dark else light
        return palette[Math.floorMod(index, palette.size)]
    }

    /** FNV-1a over UTF-16 code units, preserving the connector monogram colors. */
    fun monogramColor(id: String, dark: Boolean): Color {
        var hash = 0x811c9dc5.toInt()
        for (char in id) {
            hash = (hash xor char.code) * 0x01000193
        }
        val magnitude = if (id.isEmpty()) 0x811c9dc5L else abs(hash.toLong())
        return colorForIndex((magnitude % size).toInt(), dark)
    }

    fun foregroundColor(dark: Boolean, colorScheme: ColorScheme): Color =
        if (dark) colorScheme.surface else Color.White
}
