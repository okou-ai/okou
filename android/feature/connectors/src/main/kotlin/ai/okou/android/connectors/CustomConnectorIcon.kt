package ai.okou.android.connectors

import ai.okou.android.LocalOkouDarkMode
import ai.okou.android.OkouCategoricalPalette
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImagePainter
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import kotlin.math.abs

internal const val MAX_CUSTOM_CONNECTOR_ICON_BYTES = 131_072
private const val MAX_CUSTOM_CONNECTOR_ICON_BASE64_CHARS =
    ((MAX_CUSTOM_CONNECTOR_ICON_BYTES + 2) / 3) * 4
private const val MAX_CUSTOM_CONNECTOR_ICON_DIMENSION = 2048
private const val PNG_DATA_URL_PREFIX = "data:image/png;base64,"
private const val MIN_PNG_HEADER_BYTES = 33

private val pngSignature = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
private val ihdrChunkType = byteArrayOf(0x49, 0x48, 0x44, 0x52)

internal fun decodeCustomConnectorIconPng(iconDataUrl: String?): ByteArray? {
    if (iconDataUrl == null || !iconDataUrl.startsWith(PNG_DATA_URL_PREFIX)) return null
    val encoded = iconDataUrl.substring(PNG_DATA_URL_PREFIX.length)
    if (encoded.isEmpty() || encoded.length > MAX_CUSTOM_CONNECTOR_ICON_BASE64_CHARS) return null
    val bytes =
        try {
            Base64.getDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            return null
        }
    if (bytes.size !in MIN_PNG_HEADER_BYTES..MAX_CUSTOM_CONNECTOR_ICON_BYTES) return null
    for (index in pngSignature.indices) {
        if (bytes[index] != pngSignature[index]) return null
    }
    if (readBigEndianInt(bytes, 8) != 13) return null
    for (index in ihdrChunkType.indices) {
        if (bytes[12 + index] != ihdrChunkType[index]) return null
    }
    val width = readBigEndianInt(bytes, 16)
    val height = readBigEndianInt(bytes, 20)
    if (
        width !in 1..MAX_CUSTOM_CONNECTOR_ICON_DIMENSION ||
            height !in 1..MAX_CUSTOM_CONNECTOR_ICON_DIMENSION
    ) {
        return null
    }
    return bytes
}

private fun readBigEndianInt(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xFF) shl 24) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
        (bytes[offset + 3].toInt() and 0xFF)

internal data class CustomConnectorMonogramColors(val container: Color, val content: Color)

internal fun customConnectorMonogramColorIndex(id: String): Int {
    if (id.isEmpty()) return (0x811c9dc5L % OkouCategoricalPalette.size.toLong()).toInt()
    var hash = 0x811c9dc5.toInt()
    for (index in id.indices) {
        hash = hash xor id[index].code
        hash *= 0x01000193
    }
    return (abs(hash.toLong()) % OkouCategoricalPalette.size.toLong()).toInt()
}

internal fun customConnectorMonogramColors(
    id: String,
    dark: Boolean,
    colorScheme: ColorScheme,
): CustomConnectorMonogramColors {
    val index = customConnectorMonogramColorIndex(id)
    return CustomConnectorMonogramColors(
        container = OkouCategoricalPalette.colorForIndex(index, dark),
        content = OkouCategoricalPalette.foregroundColor(dark, colorScheme),
    )
}

internal fun customConnectorMonogram(displayName: String): String {
    val trimmed = displayName.trim()
    if (trimmed.isEmpty()) return "?"
    var index = 0
    while (index < trimmed.length) {
        val codePoint = trimmed.codePointAt(index)
        if (Character.isLetter(codePoint)) {
            return String(Character.toChars(codePoint)).uppercase(Locale.ROOT)
        }
        index += Character.charCount(codePoint)
    }
    val first = trimmed.codePointAt(0)
    return String(Character.toChars(first)).uppercase(Locale.ROOT)
}

private fun customConnectorIconCacheKey(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val hex = StringBuilder(digest.size * 2)
    for (byte in digest) {
        val value = byte.toInt() and 0xFF
        hex.append("0123456789abcdef"[value ushr 4])
        hex.append("0123456789abcdef"[value and 0x0F])
    }
    return "custom-connector-icon:$hex"
}

@Composable
fun CustomConnectorMark(
    id: String,
    displayName: String,
    iconDataUrl: String?,
    size: Dp,
    modifier: Modifier = Modifier,
) {
    val pngBytes = remember(iconDataUrl) { decodeCustomConnectorIconPng(iconDataUrl) }
    if (pngBytes == null) {
        CustomConnectorMonogram(id, displayName, size, modifier)
        return
    }
    val cacheKey = remember(pngBytes) { customConnectorIconCacheKey(pngBytes) }
    key(cacheKey) {
        val context = LocalPlatformContext.current
        val edge = with(LocalDensity.current) { size.roundToPx().coerceAtLeast(1) }
        val request =
            remember(context, cacheKey, edge) {
                ImageRequest.Builder(context)
                    .data(pngBytes)
                    .size(edge)
                    .memoryCacheKey(cacheKey)
                    .build()
            }
        val painter = rememberAsyncImagePainter(request)
        val loadState by painter.state.collectAsStateWithLifecycle()
        if (loadState is AsyncImagePainter.State.Error) {
            CustomConnectorMonogram(id, displayName, size, modifier)
        } else {
            val loaded = loadState is AsyncImagePainter.State.Success
            Box(modifier.size(size), contentAlignment = Alignment.Center) {
                if (!loaded) {
                    CustomConnectorMonogram(id, displayName, size)
                }
                Image(
                    painter = painter,
                    contentDescription = null,
                    modifier =
                        Modifier.size(size)
                            .clip(RoundedCornerShape(6.dp))
                            .then(
                                if (loaded) Modifier.testTag("custom-connector-icon-image")
                                else Modifier,
                            ),
                    contentScale = ContentScale.Fit,
                )
            }
        }
    }
}

@Composable
private fun CustomConnectorMonogram(
    id: String,
    displayName: String,
    size: Dp,
    modifier: Modifier = Modifier,
) {
    val colorScheme = MaterialTheme.colorScheme
    val dark = LocalOkouDarkMode.current || colorScheme.surface.luminance() < 0.5f
    val monogramColors =
        remember(id, dark, colorScheme.surface) {
            customConnectorMonogramColors(id, dark, colorScheme)
        }
    val letter = remember(displayName) { customConnectorMonogram(displayName) }
    val fontSize = with(LocalDensity.current) { (size * 0.45f).coerceAtLeast(10.dp).toSp() }
    Box(
        modifier
            .size(size)
            .clip(CircleShape)
            .background(monogramColors.container)
            .testTag("custom-connector-icon-monogram")
            .clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = letter,
            color = monogramColors.content,
            fontSize = fontSize,
            lineHeight = fontSize,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.sp,
            maxLines = 1,
            softWrap = false,
        )
    }
}
