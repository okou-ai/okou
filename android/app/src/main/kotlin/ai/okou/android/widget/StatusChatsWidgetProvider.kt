package ai.okou.android.widget

import ai.okou.android.OkouApplication
import ai.okou.android.R
import ai.okou.android.entry.AppEntryAction
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.format.DateFormat
import android.text.style.StyleSpan
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

internal enum class StatusChatsWidgetSize {
    Size2x2,
    Size4x2,
    SizeLarge,
}

internal fun selectStatusChatsWidgetSize(widthDp: Int, heightDp: Int): StatusChatsWidgetSize {
    if (widthDp <= 0 && heightDp <= 0) return StatusChatsWidgetSize.Size4x2
    return when {
        heightDp >= 180 && widthDp >= 220 -> StatusChatsWidgetSize.SizeLarge
        widthDp >= 220 -> StatusChatsWidgetSize.Size4x2
        else -> StatusChatsWidgetSize.Size2x2
    }
}

internal fun formatWidgetClockTime(context: Context, millis: Long): String =
    DateFormat.getTimeFormat(context).format(Date(millis))

internal fun formatWidgetRowTime(context: Context, sortAtMillis: Long, nowMillis: Long): String {
    if (sortAtMillis <= 0L) return ""
    val nowCal = Calendar.getInstance().apply { timeInMillis = nowMillis }
    val rowCal = Calendar.getInstance().apply { timeInMillis = sortAtMillis }
    val sameDay =
        nowCal.get(Calendar.YEAR) == rowCal.get(Calendar.YEAR) &&
            nowCal.get(Calendar.DAY_OF_YEAR) == rowCal.get(Calendar.DAY_OF_YEAR)
    if (sameDay) {
        return formatWidgetClockTime(context, sortAtMillis)
    }
    val locale =
        context.resources.configuration.locales.takeIf { !it.isEmpty }?.get(0)
            ?: Locale.getDefault()
    val pattern = DateFormat.getBestDateTimePattern(locale, "MMMd")
    return SimpleDateFormat(pattern, locale).format(Date(sortAtMillis))
}

internal fun formatWidgetBusySummary(
    context: Context,
    unreadCount: Int,
    workingCount: Int,
): String {
    val resources = context.resources
    return when {
        unreadCount > 0 && workingCount > 0 ->
            context.getString(
                R.string.widget_summary_unread_working,
                resources.getQuantityString(
                    R.plurals.widget_summary_unread,
                    unreadCount,
                    unreadCount,
                ),
                resources.getQuantityString(
                    R.plurals.widget_summary_working,
                    workingCount,
                    workingCount,
                ),
            )
        unreadCount > 0 ->
            resources.getQuantityString(R.plurals.widget_summary_unread, unreadCount, unreadCount)
        workingCount > 0 ->
            resources.getQuantityString(
                R.plurals.widget_summary_working,
                workingCount,
                workingCount,
            )
        else -> context.getString(R.string.widget_nothing_running)
    }
}

