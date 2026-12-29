package ai.okou.android.widget

import ai.okou.android.OkouApplication
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/**
 * Private `BIND_REMOTEVIEWS` collection adapter backing the scrollable Status & Chats widget list
 * on API 28–30. API 31+ renders items inline via `RemoteViews.RemoteCollectionItems`.
 */
class StatusChatsWidgetRemoteViewsService : RemoteViewsService() {
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory =
        StatusChatsRemoteViewsFactory(applicationContext)
}

internal class StatusChatsRemoteViewsFactory(
    private val context: Context,
    private val publisher: StatusChatsWidgetPublisher? =
        (context.applicationContext as? OkouApplication)?.widgetSnapshotPublisher,
    private val clock: () -> Long = System::currentTimeMillis,
) : RemoteViewsService.RemoteViewsFactory {
    @Volatile private var items = emptyList<StatusChatsWidgetItem>()

    override fun onCreate() = Unit

    override fun onDataSetChanged() {
        val source = publisher ?: return
        runBlocking(Dispatchers.IO) {
            source.renderCurrent { snapshot ->
                // The launcher can request rows much later, after the clock settings change.
                items = snapshot?.let { buildStatusChatsItems(context, it, clock()) }.orEmpty()
            }
        }
    }

    override fun onDestroy() {
        items = emptyList()
    }

    override fun getCount(): Int = items.size

    override fun getViewAt(position: Int): RemoteViews? = items.getOrNull(position)?.views

    override fun getLoadingView(): RemoteViews? = null

    override fun getViewTypeCount(): Int = 1

    override fun getItemId(position: Int): Long = items.getOrNull(position)?.id ?: position.toLong()

    override fun hasStableIds(): Boolean = true
}
