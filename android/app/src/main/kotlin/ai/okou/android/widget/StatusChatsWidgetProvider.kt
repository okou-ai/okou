package ai.okou.android.widget

import ai.okou.android.LocalActivityDates
import ai.okou.android.OkouApplication
import ai.okou.android.R
import ai.okou.android.core.ui.R as UiR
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
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal enum class StatusChatsWidgetSize {
    Size2x2,
    SizeList,
}

internal fun selectStatusChatsWidgetSize(widthDp: Int, heightDp: Int): StatusChatsWidgetSize {
    if (widthDp <= 0 && heightDp <= 0) return StatusChatsWidgetSize.SizeList
    return if (widthDp >= 220) StatusChatsWidgetSize.SizeList else StatusChatsWidgetSize.Size2x2
}

internal fun formatWidgetClockTime(context: Context, millis: Long): String =
    DateFormat.getTimeFormat(context).format(Date(millis))

internal fun formatWidgetBusySummary(
    context: Context,
    unreadCount: Int,
    workingCount: Int,
): String {
    val resources = context.resources
    return when {
        unreadCount > 0 && workingCount > 0 ->
            context.getString(
                UiR.string.okou_metadata,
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

internal class StatusChatsWidgetItem(val id: Long, val views: RemoteViews)

internal fun buildStatusChatsItems(
    context: Context,
    snapshot: StatusChatsWidgetSnapshot,
    nowMillis: Long,
): List<StatusChatsWidgetItem> {
    val dates by
        lazy(LazyThreadSafetyMode.NONE) { LocalActivityDates.forContext(context, nowMillis) }
    return snapshot.chats.map { row ->
        val time =
            if (row.state == WidgetChatState.Idle && row.sortAtMillis > 0L)
                dates.compactTimestamp(row.sortAtMillis)
            else null
        StatusChatsWidgetItem(
            row.threadId.hashCode().toLong(),
            buildStatusChatsRowRemoteViews(context, snapshot, row, time),
        )
    }
}

private fun buildStatusChatsRowRemoteViews(
    context: Context,
    snapshot: StatusChatsWidgetSnapshot,
    row: WidgetChatRow,
    time: String?,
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
        setTextViewText(R.id.widget_sc_item_time, time)
        setViewVisibility(R.id.widget_sc_item_time, if (time != null) View.VISIBLE else View.GONE)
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
        StatusChatsWidgetSize.SizeList -> buildListLayout(context, snapshot, nowMillis)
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

private fun RemoteViews.bindCompactHeader(
    context: Context,
    snapshot: StatusChatsWidgetSnapshot,
) {
    val isBusy = snapshot.unreadCount > 0 || snapshot.workingCount > 0
    if (isBusy) {
        val clockTime = formatWidgetClockTime(context, snapshot.updatedAtMillis)
        setTextViewText(
            R.id.widget_sc_header_title,
            formatWidgetBusySummary(context, snapshot.unreadCount, snapshot.workingCount),
        )
        setTextViewText(R.id.widget_sc_header_time, clockTime)
        setContentDescription(
            R.id.widget_sc_header_time,
            context.getString(R.string.widget_updated_at, clockTime),
        )
        setViewVisibility(R.id.widget_sc_header_time, View.VISIBLE)
    } else {
        setTextViewText(
            R.id.widget_sc_header_title,
            context.getString(R.string.widget_prompt_placeholder),
        )
        setViewVisibility(R.id.widget_sc_header_time, View.GONE)
    }
    setOnClickPendingIntent(R.id.widget_sc_header, widgetOpenAppPendingIntent(context))
    setOnClickPendingIntent(
        R.id.widget_sc_new_chat,
        widgetEntryPendingIntent(context, AppEntryAction.NewChat),
    )
}

private fun buildListLayout(
    context: Context,
    snapshot: StatusChatsWidgetSnapshot,
    nowMillis: Long,
): RemoteViews =
    RemoteViews(context.packageName, R.layout.widget_status_chats_list).apply {
        bindCompactHeader(context, snapshot)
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
                for (item in buildStatusChatsItems(context, snapshot, nowMillis)) {
                    items.addItem(item.id, item.views)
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
                        StatusChatsWidgetSize.SizeList,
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

    internal fun dispatchUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
        explicitOptions: Bundle? = null,
        beginAsync: () -> (() -> Unit)? = { goAsync()?.let { it::finish } },
    ): Job? {
        val app = context.applicationContext as? OkouApplication
        if (app == null) {
            updateWidgets(context, appWidgetManager, appWidgetIds, null, explicitOptions)
            return null
        }
        val onFinish = beginAsync()
        if (onFinish == null) {
            val cached = app.widgetSnapshotStore.peekCached()
            val snapshot = cached?.takeIf {
                app.authentication.state.value.authorizesWidgetSnapshot(it)
            }
            updateWidgets(context, appWidgetManager, appWidgetIds, snapshot, explicitOptions)
            return null
        }
        return launchUpdate(
            scope = app.applicationScope,
            publisher = app.widgetSnapshotPublisher,
            context = context,
            appWidgetManager = appWidgetManager,
            appWidgetIds = appWidgetIds,
            explicitOptions = explicitOptions,
            onFinish = onFinish,
        )
    }

    companion object {
        internal fun launchUpdate(
            scope: CoroutineScope,
            publisher: StatusChatsWidgetPublisher,
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetIds: IntArray,
            explicitOptions: Bundle? = null,
            authReadyTimeoutMillis: Long = WIDGET_AUTH_READY_TIMEOUT_MS,
            onFinish: () -> Unit,
        ): Job = scope.launch {
            try {
                publisher.renderCurrent(authReadyTimeoutMillis) { snapshot ->
                    updateWidgets(
                        context,
                        appWidgetManager,
                        appWidgetIds,
                        snapshot,
                        explicitOptions,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: RuntimeException) {
                // Best-effort launcher IPC must never crash the broadcast process.
            } finally {
                onFinish()
            }
        }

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
