package ai.okou.android

import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick

internal fun ComposeTestRule.openChatListSettings(settings: String = "Settings") {
    onNodeWithContentDescription(settings).performClick()
}
