package ai.okou.android

import ai.okou.android.feature.chatlist.R as ChatListR
import android.content.Context
import androidx.test.uiautomator.*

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
