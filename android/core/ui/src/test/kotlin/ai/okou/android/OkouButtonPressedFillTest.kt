package ai.okou.android

import ai.okou.android.designsystem.components.actions.*
import ai.okou.android.designsystem.foundations.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h820dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OkouButtonPressedFillTest : CoreUiActivityFixture() {

    @Test
    fun actionButtonInvokesUpdatedLocalFunctionReferenceAfterStateChange() {
        val dirty = mutableStateOf(false)
        val events = mutableListOf<String>()
        compose.setOkouContent {
            val isDirty = dirty.value
            fun close() {
                events += if (isDirty) "discard" else "close"
            }
            OkouActionButton("Cancel", onClick = ::close, treatment = OkouActionTreatment.Text)
        }
        compose.waitForIdle()
        compose.updateAndSettle { dirty.value = true }
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(listOf("discard"), events) }
    }
}
