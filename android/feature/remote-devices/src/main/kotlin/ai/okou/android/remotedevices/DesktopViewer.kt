package ai.okou.android.remotedevices

import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.OkouFloatingControlDefaults
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.remotedevices.R
import ai.okou.android.showFeedbackFailure
import ai.okou.android.showFeedbackResult
import android.content.res.Configuration
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.AndroidEmbeddedExternalSurface
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.coerceIn
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive

internal class DesktopZoom {
    var scale by mutableFloatStateOf(1f)
    var translation by mutableStateOf(Offset.Zero)
    val isZoomed by derivedStateOf(structuralEqualityPolicy()) { scale > 1f }

    private var viewport = IntSize.Zero
    private var aspect = 1f

    fun fit() {
        scale = 1f
        translation = Offset.Zero
    }

    /**
     * iOS `toggleZoom`: twice the size around the pointer, or the whole display again. [pointer] is
     * a share of the display's width and height.
     */
    fun toggle(pointer: Pair<Float, Float>) {
        if (isZoomed) return fit()
        val width = minOf(viewport.width.toFloat(), viewport.height * aspect)
        val height = width / aspect
        val center =
            Offset(
                viewport.width / 2f + (pointer.first - 0.5f) * width,
                viewport.height / 2f + (pointer.second - 0.5f) * height,
            )
        transform(viewport, aspect, center, factor = 2f)
    }

    fun transform(
        size: IntSize,
        aspect: Float,
        center: Offset = Offset.Zero,
        pan: Offset = Offset.Zero,
        factor: Float = 1f,
    ) {
        viewport = size
        this.aspect = aspect
        val next = (scale * factor).coerceIn(1f, 5f)
        val focus = center - Offset(size.width / 2f, size.height / 2f)
        val offset = focus + (translation - focus) * (next / scale) + pan
        val width = minOf(size.width.toFloat(), size.height * aspect)
        val maxX = ((width * next - size.width) / 2f).coerceAtLeast(0f)
        val maxY = ((width / aspect * next - size.height) / 2f).coerceAtLeast(0f)
        scale = next
        translation = Offset(offset.x.coerceIn(-maxX, maxX), offset.y.coerceIn(-maxY, maxY))
    }
}

