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
    private val snapshotProvider: () -> StatusChatsWidgetSnapshot? = {
        val store = (context.applicationContext as? OkouApplication)?.widgetSnapshotStore
        if (store == null) {
            null
        } else if (store.hasCachedValue) {
            store.peekCached()
        } else {
            runBlocking(Dispatchers.IO) { store.read() }
        }
    },
    private val clock: () -> Long = System::currentTimeMillis,
) : RemoteViewsService.RemoteViewsFactory {
    @Volatile private var snapshot: StatusChatsWidgetSnapshot? = null

    override fun onCreate() = Unit

    override fun onDataSetChanged() {
        snapshot = snapshotProvider()
    }

    override fun onDestroy() {
        snapshot = null
    }

    override fun getCount(): Int = snapshot?.chats?.size ?: 0

    override fun getViewAt(position: Int): RemoteViews? {
        val current = snapshot ?: return null
        val row = current.chats.getOrNull(position) ?: return null
        return buildStatusChatsRowRemoteViews(context, current, row, clock())
    }

    override fun getLoadingView(): RemoteViews? = null

    override fun getViewTypeCount(): Int = 1

    override fun getItemId(position: Int): Long =
        snapshot?.chats?.getOrNull(position)?.threadId?.hashCode()?.toLong() ?: position.toLong()

    override fun hasStableIds(): Boolean = true
}
