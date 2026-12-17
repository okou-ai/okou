package ai.okou.android.chat

import ai.okou.android.OkouMotion
import ai.okou.android.R
import ai.okou.android.contentFade
import ai.okou.android.rememberReducedMotion
import ai.okou.android.retainLivePageContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.neverEqualPolicy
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
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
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
import kotlin.math.roundToInt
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
    private val buttonCenter: () -> Offset,
) {
    val micOnScreen = buttonCenter()

    // Once the finger lifts, a moved composer can show through the fading popup.
    fun showPopupMic(pressed: Boolean) = pressed || buttonCenter() == micOnScreen

    fun hideKeyboard() {
        keyboard?.hide()
        keyboard = null
    }
}

@Composable
internal fun ComposerActionButton(
    capture: () -> VoiceCapture?,
    request: ((Boolean) -> Unit)?,
    enabled: Boolean,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
    composerSize: IntSize = IntSize.Zero,
) {
    val showMic = request != null
    val target = if (showMic) 1f else 0f
    val progress =
        if (rememberReducedMotion()) null
        else
            animateFloatAsState(
                target,
                tween(OkouMotion.Short4, easing = OkouMotion.Standard),
                label = "Composer microphone",
            )
    var hold by remember { mutableStateOf<VoiceHold?>(null) }
    VoiceOverlay(hold?.takeIf { showMic && it.capture === capture() }, composerSize)
    val label = stringResource(if (showMic) R.string.voice_record else R.string.composer_send)
    val colors = MaterialTheme.colorScheme
    // Keep tracking the button across the role switch. A draft can arrive before the
    // keyboard moves Send during the popup's exit fade.
    val actionModifier =
        modifier
            .semantics { contentDescription = label }
            .voiceGesture(capture, request, enabled) { hold = it }
    // Retire the old press and semantics immediately. Only the glyphs share the transition.
    key(showMic) {
        FilledIconButton(
            onClick = { if (request == null) onSend() else request(false) },
            enabled = enabled,
            shape = CircleShape,
            modifier = actionModifier,
            colors =
                IconButtonDefaults.filledIconButtonColors(
                    containerColor = colors.primary,
                    contentColor = colors.onPrimary,
                    disabledContainerColor = colors.surfaceVariant,
                    disabledContentColor = colors.onSurfaceVariant,
                ),
        ) {
            // A graphics layer on each icon would expose child semantics and separate the
            // Android accessibility label from the clickable button.
            val mic = painterResource(R.drawable.ic_mic)
            val send = painterResource(R.drawable.ic_arrow_upward)
            val tint = ColorFilter.tint(LocalContentColor.current)
            Canvas(Modifier.size(24.dp)) {
                val fraction = progress?.value ?: target
                fun glyph(painter: Painter, diameter: Float, alpha: Float) {
                    if (alpha == 0f) return
                    val side = diameter * (.75f + .25f * alpha)
                    val inset = (size.width - side) / 2f
                    translate(inset, inset) {
                        with(painter) { draw(Size(side, side), alpha, tint) }
                    }
                }
                glyph(mic, size.width, fraction)
                glyph(send, 20.dp.toPx(), 1f - fraction)
            }
        }
    }
}

