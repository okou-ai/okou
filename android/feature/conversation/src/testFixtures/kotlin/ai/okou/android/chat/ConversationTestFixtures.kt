package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_RUN
import ai.okou.android.testConfirmedChat
import ai.okou.android.testHistoryEvent
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okio.ByteString.Companion.encodeUtf8

const val OptionsTestId = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"

const val PlanOptionsJson =
    """{"title":"Plan","options":[{"id":"one","label":"Brief","preview":"First **preview**"},{"id":"two","label":"Long","preview":"Hidden detail"}],"actions":[{"type":"confirm","label":"Use it"}]}"""

const val PlanOptionsFence = "```okou-options\n$PlanOptionsJson\n```"

private const val DefaultRecapWorkflowId = "a1111111-1111-4111-8111-111111111111"
private const val DefaultRecapIdField = "\"workflowId\":\"$DefaultRecapWorkflowId\","
private const val DefaultRecapSnapshot =
    """{"version":1,${DefaultRecapIdField}"name":"daily-digest","displayName":"Morning digest","recap":{"icon":"mail","steps":[{"title":" Fetch changes ","description":"Read the latest release notes","connectors":["github","github"]},{"title":"Notify","connectors":["gmail"]}],"outputs":[" Email ","Email"],"mermaid":"flowchart LR; A-->B"}}"""

fun projectEvents(
    events: List<HistoryEvent>,
    threadId: String = CHAT_PERSONAL,
    cursor: HistoryCursor =
        events.lastOrNull()?.let { HistoryCursor(it.id, it.seqId) } ?: HistoryCursor(),
): HistoryTranscript = projectHistory(HistoryCheckpoint(threadId, events, cursor))

fun projectEvents(
    vararg events: HistoryEvent,
    threadId: String = CHAT_PERSONAL,
): HistoryTranscript = projectEvents(events.toList(), threadId = threadId)

fun historyWithInput(
    threadId: String,
    eventId: String,
    outcome: FollowupDelivery = FollowupDelivery.Sent,
) =
    ConversationUiState(
        thread = testConfirmedChat(threadId),
        transcript =
            HistoryTranscript(
                listOf(
                    HistoryMessage(eventId, null, HistoryRole.User, emptyList(), sourceSeqId = 1),
                ),
                HistoryExecution.Idle,
                0,
                persistedIds = setOf(eventId),
                pendingInputIds =
                    if (outcome == FollowupDelivery.Sent) setOf(eventId) else emptySet(),
                inputReceipts = mapOf(eventId to outcome),
            ),
    )

fun textBlocks(text: String): List<HistoryBlock> = listOf(HistoryBlock(HistoryBlockKind.Text, text))

fun testReply(
    text: String,
    id: String = "reply",
    runId: String? = null,
    streaming: Boolean = false,
    sourceSeqId: Long? = null,
): HistoryMessage =
    HistoryMessage(
        id,
        runId,
        HistoryRole.Assistant,
        textBlocks(text),
        streaming = streaming,
        sourceSeqId = sourceSeqId,
    )

fun testLinkActions(
    canOpenTrigger: (ConversationLink) -> Boolean = { true },
    open: (ConversationLink, String) -> Unit = { _, _ -> },
): ConversationLinkActions = ConversationLinkActions(open, null, {}, canOpenTrigger)

const val ElicitationTestId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
const val ElicitationFixtureFields =
    """
    "choice":{"type":"string","title":"Access","oneOf":[{"const":"once","title":"Allow once"}]},
    "tags":{"type":"array","items":{"anyOf":[{"const":"work","title":"Work"},{"const":"home","title":"Home"}]}},
    "include":{"type":"boolean"},
    "limit":{"type":"integer","minimum":0,"maximum":10},
    "reference":{"type":"string","format":"uri"},
    "when":{"type":"string","format":"date-time"}
"""

fun elicitationFixtureLink(
    fields: String = "",
    required: String = "",
    thread: String = CHAT_PERSONAL,
): String = elicitationLink(ordinaryFormPayload(fields, required), thread)

fun ordinaryFormPayload(fields: String, required: String) =
    """{"v":1,"source":"Example tool","title":"Review  request","message":"確認してください 🔎","requestedSchema":{"type":"object","properties":{$fields},"required":[$required]}}"""

