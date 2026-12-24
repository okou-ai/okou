package ai.okou.android.chat

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ContentComposeFixture
import ai.okou.android.OkouNavDisplay
import ai.okou.android.TestChatService
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.runWithCleanups
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ApplicationProvider
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.robolectric.annotation.Config

@Config(sdk = [35])
internal class ReplyMarkdownCacheTest : ContentComposeFixture() {
    @get:Rule val temporary = TemporaryFolder()

    private fun blocks(text: String) = listOf(HistoryBlock(HistoryBlockKind.Text, text))

    private fun artifactActions(threadId: String = CHAT_PERSONAL) =
        ChatArtifactActions(
            open = { _, _ -> },
            restoreKey = null,
            restored = {},
            threadId = threadId,
        )

    private fun key(
        messageId: String = "reply-1",
        text: String = "Settled **reply**",
        earlier: List<HistoryMessage> = emptyList(),
        requireUrlTerminator: Boolean = false,
        actionContext: ConversationActionContext? = ConversationActionContext(CHAT_PERSONAL),
        readOnlyImageLabel: String? = null,
        timeFormat: MarkdownTimeFormat? = null,
        readOnlyOptions: OptionsText? = null,
        artifactCards: Boolean = true,
        inlineImages: Boolean = false,
        interactiveLinks: Boolean = true,
        showCode: Boolean = false,
        readOnlyHtmlPreview: Boolean = false,
    ) =
        ReplyMarkdownCache.Key(
            messageId = messageId,
            blocks = blocks(text),
            earlier = earlier,
            requireUrlTerminator = requireUrlTerminator,
            actionContext = actionContext,
            readOnlyImageLabel = readOnlyImageLabel,
            timeFormat = timeFormat,
            readOnlyOptions = readOnlyOptions,
            artifactCards = artifactCards,
            inlineImages = inlineImages,
            interactiveLinks = interactiveLinks,
            showCode = showCode,
            readOnlyHtmlPreview = readOnlyHtmlPreview,
        )

    private fun parsed(key: ReplyMarkdownCache.Key): ReplyMarkdown =
        ReplyMarkdown(
            blocks = key.blocks,
            interactiveLinks = key.interactiveLinks,
            earlier =
                if (key.artifactCards && key.earlier.isNotEmpty())
                    earlierReplyArtifacts(key.earlier)
                else emptyList(),
            requireUrlTerminator = key.requireUrlTerminator,
            actionContext = key.actionContext,
            timeFormat = key.timeFormat,
            artifactCards = key.artifactCards,
            inlineImages = key.inlineImages,
            showCode = key.showCode,
            readOnlyImageLabel = key.readOnlyImageLabel,
            messageId = key.messageId,
            readOnlyOptions = key.readOnlyOptions,
            readOnlyHtmlPreview = key.readOnlyHtmlPreview,
        )

    @Test
    fun settledScrollBackReusesCachedReplyMarkdownAndEarlierArtifacts() {
        val cache = ReplyMarkdownCache()
        val mounted = mutableStateOf(true)
        val firstArtifact = "/artifacts/aaaaaaaaaa.pdf"
        val secondArtifact = "/artifacts/bbbbbbbbbb.pdf"
        val earlier =
            mutableStateOf(listOf(testReply("Saved $firstArtifact", id = "work-1", runId = "r1")))
        val context = ConversationActionContext(CHAT_PERSONAL)
        val actions = artifactActions(CHAT_PERSONAL)
        var observedLayout: ReplyMarkdown? = null
        var observedCurrent = false

        compose.setContent {
            CompositionLocalProvider(LocalReplyMarkdownCache provides cache) {
                if (mounted.value) {
                    val (layout, current) =
                        rememberReplyMarkdown(
                            messageId = "reply-1",
                            blocks = blocks("Done."),
                            earlier = earlier.value,
                            artifacts = actions,
                            interactiveLinks = true,
                            showCode = false,
                            requireUrlTerminator = false,
                            actionContext = context,
                            beforeParsedLayout = null,
                        )
                    SideEffect {
                        observedLayout = layout
                        observedCurrent = current
                    }
                }
            }
        }

        val firstLayout = compose.runOnIdle {
            val layout = checkNotNull(observedLayout)
            assertEquals(true, observedCurrent)
            assertEquals(listOf(firstArtifact), layout.footer.cards.map { it.link })
            mounted.value = false
            layout
        }
        compose.runOnIdle {
            observedLayout = null
            observedCurrent = false
            mounted.value = true
        }
        compose.runOnIdle {
            assertSame(firstLayout, observedLayout)
            assertEquals(true, observedCurrent)
            earlier.value =
                listOf(
                    testReply(
                        "Saved $firstArtifact and $secondArtifact",
                        id = "work-1",
                        runId = "r1",
                    ),
                )
        }
        compose.waitUntil(5_000) {
            compose.runOnIdle {
                observedCurrent &&
                    observedLayout?.footer?.cards?.map { it.link } ==
                        listOf(firstArtifact, secondArtifact)
            }
        }
        val updatedLayout = compose.runOnIdle {
            val layout = checkNotNull(observedLayout)
            assertNotSame(firstLayout, layout)
            mounted.value = false
            layout
        }
        compose.runOnIdle {
            observedLayout = null
            observedCurrent = false
            mounted.value = true
        }
        compose.runOnIdle {
            assertSame(updatedLayout, observedLayout)
            assertEquals(true, observedCurrent)
        }
    }

