package ai.okou.android.designsystem.components.identity

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp

/**
 * iOS `OkouWorkspaceLogo`'s frame: workspace marks are rounded squares with a corner of a quarter
 * of their [size], and people stay round.
 */
fun okouWorkspaceLogoShape(size: Dp): Shape = RoundedCornerShape(size / 4)