private fun styledRowTitle(row: WidgetChatRow): CharSequence =
    if (row.state == WidgetChatState.Unread) {
        SpannableString(row.title).apply {
            setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    } else {
        row.title
    }

internal fun buildStatusChatsRowRemoteViews(
    context: Context,
    snapshot: StatusChatsWidgetSnapshot,
    row: WidgetChatRow,
    nowMillis: Long,
): RemoteViews =
    RemoteViews(context.packageName, R.layout.widget_status_chats_row).apply {
        setViewVisibility(R.id.widget_sc_item_draft, if (row.hasDraft) View.VISIBLE else View.GONE)
        setTextViewText(R.id.widget_sc_item_title, styledRowTitle(row))
        setViewVisibility(
            R.id.widget_sc_item_unread_dot,
            if (row.state == WidgetChatState.Unread) View.VISIBLE else View.GONE,
        )
        setViewVisibility(
            R.id.widget_sc_item_running,
            if (row.state == WidgetChatState.Working) View.VISIBLE else View.GONE,
        )
        if (row.state == WidgetChatState.Idle) {
            val timeText = formatWidgetRowTime(context, row.sortAtMillis, nowMillis)
            setTextViewText(R.id.widget_sc_item_time, timeText)
            setViewVisibility(
                R.id.widget_sc_item_time,
                if (timeText.isNotEmpty()) View.VISIBLE else View.GONE,
            )
        } else {
            setViewVisibility(R.id.widget_sc_item_time, View.GONE)
        }
        setOnClickFillInIntent(
            R.id.widget_sc_item_root,
            widgetOpenChatFillInIntent(snapshot.userId, snapshot.workspaceId, row.threadId),
        )
    }

internal fun buildStatusChatsLayout(
    context: Context,
    size: StatusChatsWidgetSize,
    snapshot: StatusChatsWidgetSnapshot?,
    nowMillis: Long = System.currentTimeMillis(),
): RemoteViews {
    if (snapshot == null) {
        return RemoteViews(context.packageName, R.layout.widget_status_chats_signed_out).apply {
            setOnClickPendingIntent(R.id.widget_sc_open_app, widgetOpenAppPendingIntent(context))
        }
    }
    return when (size) {
        StatusChatsWidgetSize.Size2x2 -> buildSmallLayout(context, snapshot)
        StatusChatsWidgetSize.Size4x2 -> buildMediumLayout(context, snapshot, nowMillis)
        StatusChatsWidgetSize.SizeLarge -> buildLargeLayout(context, snapshot, nowMillis)
    }
}

private fun buildSmallLayout(
    context: Context,
    snapshot: StatusChatsWidgetSnapshot,
): RemoteViews =
    RemoteViews(context.packageName, R.layout.widget_status_chats_2x2).apply {
        val lead =
            snapshot.chats.firstOrNull {
                it.state == WidgetChatState.Unread || it.state == WidgetChatState.Working
            }
        if (lead != null) {
            setTextViewText(
                R.id.widget_sc_small_status,
                formatWidgetBusySummary(context, snapshot.unreadCount, snapshot.workingCount),
            )
            setTextViewText(R.id.widget_sc_small_title, lead.title)
            setTextViewText(
                R.id.widget_sc_small_meta,
                context.getString(
                    R.string.widget_updated_at,
                    formatWidgetClockTime(context, snapshot.updatedAtMillis),
                ),
            )
            setViewVisibility(R.id.widget_sc_small_meta, View.VISIBLE)
            setOnClickPendingIntent(
                R.id.widget_sc_root,
                widgetEntryPendingIntent(
                    context,
                    AppEntryAction.OpenChat(snapshot.userId, snapshot.workspaceId, lead.threadId),
                    slotOffset = 2,
                ),
            )
        } else {
            setTextViewText(
                R.id.widget_sc_small_status,
                context.getString(R.string.widget_nothing_running),
            )
            setTextViewText(
                R.id.widget_sc_small_title,
                context.getString(R.string.widget_prompt_placeholder),
            )
            setViewVisibility(R.id.widget_sc_small_meta, View.GONE)
            setOnClickPendingIntent(
                R.id.widget_sc_root,
                widgetEntryPendingIntent(context, AppEntryAction.NewChat),
            )
        }
    }

private fun RemoteViews.bindUnifiedHeader(
    context: Context,
    snapshot: StatusChatsWidgetSnapshot,
) {
    val isBusy = snapshot.unreadCount > 0 || snapshot.workingCount > 0
    if (isBusy) {
        setTextViewText(
            R.id.widget_sc_header_title,
            formatWidgetBusySummary(context, snapshot.unreadCount, snapshot.workingCount),
        )
        setTextViewText(
            R.id.widget_sc_header_subtitle,
            context.getString(
                R.string.widget_updated_at,
                formatWidgetClockTime(context, snapshot.updatedAtMillis),
            ),
        )
    } else {
        setTextViewText(
            R.id.widget_sc_header_title,
            context.getString(R.string.widget_prompt_placeholder),
        )
        setTextViewText(
            R.id.widget_sc_header_subtitle,
            context.getString(R.string.widget_nothing_running),
        )
    }
    setOnClickPendingIntent(R.id.widget_sc_header, widgetOpenAppPendingIntent(context))
    setOnClickPendingIntent(
        R.id.widget_sc_new_chat,
        widgetEntryPendingIntent(context, AppEntryAction.NewChat),
    )
}

private fun buildMediumLayout(
    context: Context,
    snapshot: StatusChatsWidgetSnapshot,
    nowMillis: Long,
): RemoteViews =
    RemoteViews(context.packageName, R.layout.widget_status_chats_4x2).apply {
        bindUnifiedHeader(context, snapshot)
        if (snapshot.chats.isEmpty()) {
            setViewVisibility(R.id.widget_sc_row_0, View.GONE)
            setViewVisibility(R.id.widget_sc_row_1, View.GONE)
            setViewVisibility(R.id.widget_sc_empty, View.VISIBLE)
            setOnClickPendingIntent(
                R.id.widget_sc_empty,
                widgetEntryPendingIntent(context, AppEntryAction.NewChat),
            )
        } else {
            setViewVisibility(R.id.widget_sc_empty, View.GONE)
            bindInlineRow(
                context = context,
                snapshot = snapshot,
                row = snapshot.chats.getOrNull(0),
                nowMillis = nowMillis,
                slotOffset = 0,
                rootId = R.id.widget_sc_row_0,
                draftId = R.id.widget_sc_row_0_draft,
                titleId = R.id.widget_sc_row_0_title,
                unreadDotId = R.id.widget_sc_row_0_unread_dot,
                runningId = R.id.widget_sc_row_0_running,
                timeId = R.id.widget_sc_row_0_time,
            )
            bindInlineRow(
                context = context,
                snapshot = snapshot,
                row = snapshot.chats.getOrNull(1),
                nowMillis = nowMillis,
                slotOffset = 1,
                rootId = R.id.widget_sc_row_1,
                draftId = R.id.widget_sc_row_1_draft,
                titleId = R.id.widget_sc_row_1_title,
                unreadDotId = R.id.widget_sc_row_1_unread_dot,
                runningId = R.id.widget_sc_row_1_running,
                timeId = R.id.widget_sc_row_1_time,
            )
        }
    }

private fun RemoteViews.bindInlineRow(
    context: Context,
    snapshot: StatusChatsWidgetSnapshot,
    row: WidgetChatRow?,
    nowMillis: Long,
    slotOffset: Int,
    rootId: Int,
    draftId: Int,
    titleId: Int,
    unreadDotId: Int,
    runningId: Int,
    timeId: Int,
) {
    if (row == null) {
        setViewVisibility(rootId, View.GONE)
        return
    }
    setViewVisibility(rootId, View.VISIBLE)
    setViewVisibility(draftId, if (row.hasDraft) View.VISIBLE else View.GONE)
    setTextViewText(titleId, styledRowTitle(row))
    setViewVisibility(
        unreadDotId,
        if (row.state == WidgetChatState.Unread) View.VISIBLE else View.GONE,
    )
    setViewVisibility(
        runningId,
        if (row.state == WidgetChatState.Working) View.VISIBLE else View.GONE,
    )
    if (row.state == WidgetChatState.Idle) {
        val timeText = formatWidgetRowTime(context, row.sortAtMillis, nowMillis)
        setTextViewText(timeId, timeText)
        setViewVisibility(timeId, if (timeText.isNotEmpty()) View.VISIBLE else View.GONE)
    } else {
        setViewVisibility(timeId, View.GONE)
    }
    setOnClickPendingIntent(
        rootId,
        widgetEntryPendingIntent(
            context,
            AppEntryAction.OpenChat(snapshot.userId, snapshot.workspaceId, row.threadId),
            slotOffset = slotOffset,
        ),
    )
}

private fun buildLargeLayout(
    context: Context,
    snapshot: StatusChatsWidgetSnapshot,
    nowMillis: Long,
): RemoteViews =
    RemoteViews(context.packageName, R.layout.widget_status_chats_large).apply {
        bindUnifiedHeader(context, snapshot)
        if (snapshot.chats.isEmpty()) {
            setViewVisibility(R.id.widget_sc_list, View.GONE)
            setViewVisibility(R.id.widget_sc_empty, View.VISIBLE)
            setOnClickPendingIntent(
                R.id.widget_sc_empty,
                widgetEntryPendingIntent(context, AppEntryAction.NewChat),
            )
        } else {
            setViewVisibility(R.id.widget_sc_empty, View.GONE)
            setViewVisibility(R.id.widget_sc_list, View.VISIBLE)
            setPendingIntentTemplate(
                R.id.widget_sc_list,
                widgetOpenChatTemplatePendingIntent(context),
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val items = RemoteViews.RemoteCollectionItems.Builder().setHasStableIds(true)
                for (row in snapshot.chats) {
                    items.addItem(
                        row.threadId.hashCode().toLong(),
                        buildStatusChatsRowRemoteViews(context, snapshot, row, nowMillis),
                    )
                }
                setRemoteAdapter(R.id.widget_sc_list, items.setViewTypeCount(1).build())
            } else {
                bindLegacyRemoteAdapter(context, this)
            }
        }
    }

@Suppress("DEPRECATION")
private fun bindLegacyRemoteAdapter(context: Context, views: RemoteViews) {
    views.setRemoteAdapter(
        R.id.widget_sc_list,
        Intent(context, StatusChatsWidgetRemoteViewsService::class.java),
    )
}

@Suppress("DEPRECATION")
private fun notifyLegacyListChanged(manager: AppWidgetManager, appWidgetIds: IntArray) {
    manager.notifyAppWidgetViewDataChanged(appWidgetIds, R.id.widget_sc_list)
}

internal fun buildStatusChatsRemoteViews(
    context: Context,
    options: Bundle?,
    snapshot: StatusChatsWidgetSnapshot?,
    nowMillis: Long = System.currentTimeMillis(),
): RemoteViews {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        return RemoteViews(
            mapOf(
                SizeF(110f, 110f) to
                    buildStatusChatsLayout(
                        context,
                        StatusChatsWidgetSize.Size2x2,
                        snapshot,
                        nowMillis,
                    ),
                SizeF(220f, 110f) to
                    buildStatusChatsLayout(
                        context,
                        StatusChatsWidgetSize.Size4x2,
                        snapshot,
                        nowMillis,
                    ),
                SizeF(220f, 180f) to
                    buildStatusChatsLayout(
                        context,
                        StatusChatsWidgetSize.SizeLarge,
                        snapshot,
                        nowMillis,
                    ),
            ),
        )
    }
    val widthDp = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH) ?: 0
    val heightDp = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT) ?: 0
    return buildStatusChatsLayout(
        context,
        selectStatusChatsWidgetSize(widthDp, heightDp),
        snapshot,
        nowMillis,
    )
}

class StatusChatsWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        if (appWidgetIds.isEmpty()) return
        dispatchUpdate(context, appWidgetManager, appWidgetIds)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        dispatchUpdate(context, appWidgetManager, intArrayOf(appWidgetId), newOptions)
    }

    private fun dispatchUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
        explicitOptions: Bundle? = null,
    ) {
        val store = (context.applicationContext as? OkouApplication)?.widgetSnapshotStore
        if (store == null || store.hasCachedValue) {
            updateWidgets(
                context,
                appWidgetManager,
                appWidgetIds,
                store?.peekCached(),
                explicitOptions,
            )
            return
        }
        val pendingResult = goAsync()
        if (pendingResult == null) {
            updateWidgets(
                context,
                appWidgetManager,
                appWidgetIds,
                store.peekCached(),
                explicitOptions,
            )
            return
        }
        providerScope.launch {
            try {
                val snapshot = store.read()
                updateWidgets(context, appWidgetManager, appWidgetIds, snapshot, explicitOptions)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: RuntimeException) {
                // Best-effort launcher IPC must never crash the broadcast process.
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private val providerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        internal fun updateWidgets(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetIds: IntArray,
            snapshot: StatusChatsWidgetSnapshot?,
            explicitOptions: Bundle? = null,
        ) {
            for (appWidgetId in appWidgetIds) {
                val options = explicitOptions ?: appWidgetManager.getAppWidgetOptions(appWidgetId)
                appWidgetManager.updateAppWidget(
                    appWidgetId,
                    buildStatusChatsRemoteViews(context, options, snapshot),
                )
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                notifyLegacyListChanged(appWidgetManager, appWidgetIds)
            }
        }

        fun refreshAll(context: Context, snapshot: StatusChatsWidgetSnapshot?) {
            try {
                val manager = AppWidgetManager.getInstance(context) ?: return
                val ids =
                    manager.getAppWidgetIds(
                        ComponentName(context, StatusChatsWidgetProvider::class.java),
                    )
                if (ids.isEmpty()) return
                updateWidgets(context, manager, ids, snapshot)
            } catch (_: RuntimeException) {
                // Best-effort launcher IPC must never disrupt workspace work or sign-out.
            }
        }
    }
}