    @Test
    fun streamingRepliesAndStreamingEarlierWorkNeverPopulateOrEvictSettledEntries() {
        val cache = ReplyMarkdownCache(maxEntries = 1, maxSourceChars = 10_000)
        val settledKey = key(messageId = "settled", text = "Settled answer")
        val settledLayout = parsed(settledKey)
        cache.put(settledKey, settledLayout)

        val mounted = mutableStateOf(true)
        val streaming = mutableStateOf(true)
        val text = mutableStateOf("Partial")
        val earlier = mutableStateOf(emptyList<HistoryMessage>())
        val context = ConversationActionContext(CHAT_PERSONAL)
        val actions = artifactActions(CHAT_PERSONAL)
        var observedLayout: ReplyMarkdown? = null
        var observedCurrent = false

        compose.setContent {
            CompositionLocalProvider(LocalReplyMarkdownCache provides cache) {
                if (mounted.value) {
                    val (layout, current) =
                        rememberReplyMarkdown(
                            messageId = "live",
                            blocks = blocks(text.value),
                            earlier = earlier.value,
                            artifacts = actions,
                            interactiveLinks = true,
                            showCode = false,
                            requireUrlTerminator = streaming.value,
                            actionContext = context,
                            beforeParsedLayout = null,
                        )
                    SideEffect {
                        observedLayout = layout
                        observedCurrent = current
                    }
                }
            }
        }

        compose.runOnIdle {
            assertSame(settledLayout, cache.get(settledKey))
            text.value = "Partial update"
        }
        compose.waitUntil(5_000) {
            compose.runOnIdle {
                observedCurrent && observedLayout?.blocks?.single()?.text == "Partial update"
            }
        }
        compose.runOnIdle {
            assertSame(settledLayout, cache.get(settledKey))
            assertNull(
                cache.get(
                    key(
                        messageId = "live",
                        text = "Partial update",
                        requireUrlTerminator = true,
                    ),
                ),
            )
            // A settled latest reply with a still-streaming earlier step must not be cached either.
            streaming.value = false
            text.value = "Settled with streaming earlier"
            earlier.value =
                listOf(testReply("/artifacts/aaaaaaaaaa.pdf", id = "work", streaming = true))
        }
        compose.waitUntil(5_000) {
            compose.runOnIdle {
                observedCurrent &&
                    observedLayout?.blocks?.single()?.text == "Settled with streaming earlier"
            }
        }
        compose.runOnIdle {
            assertSame(settledLayout, cache.get(settledKey))
            earlier.value =
                listOf(testReply("/artifacts/aaaaaaaaaa.pdf", id = "work", streaming = false))
            text.value = "Final answer"
        }
        compose.waitUntil(5_000) {
            compose.runOnIdle {
                observedCurrent && observedLayout?.blocks?.single()?.text == "Final answer"
            }
        }
        val finalLayout = compose.runOnIdle {
            val layout = checkNotNull(observedLayout)
            // With maxEntries = 1, caching the now-settled reply evicts the previous settled entry.
            assertNull(cache.get(settledKey))
            mounted.value = false
            layout
        }
        compose.runOnIdle {
            observedLayout = null
            observedCurrent = false
            mounted.value = true
        }
        compose.runOnIdle {
            assertSame(finalLayout, observedLayout)
            assertEquals(true, observedCurrent)
        }
    }

