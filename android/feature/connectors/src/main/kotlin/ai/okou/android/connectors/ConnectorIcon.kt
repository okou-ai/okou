package ai.okou.android.connectors

import ai.okou.android.LocalOkouDarkMode
import ai.okou.android.OkouMotion
import ai.okou.android.api.imageVersion
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberReducedMotion
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.annotation.ExperimentalCoilApi
import coil3.compose.AsyncImageModelEqualityDelegate
import coil3.compose.AsyncImagePainter
import coil3.compose.LocalAsyncImageModelEqualityDelegate
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import coil3.decode.DataSource
import coil3.request.CachePolicy
import coil3.request.ImageRequest

private val connectorIconInversion =
    ColorFilter.colorMatrix(
        ColorMatrix().apply {
            setToScale(-1f, -1f, -1f, 1f)
            this[0, 4] = 255f
            this[1, 4] = 255f
            this[2, 4] = 255f
        },
    )

@Composable
internal fun ConnectorIcon(icon: ConnectorBrandIcon?) {
    Box(
        Modifier.size(48.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center,
    ) {
        ConnectorMark(icon, 24.dp)
    }
}

@Composable
internal fun ConnectorVisualIcon(visual: ConnectorVisual) {
    Box(
        Modifier.size(48.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center,
    ) {
        ConnectorVisualMark(visual, 24.dp)
    }
}

@Composable
fun ConnectorVisualMark(visual: ConnectorVisual, size: Dp, modifier: Modifier = Modifier) {
    when (visual) {
        is ConnectorVisual.Brand -> ConnectorMark(visual.icon, size, modifier)
        is ConnectorVisual.Custom ->
            CustomConnectorMark(
                id = visual.id,
                displayName = visual.displayName,
                iconDataUrl = visual.iconDataUrl,
                size = size,
                modifier = modifier,
            )
    }
}

@OptIn(ExperimentalCoilApi::class)
@Composable
fun ConnectorMark(
    icon: ConnectorBrandIcon?,
    size: Dp,
    modifier: Modifier = Modifier,
    placeholder: (@Composable () -> Unit)? = null,
) {
    Box(modifier.size(size)) {
        if (icon != null)
            key(icon.url) {
                val context = LocalPlatformContext.current
                val allowNetwork = rememberDestinationActivated()
                // Both surfaces use one decode sized for the 24dp detail mark at the maximum scale.
                val edge = with(LocalDensity.current) { 72.dp.roundToPx() }
                val request =
                    remember(context, icon.url, edge, allowNetwork) {
                        val cacheKey = imageVersion("connector", icon.url)
                        ImageRequest.Builder(context)
                            .data(icon.url.toString())
                            .size(edge)
                            .decoderFactory(connectorSvgDecoder)
                            .diskCacheKey(cacheKey)
                            .memoryCacheKey(cacheKey)
                            .networkCachePolicy(
                                if (allowNetwork) CachePolicy.ENABLED else CachePolicy.DISABLED,
                            )
                            .build()
                    }
                CompositionLocalProvider(
                    LocalAsyncImageModelEqualityDelegate provides
                        AsyncImageModelEqualityDelegate.AllProperties,
                ) {
                    val painter = rememberAsyncImagePainter(request)
                    val loadState by painter.state.collectAsStateWithLifecycle()
                    val result = (loadState as? AsyncImagePainter.State.Success)?.result
                    if (result == null) placeholder?.invoke()
                    val cached = result?.dataSource == DataSource.MEMORY_CACHE
                    val invert = icon.invertInDarkMode && LocalOkouDarkMode.current
                    val opacity =
                        if (cached || rememberReducedMotion()) null
                        else
                            animateFloatAsState(
                                targetValue = if (result != null) 1f else 0f,
                                animationSpec = tween(OkouMotion.Short3, easing = OkouMotion.Enter),
                            )
                    Image(
                        painter = painter,
                        contentDescription = null,
                        modifier =
                            Modifier.size(size).clipToBounds().graphicsLayer {
                                scaleX = icon.scale
                                scaleY = icon.scale
                                alpha = opacity?.value ?: 1f
                            },
                        colorFilter = connectorIconInversion.takeIf { invert },
                        contentScale = ContentScale.Fit,
                    )
                }
            }
    }
}
