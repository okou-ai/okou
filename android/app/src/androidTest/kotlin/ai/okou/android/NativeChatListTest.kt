package ai.okou.android

import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ProjectArchive
import ai.okou.android.api.generated.ProjectArchiveProjectsItem
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.scopeHash
import ai.okou.android.chat.ChatCheckpoint
import ai.okou.android.chat.ChatCursor
import ai.okou.android.chat.ProjectCheckpoint
import ai.okou.android.chat.cursor
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.chatlist.R as ChatListR
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.takeScreenshot
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeChatListTest {
    @Test
    fun cachedHomePaintsBeforeInputWhileRefreshIsPending() =
        runNativeCase("native-cached-paint-failure.png") {
            preserveAppState()
            val fixture = autoClose(ChatListApiFixture())
            val release = CountDownLatch(1)
            fixture.beforeResponse = { release.await() }
            replace(app::chatService, fixture.service)
            val events =
                ChatReplayFixture.decodeEvents(
                    chatEventWire(),
                    chatEventWire(
                        id = "77777777-7777-4777-8777-777777777777",
                        seq = 23,
                        thread = CHAT_IN_PROJECT,
                        extra = ",\"projectId\":\"$CHAT_PROJECT\"",
                        title = "Project chat",
                    ),
                )
            val identity =
                WorkspaceIdentity(
                    BuildConfig.API_ORIGIN,
                    "user-a",
                    "session-a",
                    "org-a",
                    scopeHash(listOf("org:member")),
                )
            val project = ProjectArchiveProjectsItem(CHAT_PROJECT, "Research", CHAT_DATE, CHAT_DATE)
            runBlocking {
                val now = System.currentTimeMillis()
                app.chatCache
                    .open(identity) { true }
                    .use { cache ->
                        assertTrue(
                            cache.save(
                                ChatCheckpoint(
                                    ChatArchive(emptyList()),
                                    ChatCursor(),
                                    events,
                                    events.last().cursor(),
                                ),
                                now,
                            ),
                        )
                        assertTrue(
                            cache.saveProjects(
                                ProjectCheckpoint(ProjectArchive(listOf(project), null, 0L)),
                                now,
                            ),
                        )
                    }
            }
            launchMainAndTrackReadyJobs(releaseBeforeClose = release::countDown)
            // A hit-testable Compose row can still be missing from the hardware-rendered frame.
            val bounds = text("Research").visibleBounds
            val frame = checkNotNull(takeScreenshot().copy(Bitmap.Config.ARGB_8888, false))
            val pixels = IntArray(bounds.width() * bounds.height())
            frame.getPixels(
                pixels,
                0,
                bounds.width(),
                bounds.left,
                bounds.top,
                bounds.width(),
                bounds.height(),
            )
            val lightest = pixels.maxOf(Color::luminance)
            val darkest = pixels.minOf(Color::luminance)
            assertTrue("Cached project title did not paint after launch", lightest - darkest > 0.2f)
        }

    @Test
    fun nativeSearchImeAdaptiveTwoPaneAndSwipeArchiveWithUndo() =
        runNativeCase("native-chat-list-failure.png") {
            val auth = preserveAuth()
            preserveAppState()
            val fixture = autoClose(ChatListApiFixture())
            val searchRequests = ConcurrentLinkedQueue<String>()
            val rowEvents = fixture.rowEventTail()
            fixture.commandResponse = { request ->
                val path = request.requestUrl?.encodedPath
                if (
                    path == "/api/chat/search" ||
                        path == "/api/artifacts/catalog" ||
                        path == "/api/workflows" ||
                        path?.startsWith("/api/connectors/") == true ||
                        path?.startsWith("/api/custom-connectors") == true
                ) {
                    searchRequests.add(checkNotNull(path))
                }
                when (path) {
                    "/api/chat-threads/$CHAT_PERSONAL/archive" -> {
                        rowEvents.add(24L to request.rowEvent(24, CHAT_PERSONAL, "archived"))
                        MockResponse().setResponseCode(204)
                    }
                    "/api/chat-threads/$CHAT_PERSONAL/unarchive" -> {
                        rowEvents.add(25L to request.rowEvent(25, CHAT_PERSONAL, "unarchived"))
                        MockResponse().setResponseCode(204)
                    }
                    else -> null
                }
            }
            replace(app::chatService, fixture.service)
            replace(app::workflows, fixture.service.workflowService)
            replace(app::connectorService, fixture.service.connectors)
            replace(app::searchService, fixture.service)
            auth.state.value = testAuthenticationState(user = "project-list-${UUID.randomUUID()}")
            val scenario = launchMainAndTrackReadyJobs()

            text("Personal chat")
            desc(R.string.chat_search_short).click()
            awaitIme(scenario, visible = true) {
                "Expected workspace search IME visibility to be true"
            }
            text(R.string.chat_search_recent)
            assertTrue(
                "Blank workspace search made catalog requests: $searchRequests",
                searchRequests.isEmpty(),
            )
            chooseSearchType(R.string.chat_search_artifacts)
            awaitIme(scenario, visible = false) {
                "Expected workspace search IME visibility to be false"
            }
            device.assertEventually { "/api/artifacts/catalog" in searchRequests }
            desc(UiR.string.okou_back).click()
            text(R.string.chat_search_recent)
            desc(UiR.string.okou_back).click()
            device.awaitChatList(app)

            text("Personal chat").click()
            text("Native history reply")
            // Resize the actual emulator display around the open conversation.
            withDisplayOverrides(size = "1000x1000", density = 160) {
                val listTitle = device.awaitChatList(app)
                val conversation = text("Native history reply")
                assertTrue(listTitle.visibleBounds.right < conversation.visibleBounds.left)
                device.assertGone(app.pkgDesc(UiR.string.okou_back))
            }
            device.assertGone(chatListRegion(app))
            text("Native history reply")
            desc(UiR.string.okou_back).click()
            device.awaitChatList(app)

            val personalChat = app.pkgText("Personal chat")
            val rowY = text("Personal chat").visibleCenter.y
            val list = device.awaitChatList(app).visibleBounds
            val edge = (48 * app.resources.displayMetrics.density).toInt()
            assertTrue(device.swipe(list.right - edge, rowY, list.left + edge, rowY, 16))
            device.assertGone(personalChat, "Archived chat stayed in Inbox")
            text(ChatListR.string.chat_undo_archived)
            val undo = app.pkgText(ChatListR.string.chat_undo)
            text(ChatListR.string.chat_undo).click()
            device.assertGone(undo)
            text("Personal chat")
            assertEquals(2, rowEvents.size)
        }
}
