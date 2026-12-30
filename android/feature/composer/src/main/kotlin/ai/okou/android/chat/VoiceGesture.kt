package ai.okou.android.chat

import ai.okou.android.contentFade
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.okouBrandColorScheme
import ai.okou.android.feature.composer.R
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberReducedMotion
import ai.okou.android.retainLivePageContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.util.lerp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import kotlin.math.hypot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal data class VoiceTargets(val text: Offset, val send: Offset, val radius: Float) {
    fun translated(offset: Offset) = copy(text = text + offset, send = send + offset)

    fun hit(position: Offset) =
        when {
            (position - send).getDistance() <= radius -> VoiceAction.Send
            (position - text).getDistance() <= radius -> VoiceAction.Text
            else -> VoiceAction.Draft
        }
}

private val FullFeedbackHeight = 244.dp

/** Place both targets in the recording surface, leaving the entire mic touch area neutral. */
internal fun voiceTargets(origin: Offset, size: IntSize, density: Float): VoiceTargets {
    // Leave a gap below the recording hint and between the two bubbles.
    val feedback = (FullFeedbackHeight + 16.dp).value * density
    val gap = 8f * density
    val short = origin.y < 238f * density
    val radius =
        if (short) {
            val room = maxOf(origin.x, size.width - origin.x)
            minOf(
                40f * density,
                size.height * .45f,
                ((room - 44f * density) / 4).coerceAtLeast(24f * density),
            )
        } else {
            val aboveMic = ((origin.y - feedback - gap) / 2).coerceAtLeast(40f * density)
            minOf(52f * density, size.width / 5f, size.height / 6f, aboveMic)
        }
    val inset = radius + 4f * density
    val direction = if (origin.x >= size.width / 2f) -1 else 1
    fun center(dx: Float, dy: Float) =
        Offset(
            (origin.x + direction * dx).coerceIn(inset, maxOf(inset, size.width - inset)),
            (origin.y - dy).coerceIn(inset, maxOf(inset, size.height - inset)),
        )
    if (short) {
        // With a landscape IME the mic can be almost at the top. Clamping Send above it
        // would put the release target under a stationary thumb.
        val near = radius + 32f * density
        return VoiceTargets(center(near + 2 * radius + gap, 0f), center(near, 0f), radius)
    }
    // As the mic rises, move the arc inward until it straddles the thumb. Only use
    // space below the mic that is actually available in this window.
    val reach = radius * 2.55f
    val side = radius * .44f
    val halfSpacing = radius + gap
    val inward = radius * 2.25f
    val needed = (feedback + radius + reach - origin.y) / (reach - halfSpacing)
    val roomBelow = (size.height - inset - origin.y + side) / (halfSpacing + side)
    val shift = minOf(needed, roomBelow).coerceIn(0f, 1f)
    return VoiceTargets(
        text = center(lerp(reach, inward, shift), lerp(side, -halfSpacing, shift)),
        send = center(lerp(side, inward, shift), lerp(reach, halfSpacing, shift)),
        radius = radius,
    )
}

// A press can end before the popup is positioned or the recorder returns its result.
internal class VoiceHold(
    val capture: VoiceCapture,
    private var keyboard: SoftwareKeyboardController?,
    val buttonCenter: () -> Offset,
) {
    fun hideKeyboard() {
        keyboard?.hide()
        keyboard = null
    }
}

