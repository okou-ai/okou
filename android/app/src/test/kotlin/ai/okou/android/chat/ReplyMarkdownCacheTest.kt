package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ConversationActionContext as ActionContext
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

internal class ReplyMarkdownCacheTest : ContentComposeFixture() {
    @get:Rule val temporary = TemporaryFolder()

    private fun key(
        messageId: String = "reply-1",
        text: String = "Settled **reply**",
        earlier: List<HistoryMessage> = emptyList(),
        requireUrlTerminator: Boolean = false,
        actionContext: ActionContext? = ActionContext(CHAT_PERSONAL),
        readOnlyOptions: OptionsText? = null,
    ) =
        ReplyMarkdownCache.Key(
            messageId = messageId,
            blocks = textBlocks(text),
            earlier = earlier,
            requireUrlTerminator = requireUrlTerminator,
            actionContext = actionContext,
            readOnlyImageLabel = null,
            timeFormat = null,
            readOnlyOptions = readOnlyOptions,
            artifactCards = true,
            inlineImages = false,
            interactiveLinks = true,
            showCode = false,
            readOnlyHtmlPreview = false,
            artifactParserKey = WorkspaceArtifactParser.cacheKey,
        )

    private fun ReplyMarkdownCache.seed(key: ReplyMarkdownCache.Key) =
        parsed(key).also { put(key, it) }

    private fun parsed(key: ReplyMarkdownCache.Key): ReplyMarkdown =
        ReplyMarkdown(
            blocks = key.blocks,
            interactiveLinks = key.interactiveLinks,
            earlier =
                if (key.artifactCards && key.earlier.isNotEmpty())
                    earlierReplyArtifacts(key.earlier, WorkspaceArtifactParser)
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
            artifactParser = WorkspaceArtifactParser,
        )

    @Test
    fun reopeningAReplyReusesItsLayoutAndKeepsApprovalActionsScopedToTheChat() {
        val cache = ReplyMarkdownCache()
        val blocks = textBlocks("[Review](/actions/75000000-0000-4000-8000-000000000001)")
        var thread by mutableStateOf(CHAT_PERSONAL)
        var displayed: ReplyMarkdown? = null
        compose.setContent {
            CompositionLocalProvider(LocalReplyMarkdownCache provides cache) {
                key(thread) {
                    val (reply, _) =
                        rememberReplyMarkdown(
                            messageId = "reply",
                            blocks = blocks,
                            earlier = emptyList(),
                            artifacts = null,
                            interactiveLinks = true,
                            showCode = false,
                            requireUrlTerminator = false,
                            actionContext = ActionContext(thread),
                            beforeParsedLayout = null,
                            externalActions = WorkspaceExternalActions,
                        )
                    SideEffect { displayed = reply }
                }
            }
        }
        fun currentReply(): ReplyMarkdown {
            val reply = checkNotNull(displayed)
            val paragraph = reply.parsed.single().single() as MarkdownBlock.Paragraph
            val action = paragraph.content.actions.single().payload
            assertEquals(thread, (action as ExternalConversationActionBlock.Approval).threadId)
            return reply
        }
        val first = compose.runOnIdle { currentReply().also { thread = CHAT_IN_PROJECT } }
        compose.runOnIdle {
            currentReply()
            thread = CHAT_PERSONAL
        }
        compose.runOnIdle { assertSame(first, currentReply()) }
    }

    @Test
    fun lruEvictsLeastRecentlyUsedEntriesByCountAndPromotesHits() {
        val cache = ReplyMarkdownCache(maxEntries = 2, maxSourceChars = 10_000)
        val firstKey = key(messageId = "m1", text = "First")
        val secondKey = key(messageId = "m2", text = "Second")
        val thirdKey = key(messageId = "m3", text = "Third")

        val firstLayout = cache.seed(firstKey)
        cache.seed(secondKey)
        // Promote firstKey so secondKey becomes least recently used.
        assertSame(firstLayout, cache.get(firstKey))
        val thirdLayout = cache.seed(thirdKey)

        assertSame(firstLayout, cache.get(firstKey))
        assertNull(cache.get(secondKey))
        assertSame(thirdLayout, cache.get(thirdKey))
    }

    @Test
    fun rememberReplyMarkdownCacheReplacesAndClearsOnOwnerSwitchAndDispose() {
        val cacheStore = testChatCacheStore(temporary.newFolder())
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
}
