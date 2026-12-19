package ai.okou.android.widget

import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.entry.ACTION_ENTRY_NEW_CHAT
import ai.okou.android.entry.ACTION_ENTRY_PICK_FILES
import ai.okou.android.entry.ACTION_ENTRY_PICK_PHOTOS
import ai.okou.android.entry.ACTION_ENTRY_SEARCH
import ai.okou.android.entry.ACTION_ENTRY_TAKE_PHOTO
import ai.okou.android.entry.ACTION_ENTRY_VOICE_INPUT
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = TestOkouApplication::class)
class QuickCaptureWidgetProviderTest {
    private val app: TestOkouApplication
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun selectQuickCaptureWidgetSizeCoversAllBreakpoints() {
        assertEquals(QuickCaptureWidgetSize.Size4x1, selectQuickCaptureWidgetSize(0, 0))
        assertEquals(QuickCaptureWidgetSize.Size2x1, selectQuickCaptureWidgetSize(110, 40))
        assertEquals(QuickCaptureWidgetSize.Size2x1, selectQuickCaptureWidgetSize(110, 109))
        assertEquals(QuickCaptureWidgetSize.Size4x1, selectQuickCaptureWidgetSize(250, 40))
        assertEquals(QuickCaptureWidgetSize.Size4x1, selectQuickCaptureWidgetSize(250, 109))
        assertEquals(QuickCaptureWidgetSize.Size5x1, selectQuickCaptureWidgetSize(320, 40))
        assertEquals(QuickCaptureWidgetSize.Size2x2, selectQuickCaptureWidgetSize(110, 110))
        assertEquals(QuickCaptureWidgetSize.Size4x2, selectQuickCaptureWidgetSize(220, 110))
        assertEquals(QuickCaptureWidgetSize.Size4x2, selectQuickCaptureWidgetSize(250, 110))
    }

    @Test
    fun twoRowLayoutsKeepActionIconsAndTilesUnclippedAtMinimumBreakpoints() {
        val density = app.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).roundToInt()

