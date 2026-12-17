package ai.okou.android.widget

import ai.okou.android.MainActivity
import ai.okou.android.entry.ACTION_ENTRY_OPEN_CHAT
import ai.okou.android.entry.AppEntryAction
import ai.okou.android.entry.EXTRA_ENTRY_THREAD_ID
import ai.okou.android.entry.EXTRA_ENTRY_USER_ID
import ai.okou.android.entry.EXTRA_ENTRY_WORKSPACE_ID
import ai.okou.android.entry.buildAppEntryIntent
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

private const val REQUEST_CODE_OPEN_APP = 7500
private const val REQUEST_CODE_NEW_CHAT = 7501
private const val REQUEST_CODE_VOICE = 7502
private const val REQUEST_CODE_CAMERA = 7503
private const val REQUEST_CODE_PHOTOS = 7504
private const val REQUEST_CODE_FILES = 7505
private const val REQUEST_CODE_SEARCH = 7506
private const val REQUEST_CODE_OPEN_CHAT_TEMPLATE = 7507
private const val REQUEST_CODE_OPEN_CHAT_BASE = 7600

internal fun widgetEntryPendingIntent(
    context: Context,
    action: AppEntryAction,
    slotOffset: Int = 0,
): PendingIntent {
    val requestCode =
        when (action) {
            AppEntryAction.NewChat -> REQUEST_CODE_NEW_CHAT
            AppEntryAction.VoiceInput -> REQUEST_CODE_VOICE
            AppEntryAction.TakePhoto -> REQUEST_CODE_CAMERA
            AppEntryAction.PickPhotos -> REQUEST_CODE_PHOTOS
            AppEntryAction.PickFiles -> REQUEST_CODE_FILES
            AppEntryAction.Search -> REQUEST_CODE_SEARCH
            is AppEntryAction.OpenChat -> REQUEST_CODE_OPEN_CHAT_BASE + slotOffset
        }
    return PendingIntent.getActivity(
        context,
        requestCode,
        buildAppEntryIntent(context, action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}

internal fun widgetOpenAppPendingIntent(context: Context): PendingIntent {
    val intent =
        Intent(context, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
        }
    return PendingIntent.getActivity(
        context,
        REQUEST_CODE_OPEN_APP,
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}

internal fun widgetOpenChatTemplatePendingIntent(context: Context): PendingIntent {
    val template =
        Intent(context, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
        }
    val flags =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
    return PendingIntent.getActivity(context, REQUEST_CODE_OPEN_CHAT_TEMPLATE, template, flags)
}

internal fun widgetOpenChatFillInIntent(
    userId: String,
    workspaceId: String,
    threadId: String,
): Intent =
    Intent(ACTION_ENTRY_OPEN_CHAT).apply {
        putExtra(EXTRA_ENTRY_USER_ID, userId)
        putExtra(EXTRA_ENTRY_WORKSPACE_ID, workspaceId)
        putExtra(EXTRA_ENTRY_THREAD_ID, threadId)
    }