/** Build the model input without promoting a historical approval URL in a transcript. */
fun elicitationModelRequest(payload: String, thread: String = CHAT_PERSONAL) =
    ElicitationActionRequest(
        ElicitationTestId,
        thread,
        parseElicitationPayload(Json.parseToJsonElement(payload).jsonObject),
        payload.encodeUtf8().base64Url().trimEnd('='),
    )

fun elicitationLink(payload: String, thread: String = CHAT_PERSONAL) =
    "/elicitation/$ElicitationTestId?payload=${payload.encodeUtf8().base64Url().trimEnd('=')}&threadId=$thread"

fun optionsFixturePayload(
    title: String = "Choose outreach angle",
    note: String? = "Variables can be refined after confirming.",
    options: String =
        """
        [
          {"id":"direct","label":"Direct pitch","description":"Short value proposition for busy leads","preview":"Hi {{name}},\n\nWe can cut **onboarding time** by 40%.\n\n`{{kept_in_code}}`"},
          {"id":"warm","label":"Warm intro","description":"Opens with mutual context","preview":"Hi {{first_name}},\n\nSaw your note on {{topic}}."}
        ]
        """
            .trimIndent(),
    actions: String =
        """
        [
          {"type":"prefill","label":"Customize","text":"Tweak {{option}} to sound more casual"},
          {"type":"confirm","label":"Use this draft"}
        ]
        """
            .trimIndent(),
): String {
    val noteEntry = note?.let { ""","note":${JsonPrimitive(it)}""" }.orEmpty()
    return """{"v":1,"title":${JsonPrimitive(title)}$noteEntry,"options":$options,"actions":$actions}"""
}

fun optionsFixtureLink(
    payload: String = optionsFixturePayload(),
    requestId: String = OptionsTestId,
    thread: String = CHAT_PERSONAL,
): String =
    "/options/$requestId?payload=${payload.encodeUtf8().base64Url().trimEnd('=')}&threadId=$thread"

class OptionsSelectionFixture(private val request: OptionsActionRequest) {
    val warmPrompt =
        formatChatOptionsSelectionMessage(
            request.requestId,
            request.payload.title,
            "warm",
            "Warm intro",
        )
    val visibleAnswer = "${request.payload.title}\nWarm intro"

    fun part(type: String, text: String) = """{"type":"$type","text":${JsonPrimitive(text)}}"""

    val metadata = part("additional_info", warmPrompt)
    val answer = part("text", visibleAnswer)

    fun promptRow(
        id: String = request.requestId,
        seq: Long = 1L,
        run: String? = null,
        revokesId: String? = null,
        type: String = "input.prompt",
        parts: String,
    ): HistoryEvent =
        testHistoryEvent(
            id = id,
            seq = seq,
            thread = request.threadId,
            type = type,
            payload = """{"userMessage":{"version":1,"parts":[$parts]}}""",
            run = run,
            revoke = revokesId,
        )
}

fun recapEvent(
    seq: Long,
    content: String = "```workflow-recap\n$DefaultRecapSnapshot\n```",
    run: String? = HISTORY_RUN,
): HistoryEvent =
    testHistoryEvent(
        "save-$seq",
        seq,
        run = run,
        payload = """{"content":${JsonPrimitive(content)}}""",
    )

class FakeConversationHistoryCache : ConversationHistoryCache {
    private val lock = Any()
    private val anchors = mutableMapOf<String, ConversationAnchor>()
    private val histories = mutableMapOf<String, CachedHistory>()
    private val revisions = mutableMapOf<String, HistoryCacheRevision>()
    private val activeReads = mutableMapOf<HistoryReadRequest, MutableSet<String>>()
    private val supersededDetails = mutableSetOf<HistoryReadRequest>()
    private var requestOrder = 0L

    override suspend fun loadReadingAnchor(threadId: String): ConversationAnchor? =
        synchronized(lock) { anchors[threadId] }

    override suspend fun saveReadingAnchor(
        threadId: String,
        anchor: ConversationAnchor?,
    ): Boolean =
        synchronized(lock) {
            if (anchor == null) anchors.remove(threadId) else anchors[threadId] = anchor
            true
        }

    override fun pendingWarmWrite(threadId: String): Deferred<Set<String>>? = null

