package ai.okou.android.foryou

import ai.okou.android.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ForYouRenderingTest {
    @get:Rule val compose = createComposeRule()

    private fun setOkouContent(content: @Composable () -> Unit) = compose.setContent {
        OkouTheme(dark = false, content = content)
    }

    private fun updateAndSettle(action: () -> Unit) {
        compose.runOnIdle(action)
        compose.waitForIdle()
    }

    @Test
    fun cardLayoutTransitionsWithoutPerFrameMaxIntrinsicHeight() {
        val scroll = ScrollState(0)
        val progress = mutableFloatStateOf(0f)
        val showSource = mutableStateOf(true)
        var intrinsicCalls = 0
        var cardHeightPx = 0
        setOkouContent {
            ForYouCardSurface(Modifier.width(240.dp).onSizeChanged { cardHeightPx = it.height }) {
                ForYouCardLayout(
                    height = 240.dp,
                    spacing = 16.dp,
                    scroll = scroll,
                    contextHeight = 200.dp,
                    composing = { progress.floatValue },
                    source =
                        if (showSource.value) {
                            { Spacer(Modifier.fillMaxWidth().height(36.dp)) }
                        } else null,
                    heading = { IntrinsicHeightProbe(80.dp) { intrinsicCalls++ } },
                    actions = { Spacer(Modifier.fillMaxWidth().height(60.dp)) },
                )
            }
        }
        compose.waitForIdle()
        // Resting height = top (48) + height (480) + bottom (40) = 568px.
        assertEquals(568, cardHeightPx)
        assertEquals(0, intrinsicCalls)

        for (step in listOf(0.1f, 0.25f, 0.5f, 0.75f, 0.9f, 1f)) {
            updateAndSettle { progress.floatValue = step }
            assertEquals("unexpected maxIntrinsicHeight at progress=$step", 0, intrinsicCalls)
        }
        // Settled context height = top (48) + heading (160) + textBottom (48) = 256px.
        assertEquals(256, cardHeightPx)

        // Dynamically removing source mid-transition must not keep stale sourceHeight.
        updateAndSettle { progress.floatValue = 0.5f }
        // With source (72px): natural = 48 + 36 + 160 + 24 = 268 -> lerp(568, 268, 0.5) = 418px.
        assertEquals(418, cardHeightPx)
        updateAndSettle { showSource.value = false }
        // Without source: natural = 48 + 0 + 160 + 24 = 232 -> lerp(568, 232, 0.5) = 400px.
        assertEquals(400, cardHeightPx)

        for (step in listOf(0.25f, 0f)) {
            updateAndSettle { progress.floatValue = step }
        }
        assertEquals(568, cardHeightPx)
        assertEquals(0, intrinsicCalls)
    }
}

@Composable
private fun IntrinsicHeightProbe(height: Dp, onMaxIntrinsicHeight: () -> Unit) {
    Layout(
        measurePolicy =
            object : MeasurePolicy {
                override fun MeasureScope.measure(
                    measurables: List<Measurable>,
                    constraints: Constraints,
                ): MeasureResult = layout(constraints.maxWidth, height.roundToPx()) {}

                override fun IntrinsicMeasureScope.maxIntrinsicHeight(
                    measurables: List<IntrinsicMeasurable>,
                    width: Int,
                ): Int {
                    onMaxIntrinsicHeight()
                    return height.roundToPx()
                }
            },
    )
}