    @Test
    fun cacheKeyDistinguishesAllRenderingConfigurationFields() {
        val cache = ReplyMarkdownCache()
        val base = key()
        val layout = parsed(base)
        cache.put(base, layout)

        assertSame(layout, cache.get(base.copy()))
        assertNull(cache.get(base.copy(messageId = "reply-2")))
        assertNull(cache.get(base.copy(blocks = blocks("Different"))))
        assertNull(cache.get(base.copy(earlier = listOf(testReply("Work", id = "w1")))))
        assertNull(
            cache.get(
                base.copy(
                    actionContext =
                        ConversationActionContext(CHAT_PERSONAL, htmlPreviewEnabled = true),
                ),
            ),
        )
        assertNull(cache.get(base.copy(readOnlyImageLabel = "Image")))
        assertNull(
            cache.get(base.copy(timeFormat = MarkdownTimeFormat(Locale.US, "UTC", "HH:mm"))),
        )
        assertNull(
            cache.get(
                base.copy(readOnlyOptions = OptionsText(CHAT_PERSONAL, mapOf("r1" to "opt-a"))),
            ),
        )
        assertNull(cache.get(base.copy(artifactCards = false)))
        assertNull(cache.get(base.copy(inlineImages = true)))
        assertNull(cache.get(base.copy(interactiveLinks = false)))
        assertNull(cache.get(base.copy(showCode = true)))
        assertNull(cache.get(base.copy(readOnlyHtmlPreview = true)))
    }

    @Test
    fun lruEvictsLeastRecentlyUsedEntriesByCountAndPromotesHits() {
        val cache = ReplyMarkdownCache(maxEntries = 2, maxSourceChars = 10_000)
        val firstKey = key(messageId = "m1", text = "First")
        val secondKey = key(messageId = "m2", text = "Second")
        val thirdKey = key(messageId = "m3", text = "Third")
        val firstLayout = parsed(firstKey)
        val secondLayout = parsed(secondKey)
        val thirdLayout = parsed(thirdKey)

        cache.put(firstKey, firstLayout)
        cache.put(secondKey, secondLayout)
        // Promote firstKey so secondKey becomes least recently used.
        assertSame(firstLayout, cache.get(firstKey))
        cache.put(thirdKey, thirdLayout)

        assertSame(firstLayout, cache.get(firstKey))
        assertNull(cache.get(secondKey))
        assertSame(thirdLayout, cache.get(thirdKey))
    }

    @Test
    fun lruEvictsByEstimatedSourceCharBudgetAndSkipsOversizedEntry() {
        val cache = ReplyMarkdownCache(maxEntries = 10, maxSourceChars = 100)
        val firstKey =
            key(
                messageId = "m1",
                text = "a".repeat(30),
                earlier = listOf(testReply("e".repeat(30), id = "w1")),
            )
        val secondKey = key(messageId = "m2", text = "b".repeat(40))
        val thirdKey = key(messageId = "m3", text = "c".repeat(50))
        val oversizedKey =
            key(
                messageId = "m4",
                text = "d".repeat(60),
                earlier = listOf(testReply("w".repeat(60), id = "w2")),
            )
        val firstLayout = parsed(firstKey)
        val secondLayout = parsed(secondKey)
        val thirdLayout = parsed(thirdKey)
        val oversizedLayout = parsed(oversizedKey)

        cache.put(firstKey, firstLayout)
        cache.put(secondKey, secondLayout)
        assertSame(firstLayout, cache.get(firstKey))
        assertSame(secondLayout, cache.get(secondKey))

        // Total is 60 + 40 + 50 = 150 > 100, so firstKey (LRU, 60 chars) is evicted -> 90 <= 100.
        cache.put(thirdKey, thirdLayout)
        assertNull(cache.get(firstKey))
        assertSame(secondLayout, cache.get(secondKey))
        assertSame(thirdLayout, cache.get(thirdKey))

        // An oversized single entry (120 > 100) must not be cached and must not wipe existing ones.
        cache.put(oversizedKey, oversizedLayout)
        assertNull(cache.get(oversizedKey))
        assertSame(secondLayout, cache.get(secondKey))
        assertSame(thirdLayout, cache.get(thirdKey))
    }