@Composable
internal fun DesktopViewer(
    session: DesktopSession,
    fullscreen: Boolean,
    toggleFullscreen: () -> Unit,
    topBar: @Composable (String, @Composable RowScope.() -> Unit) -> Unit,
) {
    val display by session.display.collectAsStateWithLifecycle()
    val target by session.targets.state.collectAsStateWithLifecycle()
    val controls = target.input
    val catalog = target.catalog
    val zoom = remember(catalog?.epoch) { DesktopZoom() }
    val owner = controls?.control?.collectAsStateWithLifecycle()?.value
    val controlling = owner != null
    var keyboard by remember(owner) { mutableStateOf(false) }
    val feedback = remember(session) { SnackbarHostState() }
    val resources by rememberUpdatedState(LocalResources.current)
    val privacyEvent = target.privacy?.event
    LaunchedEffect(privacyEvent) {
        val message = privacyEvent?.notice ?: return@LaunchedEffect
        if (privacyEvent == PrivacyEvent.Locked)
            feedback.showFeedbackResult(resources.getString(message))
        else feedback.showFeedbackFailure(resources.getString(message))
    }
    LaunchedEffect(controls) {
        controls?.textRejections?.collectLatest { reason ->
            val label =
                when (reason) {
                    DesktopTextResult.Rejected.TooLong -> R.string.computer_viewer_paste_too_long
                    DesktopTextResult.Rejected.QueueBusy -> R.string.computer_viewer_paste_busy
                }
            feedback.showFeedbackFailure(resources.getString(label))
        }
    }
    val keys =
        if (controls != null && controlling && keyboard) {
            remember(owner) { DesktopKeys(controls) }
        } else null
    val status =
        when {
            controls == null -> R.string.computer_viewer_connecting
            controlling -> R.string.computer_viewer_control
            else -> R.string.computer_viewer_watching
        }
    if (!fullscreen) {
        topBar(stringResource(status)) { PrivacyIndicator(target.privacy) }
    }
    Column(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val portrait = maxHeight >= 420.dp && maxHeight > maxWidth
            // iOS sizes the trackpad to 28% of the height, kept within 100–232 dp.
            val touchpadHeight = (maxHeight * 0.28f).coerceIn(100.dp, 232.dp)
            Column(Modifier.fillMaxSize()) {
                val spec = display
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    if (spec != null) {
                        DesktopSurface(session, spec, controls?.takeIf { controlling }, zoom)
                    }
                    if (controls == null) {
                        // As iOS: the screen area stays the media scrim while it connects, its
                        // text and spinner in the media foreground.
                        val okou = LocalOkouColors.current
                        Box(
                            Modifier.fillMaxSize().background(okou.mediaScrim),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (target.selected == 0) {
                                Text(
                                    stringResource(
                                        if (catalog?.showChoices == true)
                                            R.string.computer_viewer_display_removed
                                        else R.string.computer_viewer_display_waiting,
                                    ),
                                    modifier = Modifier.padding(OkouSpace.xxl),
                                    color = okou.mediaForeground,
                                    textAlign = TextAlign.Center,
                                )
                            } else ViewerConnecting(okou.mediaForeground)
                        }
                    }
                    if (fullscreen) {
                        // The controls float over the picture as one flat capsule, Android's
                        // stand-in for the iOS material bar (same surface as OkouFloatingSurface).
                        Surface(
                            Modifier.align(Alignment.TopEnd).padding(OkouSpace.sm),
                            shape = OkouFloatingControlDefaults.shape,
                            color = OkouFloatingControlDefaults.containerColor,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                PrivacyIndicator(target.privacy)
                                if (catalog?.showChoices == true)
                                    FullscreenDisplays(target, session.targets)
                                ViewerIcon(
                                    UiR.drawable.okou_ic_fullscreen_exit,
                                    R.string.computer_viewer_exit_fullscreen,
                                    toggleFullscreen,
                                )
                            }
                        }
                    }
                }
                if (controls != null && !fullscreen) {
                    // iOS desktop tools: equal columns of a glyph over a caption, between the
                    // picture and the trackpad.
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = OkouSpace.md),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val zoomed = zoom.isZoomed
                        ViewerTool(
                            if (zoomed) UiR.drawable.okou_ic_zoom_out
                            else UiR.drawable.okou_ic_zoom_in,
                            if (zoomed) R.string.computer_viewer_fit
                            else R.string.computer_viewer_zoom,
                            { zoom.toggle(controls.pointer) },
                        )
                        ViewerTool(
                            R.drawable.okou_ic_keyboard,
                            R.string.computer_viewer_keyboard,
                            { keyboard = !keyboard },
                            enabled = controlling,
                        )
                        // iOS turns the session to landscape here, which leaves the picture alone
                        // on the screen; full screen does that in any orientation.
                        ViewerTool(
                            UiR.drawable.okou_ic_fullscreen,
                            R.string.computer_viewer_fullscreen,
                            toggleFullscreen,
                        )
                        ViewerTool(
                            if (controlling) UiR.drawable.okou_ic_lock
                            else R.drawable.okou_ic_desktop_windows,
                            if (controlling) R.string.computer_viewer_watching
                            else R.string.computer_viewer_take,
                            { session.setControl(!controlling) },
                        )
                    }
                }
                if (portrait && !fullscreen && controls != null && controlling && !keyboard) {
                    val mac by session.isMac.collectAsStateWithLifecycle()
                    DesktopTouchpad(
                        controls,
                        mac,
                        Modifier.fillMaxWidth()
                            .padding(horizontal = OkouSpace.lg, vertical = OkouSpace.sm)
                            .height(touchpadHeight),
                    )
                }
            }
            if (keys != null) {
                DesktopKeyboard(keys, onDismiss = { keyboard = false })
            }
            Box(Modifier.align(Alignment.BottomCenter)) {
                WorkspaceFeedbackHost(feedback, Modifier.padding(bottom = OkouSpace.sm))
            }
        }
        if (controls != null && !fullscreen) {
            if (keys != null) {
                ViewerKeyStrip {
                    Shortcut("Esc") { keys.send(0xff1b) }
                    Shortcut("Tab") { keys.send(0xff09) }
                    Shortcut("←") { keys.send(0xff51) }
                    Shortcut("↑") { keys.send(0xff52) }
                    Shortcut("↓") { keys.send(0xff54) }
                    Shortcut("→") { keys.send(0xff53) }
                }
            }
        }
    }
}

@Composable
private fun PrivacyIndicator(privacy: DesktopPrivacy?) {
    if (privacy?.covered == true) {
        Icon(
            painterResource(UiR.drawable.okou_ic_shield_check),
            stringResource(R.string.computer_privacy_on),
            Modifier.padding(horizontal = OkouSpace.sm),
        )
    }
}

