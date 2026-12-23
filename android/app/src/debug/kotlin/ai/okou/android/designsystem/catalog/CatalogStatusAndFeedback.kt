package ai.okou.android.designsystem.catalog

import ai.okou.android.ChatFeedbackContent
import ai.okou.android.ChatFeedbackSnackbar
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouLinearProgressIndicator
import ai.okou.android.R as AppR
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.chat.ChatRunningWave
import ai.okou.android.chat.ConversationThinkingMark
import ai.okou.android.chat.STATIC_RUNNING_FRAME
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.OkouPictureLoading
import ai.okou.android.designsystem.components.statusandfeedback.OkouBanner
import ai.okou.android.designsystem.components.statusandfeedback.OkouBannerAction
import ai.okou.android.designsystem.components.statusandfeedback.OkouBannerTone
import ai.okou.android.designsystem.components.statusandfeedback.OkouChatSkeleton
import ai.okou.android.designsystem.components.statusandfeedback.OkouEmptyState
import ai.okou.android.designsystem.components.statusandfeedback.OkouLoadErrorRow
import ai.okou.android.designsystem.components.statusandfeedback.OkouLoadingMark
import ai.okou.android.designsystem.components.statusandfeedback.OkouLoadingRow
import ai.okou.android.designsystem.components.statusandfeedback.OkouRunningBadge
import ai.okou.android.designsystem.components.statusandfeedback.OkouRunningSpinner
import ai.okou.android.designsystem.components.statusandfeedback.OkouUnreadBadge
import ai.okou.android.designsystem.components.statusandfeedback.OkouUsageMeter
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.rememberReducedMotion
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay

/**
 * The Status & feedback page, mirroring iOS `OkouCatalogStatusPage` section for section (Running,
 * Loading & failed reads, Skeleton, Banners, Chat feedback with its sync gallery, Empty states,
 * Usage), with the rest of the group on Android after each section's iOS samples.
 */
@Composable
internal fun CatalogStatusAndFeedback() {
    val open = LocalCatalogOpen.current
    OkouCatalogPage(CatalogPage.StatusAndFeedback) {
        OkouCatalogSection("Running", source = "Okou, over Material 3 · Badge") {
            StatusSampleLine("The transcript's working line") {
                ConversationThinkingMark(rememberCatalogFrame())
            }
            StatusSampleLine("Working chat preview") {
                ChatRunningWave(rememberCatalogFrame(), row = 0)
            }
            StatusSampleLine("A working chat in the inbox") { OkouRunningSpinner() }
            StatusSampleLine("Something unread behind a button") {
                OkouUnreadBadge(visible = true) { BadgedGlyph(UiR.drawable.okou_ic_more_vert) }
            }
            StatusSampleLine("A working chat inside a folded project") {
                OkouRunningBadge(visible = true) { BadgedGlyph(UiR.drawable.okou_ic_folder) }
            }
        }
        OkouCatalogSection(
            "Loading & failed reads",
            source = "Okou, with Material 3 progress indicators",
        ) {
            StatusSampleLine("The launch screen, and a session being restored") {
                OkouLoadingMark()
            }
            OkouLoadingRow("Loading connectors…")
            OkouLoadErrorRow(message = "Connectors could not be loaded.", onRetry = {})
            CatalogSampleLabel("A page refreshing what it already shows")
            OkouLinearProgressIndicator(Modifier.fillMaxWidth())
        }
        OkouCatalogSection("Skeleton", source = "Okou") {
            OkouChatSkeleton(Modifier.height(280.dp))
            CatalogSampleLabel("A picture on its way")
            Box(
                Modifier.width(OkouControl.mediaTileWidth)
                    .height(OkouControl.cardMediaHeight)
                    .clip(StatusTileShape)
                    .background(MaterialTheme.colorScheme.background)
                    .border(
                        OkouSpace.hairline,
                        LocalOkouColors.current.tokens.border,
                        StatusTileShape,
                    )
                    .padding(OkouSpace.hairline),
            ) {
                OkouPictureLoading(icon = UiR.drawable.okou_ic_image)
            }
        }
        OkouCatalogSection("Banners", source = "Okou") {
            OkouBanner(
                "Chats are taking longer than usual to update.",
                icon = UiR.drawable.okou_ic_update,
            )
            OkouBanner(
                "Your draft could not be saved on this device.",
                icon = UiR.drawable.okou_ic_message_circle_warning,
                tone = OkouBannerTone.Problem,
                onDismiss = {},
            ) {
                OkouBannerAction("Try again", onClick = {})
            }
        }
        OkouCatalogSection("Chat feedback", source = "Material 3 · Snackbar") {
            CatalogFeedback(
                ChatFeedbackContent(
                    message = "Chat archived",
                    actionLabel = "Undo",
                    enabled = true,
                    showDismiss = true,
                    icon = AppR.drawable.ic_check_circle,
                ),
            )
            CatalogFeedback(
                ChatFeedbackContent(
                    message = "Automation enabled",
                    actionLabel = null,
                    enabled = true,
                    showDismiss = false,
                    icon = AppR.drawable.ic_check_circle,
                ),
            )
            CatalogPageLink(CatalogPage.ChatSyncFeedback) { open(CatalogPage.ChatSyncFeedback) }
        }
        OkouCatalogSection("Empty states", source = "Okou") {
            OkouEmptyState(
                "No results",
                icon = UiR.drawable.okou_ic_search,
                modifier = Modifier.height(260.dp),
                description = "Try another search.",
            )
            OkouEmptyState(
                "Unable to load chat",
                icon = UiR.drawable.okou_ic_message_circle_warning,
                modifier = Modifier.height(320.dp),
                description = "Check your connection and try again. Your draft is still here.",
            ) {
                OkouActionButton(
                    label = "Try again",
                    onClick = {},
                    treatment = OkouActionTreatment.Outline,
                    isCapsule = false,
                )
            }
        }
        OkouCatalogSection("Usage", source = "Okou") {
            val shape = RoundedCornerShape(OkouRadius.card)
            val tokens = LocalOkouColors.current.tokens
            Column(
                Modifier.fillMaxWidth()
                    .background(tokens.card, shape)
                    .border(OkouSpace.hairline, tokens.border, shape)
                    .padding(OkouSpace.lg),
            ) {
                OkouUsageMeter(
                    "5-hour limit",
                    remaining = 64.0,
                    valueLabel = "64% remaining",
                    resetLabel = "Resets in 2 hr 10 min",
                )
                HorizontalDivider(thickness = OkouSpace.hairline, color = tokens.border)
                OkouUsageMeter(
                    "Weekly limit",
                    remaining = 18.0,
                    valueLabel = "18% remaining",
                    resetLabel = "Resets ${weeklyReset()}",
                )
                HorizontalDivider(thickness = OkouSpace.hairline, color = tokens.border)
                OkouUsageMeter("Weekly limit", remaining = 0.0, valueLabel = "Limit reached")
            }
        }
    }
}