@Composable
internal fun Modifier.voiceGesture(
    capture: () -> VoiceCapture?,
    request: ((Boolean) -> Unit)?,
    enabled: Boolean,
    onHold: (VoiceHold?) -> Unit,
): Modifier {
    var corner by remember { mutableStateOf(Offset.Zero) }
    val positioned = onGloballyPositioned { corner = it.positionOnScreen() }
    if (request == null) return positioned
    val haptic = LocalHapticFeedback.current
    val keyboard = LocalSoftwareKeyboardController.current
    val latestRequest by rememberUpdatedState(request)
    val currentCapture by rememberUpdatedState(capture)
    return positioned.pointerInput(enabled) {
        if (!enabled) return@pointerInput
        awaitEachGesture {
            // Start on Main after the icon button has seen this down. Starting on
            // Initial would feed its consumed down back to the long-press detector.
            val down = awaitFirstDown(requireUnconsumed = false)
            val start = corner + down.position
            awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
            // A previous capture can still be finishing when another press arrives.
            val session =
                if (currentCapture() != null) null
                else {
                    latestRequest(true)
                    currentCapture()?.takeIf { it.holding }
                }
            // The IME moves the button. Freeze its center, but keep translating
            // local pointer events with the live corner.
            val hold = session?.let {
                val center = Offset(size.width / 2f, size.height / 2f)
                VoiceHold(it, keyboard) { corner + center }
            }
            if (hold != null) {
                onHold(hold)
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            }
            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val pointer = event.changes.firstOrNull { it.id == down.id } ?: break
                    val cancelled = pointer.isConsumed || event.changes.size != 1
                    pointer.consume()
                    if (cancelled) break
                    if (session != null && session === currentCapture()) {
                        val position = corner + pointer.position
                        val target =
                            if ((position - start).getDistance() <= viewConfiguration.touchSlop)
                                VoiceAction.Draft
                            else session.targets?.hit(position) ?: VoiceAction.Draft
                        val hit = session.releaseAction(target)
                        if (hit != session.action) {
                            session.action = hit
                            haptic.performHapticFeedback(
                                HapticFeedbackType.TextHandleMove,
                            )
                        }
                        if (!pointer.pressed) session.finish(hit)
                    }
                    if (!pointer.pressed) break
                }
            } finally {
                session?.finish()
                if (hold != null) {
                    onHold(null)
                    hold.hideKeyboard()
                }
            }
        }
    }
}

private object VoiceWindowPosition : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ) = IntOffset.Zero
}

private val MicDiameter = 40.dp

private fun Size.revealRadius(origin: Offset, start: Float, progress: Float): Float {
    val end = hypot(maxOf(origin.x, width - origin.x), maxOf(origin.y, height - origin.y))
    return start + (end - start) * progress
}

internal fun Modifier.voiceReveal(origin: Offset, colors: ColorScheme, progress: () -> Float) =
    drawWithCache {
        val circle = Path()
        val start = MicDiameter.toPx() / 2
        onDrawWithContent {
            if (!origin.isSpecified) return@onDrawWithContent
            val p = progress()
            if (p >= 1f) {
                drawRect(colors.surface)
                drawContent()
            } else {
                circle.rewind()
                circle.addOval(Rect(origin, size.revealRadius(origin, start, p)))
                val from = lerp(colors.primary, colors.primaryContainer, p)
                val to = lerp(colors.primaryContainer, colors.surface, p)
                clipPath(circle) {
                    drawRect(lerp(from, to, p))
                    this@onDrawWithContent.drawContent()
                }
            }
        }
    }

