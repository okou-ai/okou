package ai.okou.android.widget

import ai.okou.android.R
import ai.okou.android.entry.AppEntryAction
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.util.SizeF
import android.widget.RemoteViews

internal enum class QuickCaptureWidgetSize {
    Size2x1,
    Size4x1,
    Size5x1,
    Size2x2,
    Size4x2,
}

internal fun selectQuickCaptureWidgetSize(widthDp: Int, heightDp: Int): QuickCaptureWidgetSize {
    if (widthDp <= 0 && heightDp <= 0) return QuickCaptureWidgetSize.Size4x1
    return if (heightDp >= 100) {
        if (widthDp >= 220) QuickCaptureWidgetSize.Size4x2 else QuickCaptureWidgetSize.Size2x2
    } else {
        when {
            widthDp >= 310 -> QuickCaptureWidgetSize.Size5x1
            widthDp >= 200 -> QuickCaptureWidgetSize.Size4x1
            else -> QuickCaptureWidgetSize.Size2x1
        }
    }
}

internal fun buildQuickCaptureLayout(context: Context, size: QuickCaptureWidgetSize): RemoteViews {
    val layoutRes =
        when (size) {
            QuickCaptureWidgetSize.Size2x1 -> R.layout.widget_quick_capture_2x1
            QuickCaptureWidgetSize.Size4x1 -> R.layout.widget_quick_capture_4x1
            QuickCaptureWidgetSize.Size5x1 -> R.layout.widget_quick_capture_5x1
            QuickCaptureWidgetSize.Size2x2 -> R.layout.widget_quick_capture_2x2
            QuickCaptureWidgetSize.Size4x2 -> R.layout.widget_quick_capture_4x2
        }
    return RemoteViews(context.packageName, layoutRes).apply {
        setOnClickPendingIntent(
            R.id.widget_qc_new_chat,
            widgetEntryPendingIntent(context, AppEntryAction.NewChat),
        )
        setOnClickPendingIntent(
            R.id.widget_qc_voice,
            widgetEntryPendingIntent(context, AppEntryAction.VoiceInput),
        )
        when (size) {
            QuickCaptureWidgetSize.Size2x1 -> Unit
            QuickCaptureWidgetSize.Size4x1 -> {
                setOnClickPendingIntent(
                    R.id.widget_qc_camera,
                    widgetEntryPendingIntent(context, AppEntryAction.TakePhoto),
                )
            }
            QuickCaptureWidgetSize.Size5x1 -> {
                setOnClickPendingIntent(
                    R.id.widget_qc_camera,
                    widgetEntryPendingIntent(context, AppEntryAction.TakePhoto),
                )
                setOnClickPendingIntent(
                    R.id.widget_qc_photos,
                    widgetEntryPendingIntent(context, AppEntryAction.PickPhotos),
                )
                setOnClickPendingIntent(
                    R.id.widget_qc_files,
                    widgetEntryPendingIntent(context, AppEntryAction.PickFiles),
                )
            }
            QuickCaptureWidgetSize.Size2x2 -> {
                setOnClickPendingIntent(
                    R.id.widget_qc_camera,
                    widgetEntryPendingIntent(context, AppEntryAction.TakePhoto),
                )
                setOnClickPendingIntent(
                    R.id.widget_qc_search,
                    widgetEntryPendingIntent(context, AppEntryAction.Search),
                )
            }
            QuickCaptureWidgetSize.Size4x2 -> {
                setOnClickPendingIntent(
                    R.id.widget_qc_camera,
                    widgetEntryPendingIntent(context, AppEntryAction.TakePhoto),
                )
                setOnClickPendingIntent(
                    R.id.widget_qc_photos,
                    widgetEntryPendingIntent(context, AppEntryAction.PickPhotos),
                )
                setOnClickPendingIntent(
                    R.id.widget_qc_search,
                    widgetEntryPendingIntent(context, AppEntryAction.Search),
                )
            }
        }
    }
}

internal fun buildQuickCaptureRemoteViews(context: Context, options: Bundle?): RemoteViews {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        return RemoteViews(
            mapOf(
                SizeF(110f, 40f) to
                    buildQuickCaptureLayout(context, QuickCaptureWidgetSize.Size2x1),
                SizeF(200f, 40f) to
                    buildQuickCaptureLayout(context, QuickCaptureWidgetSize.Size4x1),
                SizeF(310f, 40f) to
                    buildQuickCaptureLayout(context, QuickCaptureWidgetSize.Size5x1),
                SizeF(110f, 100f) to
                    buildQuickCaptureLayout(context, QuickCaptureWidgetSize.Size2x2),
                SizeF(220f, 100f) to
                    buildQuickCaptureLayout(context, QuickCaptureWidgetSize.Size4x2),
            ),
        )
    }
    val widthDp = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH) ?: 0
    val heightDp = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT) ?: 0
    return buildQuickCaptureLayout(context, selectQuickCaptureWidgetSize(widthDp, heightDp))
}

class QuickCaptureWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        for (appWidgetId in appWidgetIds) {
            val options = appWidgetManager.getAppWidgetOptions(appWidgetId)
            appWidgetManager.updateAppWidget(
                appWidgetId,
                buildQuickCaptureRemoteViews(context, options),
            )
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        appWidgetManager.updateAppWidget(
            appWidgetId,
            buildQuickCaptureRemoteViews(context, newOptions),
        )
    }
}
