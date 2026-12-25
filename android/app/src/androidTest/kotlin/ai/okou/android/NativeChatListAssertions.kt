package ai.okou.android

import ai.okou.android.feature.chatlist.R as ChatListR
import android.content.Context
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until

internal fun chatListRegion(context: Context) =
    By.pkg(context.packageName).desc(context.getString(ChatListR.string.chat_list_title))

internal fun UiDevice.awaitChatList(context: Context) =
    checkNotNull(wait(Until.findObject(chatListRegion(context)), 10_000)) {
        "The chat list is not visible"
    }

internal fun UiDevice.openChatListSettings(context: Context) {
    val settings =
        By.pkg(context.packageName).desc(context.getString(R.string.settings)).enabled(true)
    checkNotNull(wait(Until.findObject(settings), 10_000)).click()
}

/** The header's filter control states which chats the list shows; its drawn name is for sight. */
internal fun UiDevice.awaitChatFilter(context: Context, filter: Int) {
    val control = context.pkgDesc(R.string.chat_filter)
    val expected = context.getString(filter)
    var stated = emptyList<String>()
    check(
        waitCondition {
            try {
                // Compose can expose the icon's label on a child of the control with the state.
                stated =
                    generateSequence(findObject(control)) { it.parent }
                        .mapNotNull {
                            AccessibilityNodeInfoCompat.wrap(it.accessibilityNodeInfo)
                                .stateDescription
                                ?.toString()
                        }
                        .toList()
                expected in stated
            } catch (_: StaleObjectException) {
                false
            }
        },
    ) {
        "Expected the chat filter $expected, but the control states $stated"
    }
}

internal fun UiDevice.awaitKeyboardFocus(selector: BySelector) {
    // Compose can expose the text or icon on a child of the actual focus target.
    val focusedLabel = By.copy(selector).focused(true)
    // hasChild sets the depth on its argument, so keep the caller's selector reusable.
    val focusedControl = By.focused(true).hasChild(By.copy(selector))
    val focused =
        object : Condition<UiDevice, Boolean> {
            override fun apply(device: UiDevice) =
                device.hasObject(focusedLabel) || device.hasObject(focusedControl)
        }
    check(wait(focused, 10_000)) { "Expected keyboard focus on $selector" }
}
