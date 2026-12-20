package ai.okou.android.widget

import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.entry.ACTION_ENTRY_NEW_CHAT
import ai.okou.android.entry.ACTION_ENTRY_OPEN_CHAT
import ai.okou.android.entry.ACTION_ENTRY_PICK_FILES
import ai.okou.android.entry.ACTION_ENTRY_PICK_PHOTOS
import ai.okou.android.entry.ACTION_ENTRY_SEARCH
import ai.okou.android.entry.ACTION_ENTRY_TAKE_PHOTO
import ai.okou.android.entry.ACTION_ENTRY_VOICE_INPUT
import ai.okou.android.entry.EXTRA_ENTRY_THREAD_ID
import ai.okou.android.entry.EXTRA_ENTRY_USER_ID
import ai.okou.android.entry.EXTRA_ENTRY_WORKSPACE_ID
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Typeface
import android.os.Bundle
import android.provider.Settings
import android.text.Spanned
import android.text.style.StyleSpan
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import java.time.Instant
import java.util.TimeZone
import kotlin.math.roundToInt
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
@Config(sdk = [35], qualifiers = "en-rUS", application = TestOkouApplication::class)
class StatusChatsWidgetProviderTest {
    private val app: TestOkouApplication
        get() = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        app.widgetSnapshotStoreOverride = null
    }

    private fun sampleSnapshot(
        unreadCount: Int = 1,
        workingCount: Int = 1,
        chats: List<WidgetChatRow> =
            listOf(
                WidgetChatRow(
                    threadId = THREAD_1,
                    title = "Launch readiness review",
                    state = WidgetChatState.Unread,
                    hasDraft = true,
                    sortAtMillis = NOW_MILLIS - 60_000L,
                ),
                WidgetChatRow(
                    threadId = THREAD_2,
                    title = "CI latency audit",
                    state = WidgetChatState.Working,
                    hasDraft = false,
                    sortAtMillis = NOW_MILLIS - 120_000L,
                ),
                WidgetChatRow(
                    threadId = THREAD_3,
                    title = "Weekly roadmap",
                    state = WidgetChatState.Idle,
                    hasDraft = false,
                    sortAtMillis = NOW_MILLIS - 300_000L,
                ),
            ),
    ): StatusChatsWidgetSnapshot =
        StatusChatsWidgetSnapshot(
            userId = "user-a",
            workspaceId = "org-a",
            unreadCount = unreadCount,
            workingCount = workingCount,
            updatedAtMillis = NOW_MILLIS,
            chats = chats,
        )

    @Test
    fun selectStatusChatsWidgetSizeMatchesApi31BreakpointsIncludingNarrowTall() {
        assertEquals(StatusChatsWidgetSize.SizeList, selectStatusChatsWidgetSize(0, 0))
        assertEquals(StatusChatsWidgetSize.Size2x2, selectStatusChatsWidgetSize(110, 110))
        assertEquals(StatusChatsWidgetSize.Size2x2, selectStatusChatsWidgetSize(150, 220))
        assertEquals(StatusChatsWidgetSize.SizeList, selectStatusChatsWidgetSize(220, 110))
        assertEquals(StatusChatsWidgetSize.SizeList, selectStatusChatsWidgetSize(220, 180))
        assertEquals(StatusChatsWidgetSize.SizeList, selectStatusChatsWidgetSize(360, 240))
    }

    @Test
    fun signedOutLayoutShowsPlaceholderAndNoPrivateTitlesAtEverySize() {
        for (size in StatusChatsWidgetSize.entries) {
            val view =
                buildStatusChatsLayout(app, size, snapshot = null, nowMillis = NOW_MILLIS)
                    .apply(app, FrameLayout(app))
            val title = view.findViewById<TextView>(R.id.widget_sc_signed_out_title)
            val subtitle = view.findViewById<TextView>(R.id.widget_sc_signed_out_subtitle)
            val openButton = view.findViewById<View>(R.id.widget_sc_open_app)
            assertEquals(app.getString(R.string.widget_signed_out_title), title.text.toString())
            assertEquals(
                app.getString(R.string.widget_signed_out_subtitle),
                subtitle.text.toString(),
            )

            shadowOf(app).clearNextStartedActivities()
            openButton.performClick()
            val launched = shadowOf(app).nextStartedActivity
            assertNotNull(launched)
            assertEquals(ComponentName(app, MainActivity::class.java), launched.component)
        }
    }

    @Test
    fun smallSizeShowsLeadBusyChatWhenBusyAndQuietPromptWhenIdle() {
        val busyView =
            buildStatusChatsLayout(
                    app,
                    StatusChatsWidgetSize.Size2x2,
                    sampleSnapshot(),
                    NOW_MILLIS,
                )
                .apply(app, FrameLayout(app))
        assertEquals(
            "Launch readiness review",
            busyView.findViewById<TextView>(R.id.widget_sc_small_title).text.toString(),
        )
        assertEquals(
            View.VISIBLE,
            busyView.findViewById<View>(R.id.widget_sc_small_meta).visibility,
        )
        shadowOf(app).clearNextStartedActivities()
        busyView.findViewById<View>(R.id.widget_sc_root).performClick()
        val openLead = shadowOf(app).nextStartedActivity
        assertEquals(ACTION_ENTRY_OPEN_CHAT, openLead.action)
        assertEquals(THREAD_1, openLead.getStringExtra(EXTRA_ENTRY_THREAD_ID))

        val quietSnapshot =
            sampleSnapshot(
                unreadCount = 0,
                workingCount = 0,
                chats =
                    listOf(
                        WidgetChatRow(
                            threadId = THREAD_3,
                            title = "Idle chat",
                            state = WidgetChatState.Idle,
                            hasDraft = false,
                            sortAtMillis = NOW_MILLIS - 60_000L,
                        ),
                    ),
            )
        val quietView =
            buildStatusChatsLayout(app, StatusChatsWidgetSize.Size2x2, quietSnapshot, NOW_MILLIS)
                .apply(app, FrameLayout(app))
        assertEquals(
            app.getString(R.string.widget_nothing_running),
            quietView.findViewById<TextView>(R.id.widget_sc_small_status).text.toString(),
        )
        assertEquals(
            app.getString(R.string.widget_prompt_placeholder),
            quietView.findViewById<TextView>(R.id.widget_sc_small_title).text.toString(),
        )
        assertEquals(View.GONE, quietView.findViewById<View>(R.id.widget_sc_small_meta).visibility)
        shadowOf(app).clearNextStartedActivities()
        quietView.findViewById<View>(R.id.widget_sc_root).performClick()
        assertEquals(ACTION_ENTRY_NEW_CHAT, shadowOf(app).nextStartedActivity.action)
    }

    @Test
    @Config(sdk = [28, 35])
    fun listSizeRendersCompactHeaderBusyQuietAndEmptyStatesWithScrollableList() {
        val busyView =
            buildStatusChatsLayout(
                    app,
                    StatusChatsWidgetSize.SizeList,
                    sampleSnapshot(),
                    NOW_MILLIS,
                )
                .apply(app, FrameLayout(app))
        assertEquals(
            "1 unread · 1 working",
            busyView.findViewById<TextView>(R.id.widget_sc_header_title).text.toString(),
        )
        val clockTime = formatWidgetClockTime(app, NOW_MILLIS)
        val headerTime = busyView.findViewById<TextView>(R.id.widget_sc_header_time)
        assertEquals(View.VISIBLE, headerTime.visibility)
        assertEquals(clockTime, headerTime.text.toString())
        assertEquals(
            app.getString(R.string.widget_updated_at, clockTime),
            headerTime.contentDescription.toString(),
        )
        assertEquals("2 unread", formatWidgetBusySummary(app, unreadCount = 2, workingCount = 0))
        assertEquals("3 working", formatWidgetBusySummary(app, unreadCount = 0, workingCount = 3))

        val listView = busyView.findViewById<ListView>(R.id.widget_sc_list)
        assertEquals(View.VISIBLE, listView.visibility)
        assertNotNull(listView.divider)
        assertTrue(listView.dividerHeight > 0)
        assertFalse(listView.clipToPadding)
        assertTrue(listView.paddingBottom > 0)
        assertFalse(listView.isVerticalFadingEdgeEnabled)
        assertEquals(View.GONE, busyView.findViewById<View>(R.id.widget_sc_empty).visibility)

        shadowOf(app).clearNextStartedActivities()
        busyView.findViewById<View>(R.id.widget_sc_header).performClick()
        assertEquals(
            ComponentName(app, MainActivity::class.java),
            shadowOf(app).nextStartedActivity.component,
        )

        shadowOf(app).clearNextStartedActivities()
        busyView.findViewById<View>(R.id.widget_sc_new_chat).performClick()
        assertEquals(ACTION_ENTRY_NEW_CHAT, shadowOf(app).nextStartedActivity.action)

        val quietSnapshot =
            sampleSnapshot(
                unreadCount = 0,
                workingCount = 0,
                chats =
                    listOf(
                        WidgetChatRow(
                            threadId = THREAD_3,
                            title = "Idle chat",
                            state = WidgetChatState.Idle,
                            hasDraft = false,
                            sortAtMillis = NOW_MILLIS - 60_000L,
                        ),
                    ),
            )
        val quietView =
            buildStatusChatsLayout(app, StatusChatsWidgetSize.SizeList, quietSnapshot, NOW_MILLIS)
                .apply(app, FrameLayout(app))
        assertEquals(
            app.getString(R.string.widget_prompt_placeholder),
            quietView.findViewById<TextView>(R.id.widget_sc_header_title).text.toString(),
        )
        assertEquals(View.GONE, quietView.findViewById<View>(R.id.widget_sc_header_time).visibility)
        assertEquals(View.VISIBLE, quietView.findViewById<View>(R.id.widget_sc_list).visibility)
        assertEquals(View.GONE, quietView.findViewById<View>(R.id.widget_sc_empty).visibility)

        val emptyView =
            buildStatusChatsLayout(
                    app,
                    StatusChatsWidgetSize.SizeList,
                    sampleSnapshot(unreadCount = 0, workingCount = 0, chats = emptyList()),
                    NOW_MILLIS,
                )
                .apply(app, FrameLayout(app))
        assertEquals(View.VISIBLE, emptyView.findViewById<View>(R.id.widget_sc_empty).visibility)
        assertEquals(View.GONE, emptyView.findViewById<View>(R.id.widget_sc_list).visibility)
        assertEquals(View.GONE, emptyView.findViewById<View>(R.id.widget_sc_header_time).visibility)
        shadowOf(app).clearNextStartedActivities()
        emptyView.findViewById<View>(R.id.widget_sc_empty).performClick()
        assertEquals(ACTION_ENTRY_NEW_CHAT, shadowOf(app).nextStartedActivity.action)
    }

    @Test
    fun listSizeAndRemoteViewsFactoryBindCompactRowsAndFillInIntents() {
        val snapshot = sampleSnapshot()
        val listRoot =
            buildStatusChatsLayout(app, StatusChatsWidgetSize.SizeList, snapshot, NOW_MILLIS)
                .apply(app, FrameLayout(app))
        assertEquals(View.VISIBLE, listRoot.findViewById<View>(R.id.widget_sc_list).visibility)
        assertEquals(View.GONE, listRoot.findViewById<View>(R.id.widget_sc_empty).visibility)

        val factory =
            StatusChatsRemoteViewsFactory(
                context = app,
                snapshotProvider = { snapshot },
                clock = { NOW_MILLIS },
            )
        factory.onCreate()
        factory.onDataSetChanged()
        assertEquals(3, factory.count)
        assertTrue(factory.hasStableIds())
        assertEquals(1, factory.viewTypeCount)
        assertEquals(THREAD_1.hashCode().toLong(), factory.getItemId(0))

        val row0 = checkNotNull(factory.getViewAt(0)).apply(app, FrameLayout(app))
        val row0Title = row0.findViewById<TextView>(R.id.widget_sc_item_title).text
        assertEquals("Launch readiness review", row0Title.toString())
        val spans = (row0Title as Spanned).getSpans(0, row0Title.length, StyleSpan::class.java)
        assertTrue(spans.any { it.style == Typeface.BOLD })
        assertEquals(View.VISIBLE, row0.findViewById<View>(R.id.widget_sc_item_draft).visibility)
        val itemUnreadDot = row0.findViewById<View>(R.id.widget_sc_item_unread_dot)
        assertEquals(View.VISIBLE, itemUnreadDot.visibility)

        val row1 = checkNotNull(factory.getViewAt(1)).apply(app, FrameLayout(app))
        val itemRunning = row1.findViewById<View>(R.id.widget_sc_item_running)
        assertEquals(View.VISIBLE, itemRunning.visibility)
        assertEquals(View.GONE, row1.findViewById<View>(R.id.widget_sc_item_unread_dot).visibility)
        assertEquals(View.GONE, row1.findViewById<View>(R.id.widget_sc_item_time).visibility)
        assertEquals(itemUnreadDot.layoutParams.width, itemRunning.layoutParams.width)
        assertEquals(itemUnreadDot.layoutParams.height, itemRunning.layoutParams.height)

        val row2 = checkNotNull(factory.getViewAt(2)).apply(app, FrameLayout(app))
        assertEquals(View.VISIBLE, row2.findViewById<View>(R.id.widget_sc_item_time).visibility)
        assertTrue(row2.findViewById<TextView>(R.id.widget_sc_item_time).text.isNotBlank())
        assertEquals(View.GONE, row2.findViewById<View>(R.id.widget_sc_item_draft).visibility)

        val fillIn = widgetOpenChatFillInIntent("user-a", "org-a", THREAD_2)
        assertEquals(ACTION_ENTRY_OPEN_CHAT, fillIn.action)
        assertEquals("user-a", fillIn.getStringExtra(EXTRA_ENTRY_USER_ID))
        assertEquals("org-a", fillIn.getStringExtra(EXTRA_ENTRY_WORKSPACE_ID))
        assertEquals(THREAD_2, fillIn.getStringExtra(EXTRA_ENTRY_THREAD_ID))
        factory.onDestroy()
        assertEquals(0, factory.count)
    }

    @Test
    fun listLayoutAndCompactRowsMeasureUnclippedAtMinimumDefaultAnd200PercentScale() {
        val density = app.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).roundToInt()

        val snapshot = sampleSnapshot()
        for ((widthDp, heightDp, minListHeightDp) in
            listOf(Triple(220, 110, 56), Triple(328, 184, 130))) {
            val view =
                buildStatusChatsLayout(app, StatusChatsWidgetSize.SizeList, snapshot, NOW_MILLIS)
                    .apply(app, FrameLayout(app))
            view.measure(
                View.MeasureSpec.makeMeasureSpec(dp(widthDp), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(dp(heightDp), View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, dp(widthDp), dp(heightDp))

            val newChat = view.findViewById<ViewGroup>(R.id.widget_sc_new_chat)
            assertEquals(dp(48), newChat.width)
            assertEquals(dp(36), newChat.height)
            val pill = newChat.getChildAt(0)
            assertEquals(dp(44), pill.width)
            assertEquals(dp(30), pill.height)
            assertTrue(
                pill.left >= 0 &&
                    pill.top >= 0 &&
                    pill.right <= newChat.width &&
                    pill.bottom <= newChat.height,
            )

            val header = view.findViewById<View>(R.id.widget_sc_header)
            assertTrue("Expected non-zero header width at ${widthDp}dp", header.width > 0)
            assertTrue("Expected header height >= 36dp", header.height >= dp(36))
            val headerTitle = view.findViewById<TextView>(R.id.widget_sc_header_title)
            val headerTime = view.findViewById<TextView>(R.id.widget_sc_header_time)
            assertTrue(
                "Expected visible unclipped header title at ${widthDp}dp",
                headerTitle.width > 0 &&
                    headerTitle.height > 0 &&
                    headerTitle.bottom <= header.height,
            )
            if (widthDp >= 328) {
                assertTrue(
                    "Expected inline header time right after title at ${widthDp}dp",
                    headerTime.width > 0 &&
                        headerTime.left == headerTitle.right + dp(6) &&
                        headerTime.right <= header.width - header.paddingEnd,
                )
            }

            val list = view.findViewById<ListView>(R.id.widget_sc_list)
            assertTrue(
                "Expected list height >= ${minListHeightDp}dp at ${widthDp}x${heightDp}dp",
                list.height >= dp(minListHeightDp),
            )
        }

        val row =
            buildStatusChatsRowRemoteViews(app, snapshot, snapshot.chats.first(), NOW_MILLIS)
                .apply(app, FrameLayout(app))
        row.measure(
            View.MeasureSpec.makeMeasureSpec(dp(306), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        assertTrue("Expected compact row height >= 36dp", row.measuredHeight >= dp(36))

        val scaledContext =
            app.createConfigurationContext(
                Configuration(app.resources.configuration).apply { fontScale = 2.0f },
            )
        for ((widthDp, heightDp) in listOf(220 to 110, 328 to 184)) {
            val scaledView =
                buildStatusChatsLayout(
                        scaledContext,
                        StatusChatsWidgetSize.SizeList,
                        snapshot,
                        NOW_MILLIS,
                    )
                    .apply(scaledContext, FrameLayout(scaledContext))
            scaledView.measure(
                View.MeasureSpec.makeMeasureSpec(dp(widthDp), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(dp(heightDp), View.MeasureSpec.EXACTLY),
            )
            scaledView.layout(0, 0, dp(widthDp), dp(heightDp))
            val scaledHeader = scaledView.findViewById<View>(R.id.widget_sc_header)
            val scaledHeaderTitle = scaledView.findViewById<TextView>(R.id.widget_sc_header_title)
            val scaledHeaderTime = scaledView.findViewById<TextView>(R.id.widget_sc_header_time)
            assertTrue(
                "Expected 200% header title to retain priority over time at ${widthDp}dp",
                scaledHeaderTitle.width > 0 &&
                    scaledHeaderTitle.width >= scaledHeaderTime.width &&
                    scaledHeaderTitle.right <= scaledHeader.width - scaledHeader.paddingEnd,
            )
            assertTrue(
                "Expected 200% header title to stay unclipped vertically at ${widthDp}dp",
                scaledHeaderTitle.height > 0 && scaledHeaderTitle.bottom <= scaledHeader.height,
            )
            assertTrue(
                "Expected non-zero list height at 200% font scale (${widthDp}x${heightDp}dp)",
                scaledView.findViewById<ListView>(R.id.widget_sc_list).height > 0,
            )
        }
        val scaledRow =
            buildStatusChatsRowRemoteViews(
                    scaledContext,
                    snapshot,
                    snapshot.chats.first(),
                    NOW_MILLIS,
                )
                .apply(scaledContext, FrameLayout(scaledContext))
        scaledRow.measure(
            View.MeasureSpec.makeMeasureSpec(dp(306), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        scaledRow.layout(0, 0, dp(306), scaledRow.measuredHeight)
        val scaledTitle = scaledRow.findViewById<TextView>(R.id.widget_sc_item_title)
        assertTrue(
            "Expected 200% font scale row to expand without clipping title",
            scaledTitle.height > 0 && scaledTitle.bottom <= scaledRow.height,
        )
    }

    @Test
    @Config(sdk = [28, 35])
    fun widgetManifestAndInfoCategoriesMatchHomeAndLockScreenPolicies() {
        val statusCategory = readWidgetCategory(R.xml.widget_status_chats_info)
        assertTrue((statusCategory and AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN) != 0)
        assertFalse((statusCategory and AppWidgetProviderInfo.WIDGET_CATEGORY_KEYGUARD) != 0)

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

        val quickCaptureCategory = readWidgetCategory(R.xml.widget_quick_capture_info)
        assertTrue(
            (quickCaptureCategory and AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN) != 0,
        )
        assertTrue((quickCaptureCategory and AppWidgetProviderInfo.WIDGET_CATEGORY_KEYGUARD) != 0)
    }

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
    fun providerOnUpdateAndRefreshAllUpdateRegisteredWidgets() {
        val snapshot = sampleSnapshot()
        app.widgetSnapshotStoreOverride =
            object : WidgetSnapshotStore {
                override val hasCachedValue: Boolean = true

                override fun peekCached(): StatusChatsWidgetSnapshot = snapshot

                override suspend fun read(): StatusChatsWidgetSnapshot = snapshot

                override suspend fun write(snapshot: StatusChatsWidgetSnapshot) = Unit

                override suspend fun clear() = Unit
            }
        val manager = AppWidgetManager.getInstance(app)
        val shadowManager = shadowOf(manager)
        val widgetId =
            shadowManager.createWidget(
                StatusChatsWidgetProvider::class.java,
                R.layout.widget_status_chats_signed_out,
            )
        val provider = StatusChatsWidgetProvider()
        provider.onUpdate(app, manager, intArrayOf(widgetId))
        assertNotNull(shadowManager.getViewFor(widgetId))

        StatusChatsWidgetProvider.refreshAll(app, null)
        assertNotNull(shadowManager.getViewFor(widgetId))
    }

    @Test
    fun launchUncachedUpdateReadsOnApplicationScopeUpdatesWidgetAndFinishes() = runBlocking {
        val snapshot = sampleSnapshot()
        var reads = 0
        val store =
            object : WidgetSnapshotStore {
                override val hasCachedValue: Boolean = false

                override fun peekCached(): StatusChatsWidgetSnapshot? = null

                override suspend fun read(): StatusChatsWidgetSnapshot {
                    reads++
                    return snapshot
                }

                override suspend fun write(snapshot: StatusChatsWidgetSnapshot) = Unit

                override suspend fun clear() = Unit
            }
        val manager = AppWidgetManager.getInstance(app)
        val shadowManager = shadowOf(manager)
        val widgetId =
            shadowManager.createWidget(
                StatusChatsWidgetProvider::class.java,
                R.layout.widget_status_chats_signed_out,
            )
        val initialView = shadowManager.getViewFor(widgetId)
        assertNotNull(initialView.findViewById<View>(R.id.widget_sc_signed_out_title))
        var finished = false
        StatusChatsWidgetProvider.launchUncachedUpdate(
                app = app,
                context = app,
                appWidgetManager = manager,
                appWidgetIds = intArrayOf(widgetId),
                store = store,
                onFinish = { finished = true },
            )
            .join()
        assertEquals(1, reads)
        assertTrue(finished)
        val updatedView = shadowManager.getViewFor(widgetId)
        assertTrue(updatedView !== initialView)
        assertNull(updatedView.findViewById<View>(R.id.widget_sc_signed_out_title))
        val statusText =
            (updatedView.findViewById<TextView>(R.id.widget_sc_small_status)
                    ?: updatedView.findViewById<TextView>(R.id.widget_sc_header_title))
                ?.text
                ?.toString()
        assertEquals("1 unread · 1 working", statusText)
    }

    @Test
    fun formatWidgetRowTimeIncludesYearForPriorYearDatesAndClockTimeForToday() {
        val setting = Settings.System.TIME_12_24
        val previousHourCycle = Settings.System.getString(app.contentResolver, setting)
        val previousZone = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            Settings.System.putString(app.contentResolver, setting, "24")
            val now = Instant.parse("2025-12-17T12:00:00Z").toEpochMilli()
            val today = Instant.parse("2025-12-17T09:15:00Z").toEpochMilli()
            val sameYear = Instant.parse("2025-11-05T12:00:00Z").toEpochMilli()
            val priorYear = Instant.parse("2024-12-20T12:00:00Z").toEpochMilli()

            assertEquals("09:15", formatWidgetRowTime(app, today, now))
            val sameYearLabel = formatWidgetRowTime(app, sameYear, now)
            assertTrue("Expected month/day in $sameYearLabel", sameYearLabel.contains("Nov"))
            assertFalse(
                "Did not expect current year in $sameYearLabel",
                sameYearLabel.contains("2025"),
            )
            val priorYearLabel = formatWidgetRowTime(app, priorYear, now)
            assertTrue(
                "Expected month/day and year in $priorYearLabel",
                priorYearLabel.contains("Dec") && priorYearLabel.contains("2024"),
            )
        } finally {
            Settings.System.putString(app.contentResolver, setting, previousHourCycle)
            TimeZone.setDefault(previousZone)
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

    private companion object {
        const val NOW_MILLIS = 1_765_972_800_000L
        const val THREAD_1 = "11111111-1111-4111-8111-111111111111"
        const val THREAD_2 = "22222222-2222-4222-8222-222222222222"
        const val THREAD_3 = "33333333-3333-4333-8333-333333333333"
    }
}