    override fun trackPendingHistory(
        history: CachedHistory,
        baseline: CachedHistory?,
    ): PendingHistory =
        synchronized(lock) {
            val threadId = history.checkpoint.threadId
            val observed = baseline?.cacheRevision ?: currentRevisionLocked(threadId)
            PendingHistory(history, observed)
        }

    override suspend fun restoreHistory(
        threadId: String,
        retained: CachedHistory?,
        pending: PendingHistory?,
    ): CachedHistory? =
        synchronized(lock) {
            val observed = pending?.observed ?: retained?.cacheRevision
            if (observed != null && revisions[threadId] === observed) {
                pending?.history ?: retained
            } else {
                loadHistoryLocked(threadId, pending?.history?.checkpoint?.cursor)
                    ?: pending?.history
            }
        }

    override suspend fun loadHistory(threadId: String, minimum: HistoryCursor?): CachedHistory? =
        synchronized(lock) { loadHistoryLocked(threadId, minimum) }

    override suspend fun saveHistory(
        checkpoint: HistoryCheckpoint,
        confirmedAt: Long,
        baseline: CachedHistory?,
    ): CachedHistory {
        checkpoint.validate()
        return synchronized(lock) {
            val threadId = checkpoint.threadId
            val revision = HistoryCacheRevision(threadId, 0L)
            revisions[threadId] = revision
            val saved = CachedHistory(checkpoint, confirmedAt, revision)
            histories[threadId] = saved
            retireReadsLocked(threadId, before = null, confirmedAccess = true)
            saved
        }
    }

    override fun beginHistoryRead(threadId: String): HistoryReadRequest =
        synchronized(lock) {
            HistoryReadRequest(++requestOrder, detailOnly = false).also {
                activeReads[it] = mutableSetOf(threadId)
            }
        }

    override fun beginDetailRead(threadId: String): HistoryReadRequest =
        synchronized(lock) {
            HistoryReadRequest(++requestOrder, detailOnly = true, detailThreadId = threadId).also {
                activeReads[it] = mutableSetOf(threadId)
            }
        }

    override fun isDetailAccessSuperseded(request: HistoryReadRequest): Boolean =
        synchronized(lock) { request in supersededDetails }

    override fun acceptsHistoryRead(threadId: String, request: HistoryReadRequest): Boolean =
        synchronized(lock) { activeReads[request]?.contains(threadId) == true }

    override fun confirmAccess(threadId: String, request: HistoryReadRequest) {
        synchronized(lock) { retireReadsLocked(threadId, before = request, confirmedAccess = true) }
    }

    override suspend fun deleteHistory(
        threadId: String,
        expected: HistoryReadRequest?,
        precedingPositionWrite: Job?,
        onAccepted: () -> Unit,
    ) {
        precedingPositionWrite?.join()
        val accepted =
            synchronized(lock) {
                val allowed = expected == null || activeReads[expected]?.contains(threadId) == true
                if (allowed) {
                    retireReadsLocked(threadId, before = expected, confirmedAccess = false)
                    histories.remove(threadId)
                    revisions.remove(threadId)
                    anchors.remove(threadId)
                }
                allowed
            }
        if (accepted) onAccepted()
    }

    private fun currentRevisionLocked(threadId: String): HistoryCacheRevision =
        revisions.getOrPut(threadId) { HistoryCacheRevision(threadId, 0L) }

    private fun loadHistoryLocked(threadId: String, minimum: HistoryCursor?): CachedHistory? {
        val stored = histories[threadId] ?: return null
        val cursor = stored.checkpoint.cursor
        if (minimum != null && cursor.seqId <= minimum.seqId && cursor != minimum) return null
        return stored
    }

    private fun retireReadsLocked(
        threadId: String,
        before: HistoryReadRequest?,
        confirmedAccess: Boolean,
    ) {
        val accepted = before == null || activeReads[before]?.contains(threadId) == true
        if (!accepted) return
        for ((request, ids) in activeReads) {
            if (before != null && request.order >= before.order) continue
            if (before?.detailOnly == true && !request.detailOnly) continue
            ids.remove(threadId)
            if (confirmedAccess && request.detailOnly && request.detailThreadId == threadId) {
                supersededDetails += request
            }
        }
    }
}
