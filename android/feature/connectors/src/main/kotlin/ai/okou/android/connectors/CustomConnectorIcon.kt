package ai.okou.android.connectors

import ai.okou.android.LocalOkouDarkMode
import ai.okou.android.OkouCategoricalPalette
import ai.okou.android.OkouMonogramAvatar
import ai.okou.android.designsystem.components.identity.okouAvatarInitial
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.LocalPlatformContext
import coil3.compose.asPainter
import coil3.imageLoader
import coil3.memory.MemoryCache
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.size.Precision
import coil3.size.Scale
import java.lang.ref.WeakReference
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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

internal fun customConnectorMonogramColors(
    id: String,
    dark: Boolean,
    colorScheme: ColorScheme,
): CustomConnectorMonogramColors {
    return CustomConnectorMonogramColors(
        container = OkouCategoricalPalette.monogramColor(id, dark),
        content = OkouCategoricalPalette.foregroundColor(dark, colorScheme),
    )
}

internal fun customConnectorMonogram(displayName: String): String =
    okouAvatarInitial(displayName) { Character.isLetter(it.codePointAt(0)) }
        ?: okouAvatarInitial(displayName)
        ?: "?"

private fun customConnectorIconCacheKey(bytes: ByteArray, edge: Int): MemoryCache.Key {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val hex = StringBuilder(digest.size * 2)
    for (byte in digest) {
        val value = byte.toInt() and 0xFF
        hex.append("0123456789abcdef"[value ushr 4])
        hex.append("0123456789abcdef"[value and 0x0F])
    }
    return MemoryCache.Key("custom-connector-icon:$hex:$edge")
}

// A remounted row can draw a Coil hit immediately without hashing the data URL on main.
// Keep neither the source payload nor a second copy of the image alive.
private class RecentIcon(val source: WeakReference<String>, val key: MemoryCache.Key)

private val recentIcons by lazy { LruCache<Pair<String, Int>, RecentIcon>(64) }

@Composable
private fun rememberCustomConnectorPainter(id: String, dataUrl: String, size: Dp): Painter? {
    val context = LocalPlatformContext.current
    val loader = context.imageLoader
    val edge = with(LocalDensity.current) { size.roundToPx().coerceAtLeast(1) }
    val state =
        remember(loader, id, dataUrl, edge) {
            val recent = recentIcons.get(id to edge)?.takeIf { it.source.get() == dataUrl }
            mutableStateOf(recent?.let { loader.memoryCache?.get(it.key)?.image })
        }
    val image = state.value
    if (image != null) return remember(context, image) { image.asPainter(context) }

    LaunchedEffect(state) {
        state.value =
            withContext(Dispatchers.Default) {
                val bytes = decodeCustomConnectorIconPng(dataUrl) ?: return@withContext null
                val key = customConnectorIconCacheKey(bytes, edge)
                val request =
                    ImageRequest.Builder(context)
                        .data(bytes)
                        .size(edge)
                        .scale(Scale.FIT)
                        .precision(Precision.INEXACT)
                        .memoryCacheKey(key)
                        .build()
                val result = loader.execute(request) as? SuccessResult ?: return@withContext null
                recentIcons.put(id to edge, RecentIcon(WeakReference(dataUrl), key))
                result.image
            }
    }
    return null
}

@Composable
fun CustomConnectorMark(
    id: String,
    displayName: String,
    iconDataUrl: String?,
    size: Dp,
    modifier: Modifier = Modifier,
) {
    val painter = iconDataUrl?.let { rememberCustomConnectorPainter(id, it, size) }
    if (painter == null) {
        CustomConnectorMonogram(id, displayName, size, modifier)
    } else {
        Image(
            painter = painter,
            contentDescription = null,
            modifier =
                modifier
                    .size(size)
                    .clip(RoundedCornerShape(6.dp))
                    .testTag("custom-connector-icon-image"),
            contentScale = ContentScale.Fit,
        )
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
    val dark = LocalOkouDarkMode.current
    val monogramColors =
        remember(id, dark, colorScheme.surface) {
            customConnectorMonogramColors(id, dark, colorScheme)
        }
    val letter = remember(displayName) { customConnectorMonogram(displayName) }
    OkouMonogramAvatar(
        initial = letter,
        size = size,
        contentColor = monogramColors.content,
        containerColor = monogramColors.container,
        modifier = modifier.testTag("custom-connector-icon-monogram"),
    )
}
