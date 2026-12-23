package ai.okou.android.chat

import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.feature.browser.R as BrowserR
import ai.okou.android.openWebLink
import ai.okou.android.rememberReducedMotion
import ai.okou.android.web.LocalAuthenticatedWebOpener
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
fun BrowserSessionCard(
    originalUrl: String,
    threadId: String,
    model: BrowserSessionModel?,
    modifier: Modifier = Modifier,
) {
    val waitingForModel = model == null && LocalConversationCardModelsPending.current
    val screenshotWidthPx = remember { intArrayOf(0) }
    if (model != null) {
        LifecycleResumeEffect(model, threadId) {
            model.activate(threadId, screenshotWidthPx[0])
            onPauseOrDispose { model.deactivate(threadId) }
        }
    }
    val entry =
        if (model != null) {
            remember(model, threadId) { model.observe(threadId) }
                .collectAsStateWithLifecycle(
                    remember(model, threadId) { model.currentEntry(threadId) },
                )
                .value
        } else {
            BrowserSessionModel.Entry(reading = waitingForModel)
        }
    val summary = entry.summary
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val unavailable = LocalConversationBrowserUnavailable.current
    val authenticatedWebOpener = LocalAuthenticatedWebOpener.current
    val resolvedUrl = TrustedPlatformUrls.parseTrustedPlatformUrl(originalUrl)
    val openInApp =
        resolvedUrl != null &&
            authenticatedWebOpener != null &&
            authenticatedWebOpener.canOpen(resolvedUrl)
    val cardTitle =
        summary?.name ?: stringResource(BrowserR.string.conversation_browser_session_title)
    ConversationResourceCard(
        modifier.widthIn(max = ConversationResourceCardMediaMaxWidth).fillMaxWidth(),
        contentModifier = Modifier.testTag("browser-session-card"),
        onClick =
            if (waitingForModel) null
            else {
                {
                    if (resolvedUrl == null) {
                        unavailable?.invoke()
                    } else if (
                        !openWebLink(context, resolvedUrl, authenticatedWebOpener, cardTitle)
                    ) {
                        unavailable?.invoke()
                    }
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
                        if (openInApp) {
                            ConversationResourceCardTrailingIcon(
                                UiR.drawable.okou_ic_chevron_right,
                                24.dp,
                            )
                        } else {
                            ConversationResourceCardTrailingIcon(
                                UiR.drawable.okou_ic_open_in_new,
                                20.dp,
                            )
                        }
                    }
                },
            ) {
                ConversationResourceCardTitle(cardTitle)
                if (summary == null && entry.reading) {
                    ConversationActionSkeleton(
                        readScope = threadId,
                        testTag = "browser-session-skeleton",
                        loadingLabel = BrowserR.string.conversation_browser_session_loading,
                        topPadding = 0.dp,
                        lineStyle = MaterialTheme.typography.bodySmall,
                    )
                } else {
                    val status = summary?.status
                    val label =
                        when (status) {
                            BrowserSessionStatus.Live ->
                                BrowserR.string.conversation_browser_session_live
                            BrowserSessionStatus.Stopped ->
                                BrowserR.string.conversation_browser_session_stopped
                            BrowserSessionStatus.AuthorizationRequired ->
                                BrowserR.string.conversation_browser_session_authorization
                            null -> BrowserR.string.conversation_browser_session_read_failed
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
                    model?.onScreenshotWidth(threadId, widthPx)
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
                if (shouldAnimate) tween(OkouMotion.pressMillis, easing = OkouMotion.decelerate)
                else snap(),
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