    @Test
    fun evictThreadsRemovesMatchingThreadsAndUnattributedEntries() {
        val cache = ReplyMarkdownCache()
        val personalKey =
            key(messageId = "m1", actionContext = ConversationActionContext(CHAT_PERSONAL))
        val personalOptionsKey =
            key(
                messageId = "m2",
                actionContext = null,
                readOnlyOptions = OptionsText(CHAT_PERSONAL),
            )
        val projectKey =
            key(messageId = "m3", actionContext = ConversationActionContext(CHAT_IN_PROJECT))
        val unattributedKey = key(messageId = "m4", actionContext = null, readOnlyOptions = null)
        val blankThreadKey = key(messageId = "m5", actionContext = null, readOnlyOptions = null)

        val personalLayout = parsed(personalKey)
        val personalOptionsLayout = parsed(personalOptionsKey)
        val projectLayout = parsed(projectKey)
        val unattributedLayout = parsed(unattributedKey)
        val blankThreadLayout = parsed(blankThreadKey)

        cache.put(personalKey, personalLayout)
        cache.put(personalOptionsKey, personalOptionsLayout)
        cache.put(projectKey, projectLayout)
        cache.put(unattributedKey, unattributedLayout)
        cache.put(blankThreadKey, blankThreadLayout, threadId = "")

        cache.evictThreads(setOf(CHAT_PERSONAL))

        assertNull(cache.get(personalKey))
        assertNull(cache.get(personalOptionsKey))
        assertNull(cache.get(unattributedKey))
        assertNull(cache.get(blankThreadKey, threadId = ""))
        assertSame(projectLayout, cache.get(projectKey))
    }

    @Test
    fun rememberReplyMarkdownCacheReplacesAndClearsOnOwnerSwitchAndDispose() {
        val cacheStore =
            ChatCacheStore(ApplicationProvider.getApplicationContext(), temporary.newFolder())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val leaseA =
            cacheStore.open(WorkspaceIdentity("https://api.okou.ai", "u1", "s1", "w1")) { true }
        val leaseB =
            cacheStore.open(WorkspaceIdentity("https://api.okou.ai", "u2", "s2", "w2")) { true }
        val modelA = ConversationHistoryModel(TestChatService(), leaseA, scope, { true }, {}, {})
        val modelB = ConversationHistoryModel(TestChatService(), leaseB, scope, { true }, {}, {})

        runWithCleanups(
            { modelA.close() },
            { modelB.close() },
            { leaseA.close() },
            { leaseB.close() },
            { scope.cancel() },
            { runBlocking { cacheStore.close() } },
        ) {
            val mounted = mutableStateOf(true)
            val activeModel = mutableStateOf<ConversationHistoryModel?>(modelA)
            var currentCache: ReplyMarkdownCache? = null

            compose.setContent {
                if (mounted.value) {
                    val cache = rememberReplyMarkdownCache(activeModel.value)
                    SideEffect { currentCache = cache }
                }
            }

            val sampleKey = key()
            val sampleLayout = parsed(sampleKey)
            val cacheA = compose.runOnIdle {
                val cache = checkNotNull(currentCache)
                cache.put(sampleKey, sampleLayout)
                assertSame(sampleLayout, cache.get(sampleKey))
                activeModel.value = modelB
                cache
            }
            val cacheB = compose.runOnIdle {
                val cache = checkNotNull(currentCache)
                assertNotSame(cacheA, cache)
                assertNull(cache.get(sampleKey))
                assertNull(cacheA.get(sampleKey))
                cache.put(sampleKey, sampleLayout)
                assertSame(sampleLayout, cache.get(sampleKey))
                mounted.value = false
                cache
            }
            compose.runOnIdle { assertNull(cacheB.get(sampleKey)) }
        }
    }

