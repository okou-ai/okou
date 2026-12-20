package ai.okou.android.chat

import ai.okou.android.textLayoutResult
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.SemanticsNodeInteraction
import org.junit.Assert.assertEquals

internal fun SemanticsNodeInteraction.assertTextColor(expected: Color) {
    val layout = textLayoutResult().layoutInput
    assertEquals(layout.text.text, expected, layout.style.color)
}
