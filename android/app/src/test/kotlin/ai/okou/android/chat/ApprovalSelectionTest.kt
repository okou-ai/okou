package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.OkouApprovalDetailRow
import ai.okou.android.designsystem.components.content.OkouApprovalSection
import ai.okou.android.designsystem.components.content.OkouApprovalStatusRow
import ai.okou.android.designsystem.components.content.OkouApprovalTone
import ai.okou.android.designsystem.components.statusandfeedback.OkouLoadErrorRow
import ai.okou.android.designsystem.foundations.okouColors
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.test.*
import org.junit.Assert.*
import org.junit.Test

internal class ApprovalSelectionTest : TextSelectionFixture() {
    @Test
    fun selectionUsesBodyInkAndClearingRestoresEachRowColor() {
        val palette = OkouColorPalette.DAYDREAM
        val colors = okouColors(false, palette)
        val toolbar = CapturingToolbarProvider()
        compose.setContent {
            OkouTheme(dark = false, palette = palette) {
                CompositionLocalProvider(LocalTextContextMenuToolbarProvider provides toolbar) {
                    OkouApprovalSection {
                        OkouApprovalDetailRow("Website", "example.org")
                        OkouApprovalStatusRow(
                            "Rejected",
                            UiR.drawable.okou_ic_circle_alert,
                            tone = OkouApprovalTone.Destructive,
                        )
                        OkouLoadErrorRow("Unavailable")
                    }
                }
            }
        }

        val highlight = colors.textSelection.backgroundColor.compositeOver(colors.groupedRow)
        fun checkSelection(label: String, resting: Color) {
            val node = unmergedText(label)
            node.assertTextColor(resting)
            val point = node.textLayoutResult().getBoundingBox(2).center
            node.performTouchInput { longClick(point) }
            node.assertTextColor(colors.scheme.onSurface)
            assertTrue(label, node.pixels().containsColor(highlight))
            node.performTouchInput { click(point) }
            node.assertTextColor(resting)
        }

        checkSelection("example.org", colors.trailingValue)
        checkSelection("Rejected", colors.scheme.error)
        checkSelection("Unavailable", colors.scheme.onSurfaceVariant)
    }
}
