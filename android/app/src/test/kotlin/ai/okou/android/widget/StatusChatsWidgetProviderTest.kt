package ai.okou.android.widget

import ai.okou.android.*
import ai.okou.android.R
import ai.okou.android.entry.*
import ai.okou.android.widget.WidgetChatState as ChatState
import android.appwidget.*
import android.content.*
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Typeface
import android.os.Bundle
import android.provider.Settings
import android.text.Spanned
import android.text.format.DateFormat
import android.text.style.StyleSpan
import android.view.*
import android.widget.*
import androidx.test.core.app.ApplicationProvider
import java.time.Instant
import java.util.TimeZone
import kotlin.math.roundToInt
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
class StatusChatsWidgetProviderTest {
    private val app: TestOkouApplication
        get() = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        app.widgetSnapshotStoreOverride = null
    }

    private fun row(
        threadId: String,
        title: String,
        minutesAgo: Int,
        state: ChatState = ChatState.Idle,
        hasDraft: Boolean = false,
    ) = WidgetChatRow(threadId, title, state, hasDraft, NOW_MILLIS - minutesAgo * 60_000L)

    private fun sampleSnapshot(
        unreadThreadIds: Set<String> = setOf(THREAD_1),
        workingThreadIds: Set<String> = setOf(THREAD_2),
        chats: List<WidgetChatRow> =
            listOf(
                row(THREAD_1, "Launch readiness review", 1, ChatState.Unread, hasDraft = true),
                row(THREAD_2, "CI latency audit", 2, ChatState.Working),
                row(THREAD_3, "Weekly roadmap", 5),
            ),
    ): StatusChatsWidgetSnapshot =
        StatusChatsWidgetSnapshot(
            version = STATUS_CHATS_SNAPSHOT_VERSION,
            userId = "user-a",
            sessionId = "session-a",
            workspaceId = "org-a",
            updatedAtMillis = NOW_MILLIS,
            chats = chats,
            unreadThreadIds = unreadThreadIds,
            workingThreadIds = workingThreadIds,
        )

    private fun quietSnapshot(): StatusChatsWidgetSnapshot =
        sampleSnapshot(
            unreadThreadIds = emptySet(),
            workingThreadIds = emptySet(),
            chats = listOf(row(THREAD_3, "Idle chat", 1)),
        )

    private fun inflateStatus(
        size: StatusChatsWidgetSize,
        snapshot: StatusChatsWidgetSnapshot?,
        context: Context = app,
    ): View =
        buildStatusChatsLayout(context, size, snapshot, NOW_MILLIS)
            .apply(context, FrameLayout(context))

    private fun dp(value: Int): Int = (value * app.resources.displayMetrics.density).roundToInt()

    private fun measureExact(view: View, widthDp: Int, heightDp: Int) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(dp(widthDp), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(dp(heightDp), View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, dp(widthDp), dp(heightDp))
    }

    private fun clickAndTakeIntent(view: View, message: String = "Expected launch intent"): Intent {
        shadowOf(app).clearNextStartedActivities()
        view.performClick()
        return checkNotNull(shadowOf(app).nextStartedActivity) { message }
    }

    private fun str(id: Int, vararg args: Any) = app.getString(id, *args)

    private fun View.textOf(id: Int): String = findViewById<TextView>(id).text.toString()

    private fun View.assertLabel(id: Int, label: Int) = assertEquals(str(label), textOf(id))

    private fun View.assertNewChat(id: Int) {
        val intent = clickAndTakeIntent(findViewById(id))
        assertEquals(ComponentName(app, AppEntryActivity::class.java), intent.component)
        assertEquals(ACTION_ENTRY_NEW_CHAT, intent.action)
    }

    private fun View.assertVisible(vararg ids: Int) = ids.forEach {
        assertEquals(View.VISIBLE, findViewById<View>(it).visibility)
    }

    private fun View.assertGone(vararg ids: Int) = ids.forEach {
        assertEquals(View.GONE, findViewById<View>(it).visibility)
    }

    private fun fakeStore(
        cached: StatusChatsWidgetSnapshot? = null,
        onRead: () -> StatusChatsWidgetSnapshot? = { cached },
    ): WidgetSnapshotStore =
        object : WidgetSnapshotStore {
            override val hasCachedValue: Boolean = cached != null

            override fun peekCached(): StatusChatsWidgetSnapshot? = cached

            override suspend fun read(): StatusChatsWidgetSnapshot? = onRead()

            override suspend fun write(snapshot: StatusChatsWidgetSnapshot): Boolean = true

            override suspend fun clear(): Boolean = true
        }

    @Test
    fun signedOutLayoutShowsPlaceholderAndNoPrivateTitlesAtEverySize() {
        for (size in StatusChatsWidgetSize.entries) {
            val view = inflateStatus(size, snapshot = null)
            view.assertLabel(R.id.widget_sc_signed_out_title, R.string.widget_signed_out_title)
            view.assertLabel(
                R.id.widget_sc_signed_out_subtitle,
                R.string.widget_signed_out_subtitle,
            )

            val launched = clickAndTakeIntent(view.findViewById(R.id.widget_sc_open_app))
            assertEquals(ComponentName(app, MainActivity::class.java), launched.component)
        }
    }

    @Test
    fun smallSizeShowsLeadBusyChatWhenBusyAndQuietPromptWhenIdle() {
        val busyView = inflateStatus(StatusChatsWidgetSize.Size2x2, sampleSnapshot())
        assertEquals("Launch readiness review", busyView.textOf(R.id.widget_sc_small_title))
        busyView.assertVisible(R.id.widget_sc_small_meta)
        val openLead = clickAndTakeIntent(busyView.findViewById(R.id.widget_sc_root))
        assertEquals(ComponentName(app, AppEntryActivity::class.java), openLead.component)
        assertEquals(ACTION_ENTRY_OPEN_CHAT, openLead.action)
        assertEquals(THREAD_1, openLead.getStringExtra(EXTRA_ENTRY_THREAD_ID))

        val quietView = inflateStatus(StatusChatsWidgetSize.Size2x2, quietSnapshot())
        quietView.assertLabel(R.id.widget_sc_small_status, R.string.widget_nothing_running)
        quietView.assertLabel(R.id.widget_sc_small_title, R.string.widget_prompt_placeholder)
        quietView.assertGone(R.id.widget_sc_small_meta)
        quietView.assertNewChat(R.id.widget_sc_root)
    }

    @Test
    @Config(sdk = [28, 35])
    fun listSizeRendersCompactHeaderBusyQuietAndEmptyStatesWithScrollableList() {
        val busyView = inflateStatus(StatusChatsWidgetSize.SizeList, sampleSnapshot())
        assertEquals("1 unread · 1 working", busyView.textOf(R.id.widget_sc_header_title))
        val clockTime = formatWidgetClockTime(app, NOW_MILLIS)
        val headerTime = busyView.findViewById<TextView>(R.id.widget_sc_header_time)
        busyView.assertVisible(R.id.widget_sc_header_time, R.id.widget_sc_list)
        assertEquals(clockTime, headerTime.text.toString())
        val expected = str(R.string.widget_updated_at, clockTime)
        assertEquals(expected, headerTime.contentDescription.toString())
        assertEquals("2 unread", formatWidgetBusySummary(app, unreadCount = 2, workingCount = 0))
        assertEquals("3 working", formatWidgetBusySummary(app, unreadCount = 0, workingCount = 3))

        val listView = busyView.findViewById<ListView>(R.id.widget_sc_list)
        assertNotNull(listView.divider)
        assertTrue(listView.dividerHeight > 0)
        assertFalse(listView.clipToPadding)
        assertTrue(listView.paddingBottom > 0)
        assertFalse(listView.isVerticalFadingEdgeEnabled)
        busyView.assertGone(R.id.widget_sc_empty)

        assertEquals(
            ComponentName(app, MainActivity::class.java),
            clickAndTakeIntent(busyView.findViewById(R.id.widget_sc_header)).component,
        )
        busyView.assertNewChat(R.id.widget_sc_new_chat)

        val quietView = inflateStatus(StatusChatsWidgetSize.SizeList, quietSnapshot())
        quietView.assertLabel(R.id.widget_sc_header_title, R.string.widget_prompt_placeholder)
        quietView.assertVisible(R.id.widget_sc_list)
        quietView.assertGone(R.id.widget_sc_header_time, R.id.widget_sc_empty)

        val emptyView =
            inflateStatus(
                StatusChatsWidgetSize.SizeList,
                sampleSnapshot(
                    unreadThreadIds = emptySet(),
                    workingThreadIds = emptySet(),
                    chats = emptyList(),
                ),
            )
        emptyView.assertVisible(R.id.widget_sc_empty)
        emptyView.assertGone(R.id.widget_sc_list, R.id.widget_sc_header_time)
        emptyView.assertNewChat(R.id.widget_sc_empty)
    }

    @Test
    fun listSizeAndRemoteViewsFactoryBindCompactRowsAndFillInIntents() {
        val snapshot = sampleSnapshot()
        val publisher = StatusChatsWidgetPublisher(fakeStore(snapshot), { "New chat" }, {})
        val factory = StatusChatsRemoteViewsFactory(app, publisher) { NOW_MILLIS }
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
        row0.assertVisible(R.id.widget_sc_item_draft, R.id.widget_sc_item_unread_dot)
        val itemUnreadDot = row0.findViewById<View>(R.id.widget_sc_item_unread_dot)

        val row1 = checkNotNull(factory.getViewAt(1)).apply(app, FrameLayout(app))
        val itemRunning = row1.findViewById<View>(R.id.widget_sc_item_running)
        row1.assertVisible(R.id.widget_sc_item_running)
        row1.assertGone(R.id.widget_sc_item_unread_dot, R.id.widget_sc_item_time)
        assertEquals(itemUnreadDot.layoutParams.width, itemRunning.layoutParams.width)
        assertEquals(itemUnreadDot.layoutParams.height, itemRunning.layoutParams.height)

        val row2 = checkNotNull(factory.getViewAt(2)).apply(app, FrameLayout(app))
        row2.assertVisible(R.id.widget_sc_item_time)
        assertTrue(row2.textOf(R.id.widget_sc_item_time).isNotBlank())
        row2.assertGone(R.id.widget_sc_item_draft)

        factory.onDestroy()
        assertEquals(0, factory.count)
    }

    @Test
    @Config(sdk = [28, 35])
    fun listTemplateOnlyAllowsOpeningTheChatFromRowExtras() {
        val template = widgetOpenChatTemplatePendingIntent(app)
        val row = widgetOpenChatFillInIntent("user-a", "org-a", THREAD_2)
        row.action = ACTION_ENTRY_VOICE_INPUT
        template.send(app, 0, row)
        val intent = checkNotNull(shadowOf(app).nextStartedActivity)
        assertEquals(ComponentName(app, AppEntryActivity::class.java), intent.component)
        assertEquals(
            AppEntryAction.OpenChat("user-a", "org-a", THREAD_2),
            extractAppEntryRequest(intent)?.action,
        )
    }

    @Test
    fun listLayoutAndCompactRowsMeasureUnclippedAtMinimumDefaultAnd200PercentScale() {
        val snapshot = sampleSnapshot()
        for ((widthDp, heightDp, minListHeightDp) in
            listOf(Triple(220, 110, 56), Triple(328, 184, 130))) {
            val view = inflateStatus(StatusChatsWidgetSize.SizeList, snapshot)
            measureExact(view, widthDp, heightDp)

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
            if (widthDp >= 328)
                assertTrue(
                    "Expected inline header time right after title at ${widthDp}dp",
                    headerTime.width > 0 &&
                        headerTime.left == headerTitle.right + dp(6) &&
                        headerTime.right <= header.width - header.paddingEnd,
                )

            val list = view.findViewById<ListView>(R.id.widget_sc_list)
            val message = "Expected list height >= ${minListHeightDp}dp at ${widthDp}x${heightDp}dp"
            assertTrue(message, list.height >= dp(minListHeightDp))
        }

        fun measureRow(ctx: Context): View =
            buildStatusChatsItems(ctx, snapshot, NOW_MILLIS)
                .first()
                .views
                .apply(ctx, FrameLayout(ctx))
                .apply {
                    measure(
                        View.MeasureSpec.makeMeasureSpec(dp(306), View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    )
                    layout(0, 0, dp(306), measuredHeight)
                }

        assertTrue("Expected compact row height >= 36dp", measureRow(app).measuredHeight >= dp(36))

        val scaledContext =
            app.createConfigurationContext(
                Configuration(app.resources.configuration).apply { fontScale = 2.0f },
            )
        for ((widthDp, heightDp) in listOf(220 to 110, 328 to 184)) {
            val scaledView = inflateStatus(StatusChatsWidgetSize.SizeList, snapshot, scaledContext)
            measureExact(scaledView, widthDp, heightDp)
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
            val reason =
                "Expected non-zero list height at 200% font scale (${widthDp}x${heightDp}dp)"
            assertTrue(reason, scaledView.findViewById<ListView>(R.id.widget_sc_list).height > 0)
        }
        val scaledRow = measureRow(scaledContext)
        val scaledTitle = scaledRow.findViewById<TextView>(R.id.widget_sc_item_title)
        val diagnostic = "Expected 200% font scale row to expand without clipping title"
        assertTrue(diagnostic, scaledTitle.height > 0 && scaledTitle.bottom <= scaledRow.height)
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
        val expected = R.xml.widget_quick_capture_info
        assertEquals(expected, receiverInfo.metaData?.getInt("android.appwidget.provider", 0))

        val quickCaptureCategory = readWidgetCategory(R.xml.widget_quick_capture_info)
        assertTrue(
            (quickCaptureCategory and AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN) != 0,
        )
        assertTrue((quickCaptureCategory and AppWidgetProviderInfo.WIDGET_CATEGORY_KEYGUARD) != 0)
    }

    @Test
    fun twoRowLayoutsKeepActionIconsAndTilesUnclippedAtMinimumBreakpoints() {
        fun assertMinTile(view: View, label: String) =
            assertTrue(
                "Expected $label >= 48x48dp, was ${view.width}x${view.height}px",
                view.width >= dp(48) && view.height >= dp(48),
            )

        val smallCard =
            buildQuickCaptureLayout(app, QuickCaptureWidgetSize.Size2x2)
                .apply(app, FrameLayout(app))
        measureExact(smallCard, 110, 110)
        assertMinTile(smallCard.findViewById(R.id.widget_qc_new_chat), "2x2 new chat")
        for (id in listOf(R.id.widget_qc_voice, R.id.widget_qc_camera)) {
            val tile = smallCard.findViewById<ViewGroup>(id)
            assertMinTile(tile, "2x2 tile")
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
        measureExact(mediumCard, 220, 110)
        assertMinTile(mediumCard.findViewById(R.id.widget_qc_new_chat), "4x2 new chat")
        for (id in
            listOf(
                R.id.widget_qc_voice,
                R.id.widget_qc_camera,
                R.id.widget_qc_photos,
                R.id.widget_qc_search,
            )) {
            val tile = mediumCard.findViewById<ViewGroup>(id)
            assertMinTile(tile, "4x2 tile")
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
        val base =
            listOf(
                R.id.widget_qc_new_chat to ACTION_ENTRY_NEW_CHAT,
                R.id.widget_qc_voice to ACTION_ENTRY_VOICE_INPUT,
            )
        val withCamera = base + (R.id.widget_qc_camera to ACTION_ENTRY_TAKE_PHOTO)
        val withPhotos = withCamera + (R.id.widget_qc_photos to ACTION_ENTRY_PICK_PHOTOS)
        val expectations =
            mapOf(
                QuickCaptureWidgetSize.Size2x1 to base,
                QuickCaptureWidgetSize.Size4x1 to withCamera,
                QuickCaptureWidgetSize.Size5x1 to
                    withPhotos + (R.id.widget_qc_files to ACTION_ENTRY_PICK_FILES),
                QuickCaptureWidgetSize.Size2x2 to withCamera,
                QuickCaptureWidgetSize.Size4x2 to
                    withPhotos + (R.id.widget_qc_search to ACTION_ENTRY_SEARCH),
            )

        for ((size, controls) in expectations) {
            val inflated = buildQuickCaptureLayout(app, size).apply(app, FrameLayout(app))
            for ((viewId, expectedAction) in controls) {
                val button = inflated.findViewById<View>(viewId)
                assertNotNull("Expected button in $size", button)
                val diagnostic = "Expected contentDescription in $size"
                assertTrue(diagnostic, !button.contentDescription.isNullOrBlank())
                val launched =
                    clickAndTakeIntent(button, "Expected launch intent for $size/$expectedAction")
                assertEquals(expectedAction, launched.action)
                assertEquals(ComponentName(app, AppEntryActivity::class.java), launched.component)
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
        app.widgetSnapshotStoreOverride = fakeStore(cached = sampleSnapshot())
        val manager = AppWidgetManager.getInstance(app)
        val shadowManager = shadowOf(manager)
        val widgetId =
            shadowManager.createWidget(
                StatusChatsWidgetProvider::class.java,
                R.layout.widget_status_chats_signed_out,
            )
        StatusChatsWidgetProvider().onUpdate(app, manager, intArrayOf(widgetId))
        assertNotNull(shadowManager.getViewFor(widgetId))

        StatusChatsWidgetProvider.refreshAll(app, null)
        assertNotNull(shadowManager.getViewFor(widgetId))
    }

    @Test
    fun launchUpdateReadsThroughPublisherOnApplicationScopeUpdatesWidgetAndFinishes() =
        runBlocking {
            val snapshot = sampleSnapshot()
            var reads = 0
            val store = fakeStore {
                reads++
                snapshot
            }
            val publisher = StatusChatsWidgetPublisher(store, { "New chat" }, {})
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
            StatusChatsWidgetProvider.launchUpdate(
                    scope = app.applicationScope,
                    publisher = publisher,
                    context = app,
                    appWidgetManager = manager,
                    appWidgetIds = intArrayOf(widgetId),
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

    private inline fun with24HourClock(zone: String, block: () -> Unit) {
        val setting = Settings.System.TIME_12_24
        val previousHourCycle = Settings.System.getString(app.contentResolver, setting)
        val previousZone = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(zone))
            Settings.System.putString(app.contentResolver, setting, "24")
            block()
        } finally {
            Settings.System.putString(app.contentResolver, setting, previousHourCycle)
            TimeZone.setDefault(previousZone)
        }
    }

    @Test
    fun identicalConfirmationsReformatIdleRowWithoutAdvancingUpdateTime() = runTest {
        with24HourClock("Asia/Shanghai") {
            val confirmed = homeSurfaceProjection(listOf(homeSurfaceChat("t1", "15:15:00")))
            val firstUpdate = Instant.parse("2026-12-17T15:59:00Z").toEpochMilli()
            var now = firstUpdate
            val store = InMemoryWidgetSnapshotStore()
            val labels = mutableListOf<String>()
            fun renderTime(snapshot: StatusChatsWidgetSnapshot?): String {
                val saved = checkNotNull(snapshot)
                assertEquals(firstUpdate, saved.updatedAtMillis)
                val row =
                    buildStatusChatsItems(app, saved, now)
                        .single()
                        .views
                        .apply(app, FrameLayout(app))
                return row.textOf(R.id.widget_sc_item_time)
            }

            val publisher =
                StatusChatsWidgetPublisher(
                    store = store,
                    untitledLabel = { "New chat" },
                    onChanged = { labels += renderTime(it) },
                    clock = { now },
                    ioDispatcher = StandardTestDispatcher(testScheduler),
                    is24HourFormat = { DateFormat.is24HourFormat(app) },
                )

            publisher.publish(homeSurfaceIdentity, confirmed)
            assertEquals("23:15", labels.single())

            now = Instant.parse("2026-12-17T16:05:00Z").toEpochMilli()
            publisher.publish(homeSurfaceIdentity, confirmed)
            assertEquals("Dec 17", labels.last())

            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
            publisher.publish(homeSurfaceIdentity, confirmed)
            assertEquals("00:15", labels.last())

            Settings.System.putString(app.contentResolver, Settings.System.TIME_12_24, "12")
            publisher.publish(homeSurfaceIdentity, confirmed)
            val twelveHourLabel = labels.last()
            assertTrue(twelveHourLabel.startsWith("12:15") && twelveHourLabel.contains("AM"))
            now += 60_000L
            publisher.renderCurrent { assertEquals(twelveHourLabel, renderTime(it)) }
            publisher.publish(homeSurfaceIdentity, confirmed)
            assertEquals(4, labels.size)

            // The launcher resizes one widget while the user briefly switches to 24-hour time.
            Settings.System.putString(app.contentResolver, Settings.System.TIME_12_24, "24")
            publisher.renderCurrent { assertEquals("00:15", renderTime(it)) }
            Settings.System.putString(app.contentResolver, Settings.System.TIME_12_24, "12")
            publisher.publish(homeSurfaceIdentity, confirmed)
            assertEquals(5, labels.size)
            assertEquals(twelveHourLabel, labels.last())
            assertEquals(1, store.writeCount)
            assertEquals(firstUpdate, store.read()?.updatedAtMillis)
        }
    }

    @Test
    @Config(sdk = [28])
    fun identicalConfirmationsRestoreLegacyRowsAfterAnIndependentListReload() = runBlocking {
        with24HourClock("Asia/Shanghai") {
            val now = Instant.parse("2026-12-17T15:59:00Z").toEpochMilli()
            val confirmed = homeSurfaceProjection(listOf(homeSurfaceChat("t1", "15:15:00")))
            val auth = TestAuthentication()
            val store = InMemoryWidgetSnapshotStore()
            var notified = false
            val publisher =
                StatusChatsWidgetPublisher(
                    store = store,
                    untitledLabel = { "New chat" },
                    onChanged = { notified = true },
                    clock = { now },
                    authentication = auth,
                    is24HourFormat = { DateFormat.is24HourFormat(app) },
                )
            val factory = StatusChatsRemoteViewsFactory(app, publisher) { now }
            fun label(): String? {
                if (notified) {
                    factory.onDataSetChanged()
                    notified = false
                }
                return factory
                    .getViewAt(0)
                    ?.apply(app, FrameLayout(app))
                    ?.textOf(R.id.widget_sc_item_time)
            }

            factory.onCreate()
            publisher.publish(homeSurfaceIdentity, confirmed)
            assertEquals("23:15", label())

            // A late row request uses the original list. Reconnecting reloads just the list.
            Settings.System.putString(app.contentResolver, Settings.System.TIME_12_24, "12")
            assertEquals("23:15", label())
            factory.onDataSetChanged()
            assertTrue(checkNotNull(label()).contains("PM"))
            Settings.System.putString(app.contentResolver, Settings.System.TIME_12_24, "24")
            publisher.publish(homeSurfaceIdentity, confirmed)
            assertEquals("23:15", label())

            auth.state.value = auth.state.value.copy(failed = true)
            factory.onDataSetChanged()
            assertNull(label())
            auth.state.value = testAuthenticationState()
            publisher.publish(homeSurfaceIdentity, confirmed)
            assertEquals("23:15", label())
            publisher.publish(homeSurfaceIdentity, confirmed)
            assertFalse(notified)
            assertEquals(1, store.writeCount)
            factory.onDestroy()
        }
    }

    @Test
    fun widgetRowTimeIncludesYearForPriorYearDatesAndClockTimeForToday() =
        with24HourClock("UTC") {
            val now = Instant.parse("2025-12-17T12:00:00Z").toEpochMilli()
            val today = Instant.parse("2025-12-17T09:15:00Z").toEpochMilli()
            val sameYear = Instant.parse("2025-11-05T12:00:00Z").toEpochMilli()
            val priorYear = Instant.parse("2024-12-20T12:00:00Z").toEpochMilli()

            val snapshot =
                sampleSnapshot(
                    chats =
                        listOf(today, sameYear, priorYear).map {
                            row(it.toString(), "Chat", 0).copy(sortAtMillis = it)
                        },
                )
            val labels =
                buildStatusChatsItems(app, snapshot, now).map {
                    it.views.apply(app, FrameLayout(app)).textOf(R.id.widget_sc_item_time)
                }
            assertEquals("09:15", labels[0])
            val sameYearLabel = labels[1]
            assertTrue("Expected month/day in $sameYearLabel", sameYearLabel.contains("Nov"))
            val diagnostic = "Did not expect current year in $sameYearLabel"
            assertFalse(diagnostic, sameYearLabel.contains("2025"))
            val priorYearLabel = labels[2]
            val message = "Expected month/day and year in $priorYearLabel"
            assertTrue(message, priorYearLabel.contains("Dec") && priorYearLabel.contains("2024"))
        }

    private fun readWidgetCategory(xmlRes: Int): Int {
        val parser = app.resources.getXml(xmlRes)
        try {
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name == "appwidget-provider") {
                    val url = "http://schemas.android.com/apk/res/android"
                    return parser.getAttributeIntValue(url, "widgetCategory", 0)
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

class WidgetSizeTest {
    @Test
    fun widgetSizeSelectorsMatchStatusChatsAndQuickCaptureBreakpoints() {
        for ((widthDp, heightDp, expected) in
            listOf(
                Triple(0, 0, StatusChatsWidgetSize.SizeList),
                Triple(110, 110, StatusChatsWidgetSize.Size2x2),
                Triple(150, 220, StatusChatsWidgetSize.Size2x2),
                Triple(220, 110, StatusChatsWidgetSize.SizeList),
                Triple(220, 180, StatusChatsWidgetSize.SizeList),
                Triple(360, 240, StatusChatsWidgetSize.SizeList),
            )) assertEquals(expected, selectStatusChatsWidgetSize(widthDp, heightDp))
        for ((widthDp, heightDp, expected) in
            listOf(
                Triple(0, 0, QuickCaptureWidgetSize.Size4x1),
                Triple(110, 40, QuickCaptureWidgetSize.Size2x1),
                Triple(110, 109, QuickCaptureWidgetSize.Size2x1),
                Triple(250, 40, QuickCaptureWidgetSize.Size4x1),
                Triple(250, 109, QuickCaptureWidgetSize.Size4x1),
                Triple(320, 40, QuickCaptureWidgetSize.Size5x1),
                Triple(110, 110, QuickCaptureWidgetSize.Size2x2),
                Triple(220, 110, QuickCaptureWidgetSize.Size4x2),
                Triple(250, 110, QuickCaptureWidgetSize.Size4x2),
            )) assertEquals(expected, selectQuickCaptureWidgetSize(widthDp, heightDp))
    }
}
