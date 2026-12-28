package ai.okou.android.widget

import ai.okou.android.buildMainActivityIntent
import ai.okou.android.entry.ACTION_ENTRY_OPEN_CHAT
import ai.okou.android.entry.AppEntryAction
import ai.okou.android.entry.AppEntryActivity
import ai.okou.android.entry.EXTRA_ENTRY_THREAD_ID
import ai.okou.android.entry.EXTRA_ENTRY_USER_ID
import ai.okou.android.entry.EXTRA_ENTRY_WORKSPACE_ID
import ai.okou.android.entry.buildAppEntryIntent
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.PendingIntentCompat

private const val REQUEST_CODE_OPEN_APP = 7500
private const val REQUEST_CODE_NEW_CHAT = 7501
private const val REQUEST_CODE_VOICE = 7502
private const val REQUEST_CODE_CAMERA = 7503
private const val REQUEST_CODE_PHOTOS = 7504
private const val REQUEST_CODE_FILES = 7505
private const val REQUEST_CODE_SEARCH = 7506
private const val REQUEST_CODE_OPEN_CHAT_TEMPLATE = 7507
private const val REQUEST_CODE_OPEN_CHAT = 7600

internal fun widgetEntryPendingIntent(context: Context, action: AppEntryAction): PendingIntent {
    val requestCode =
        when (action) {
            AppEntryAction.NewChat -> REQUEST_CODE_NEW_CHAT
            AppEntryAction.VoiceInput -> REQUEST_CODE_VOICE
            AppEntryAction.TakePhoto -> REQUEST_CODE_CAMERA
            AppEntryAction.PickPhotos -> REQUEST_CODE_PHOTOS
            AppEntryAction.PickFiles -> REQUEST_CODE_FILES
            AppEntryAction.Search -> REQUEST_CODE_SEARCH
            is AppEntryAction.OpenChat -> REQUEST_CODE_OPEN_CHAT
        }
    return PendingIntent.getActivity(
        context,
        requestCode,
        buildAppEntryIntent(context, action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}

internal fun widgetOpenAppPendingIntent(context: Context): PendingIntent =
    PendingIntent.getActivity(
        context,
        REQUEST_CODE_OPEN_APP,
        buildMainActivityIntent(context),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

internal fun widgetOpenChatTemplatePendingIntent(context: Context): PendingIntent {
    // List rows need mutable extras, but the host must not choose another quick action.
    val template =
        Intent(context, AppEntryActivity::class.java).apply {
            action = ACTION_ENTRY_OPEN_CHAT
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    return checkNotNull(
        PendingIntentCompat.getActivity(
            context,
            REQUEST_CODE_OPEN_CHAT_TEMPLATE,
            template,
            PendingIntent.FLAG_UPDATE_CURRENT,
            true,
        ),
    )
}

internal fun widgetOpenChatFillInIntent(
    userId: String,
    workspaceId: String,
    threadId: String,
): Intent =
    Intent().apply {
        putExtra(EXTRA_ENTRY_USER_ID, userId)
        putExtra(EXTRA_ENTRY_WORKSPACE_ID, workspaceId)
        putExtra(EXTRA_ENTRY_THREAD_ID, threadId)
    }