@Composable
internal fun DesktopSurface(
    session: DesktopSession,
    display: DisplaySpec,
    input: DesktopInput?,
    zoom: DesktopZoom,
) {
    val label = stringResource(R.string.chat_remote_service_desktop)
    Box(
        Modifier.fillMaxSize()
            .clipToBounds()
            .background(LocalOkouColors.current.mediaScrim)
            .semantics { contentDescription = label }
            .onSizeChanged { zoom.transform(it, display.aspect) }
            .pointerInput(Unit) {
                // Cancel taps as soon as a second finger lands, even below touch slop.
                // The final pass leaves the main pass free to handle pinch and pan.
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Final)
                        if (event.changes.size > 1) event.changes.forEach { it.consume() }
                    }
                }
            }
            .pointerInput(display, zoom) {
                detectTransformGestures { center, pan, factor, _ ->
                    zoom.transform(size, display.aspect, center, pan, factor)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        AndroidEmbeddedExternalSurface(
            modifier =
                Modifier.aspectRatio(display.aspect)
                    .graphicsLayer {
                        scaleX = zoom.scale
                        scaleY = zoom.scale
                        translationX = zoom.translation.x
                        translationY = zoom.translation.y
                    }
                    .pointerInput(input, display) {
                        if (input == null) return@pointerInput
                        fun tap(point: Offset, secondary: Boolean) {
                            input.tap(
                                (point.x / size.width * display.width).toInt(),
                                (point.y / size.height * display.height).toInt(),
                                secondary,
                            )
                        }
                        detectTapGestures(
                            onTap = { tap(it, false) },
                            onLongPress = { tap(it, true) },
                        )
                    },
            surfaceSize = IntSize(display.width, display.height),
        ) {
            onSurface { surface, _, _ ->
                session.attach(surface)
                surface.onDestroyed { session.detach() }
            }
        }
    }
}

