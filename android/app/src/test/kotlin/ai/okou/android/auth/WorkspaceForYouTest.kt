package ai.okou.android.auth

import ai.okou.android.*
import ai.okou.android.api.generated.ForYouCards
import ai.okou.android.chat.ChatChanges
import ai.okou.android.foryou.ForYouService
import ai.okou.android.foryou.cardIds
import ai.okou.android.settings.ProactiveSetting
import ai.okou.android.settings.WorkspaceSettingsService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceForYouTest : SessionModelTestFixture() {
    @Test
    fun cachedFeedWaitsForVerificationAndFiltersUpdatesByVisibility() {
        val verification = CompletableDeferred<Unit>()
        val auth = memberAuth().apply { refreshAction = { verification.await() } }
        ChatListApiFixture().use { api ->
            val feed = Feed(api.service.forYou)
            check(auth, configure = { it.forYou = feed }) { session, resources ->
                runCurrent()
                val cached = session.uiState.value.opening as OpeningWorkspace.Cached
                val model = checkNotNull(cached.forYou)
                model.foreground(true)
                runStep { model.visible(true) }
                feed.assertReads(0, 0)

                runStep { verification.complete(Unit) }
                val ready = session.readyWorkspace()
                assertSame(model, ready.forYou)
                feed.assertReads(1, 1)
                assertEquals(1L, model.state.value.unreadCount)
                assertNotNull(model.state.value.cardIds)

                model.visible(false)
                runStep { ready.updates.foreground(true) }
                val realtime = resources.single().realtime
                assertEquals(1, realtime.opened.get())
                feed.assertReads(2, 1)

                runStep { realtime.invalidate(ChatChanges(forYou = true)) }
                feed.assertReads(3, 1)
                assertEquals(3L, model.state.value.unreadCount)

                runStep { model.visible(true) }
                feed.assertReads(3, 2)
                runStep { realtime.invalidate(ChatChanges(list = true, indicators = true)) }
                feed.assertReads(3, 2)

                runStep { realtime.invalidate(ChatChanges(resync = true)) }
                feed.assertReads(4, 3)

                runStep { realtime.invalidate(ChatChanges(forYou = true, resync = true)) }
                feed.assertReads(5, 4)

                model.foreground(false)
                runStep { realtime.invalidate(ChatChanges(forYou = true)) }
                feed.assertReads(5, 4)
                runStep { model.foreground(true) }
                feed.assertReads(6, 5)
            }
        }
    }

    @Test
    fun onlyConfirmedSourceEditsRefreshTheWorkspaceFeed(): Unit =
        ChatListApiFixture().use { api ->
            val sources = api.installProactiveSettings()
            val feed = Feed(api.service.forYou)
            check(
                memberAuth(),
                configure = {
                    it.settings =
                        object : WorkspaceSettingsService by it.settings {
                            override val proactivePreferences =
                                api.service.settings.proactivePreferences
                        }
                    if (it.identity.workspaceId == "org-a") it.forYou = feed
                },
            ) { session, resources ->
                runCurrent()
                val first = session.readyWorkspace()
                val model = checkNotNull(first.forYou)
                model.foreground(true)
                val offers = checkNotNull(first.settings.proactive)[ProactiveSetting.Offers]
                offers.show()
                offers.state.first { it.confirmed?.enabled == true }
                feed.assertReads(1, 0)

                sources.sourceWriteStatus = 400
                offers.choose(false)
                offers.state.first { it.choice == null }
                runCurrent()
                assertEquals(listOf(ProactiveSetting.Offers to false), sources.writes)
                assertTrue(sources.offers)
                feed.assertReads(1, 0)

                sources.sourceWriteStatus = 200
                offers.choose(false)
                offers.state.first { it.confirmed?.enabled == false }
                runCurrent()
                feed.assertReads(2, 0)
                assertEquals(2L, model.state.value.unreadCount)

                runStep { session.chooseWorkspace("org-b", session.uiState.value.generation) }
                val second = session.readyWorkspace()
                assertEquals("org-b", second.identity.workspaceId)
                assertNull(second.forYou)
                val next = checkNotNull(second.settings.proactive)[ProactiveSetting.Offers]
                next.show()
                next.state.first { it.confirmed?.enabled == false }
                next.choose(true)
                next.state.first { it.confirmed?.enabled == true }
                runStep { second.updates.foreground(true) }
                runStep { resources.last().realtime.invalidate(ChatChanges(forYou = true)) }
                feed.assertReads(2, 0)
            }
        }

    @Test
    fun retiredWorkspaceSignalsCannotRefreshTheReplacement(): Unit =
        ChatListApiFixture().use { api ->
            val first = Feed(api.service.forYou)
            val second = Feed(api.service.forYou)
            check(
                configure = {
                    it.forYou = if (it.identity.workspaceId == "org-a") first else second
                },
            ) { session, resources ->
                runCurrent()
                val previous = session.readyWorkspace()
                val oldRealtime = resources.single().realtime
                runStep { previous.updates.foreground(true) }
                val oldFeed = checkNotNull(previous.forYou)
                runStep { oldFeed.foreground(true) }
                first.assertReads(1, 0)

                runStep { session.chooseWorkspace("org-b", session.uiState.value.generation) }
                val current = session.readyWorkspace()
                runStep { current.updates.foreground(true) }
                checkNotNull(current.forYou).foreground(true)
                runCurrent()
                oldRealtime.invalidate(ChatChanges(forYou = true))
                runStep { oldFeed.refresh() }
                first.assertReads(1, 0)
                second.assertReads(1, 0)
                runStep { resources.last().realtime.invalidate(ChatChanges(forYou = true)) }
                second.assertReads(2, 0)
            }
        }

    private class Feed(service: ForYouService) : ForYouService by service {
        private var summaries = 0
        private var decks = 0

        override suspend fun unreadCount() = (++summaries).toLong()

        override suspend fun cards(): ForYouCards {
            decks++
            return ForYouCards(emptyList())
        }

        fun assertReads(summary: Int, deck: Int) {
            assertEquals("Summary reads", summary, summaries)
            assertEquals("Deck reads", deck, decks)
        }
    }
}