        val smallCard =
            buildQuickCaptureLayout(app, QuickCaptureWidgetSize.Size2x2)
                .apply(app, FrameLayout(app))
        smallCard.measure(
            View.MeasureSpec.makeMeasureSpec(dp(110), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(dp(110), View.MeasureSpec.EXACTLY),
        )
        smallCard.layout(0, 0, dp(110), dp(110))
        val smallNewChat = smallCard.findViewById<View>(R.id.widget_qc_new_chat)
        assertTrue(
            "Expected 2x2 new chat >= 48x48dp",
            smallNewChat.width >= dp(48) && smallNewChat.height >= dp(48),
        )
        for (id in listOf(R.id.widget_qc_voice, R.id.widget_qc_camera)) {
            val tile = smallCard.findViewById<ViewGroup>(id)
            assertTrue(
                "Expected 2x2 tile >= 48x48dp, was ${tile.width}x${tile.height}px",
                tile.width >= dp(48) && tile.height >= dp(48),
            )
            val icon = tile.getChildAt(0)
            assertEquals(dp(20), icon.width)
            assertEquals(dp(20), icon.height)
            assertTrue(
                "Expected 2x2 icon inside tile bounds",
                icon.left >= 0 &&
                    icon.top >= 0 &&
                    icon.right <= tile.width &&
                    icon.bottom <= tile.height,
            )
        }

        val mediumCard =
            buildQuickCaptureLayout(app, QuickCaptureWidgetSize.Size4x2)
                .apply(app, FrameLayout(app))
        mediumCard.measure(
            View.MeasureSpec.makeMeasureSpec(dp(220), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(dp(110), View.MeasureSpec.EXACTLY),
        )
        mediumCard.layout(0, 0, dp(220), dp(110))
        val mediumNewChat = mediumCard.findViewById<View>(R.id.widget_qc_new_chat)
        assertTrue(
            "Expected 4x2 new chat >= 48x48dp",
            mediumNewChat.width >= dp(48) && mediumNewChat.height >= dp(48),
        )
        for (id in
            listOf(
                R.id.widget_qc_voice,
                R.id.widget_qc_camera,
                R.id.widget_qc_photos,
                R.id.widget_qc_search,
            )) {
            val tile = mediumCard.findViewById<ViewGroup>(id)
            assertTrue(
                "Expected 4x2 tile >= 48x48dp, was ${tile.width}x${tile.height}px",
                tile.width >= dp(48) && tile.height >= dp(48),
            )
            for (index in 0 until tile.childCount) {
                val child = tile.getChildAt(index)
                assertTrue(
                    "Expected 4x2 tile child $index unclipped inside ${tile.height}px",
                    child.height > 0 && child.top >= 0 && child.bottom <= tile.height,
                )
            }
        }
    }

    @Test
    fun buildQuickCaptureLayoutInflatesAndBindsEntryActionsForEverySize() {
        val expectations =
            mapOf(
                QuickCaptureWidgetSize.Size2x1 to
                    listOf(
                        R.id.widget_qc_new_chat to ACTION_ENTRY_NEW_CHAT,
                        R.id.widget_qc_voice to ACTION_ENTRY_VOICE_INPUT,
                    ),
                QuickCaptureWidgetSize.Size4x1 to
                    listOf(
                        R.id.widget_qc_new_chat to ACTION_ENTRY_NEW_CHAT,
                        R.id.widget_qc_voice to ACTION_ENTRY_VOICE_INPUT,
                        R.id.widget_qc_camera to ACTION_ENTRY_TAKE_PHOTO,
                    ),
                QuickCaptureWidgetSize.Size5x1 to
                    listOf(
                        R.id.widget_qc_new_chat to ACTION_ENTRY_NEW_CHAT,
                        R.id.widget_qc_voice to ACTION_ENTRY_VOICE_INPUT,
                        R.id.widget_qc_camera to ACTION_ENTRY_TAKE_PHOTO,
                        R.id.widget_qc_photos to ACTION_ENTRY_PICK_PHOTOS,
                        R.id.widget_qc_files to ACTION_ENTRY_PICK_FILES,
                    ),
                QuickCaptureWidgetSize.Size2x2 to
                    listOf(
                        R.id.widget_qc_new_chat to ACTION_ENTRY_NEW_CHAT,
                        R.id.widget_qc_voice to ACTION_ENTRY_VOICE_INPUT,
                        R.id.widget_qc_camera to ACTION_ENTRY_TAKE_PHOTO,
                    ),
                QuickCaptureWidgetSize.Size4x2 to
                    listOf(
                        R.id.widget_qc_new_chat to ACTION_ENTRY_NEW_CHAT,
                        R.id.widget_qc_voice to ACTION_ENTRY_VOICE_INPUT,
                        R.id.widget_qc_camera to ACTION_ENTRY_TAKE_PHOTO,
                        R.id.widget_qc_photos to ACTION_ENTRY_PICK_PHOTOS,
                        R.id.widget_qc_search to ACTION_ENTRY_SEARCH,
                    ),
            )

        for ((size, controls) in expectations) {
            val remoteViews = buildQuickCaptureLayout(app, size)
            val inflated = remoteViews.apply(app, FrameLayout(app))
            for ((viewId, expectedAction) in controls) {
                val button = inflated.findViewById<View>(viewId)
                assertNotNull("Expected button in $size", button)
                assertTrue(
                    "Expected contentDescription in $size",
                    !button.contentDescription.isNullOrBlank(),
                )
                shadowOf(app).clearNextStartedActivities()
                button.performClick()
                val launched = shadowOf(app).nextStartedActivity
                assertNotNull("Expected launch intent for $size/$expectedAction", launched)
                assertEquals(expectedAction, launched.action)
                assertEquals(ComponentName(app, MainActivity::class.java), launched.component)
            }
        }
    }

    @Test
    @Config(sdk = [28, 35])
    fun providerOnUpdateAndOptionsChangedPublishWidgetViews() {
        val manager = AppWidgetManager.getInstance(app)
        val shadowManager = shadowOf(manager)
        val widgetId =
            shadowManager.createWidget(
                QuickCaptureWidgetProvider::class.java,
                R.layout.widget_quick_capture_4x1,
            )
        val provider = QuickCaptureWidgetProvider()
        provider.onUpdate(app, manager, intArrayOf(widgetId))
        assertNotNull(shadowManager.getViewFor(widgetId))

        val options =
            Bundle().apply {
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 110)
            }
        provider.onAppWidgetOptionsChanged(app, manager, widgetId, options)
        assertNotNull(shadowManager.getViewFor(widgetId))
    }

    @Test
    @Config(sdk = [28, 35])
    fun manifestRegistersQuickCaptureProviderForHomeAndLockScreen() {
        val receiverInfo =
            app.packageManager.getReceiverInfo(
                ComponentName(app, QuickCaptureWidgetProvider::class.java),
                PackageManager.GET_META_DATA,
            )
        assertTrue(receiverInfo.exported)
        assertEquals(
            R.xml.widget_quick_capture_info,
            receiverInfo.metaData?.getInt("android.appwidget.provider", 0),
        )

        val category = readWidgetCategory(R.xml.widget_quick_capture_info)
        assertTrue((category and AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN) != 0)
        assertTrue((category and AppWidgetProviderInfo.WIDGET_CATEGORY_KEYGUARD) != 0)
    }

    private fun readWidgetCategory(xmlRes: Int): Int {
        val parser = app.resources.getXml(xmlRes)
        try {
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name == "appwidget-provider") {
                    return parser.getAttributeIntValue(
                        "http://schemas.android.com/apk/res/android",
                        "widgetCategory",
                        0,
                    )
                }
                event = parser.next()
            }
        } finally {
            parser.close()
        }
        return 0
    }
}