@Composable
internal fun DesktopTouchpad(input: DesktopInput, isMac: Boolean, modifier: Modifier) {
    val label = stringResource(R.string.computer_viewer_touchpad)
    val help =
        stringResource(
            if (isMac) R.string.computer_viewer_mac_touchpad_help
            else R.string.computer_viewer_touchpad_help,
        )
    // iOS `ComputerTrackpad`: a tonal pad at the card radius with a quiet glyph and help.
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        modifier
            .background(LocalOkouColors.current.tonalFill, MaterialTheme.shapes.large)
            .clearAndSetSemantics {
                contentDescription = "$label. $help"
                onClick {
                    input.click(false)
                    true
                }
                onLongClick {
                    input.click(true)
                    true
                }
            }
            .pointerInput(input, isMac) {
                if (isMac) return@pointerInput
                detectTapGestures(
                    onTap = { input.click(false) },
                    onLongPress = { input.click(true) },
                )
            }
            .pointerInput(input, isMac) {
                if (isMac) return@pointerInput detectMacTouchpad(input)
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    val gesture =
                        DesktopTouchpadGesture(input, density, viewConfiguration.touchSlop)
                    do {
                        val event = awaitPointerEvent()
                        val delta = event.calculatePan()
                        if (gesture.pan(delta.x, delta.y, event.changes.count { it.pressed })) {
                            event.changes.forEach { it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
            .padding(OkouSpace.md),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(OkouSpace.sm, Alignment.CenterVertically),
    ) {
        Icon(
            painterResource(R.drawable.okou_ic_desktop_windows),
            contentDescription = null,
            modifier = Modifier.size(OkouIconSize.large),
            tint = muted,
        )
        Text(label, style = MaterialTheme.typography.bodyMedium, color = muted)
        Text(
            help,
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodySmall,
            color = muted,
        )
    }
}

private suspend fun PointerInputScope.detectMacTouchpad(input: DesktopInput) {
    awaitEachGesture {
        val down = awaitFirstDown()
        down.consume()
        val deadline = down.uptimeMillis + viewConfiguration.longPressTimeoutMillis
        val gesture = MacTouchpadGesture(input, density, viewConfiguration.touchSlop)
        val origins = mutableMapOf(down.id to down.position)
        var tap = true
        try {
            while (true) {
                val event =
                    if (gesture.canHold) {
                        val remaining = deadline - currentEvent.changes.first().uptimeMillis
                        withTimeoutOrNull(remaining) { awaitPointerEvent() }
                    } else awaitPointerEvent()
                if (event == null) {
                    gesture.hold()
                    continue
                }
                if (event.changes.any { it.isConsumed }) break
                // Input can be batched across the long-press deadline.
                val held = event.changes.first().uptimeMillis >= deadline
                if (held && gesture.canHold) gesture.hold()
                val pressed = event.changes.count { it.pressed }
                // A twist can move both fingers without changing the centroid or the radius.
                tap =
                    tap &&
                        !held &&
                        pressed <= 2 &&
                        event.changes.all { change ->
                            val start = origins.getOrPut(change.id) { change.position }
                            (change.position - start).getDistance() <= viewConfiguration.touchSlop
                        }
                event.changes.forEach { it.consume() }
                if (pressed == 0) {
                    if (tap) gesture.finish()
                    break
                }
                val delta = event.calculatePan()
                val spread =
                    if (pressed == 2)
                        event.calculateCentroidSize() -
                            event.calculateCentroidSize(useCurrent = false)
                    else 0f
                gesture.pan(delta.x, delta.y, pressed, spread)
            }
        } finally {
            gesture.cancel()
        }
    }
}

/** One desktop tool, as iOS draws it: a 20 dp glyph over a caption, sharing the row's width. */
@Composable
private fun RowScope.ViewerTool(
    @DrawableRes icon: Int,
    @StringRes label: Int,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    // iOS `tool`: a plain button, a 20 dp glyph 4 dp over a caption, in an equal column.
    TextButton(
        onClick = onClick,
        modifier = Modifier.weight(1f).heightIn(min = OkouControl.minimumTarget),
        enabled = enabled,
        shape = MaterialTheme.shapes.small,
        colors =
            ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
        contentPadding = PaddingValues(vertical = OkouSpace.xs),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(OkouSpace.xs),
        ) {
            Icon(painterResource(icon), null, Modifier.size(OkouIconSize.standard))
            Text(
                stringResource(label),
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

// Keep only the active IME composition. A sentinel makes a soft Backspace observable on empty
// input.
private const val EmptyInput = "\u200b"

internal class DesktopKeys(private val input: DesktopInput) {
    val field = TextFieldState(EmptyInput)

    fun flush(): Boolean {
        if (field.composition != null) return true
        val text = field.text.toString()
        if (text == EmptyInput) return true
        val accepted =
            if (text.isEmpty()) {
                input.key(0xff08)
                true
            } else {
                input.text(text.removePrefix(EmptyInput)) == DesktopTextResult.Accepted
            }
        field.setTextAndPlaceCursorAtEnd(EmptyInput)
        return accepted
    }

    // An IME action or hardware key can arrive before the text observer runs.
    fun send(symbol: Int) {
        if (flush()) input.key(symbol)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DesktopKeyboard(keys: DesktopKeys, onDismiss: () -> Unit) {
    val requester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val field = keys.field
    val configuration = LocalConfiguration.current
    val hardwareKeyboard =
        (configuration.keyboard == Configuration.KEYBOARD_QWERTY ||
            configuration.keyboard == Configuration.KEYBOARD_12KEY) &&
            configuration.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO
    val activeInput = WindowInsets.isImeVisible || hardwareKeyboard
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(activeInput) {
        if (activeInput) shown = true else if (shown) onDismiss()
    }
    LaunchedEffect(requester) {
        requester.requestFocus()
        keyboard?.show()
    }
    LaunchedEffect(field) {
        // Observe each commit afresh so equal consecutive edits cannot be conflated.
        while (isActive) {
            snapshotFlow { field.composition == null && field.text.toString() != EmptyInput }
                .first { it }
            keys.flush()
        }
    }
    BasicTextField(
        state = field,
        modifier =
            Modifier.size(1.dp)
                .alpha(0f)
                .clearAndSetSemantics {}
                .focusRequester(requester)
                .onPreviewKeyEvent { event ->
                    if (field.composition != null) return@onPreviewKeyEvent false
                    val symbol =
                        when (event.key) {
                            Key.Enter -> 0xff0d
                            Key.Backspace -> 0xff08
                            Key.Tab -> 0xff09
                            Key.Escape -> 0xff1b
                            Key.DirectionLeft -> 0xff51
                            Key.DirectionUp -> 0xff52
                            Key.DirectionRight -> 0xff53
                            Key.DirectionDown -> 0xff54
                            Key.Delete -> 0xffff
                            else -> return@onPreviewKeyEvent false
                        }
                    if (event.type == KeyEventType.KeyDown) keys.send(symbol)
                    true
                },
        lineLimits = TextFieldLineLimits.SingleLine,
        keyboardOptions =
            KeyboardOptions(
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Password,
                imeAction = ImeAction.Send,
            ),
        onKeyboardAction = { keys.send(0xff0d) },
    )
}
