package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.OkouMotion
import ai.okou.android.R
import ai.okou.android.api.boundedTransportRetryDelayMillis
import ai.okou.android.api.isAllowedTransportUrl
import ai.okou.android.api.retryBoundedRead
import ai.okou.android.artifacts.ArtifactImageFiles
import ai.okou.android.artifacts.imageVersion
import ai.okou.android.openWebLink
import ai.okou.android.rememberReducedMotion
import android.graphics.Bitmap
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.IOException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal val LocalBrowserSessions = staticCompositionLocalOf<BrowserSessionModel?> { null }

@Composable
internal fun BrowserSessionCard(
    block: ConversationActionBlock.BrowserSession,
    modifier: Modifier = Modifier,
) {
    val model = LocalBrowserSessions.current
    val waitingForModel = model == null && LocalConversationCardModelsPending.current
    var resumeToken by remember(model, block.threadId) { mutableStateOf<Int?>(null) }
    var nextResumeToken by remember(model, block.threadId) { mutableIntStateOf(0) }
    if (model != null) {
        LifecycleResumeEffect(model, block.threadId) {
            resumeToken = ++nextResumeToken
            model.activate(block.threadId)
            onPauseOrDispose {
                resumeToken = null
                model.deactivate(block.threadId)
            }
        }
    }
    val entries = model?.state?.collectAsStateWithLifecycle()?.value
    val entry =
        entries?.get(block.threadId)
            ?: BrowserSessionModel.Entry(reading = model != null || waitingForModel)
    val summary = entry.summary
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val unavailable = LocalConversationBrowserUnavailable.current
    ConversationResourceCard(
        modifier.widthIn(max = ConversationResourceCardMediaMaxWidth).fillMaxWidth(),
        contentModifier = Modifier.testTag("browser-session-card"),
        onClick =
            if (waitingForModel) null
            else {
                {
                    val url = TrustedPlatformUrls.parseTrustedPlatformUrl(block.originalUrl)
                    if (url == null || !openWebLink(context, url)) unavailable?.invoke()
                }
            },
    ) { cardContent ->
        Column(cardContent) {
            ConversationResourceCardHeader(
                modifier = Modifier.testTag("browser-session-header"),
                leading = {
                    Icon(painterResource(R.drawable.ic_language), null, Modifier.size(20.dp))
                },
                trailing = {
                    if (!waitingForModel) {
                        ConversationResourceCardTrailingIcon(R.drawable.ic_open_in_new, 20.dp)
                    }
                },
            ) {
                ConversationResourceCardTitle(
                    summary?.name ?: stringResource(R.string.conversation_browser_session_title),
                )
                if (summary == null && entry.reading) {
                    ConversationActionSkeleton(block.threadId, "browser-session-skeleton")
                } else {
                    val status = summary?.status
                    val label =
                        when (status) {
                            BrowserSessionStatus.Live -> R.string.conversation_browser_session_live
                            BrowserSessionStatus.Stopped ->
                                R.string.conversation_browser_session_stopped
                            BrowserSessionStatus.AuthorizationRequired ->
                                R.string.conversation_browser_session_authorization
                            null -> R.string.conversation_browser_session_read_failed
                        }
                    Text(
                        stringResource(label),
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodySmall,
                        color =
                            when (status) {
                                BrowserSessionStatus.Live -> colors.primary
                                BrowserSessionStatus.AuthorizationRequired -> colors.error
                                BrowserSessionStatus.Stopped,
                                null -> colors.onSurfaceVariant
                            },
                    )
                }
            }
            BrowserSessionScreenshot(
                model?.images,
                block.threadId,
                summary?.screenshotUrl,
                resumeToken,
            )
        }
    }
}

private data class LoadedBrowserScreenshot(
    val version: String,
    val edge: Int,
    val bitmap: Bitmap,
    val newlyLoaded: Boolean,
)

@Composable
private fun BrowserSessionScreenshot(
    images: ArtifactImageFiles?,
    threadId: String,
    source: String?,
    resumeToken: Int?,
) {
    BoxWithConstraints(
        Modifier.fillMaxWidth()
            .aspectRatio(16f / 10)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        val edge = with(LocalDensity.current) { maxWidth.roundToPx().coerceAtMost(2048) }
        val url =
            remember(source) {
                source?.toHttpUrlOrNull()?.takeIf {
                    isAllowedTransportUrl(it, allowLoopbackCleartext = BuildConfig.DEBUG)
                }
            }
        val version =
            remember(url, threadId) { url?.let { imageVersion("browser-session:$threadId", it) } }
        val cached =
            remember(images, version, edge) {
                if (images != null && version != null && edge > 0)
                    images.cachedBitmap(version, edge)?.let {
                        LoadedBrowserScreenshot(version, edge, it, newlyLoaded = false)
                    }
                else null
            }
        var loaded by remember(images, threadId) { mutableStateOf<LoadedBrowserScreenshot?>(null) }
        val displayed =
            when {
                images == null || url == null || version == null || edge <= 0 -> null
                cached != null -> cached
                else -> loaded
            }
        LaunchedEffect(images, source, version, edge, resumeToken) {
            if (images == null || url == null || version == null || edge <= 0) {
                loaded = null
                return@LaunchedEffect
            }
            if (cached != null) {
                loaded = cached
                return@LaunchedEffect
            }
            if (resumeToken == null || (loaded?.version == version && loaded?.edge == edge)) {
                return@LaunchedEffect
            }
            var result: Bitmap? = null
            val failure =
                retryBoundedRead(
                    canRead = { isActive },
                    retryDelay = { error, retries ->
                        error.boundedTransportRetryDelayMillis(retries)
                    },
                ) {
                    try {
                        result = images.bitmap(url, version, edge)
                        null
                    } catch (error: IOException) {
                        error
                    }
                }
            ensureActive()
            loaded =
                if (failure == null && result != null) {
                    LoadedBrowserScreenshot(version, edge, checkNotNull(result), newlyLoaded = true)
                } else {
                    null
                }
        }
        val reducedMotion = rememberReducedMotion()
        val opacity by
            animateFloatAsState(
                if (displayed != null) 1f else 0f,
                if (reducedMotion || displayed?.newlyLoaded != true) snap()
                else tween(OkouMotion.Short3, easing = OkouMotion.Enter),
                label = "browser-session-screenshot",
            )
        displayed?.bitmap?.let {
            Image(
                remember(it) { it.asImageBitmap() },
                contentDescription = null,
                Modifier.fillMaxSize()
                    .graphicsLayer { alpha = opacity }
                    .testTag("browser-session-screenshot"),
                contentScale = ContentScale.Fit,
            )
        }
    }
}
