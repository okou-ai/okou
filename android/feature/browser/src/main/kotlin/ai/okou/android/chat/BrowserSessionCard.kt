package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.ChatCardSummary
import ai.okou.android.designsystem.components.content.OkouPicturePlaceholder
import ai.okou.android.designsystem.components.content.OkouPreviewState
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.feature.browser.R as BrowserR
import ai.okou.android.openWebLink
import ai.okou.android.rememberReducedMotion
import ai.okou.android.web.LocalAuthenticatedWebOpener
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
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
        DisposableEffect(model, threadId) {
            model.mount(threadId)
            onDispose { model.unmount(threadId) }
        }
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
    val context = LocalContext.current
    val unavailable = LocalConversationBrowserUnavailable.current
    val authenticatedWebOpener = LocalAuthenticatedWebOpener.current
    val resolvedUrl = TrustedPlatformUrls.parseTrustedPlatformUrl(originalUrl)
    val title = stringResource(BrowserR.string.conversation_browser_session_title)
    val name = summary?.name?.takeIf { it != title }
    val interactive = LocalDestinationInteractive.current
    val latestInteractive by rememberUpdatedState(interactive)
    val status =
        when (summary?.status) {
            BrowserSessionStatus.Live -> BrowserR.string.conversation_browser_session_open
            BrowserSessionStatus.Stopped -> BrowserR.string.conversation_browser_session_stopped
            BrowserSessionStatus.AuthorizationRequired ->
                BrowserR.string.conversation_browser_session_authorization
            null ->
                if (entry.reading) BrowserR.string.conversation_browser_session_loading
                else BrowserR.string.conversation_browser_session_read_failed
        }
    ChatCardSummary(
        title = title,
        icon = UiR.drawable.okou_ic_language,
        subtitle = name,
        status = stringResource(status),
        modifier =
            modifier
                .widthIn(max = ConversationResourceCardMediaMaxWidth)
                .conversationFrame()
                .testTag("browser-session-card")
                .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
                .focusProperties { if (!interactive) canFocus = false }
                .onSizeChanged {
                    screenshotWidthPx[0] = it.width
                    model?.onScreenshotWidth(threadId, it.width)
                },
        showsDisclosure = !waitingForModel,
        onClick =
            if (waitingForModel) null
            else {
                {
                    if (
                        latestInteractive &&
                            (resolvedUrl == null ||
                                !openWebLink(
                                    context,
                                    resolvedUrl,
                                    authenticatedWebOpener,
                                    name ?: title,
                                ))
                    )
                        unavailable?.invoke()
                }
            },
        media = { BrowserSessionScreenshot(entry) },
    )
}

/** Reserve the viewport before the first read and discard its pixels as soon as access is lost. */
@Composable
private fun BrowserSessionScreenshot(entry: BrowserSessionModel.Entry) {
    val screenshot = entry.screenshot
    Box(
        Modifier.fillMaxWidth()
            .aspectRatio(16f / 10)
            // The neutral state-hover ground iOS puts behind a picture that has not loaded.
            .background(LocalOkouColors.current.fillHover),
    ) {
        if (screenshot == null) {
            val summary = entry.summary
            val placeholder =
                when (summary?.status) {
                    BrowserSessionStatus.Live ->
                        if (summary.screenshotUrl.isNullOrBlank()) {
                            OkouPreviewState.Placeholder(
                                UiR.drawable.okou_ic_language,
                                stringResource(BrowserR.string.conversation_browser_no_screenshot),
                                BrowserR.drawable.okou_browser_blank,
                            )
                        } else OkouPreviewState.Placeholder(UiR.drawable.okou_ic_language)
                    BrowserSessionStatus.AuthorizationRequired ->
                        OkouPreviewState.Placeholder(UiR.drawable.okou_ic_lock)
                    BrowserSessionStatus.Stopped ->
                        OkouPreviewState.Placeholder(UiR.drawable.okou_ic_circle_pause)
                    null ->
                        OkouPreviewState.Placeholder(
                            if (entry.reading) UiR.drawable.okou_ic_language
                            else UiR.drawable.okou_ic_circle_alert,
                        )
                }
            OkouPicturePlaceholder(placeholder, illustrationWidth = 144.dp)
            return@Box
        }
        val bitmap = screenshot.bitmap
        val fadesIn = screenshot.newlyLoaded && !rememberReducedMotion()
        val opacity = remember(bitmap) { Animatable(if (fadesIn) 0f else 1f) }
        LaunchedEffect(opacity) { if (fadesIn) opacity.animateTo(1f, OkouMotion.press()) }
        Image(
            remember(bitmap) { bitmap.asImageBitmap() },
            contentDescription = null,
            Modifier.fillMaxSize()
                .graphicsLayer { alpha = opacity.value }
                .testTag("browser-session-screenshot"),
            contentScale = ContentScale.Fit,
        )
    }
}