@Composable
internal fun VoiceOverlay(held: VoiceHold?, composerSize: IntSize = IntSize.Zero) {
    val resumed = rememberDestinationResumed()
    val reduced = rememberReducedMotion()
    val activeHeld = held.takeIf { resumed }
    // Only an animated exit needs the previous recording and its frozen center.
    val hold =
        if (!resumed || reduced) activeHeld
        else retainLivePageContent(activeHeld != null, activeHeld)
    if (hold == null) return
    val capture = hold.capture
    val reveal = remember(capture) { Animatable(0f) }
    val opacity = remember(capture) { Animatable(1f) }
    val visible by remember(opacity) { derivedStateOf { opacity.value > 0f } }
    if (activeHeld == null && !visible) return
    // Keep input focus and the gesture stream on the original mic through the entire hold.
    Popup(
        popupPositionProvider = VoiceWindowPosition,
        properties =
            PopupProperties(
                focusable = false,
                dismissOnClickOutside = false,
                dismissOnBackPress = false,
                // Measure the full window from the first frame. The IME-visible bounds can
                // lag dismissal and expose a second mic below the popup for a frame.
                clippingEnabled = false,
            ),
    ) {
        val colors = okouBrandColorScheme()
        // The platform can inset the popup below system bars independently of the activity.
        var popup by remember { mutableStateOf(Offset.Unspecified) }
        // Starting the hold can finish a pending layout change. Freeze the latest mic center
        // with the targets on the first positioned frame, before dismissing the keyboard.
        val micOnScreen =
            if (popup.isSpecified) remember(capture) { hold.buttonCenter() } else Offset.Unspecified
        val origin = if (micOnScreen.isSpecified) micOnScreen - popup else Offset.Unspecified
        val surface =
            if (activeHeld != null) Modifier
            else
                Modifier.graphicsLayer { alpha = opacity.value }
                    .clearAndSetSemantics { hideFromAccessibility() }
        BoxWithConstraints(
            surface
                .fillMaxSize()
                .voiceReveal(origin, colors) { if (reduced) 1f else reveal.value }
                .onGloballyPositioned {
                    popup = it.positionOnScreen()
                },
            // The mic and both targets use screen offsets from the physical left edge.
            contentAlignment = AbsoluteAlignment.TopLeft,
        ) {
            if (!origin.isSpecified) return@BoxWithConstraints
            val density = LocalDensity.current
            val size = IntSize(constraints.maxWidth, constraints.maxHeight)
            val mic = with(density) { MicDiameter.toPx() / 2 }
            LaunchedEffect(activeHeld, reduced) {
                if (activeHeld == null) {
                    opacity.animateTo(0f, OkouMotion.press())
                    return@LaunchedEffect
                }
                try {
                    if (reduced) reveal.snapTo(1f)
                    else {
                        launch {
                            reveal.animateTo(
                                1f,
                                tween(OkouMotion.holdRevealMillis, easing = FastOutSlowInEasing),
                            )
                        }
                        // The card diagonal covers every possible mic position, including RTL.
                        val cover =
                            hypot(composerSize.width.toFloat(), composerSize.height.toFloat())
                        val halfway = FastOutSlowInEasing.transform(.5f)
                        snapshotFlow { reveal.value }
                            .first { p ->
                                p >= halfway &&
                                    (p >= 1f || size.toSize().revealRadius(origin, mic, p) >= cover)
                            }
                    }
                    // Give the covered frame a chance to draw before the IME moves the composer.
                    withFrameNanos {}
                } finally {
                    // The capture can also end without a pointer up (timeout or interruption).
                    activeHeld.hideKeyboard()
                }
            }
            // The popup can resize and shift as the keyboard closes.
            val navigationBars = WindowInsets.navigationBars
            val screenTargets =
                remember(capture) {
                    val bounds =
                        IntSize(size.width, size.height - navigationBars.getBottom(density))
                    voiceTargets(origin, bounds, density.density).translated(popup)
                }
            SideEffect { capture.targets = screenTargets }
            val targets = screenTargets.translated(-popup)
            val available =
                with(density) {
                    when (capture.mode) {
                        VoiceMode.Message -> targets.send.y - targets.radius
                        VoiceMode.Draft -> minOf(targets.text.y - targets.radius, origin.y - mic)
                        VoiceMode.Dictation -> origin.y - mic
                    }.toDp()
                }
            val compact = available < FullFeedbackHeight * density.fontScale
            val beside = available < 96.dp
            val feedback =
                if (beside) {
                    val rightHand = origin.x >= size.width / 2f
                    val reserved =
                        with(density) {
                            val showText =
                                capture.mode != VoiceMode.Dictation && capture.canTranscribe
                            val x = if (showText) targets.text.x else origin.x
                            val radius = if (showText) targets.radius else mic
                            ((if (rightHand) size.width - x else x) + radius).toDp()
                        }
                    Modifier.fillMaxSize()
                        .absolutePadding(
                            left = if (rightHand) 0.dp else reserved,
                            right = if (rightHand) reserved else 0.dp,
                        )
                } else Modifier.fillMaxWidth().height(available)
            Column(
                feedback
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(
                            WindowInsetsSides.Top + WindowInsetsSides.Horizontal,
                        ),
                    )
                    .padding(
                        horizontal = if (beside) 4.dp else 16.dp,
                        vertical = if (compact) 0.dp else 16.dp,
                    ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement =
                    Arrangement.spacedBy(if (compact) 6.dp else 16.dp, Alignment.CenterVertically),
            ) {
                if (!compact)
                    Text(
                        stringResource(R.string.voice_recording),
                        style = MaterialTheme.typography.labelLarge,
                        color = colors.onSurfaceVariant,
                    )
                VoiceTimer(capture.seconds, capture.limitSeconds, large = !compact)
                if (available > 148.dp * density.fontScale) {
                    RecordingWaveform(
                        capture.waveform,
                        Modifier.fillMaxWidth(.84f)
                            .weight(1f, fill = false)
                            .height(if (compact) 40.dp else 88.dp),
                    )
                }
                val hint =
                    when (capture.releaseAction(capture.action)) {
                        VoiceAction.Draft -> R.string.voice_release_draft
                        VoiceAction.Text -> R.string.voice_release_text
                        VoiceAction.Send -> R.string.voice_release_send
                    }
                Text(
                    stringResource(hint),
                    style =
                        if (compact) MaterialTheme.typography.titleSmall
                        else MaterialTheme.typography.titleLarge,
                    color = colors.onSurface,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    modifier =
                        Modifier.contentFade(hint).semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            if (capture.mode != VoiceMode.Dictation && capture.canTranscribe)
                VoiceBubble(
                    targets.text,
                    targets.radius,
                    UiR.drawable.okou_ic_speech_to_text,
                    R.string.voice_text,
                    capture.action == VoiceAction.Text,
                )
            if (capture.mode == VoiceMode.Message)
                VoiceBubble(
                    targets.send,
                    targets.radius,
                    UiR.drawable.okou_ic_arrow_upward,
                    UiR.string.composer_send,
                    capture.action == VoiceAction.Send,
                )
            // A moved composer can show through the fading popup after release.
            if (held != null || hold.buttonCenter() == micOnScreen) {
                Box(
                    Modifier.absoluteOffset { (origin - Offset(mic, mic)).round() }
                        .size(MicDiameter)
                        .testTag("voice_overlay_mic")
                        .background(colors.primary, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(painterResource(UiR.drawable.okou_ic_mic), null, tint = colors.onPrimary)
                }
            }
        }
    }
}

/** A hold's target: the floating controls' surface at rest, the brand fill while it is chosen. */
@Composable
private fun VoiceBubble(center: Offset, radius: Float, icon: Int, label: Int, selected: Boolean) {
    val colors = okouBrandColorScheme()
    val okou = LocalOkouColors.current
    val diameter = with(LocalDensity.current) { (radius * 2).toDp() }
    val target = if (selected) 1f else 0f
    val highlight =
        if (rememberReducedMotion()) target
        else
            animateFloatAsState(
                    target,
                    OkouMotion.press(),
                    label = "Voice target",
                )
                .value
    val foreground = lerp(colors.onSurface, colors.onPrimary, highlight)
    Column(
        Modifier.absoluteOffset { (center - Offset(radius, radius)).round() }
            .size(diameter)
            .background(lerp(okou.floatingControl, colors.primary, highlight), CircleShape)
            .padding(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            painterResource(icon),
            stringResource(label),
            tint = foreground,
            modifier = Modifier.size(28.dp),
        )
        if (diameter >= 76.dp)
            Text(
                stringResource(label),
                color = lerp(colors.onSurface, okou.primaryActionLabel, highlight),
                style = MaterialTheme.typography.labelLarge,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
    }
}

@Composable
internal fun voiceTimerStyle(large: Boolean = false): TextStyle {
    val typography = MaterialTheme.typography
    return (if (large) typography.headlineMedium else typography.bodyMedium).copy(
        fontFeatureSettings = "tnum",
    )
}

@Composable
internal fun VoiceTimer(seconds: Int, limitSeconds: Int, large: Boolean = false) {
    val remaining = (limitSeconds - seconds).coerceAtLeast(0)
    val colors = okouBrandColorScheme()
    val style = voiceTimerStyle(large)
    val elapsed = voiceClipTime(seconds)
    val left = stringResource(R.string.voice_time_left, voiceClipTime(remaining))
    val recorded = stringResource(R.string.voice_time_recorded, elapsed)
    val sample = stringResource(R.string.voice_time_left, "0:00")
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val width =
        remember(measurer, density, style, sample) {
            with(density) {
                maxOf(
                        measurer.measure("00:00", style).size.width,
                        measurer.measure(sample, style).size.width,
                    )
                    .toDp()
            }
        }
    // Reserve the same space before and after the countdown starts. Only the waveform yields.
    BoxWithConstraints(Modifier.width(width), contentAlignment = Alignment.Center) {
        val narrow = maxWidth < width
        Text(
            if (remaining <= 60) left else elapsed,
            modifier =
                Modifier.fillMaxWidth().testTag("voice-timer").clearAndSetSemantics {
                    contentDescription = "$recorded, $left"
                    if (remaining == 60 || remaining == 10 || (seconds == 0 && remaining < 60)) {
                        liveRegion = LiveRegionMode.Polite
                    }
                },
            color =
                when {
                    remaining <= 10 -> colors.error
                    large -> colors.onSurface
                    else -> colors.onSurfaceVariant
                },
            style = style,
            textAlign = TextAlign.Center,
            minLines = if (narrow) 2 else 1,
            maxLines = if (narrow) 2 else 1,
        )
    }
}