private val StatusTileShape = RoundedCornerShape(OkouRadius.chat)

/** iOS's catalog footnote beside a running sample, in supporting grey. */
private val StatusNoteStyle: TextStyle
    @Composable
    get() = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp)

@Composable
private fun StatusSampleLine(note: String, mark: @Composable () -> Unit) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // One slot for marks of every size, so the notes share an edge.
        Box(Modifier.width(OkouIconSize.standard + OkouSpace.sm), Alignment.Center) { mark() }
        Text(note, color = MaterialTheme.colorScheme.onSurfaceVariant, style = StatusNoteStyle)
    }
}

@Composable
private fun BadgedGlyph(icon: Int) {
    Icon(
        painterResource(icon),
        contentDescription = null,
        modifier = Modifier.size(OkouIconSize.standard),
        tint = MaterialTheme.colorScheme.onSurface,
    )
}

/** The running clock the transcript passes its thinking mark; still with reduced motion. */
@Composable
private fun rememberCatalogFrame(): LongState {
    val frame = remember { mutableLongStateOf(STATIC_RUNNING_FRAME) }
    val reduced = rememberReducedMotion()
    LaunchedEffect(reduced) {
        if (reduced) frame.longValue = STATIC_RUNNING_FRAME
        else while (true) withInfiniteAnimationFrameNanos { frame.longValue = it }
    }
    return frame
}

/** One feedback specimen held on screen: the production host with its timeout off. */
@Composable
private fun CatalogFeedback(content: ChatFeedbackContent) {
    val state = remember { SnackbarHostState() }
    val visuals = remember { mutableStateOf(content) }
    LaunchedEffect(state) { state.showSnackbar(ChatFeedbackSnackbar(visuals)) }
    Box(Modifier.fillMaxWidth().heightIn(min = OkouControl.listRow)) {
        WorkspaceFeedbackHost(state, Modifier, manageTimeout = false)
    }
}

/** iOS "Resets Thu 9:00 AM": the weekday and time of a reset more than a day away. */
private fun weeklyReset(): String =
    LocalDateTime.now()
        .plusSeconds(300_000)
        .format(DateTimeFormatter.ofPattern("EEE h:mm a", Locale.getDefault()))

/**
 * iOS `ChatSyncStatusGallery`: the production sync feedback without services. A refresh failure
 * surfaces after 300 ms as a Snackbar with Retry and ✕; Show failure brings it back.
 */
@Composable
internal fun CatalogChatSyncFeedback() {
    val state = remember { SnackbarHostState() }
    var attempt by remember { mutableIntStateOf(0) }
    val visuals = remember {
        mutableStateOf(
            ChatFeedbackContent(
                message = "Unable to update chats",
                actionLabel = "Retry",
                enabled = true,
                showDismiss = true,
                icon = UiR.drawable.okou_ic_message_circle_warning,
            ),
        )
    }
    LaunchedEffect(attempt) {
        state.currentSnackbarData?.dismiss()
        // A sync failure shows only after it has lasted 300 ms.
        delay(SyncFailureDelayMillis)
        state.showSnackbar(ChatFeedbackSnackbar(visuals))
    }
    OkouCatalogPage(CatalogPage.ChatSyncFeedback) {
        OkouCatalogSection("Chat refresh", source = "Material 3 · Snackbar") {
            Box(Modifier.fillMaxWidth().heightIn(min = OkouControl.listRow)) {
                WorkspaceFeedbackHost(state, Modifier, manageTimeout = false)
            }
            OkouActionButton(
                label = "Show failure",
                onClick = { attempt++ },
                treatment = OkouActionTreatment.Outline,
            )
        }
    }
}

private const val SyncFailureDelayMillis = 300L