@Composable
private fun Modifier.voiceGesture(
    capture: () -> VoiceCapture?,
    request: ((Boolean) -> Unit)?,
    enabled: Boolean,
    onHold: (VoiceHold?) -> Unit,
): Modifier {
    // A parent can move the button after placement, including when layout direction changes.
    // Read the screen transform at the event. The exit also observes each placement, even
    // when Compose reuses the same LayoutCoordinates as the keyboard retracts.
    var button by remember { mutableStateOf<LayoutCoordinates?>(null, neverEqualPolicy()) }
    val positioned = onGloballyPositioned {
        button = it
        android.util.Log.i(
            "VoiceTrace",
            "button placement " + it.positionOnScreen() + " " + it.size,
        )
    }
    if (request == null) return positioned
    fun onScreen(point: Offset) =
        button?.takeIf { it.isAttached }?.localToScreen(point) ?: Offset.Unspecified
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
            val start = onScreen(down.position)
            android.util.Log.i("VoiceTrace", "down start=$start local=${down.position} size=$size")
            awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
            android.util.Log.i(
                "VoiceTrace",
                "accepted start=$start at=${onScreen(down.position)} size=$size",
            )
            // A previous capture can still be finishing when another press arrives.
            val session =
                if (currentCapture() != null) null
                else {
                    latestRequest(true)
                    currentCapture()?.takeIf { it.holding }
                }
            // Freeze only the original center. The IME can move subsequent pointer events.
            val hold = session?.let {
                val center = Offset(size.width / 2f, size.height / 2f)
                VoiceHold(it, keyboard) { onScreen(center) }
            }
            if (hold != null) {
                android.util.Log.i(
                    "VoiceTrace",
                    "hold=${hold.micOnScreen} session=${System.identityHashCode(session)}",
                )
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
                        val position = onScreen(pointer.position)
                        val hit =
                            if (
                                !position.isSpecified ||
                                    !start.isSpecified ||
                                    (position - start).getDistance() <= viewConfiguration.touchSlop
                            )
                                VoiceAction.Draft
                            else session.targets?.hit(position) ?: VoiceAction.Draft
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
    val reduced = rememberReducedMotion()
    // Only an animated exit needs the previous recording and its frozen center.
    val hold = if (reduced) held else retainLivePageContent(held != null, held)
    if (hold == null) return
    val capture = hold.capture
    val micOnScreen = hold.micOnScreen
    android.util.Log.i(
        "VoiceTrace",
        "overlay held=${held != null} mic=$micOnScreen session=${System.identityHashCode(capture)}",
    )
    val reveal = remember(capture) { Animatable(0f) }
    val opacity = remember(capture) { Animatable(1f) }
    val visible by remember(opacity) { derivedStateOf { opacity.value > 0f } }
    if (held == null && !visible) return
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
        val colors = MaterialTheme.colorScheme
        // The platform can inset the popup below system bars independently of the activity.
        var popup by remember { mutableStateOf(Offset.Unspecified) }
        val origin =
            if (popup.isSpecified && micOnScreen.isSpecified) micOnScreen - popup
            else Offset.Unspecified
        val surface =
            if (held != null) Modifier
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
            LaunchedEffect(held, reduced) {
                if (held == null) {
                    opacity.animateTo(0f, tween(OkouMotion.Short3, easing = OkouMotion.Exit))
                    return@LaunchedEffect
                }
                try {
                    if (reduced) reveal.snapTo(1f)
                    else {
                        launch {
                            reveal.animateTo(
                                1f,
                                tween(OkouMotion.Medium4, easing = FastOutSlowInEasing),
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
                    held.hideKeyboard()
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
            android.util.Log.i(
                "VoiceTrace",
                "box mic=$micOnScreen origin=$origin popup=$popup size=$size screen=$screenTargets session=${System.identityHashCode(capture)}",
            )
            val available = with(density) { (targets.send.y - targets.radius).toDp() }
            val compact = available < FullFeedbackHeight * density.fontScale
            val beside = available < 96.dp
            val feedback =
                if (beside) {
                    val rightHand = origin.x >= size.width / 2f
                    val reserved =
                        with(density) {
                            ((if (rightHand) size.width - targets.text.x else targets.text.x) +
                                    targets.radius)
                                .toDp()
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
                VoiceTimer(capture.seconds, large = !compact)
                if (available > 148.dp * density.fontScale) {
                    VoiceWaveform(
                        capture.levels,
                        Modifier.fillMaxWidth(.84f)
                            .weight(1f, fill = false)
                            .height(if (compact) 40.dp else 88.dp),
                    )
                }
                val hint =
                    when (capture.action) {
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
            VoiceBubble(
                targets.text,
                targets.radius,
                R.drawable.ic_speech_to_text,
                R.string.voice_text,
                capture.action == VoiceAction.Text,
            )
            VoiceBubble(
                targets.send,
                targets.radius,
                R.drawable.ic_arrow_upward,
                R.string.composer_send,
                capture.action == VoiceAction.Send,
            )
            if (hold.showPopupMic(pressed = held != null)) {
                Box(
                    Modifier.absoluteOffset { (origin - Offset(mic, mic)).round() }
                        .size(MicDiameter)
                        .testTag("voice_overlay_mic")
                        .onGloballyPositioned {
                            android.util.Log.i(
                                "VoiceTrace",
                                "drawn mic at ${it.positionOnScreen()} origin=$origin",
                            )
                        }
                        .background(colors.primary, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(painterResource(R.drawable.ic_mic), null, tint = colors.onPrimary)
                }
            }
        }
    }
}

@Composable
private fun VoiceBubble(center: Offset, radius: Float, icon: Int, label: Int, selected: Boolean) {
    val colors = MaterialTheme.colorScheme
    val diameter = with(LocalDensity.current) { (radius * 2).toDp() }
    val target = if (selected) 1f else 0f
    val highlight =
        if (rememberReducedMotion()) target
        else
            animateFloatAsState(
                    target,
                    tween(OkouMotion.Short3, easing = OkouMotion.Standard),
                    label = "Voice target",
                )
                .value
    val foreground = lerp(colors.onSecondaryContainer, colors.onPrimary, highlight)
    Column(
        Modifier.absoluteOffset { (center - Offset(radius, radius)).round() }
            .size(diameter)
            .background(lerp(colors.secondaryContainer, colors.primary, highlight), CircleShape)
            .border(
                (1f + highlight).dp,
                lerp(colors.outlineVariant, colors.onPrimary, highlight),
                CircleShape,
            )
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
                color = foreground,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
    }
}

@Composable
internal fun VoiceTimer(seconds: Int, large: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val style =
        (if (large) typography.displaySmall else typography.titleMedium).copy(
            fontFeatureSettings = "tnum",
        )
    val sample = stringResource(R.string.voice_time, 0, VoiceCaptureSeconds)
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val width =
        remember(measurer, density, style, sample) {
            with(density) { measurer.measure(sample, style, softWrap = false).size.width.toDp() }
        }
    Text(
        stringResource(R.string.voice_time, seconds, VoiceCaptureSeconds),
        modifier = Modifier.width(width),
        color = if (seconds >= VoiceCaptureSeconds - 10) colors.error else colors.onSurface,
        style = style,
        textAlign = TextAlign.Center,
        softWrap = false,
        maxLines = 1,
    )
}

@Composable
internal fun VoiceWaveform(levels: List<Float>, modifier: Modifier) {
    val color = MaterialTheme.colorScheme.primary
    Canvas(modifier) {
        val count = (size.width / 6.dp.toPx()).roundToInt().coerceIn(1, 48)
        val stride = size.width / count
        val middle = size.height / 2
        for (i in 0 until count) {
            val sample =
                if (levels.size > count) i * levels.size / count else levels.size - count + i
            val peak = levels.getOrNull(sample) ?: 0f
            val half = maxOf(1.dp.toPx(), peak * middle * .94f)
            val x = stride * (i + .5f)
            drawLine(
                color,
                Offset(x, middle - half),
                Offset(x, middle + half),
                strokeWidth = minOf(stride * .6f, 4.dp.toPx()),
                cap = StrokeCap.Round,
            )
        }
    }
}
