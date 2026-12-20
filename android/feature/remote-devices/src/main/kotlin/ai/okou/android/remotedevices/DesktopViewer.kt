package ai.okou.android.remotedevices

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.remotedevices.R
import androidx.compose.foundation.AndroidEmbeddedExternalSurface
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt

private class DesktopZoom {
    var scale by mutableFloatStateOf(1f)
    var translation by mutableStateOf(Offset.Zero)

    fun fit() {
        scale = 1f
        translation = Offset.Zero
    }

    fun transform(center: Offset, pan: Offset, factor: Float, size: IntSize, aspect: Float) {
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
    val input by session.input.collectAsStateWithLifecycle()
    val controls = input
    val zoom = remember { DesktopZoom() }
    var controlling by remember { mutableStateOf(true) }
    var keyboard by remember { mutableStateOf(false) }
    val status =
        when {
            controls == null -> R.string.computer_viewer_connecting
            controlling -> R.string.computer_viewer_control
            else -> R.string.computer_viewer_watching
        }
    if (!fullscreen) {
        topBar(stringResource(status)) {
            ViewerIcon(
                UiR.drawable.okou_ic_fullscreen,
                R.string.computer_viewer_fullscreen,
                toggleFullscreen,
                enabled = controls != null,
            )
        }
    }
    Column(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val portrait = maxHeight >= 420.dp && maxHeight > maxWidth
            Column(Modifier.fillMaxSize()) {
                val spec = display
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    if (spec != null) {
                        DesktopSurface(session, spec, controls?.takeIf { controlling }, zoom)
                    }
                    if (controls == null) ViewerConnecting()
                    if (fullscreen) {
                        Surface(
                            Modifier.align(Alignment.TopEnd).padding(8.dp),
                            shape = MaterialTheme.shapes.large,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            ViewerIcon(
                                UiR.drawable.okou_ic_fullscreen_exit,
                                R.string.computer_viewer_exit_fullscreen,
                                toggleFullscreen,
                            )
                        }
                    }
                }
                if (portrait && !fullscreen && controls != null && controlling && !keyboard) {
                    DesktopTouchpad(controls, Modifier.weight(0.7f).fillMaxWidth().padding(16.dp))
                }
            }
            if (controls != null && controlling && keyboard) {
                DesktopKeyboard(controls, onDismiss = { keyboard = false })
            }
        }
        if (controls != null && !fullscreen) {
            Row(
                Modifier.fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                ViewerIcon(
                    R.drawable.ic_keyboard,
                    R.string.computer_viewer_keyboard,
                    { keyboard = !keyboard },
                    enabled = controlling,
                )
                ViewerIcon(
                    R.drawable.ic_fit_screen,
                    R.string.computer_viewer_fit,
                    zoom::fit,
                    enabled = zoom.scale > 1f,
                )
                OkouActionButton(
                    label =
                        stringResource(
                            if (controlling) R.string.computer_viewer_watching
                            else R.string.computer_viewer_take,
                        ),
                    onClick = {
                        keyboard = false
                        controlling = !controlling
                        controls.setControl(controlling)
                    },
                    treatment =
                        if (controlling) OkouActionTreatment.Outline
                        else OkouActionTreatment.Primary,
                )
                if (keyboard) {
                    Shortcut("Esc") { controls.key(0xff1b) }
                    Shortcut("Tab") { controls.key(0xff09) }
                    Shortcut("←") { controls.key(0xff51) }
                    Shortcut("↑") { controls.key(0xff52) }
                    Shortcut("↓") { controls.key(0xff54) }
                    Shortcut("→") { controls.key(0xff53) }
                }
            }
        }
    }
}

@Composable
private fun DesktopSurface(
    session: DesktopSession,
    display: DisplaySpec,
    input: DesktopInput?,
    zoom: DesktopZoom,
) {
    val label = stringResource(R.string.chat_remote_service_desktop)
    Box(
        Modifier.fillMaxSize().clipToBounds().background(Color.Black).pointerInput(display) {
            detectTransformGestures { center, pan, factor, _ ->
                zoom.transform(center, pan, factor, size, display.aspect)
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
                    .semantics { contentDescription = label }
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
private fun DesktopTouchpad(input: DesktopInput, modifier: Modifier) {
    val label = stringResource(R.string.computer_viewer_touchpad)
    val help = stringResource(R.string.computer_viewer_touchpad_help)
    Column(
        modifier
            .background(MaterialTheme.colorScheme.surfaceContainer, MaterialTheme.shapes.extraLarge)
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
            .pointerInput(input) {
                detectTapGestures(
                    onTap = { input.click(false) },
                    onLongPress = { input.click(true) },
                )
            }
            .pointerInput(input) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    var total = Offset.Zero
                    var scrolling = false
                    do {
                        val event = awaitPointerEvent()
                        if (event.changes.count { it.pressed } > 1) scrolling = true
                        val delta = event.calculatePan()
                        total += delta
                        if (
                            total.getDistance() > viewConfiguration.touchSlop &&
                                delta != Offset.Zero
                        ) {
                            event.changes.forEach { it.consume() }
                            if (scrolling) {
                                input.scroll(
                                    (-delta.x / density).roundToInt(),
                                    (-delta.y / density).roundToInt(),
                                )
                            } else {
                                input.move(
                                    (delta.x * 3f / density).roundToInt(),
                                    (delta.y * 3f / density).roundToInt(),
                                )
                            }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        Text(label, style = MaterialTheme.typography.titleSmall)
        Text(
            help,
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// Keep only the active IME composition. A sentinel makes a soft Backspace observable on empty
// input.
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DesktopKeyboard(input: DesktopInput, onDismiss: () -> Unit) {
    val requester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val empty = "\u200b"
    val field = remember(input) { TextFieldState(empty) }
    val visible = WindowInsets.isImeVisible
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(visible) {
        if (visible) shown = true else if (shown) onDismiss()
    }
    LaunchedEffect(requester) {
        requester.requestFocus()
        keyboard?.show()
    }
    LaunchedEffect(field) {
        snapshotFlow { if (field.composition == null) field.text.toString() else empty }
            .collect { text ->
                if (text != empty) {
                    if (text.isEmpty()) input.key(0xff08) else input.text(text.removePrefix(empty))
                    field.setTextAndPlaceCursorAtEnd(empty)
                }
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
                    val symbol =
                        when (event.key) {
                            Key.Enter -> 0xff0d
                            Key.Tab -> 0xff09
                            Key.Escape -> 0xff1b
                            Key.DirectionLeft -> 0xff51
                            Key.DirectionUp -> 0xff52
                            Key.DirectionRight -> 0xff53
                            Key.DirectionDown -> 0xff54
                            Key.Delete -> 0xffff
                            else -> return@onPreviewKeyEvent false
                        }
                    if (event.type == KeyEventType.KeyDown) input.key(symbol)
                    true
                },
        lineLimits = TextFieldLineLimits.SingleLine,
        keyboardOptions =
            KeyboardOptions(
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Password,
                imeAction = ImeAction.Send,
            ),
        onKeyboardAction = { input.key(0xff0d) },
    )
}
