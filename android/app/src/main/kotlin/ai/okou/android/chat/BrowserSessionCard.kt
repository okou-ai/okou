package ai.okou.android.chat

import ai.okou.android.OkouMotion
import ai.okou.android.R
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.openWebLink
import ai.okou.android.rememberReducedMotion
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun BrowserSessionCard(
    block: ConversationActionBlock.BrowserSession,
    modifier: Modifier = Modifier,
) {
    val model = LocalConversationActionCards.current?.browserSessions
    val waitingForModel = model == null && LocalConversationCardModelsPending.current
    val screenshotWidthPx = remember { intArrayOf(0) }
    if (model != null) {
        LifecycleResumeEffect(model, block.threadId) {
            model.activate(block.threadId, screenshotWidthPx[0])
            onPauseOrDispose { model.deactivate(block.threadId) }
        }
    }
    val entry =
        if (model != null) {
            remember(model, block.threadId) { model.observe(block.threadId) }
                .collectAsStateWithLifecycle(
                    remember(model, block.threadId) { model.currentEntry(block.threadId) },
                )
                .value
        } else {
            BrowserSessionModel.Entry(reading = waitingForModel)
        }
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
                    Icon(painterResource(UiR.drawable.okou_ic_language), null, Modifier.size(20.dp))
                },
                trailing = {
                    if (!waitingForModel) {
                        ConversationResourceCardTrailingIcon(
                            UiR.drawable.okou_ic_open_in_new,
                            20.dp,
                        )
                    }
                },
            ) {
                ConversationResourceCardTitle(
                    summary?.name ?: stringResource(R.string.conversation_browser_session_title),
                )
                if (summary == null && entry.reading) {
                    ConversationActionSkeleton(
                        readScope = block.threadId,
                        testTag = "browser-session-skeleton",
                        loadingLabel = R.string.conversation_browser_session_loading,
                        topPadding = 0.dp,
                        lineStyle = MaterialTheme.typography.bodySmall,
                    )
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
                screenshot = entry.screenshot,
                onWidthChanged = { widthPx ->
                    screenshotWidthPx[0] = widthPx
                    model?.onScreenshotWidth(block.threadId, widthPx)
                },
            )
        }
    }
}

@Composable
private fun BrowserSessionScreenshot(
    screenshot: LoadedBrowserScreenshot?,
    onWidthChanged: (Int) -> Unit,
) {
    Box(
        Modifier.fillMaxWidth()
            .aspectRatio(16f / 10)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .onSizeChanged { size -> onWidthChanged(size.width) },
    ) {
        val reducedMotion = rememberReducedMotion()
        val targetOpacity = if (screenshot != null) 1f else 0f
        val shouldAnimate = !reducedMotion && screenshot?.newlyLoaded == true
        val animatedOpacity by
            animateFloatAsState(
                targetOpacity,
                if (shouldAnimate) tween(OkouMotion.Short3, easing = OkouMotion.Enter) else snap(),
                label = "browser-session-screenshot",
            )
        val opacity = if (shouldAnimate) animatedOpacity else targetOpacity
        screenshot?.bitmap?.let {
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
