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
import androidx.compose.ui.test.*
import org.junit.Assert.*
import org.junit.Test

internal class ApprovalSelectionTest : TextSelectionFixture() {
    @Test
    fun selectingAnApprovalHighlightsTheRangeAndKeepsEachLabelColor() {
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
                        OkouApprovalStatusRow(
                            "Approved",
                            UiR.drawable.okou_ic_circle_check,
                            tone = OkouApprovalTone.Success,
                        )
                        OkouApprovalStatusRow(
                            "Expiring",
                            UiR.drawable.okou_ic_circle_alert,
                            tone = OkouApprovalTone.Warning,
                        )
                        OkouLoadErrorRow("Unavailable")
                    }
                }
            }
        }

        val highlight = colors.textSelection.backgroundColor
        fun checkSelection(label: String, resting: Color) {
            val node = unmergedText(label)
            node.assertTextColor(resting)
            val point = node.textLayoutResult().getBoundingBox(2).center
            node.performTouchInput { longClick(point) }
            node.assertTextColor(resting)
            assertTrue(label, node.pixels().containsColor(highlight))
            node.performTouchInput { click(point) }
            node.assertTextColor(resting)
            assertFalse(label, node.pixels().containsColor(highlight))
        }

        checkSelection("example.org", colors.approvalValue)
        checkSelection("Rejected", colors.approvalDestructive)
        checkSelection("Approved", colors.approvalSuccess)
        checkSelection("Expiring", colors.approvalWarning)
        checkSelection("Unavailable", colors.scheme.onSurfaceVariant)
    }
}
