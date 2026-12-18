package ai.okou.android.widget

import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.entry.ACTION_ENTRY_NEW_CHAT
import ai.okou.android.entry.ACTION_ENTRY_PICK_FILES
import ai.okou.android.entry.ACTION_ENTRY_PICK_PHOTOS
import ai.okou.android.entry.ACTION_ENTRY_SEARCH
import ai.okou.android.entry.ACTION_ENTRY_TAKE_PHOTO
import ai.okou.android.entry.ACTION_ENTRY_VOICE_INPUT
import ai.okou.android.preferences.languageTag
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import android.os.LocaleList
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], qualifiers = "en-rUS", application = TestOkouApplication::class)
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
        assertNull(smallCard.findViewById<View>(R.id.widget_qc_search))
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

    @Test
    fun quickCapture5x1UsesFolderIconForFilesAndWidgetBodyLabelsUse14sp() {
        assertEquals(
            UiR.drawable.okou_ic_folder,
            readLayoutSrcForId(R.layout.widget_quick_capture_5x1, R.id.widget_qc_files),
        )
        val expected14sp =
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, app.resources.displayMetrics)
        val inflater = LayoutInflater.from(app)
        val qc2x1 = inflater.inflate(R.layout.widget_quick_capture_2x1, FrameLayout(app), false)
        val qc2x1Button = qc2x1.findViewById<ViewGroup>(R.id.widget_qc_new_chat)
        val qc2x1Label =
            (0 until qc2x1Button.childCount)
                .map { qc2x1Button.getChildAt(it) }
                .filterIsInstance<TextView>()
                .single()
        assertEquals(expected14sp, qc2x1Label.textSize, 0.01f)

        for (layoutRes in
            listOf(R.layout.widget_status_chats_4x2, R.layout.widget_status_chats_large)) {
            val view = inflater.inflate(layoutRes, FrameLayout(app), false)
            val emptyLabel = view.findViewById<TextView>(R.id.widget_sc_empty)
            assertEquals(expected14sp, emptyLabel.textSize, 0.01f)
        }
    }

    @Test
    fun widgetStringsResolveAcrossAllTwelveSupportedLocales() {
        val plainIds =
            listOf(
                R.string.widget_quick_capture_label,
                R.string.widget_quick_capture_description,
                R.string.widget_status_chats_label,
                R.string.widget_status_chats_description,
                R.string.widget_prompt_placeholder,
                R.string.widget_action_voice,
                R.string.widget_action_camera,
                R.string.widget_action_photos,
                R.string.widget_action_files,
                R.string.widget_action_search,
                R.string.widget_nothing_running,
                R.string.widget_empty_chats,
                R.string.widget_signed_out_title,
                R.string.widget_signed_out_subtitle,
                R.string.widget_open_okou,
                R.string.widget_status_unread_row,
                R.string.widget_status_working_row,
            )
        val localizedDiffIds =
            listOf(
                R.string.widget_quick_capture_label,
                R.string.widget_status_chats_label,
                R.string.widget_prompt_placeholder,
                R.string.widget_nothing_running,
                R.string.widget_signed_out_title,
                R.string.widget_open_okou,
            )
        val english = resourcesFor("en-US")
        for (locale in UserPreferencesLocale.entries) {
            val tag = locale.languageTag()
            val res = resourcesFor(tag)
            for (id in plainIds) {
                assertTrue(
                    "$tag ${english.getResourceEntryName(id)}",
                    res.getString(id).isNotBlank(),
                )
            }
            val unreadTwo = res.getQuantityString(R.plurals.widget_summary_unread, 2, 2)
            val workingThree = res.getQuantityString(R.plurals.widget_summary_working, 3, 3)
            assertTrue(tag, unreadTwo.contains("2"))
            assertTrue(tag, workingThree.contains("3"))
            assertTrue(
                tag,
                res.getQuantityString(R.plurals.widget_summary_unread, 1, 1).contains("1"),
            )
            assertTrue(
                tag,
                res.getQuantityString(R.plurals.widget_summary_working, 1, 1).contains("1"),
            )
            val combined =
                res.getString(R.string.widget_summary_unread_working, unreadTwo, workingThree)
            assertTrue(tag, combined.contains("2") && combined.contains("3"))
            assertTrue(tag, res.getString(R.string.widget_updated_at, "10:30").contains("10:30"))
            if (locale != UserPreferencesLocale.EN_US) {
                for (id in localizedDiffIds) {
                    assertTrue(
                        "$tag ${english.getResourceEntryName(id)}",
                        res.getString(id) != english.getString(id),
                    )
                }
            }
        }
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

    private fun readLayoutSrcForId(layoutRes: Int, targetId: Int): Int {
        val parser = app.resources.getLayout(layoutRes)
        try {
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (
                    event == XmlPullParser.START_TAG &&
                        parser.getAttributeResourceValue(
                            "http://schemas.android.com/apk/res/android",
                            "id",
                            0,
                        ) == targetId
                ) {
                    return parser.getAttributeResourceValue(
                        "http://schemas.android.com/apk/res/android",
                        "src",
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

    private fun resourcesFor(tag: String) =
        app.createConfigurationContext(
                Configuration(app.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags(tag))
                },
            )
            .resources
}