    @Test
    fun rememberReplyMarkdownCacheEvictsUnavailableThreadsFromHistoryModel() {
        val cacheStore =
            ChatCacheStore(ApplicationProvider.getApplicationContext(), temporary.newFolder())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val lease =
            cacheStore.open(WorkspaceIdentity("https://api.okou.ai", "u1", "s1", "w1")) { true }
        val model = ConversationHistoryModel(TestChatService(), lease, scope, { true }, {}, {})

        runWithCleanups(
            { model.close() },
            { lease.close() },
            { scope.cancel() },
            { runBlocking { cacheStore.close() } },
        ) {
            var currentCache: ReplyMarkdownCache? = null
            compose.setContent {
                val cache = rememberReplyMarkdownCache(model)
                SideEffect { currentCache = cache }
            }

            val personalKey =
                key(messageId = "p1", actionContext = ConversationActionContext(CHAT_PERSONAL))
            val projectKey =
                key(messageId = "p2", actionContext = ConversationActionContext(CHAT_IN_PROJECT))
            val personalLayout = parsed(personalKey)
            val projectLayout = parsed(projectKey)

            val cache = compose.runOnIdle {
                val active = checkNotNull(currentCache)
                active.put(personalKey, personalLayout)
                active.put(projectKey, projectLayout)
                assertNotNull(active.get(personalKey))
                assertNotNull(active.get(projectKey))
                model.forgetDeletedHistory(CHAT_PERSONAL)
                active
            }
            compose.waitUntil(5_000) {
                compose.runOnIdle { CHAT_PERSONAL in model.unavailableThreads.value }
            }
            compose.waitForIdle()
            compose.runOnIdle {
                assertNull(cache.get(personalKey))
                assertSame(projectLayout, cache.get(projectKey))
                // While still unavailable, new puts for the evicted thread are ignored.
                cache.put(personalKey, personalLayout)
                assertNull(cache.get(personalKey))
                // Closing clears unavailableThreads; the evicted entry must remain physically gone.
                model.close()
                assertNull(cache.get(personalKey))
                assertSame(projectLayout, cache.get(projectKey))
            }
        }
    }

    @Test
    fun sessionScopedCacheSurvivesRouteSwitchAcrossChats() {
        val cacheStore =
            ChatCacheStore(ApplicationProvider.getApplicationContext(), temporary.newFolder())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val lease =
            cacheStore.open(WorkspaceIdentity("https://api.okou.ai", "u1", "s1", "w1")) { true }
        val model = ConversationHistoryModel(TestChatService(), lease, scope, { true }, {}, {})

        runWithCleanups(
            { model.close() },
            { lease.close() },
            { scope.cancel() },
            { runBlocking { cacheStore.close() } },
        ) {
            val activeThread = mutableStateOf(CHAT_PERSONAL)
            val disposedThreads = mutableListOf<String>()
            var observedThread: String? = null
            var observedLayout: ReplyMarkdown? = null
            var observedCurrent = false

            compose.setContent {
                val cache = rememberReplyMarkdownCache(model)
                CompositionLocalProvider(LocalReplyMarkdownCache provides cache) {
                    val stack = listOf(activeThread.value)
                    OkouNavDisplay(backStack = stack, enabled = false) { threadId ->
                        DisposableEffect(threadId) { onDispose { disposedThreads += threadId } }
                        val (layout, current) =
                            rememberReplyMarkdown(
                                messageId = "reply-$threadId",
                                blocks = blocks("Settled reply for $threadId"),
                                earlier = emptyList(),
                                artifacts = artifactActions(threadId),
                                interactiveLinks = true,
                                showCode = false,
                                requireUrlTerminator = false,
                                actionContext = ConversationActionContext(threadId),
                                beforeParsedLayout = null,
                            )
                        SideEffect {
                            observedThread = threadId
                            observedLayout = layout
                            observedCurrent = current
                        }
                    }
                }
            }

            val personalLayout = compose.runOnIdle {
                assertEquals(CHAT_PERSONAL, observedThread)
                assertEquals(true, observedCurrent)
                val layout = checkNotNull(observedLayout)
                activeThread.value = CHAT_IN_PROJECT
                layout
            }
            compose.runOnIdle {
                assertEquals(CHAT_IN_PROJECT, observedThread)
                assertEquals(true, observedCurrent)
                assertEquals(listOf(CHAT_PERSONAL), disposedThreads)
                assertNotSame(personalLayout, observedLayout)
                observedLayout = null
                observedCurrent = false
                activeThread.value = CHAT_PERSONAL
            }
            compose.runOnIdle {
                assertEquals(CHAT_PERSONAL, observedThread)
                assertEquals(listOf(CHAT_PERSONAL, CHAT_IN_PROJECT), disposedThreads)
                assertSame(personalLayout, observedLayout)
                assertEquals(true, observedCurrent)
            }
        }
    }
}
