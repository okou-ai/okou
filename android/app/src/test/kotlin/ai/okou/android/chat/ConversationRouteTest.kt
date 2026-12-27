package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.auth.WorkspaceChatModels
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.okouColors
import ai.okou.android.feature.conversation.R as ConversationR
import ai.okou.android.httpStatusResponse
import ai.okou.android.runWithManualClock
import android.os.Looper
import android.view.ViewGroup
import android.widget.ImageView
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.core.view.descendants
import androidx.lifecycle.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

internal class ConversationRouteTest : ConversationRouteTestFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun failureUpgradeKeepsItsGapBelowAnExistingReply() {
        val rows =
            listOf(
                RecoveryApiFixture.input(),
                seqEvent(2, payload = replyPayload("Part of the report")),
                seqEvent(
                    3,
                    type = "output.error",
                    payload = """{"error":"Agent execution timed out after 120 seconds"}""",
                ),
            )
        fixture.setHistoryEvents(CHAT_PERSONAL, rows)
        val model = openRoute(CHAT_PERSONAL, timeoutMs = 5_000)
        val card = awaitTagNode("conversation_failure_card", 5_000)
        val body = tag(messageTag(2))
        val activity = text(str(ConversationR.string.conversation_processing)).assertIsDisplayed()
        val legacyBounds = card.bounds()
        assertEquals(8.dp, legacyBounds.top - body.bounds().bottom)
        assertTrue(activity.bounds().top >= legacyBounds.bottom)
        assertDisplayed("Time limit reached")
        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            rows + RecoveryApiFixture.failure("provider_request_timeout", seq = 4),
        )
        onIdle { model.history.invalidate(CHAT_PERSONAL) }
        waitExists(hasText("The model response timed out"), 5_000)
        assertMissing(text("Time limit reached"), activity)
        val confirmedBounds = card.bounds()
        assertEquals(8.dp, confirmedBounds.top - body.bounds().bottom)
        assertEquals(legacyBounds.top, confirmedBounds.top)
        tag("conversation_reply_header").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun canonicalHistoryShowsAuthoredJsonAndReferenceTitlesWithoutInternalPayloads() {
        val authored = """{"color":"blue"}"""
        val referenceTitle = "Launch decision"
        val file = "checklist.pdf"
        val mcpPrompt = "Please check the release date."
        val clientName = "Fixture MCP client"
        val reply = """{"status":"ready"}"""
        fun row(seq: Int, type: String = "output.message", payload: String) =
            seq to seqEvent(seq, type = type, payload = payload)
        val rows =
            listOf(
                row(
                    17,
                    "input.prompt",
                    """{"userMessage":{"version":1,"parts":[""" +
                        """{"type":"text","text":${JsonPrimitive(authored)}},""" +
                        """{"type":"model","selectedModel":"fixture-internal-model"},""" +
                        """{"type":"additional_info","text":"internal context only"},""" +
                        """{"type":"source","kind":"slack"},""" +
                        """{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","titleSnapshot":${JsonPrimitive(referenceTitle)}},""" +
                        """{"type":"file","fileId":"internal-file-id","filenameSnapshot":${JsonPrimitive(file)},"contentType":"application/pdf"},""" +
                        """{"type":"future","opaqueKey":8}]}}""",
                ),
                row(
                    19,
                    "input.prompt",
                    """{"userMessage":{"version":1,"parts":[""" +
                        """{"type":"text","text":${JsonPrimitive(mcpPrompt)}},""" +
                        """{"type":"source","kind":"mcp","clientId":"fixture-client-id","clientName":${JsonPrimitive(clientName)}}]}}""",
                ),
                row(23, payload = replyPayload(reply)),
                row(31, "usage.recorded", """{"usage":{"inputTokens":9}}"""),
                row(37, "run.completed", "null"),
            )
        fixture.historyRows = { req ->
            val after = sinceSeq(req)
            rowsJson(rows.filter { it.first > after }.joinToString(",") { it.second }, 37)
        }
        val model = openRoute(CHAT_PERSONAL)
        assertTrue(
            scrollEventId(31) in model.history.uiState.value.transcript?.persistedIds.orEmpty(),
        )
        val shown =
            listOf(
                reply,
                "${authored}Chat $referenceTitle",
                file,
                mcpPrompt,
                str(ConversationR.string.history_unsupported),
            )
        shown.forEach { text(it).assertIsDisplayed() }
        node(hasText(clientName) or hasText(str(ConversationR.string.history_reference)))
            .assertDoesNotExist()
        val hidden =
            listOf(
                "fixture-internal-model",
                "internal context only",
                "internal-file-id",
                "opaqueKey",
                "inputTokens",
            )
        hidden.forEach { partialText(it).assertDoesNotExist() }
        tag(messageTag(31)).assertDoesNotExist()
    }

    @Test
    fun replyAvatarSwitchRemovesTheHeaderAndRestoresItWithoutReopeningTheChat() {
        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(seqEvent(1, payload = replyPayload("Ready"))),
        )
        val show = mutableStateOf(false)
        val model = createChatModels()
        setRouteContent(model) {
            ConversationRoute(
                model.history,
                CHAT_PERSONAL,
                rememberWorkspaceConversationThreadState(it, CHAT_PERSONAL),
                showReplyAvatars = show.value,
            )
        }
        openThread(model, CHAT_PERSONAL, waitReady = true)
        awaitLabel("Ready").assertIsDisplayed()
        tag("conversation_reply_avatar").assertDoesNotExist()
        tag("conversation_reply_header").assertDoesNotExist()

        onIdle { show.value = true }
        awaitTagNode("conversation_reply_avatar").assertIsDisplayed()
        onIdle { show.value = false }
        tag("conversation_reply_avatar").assertDoesNotExist()
        tag("conversation_reply_header").assertDoesNotExist()
        text("Ready").assertIsDisplayed()
    }

    @Test
    fun bottomCopyActionCopiesTheCurrentReplyAfterAStreamUpdate() {
        fun reply(text: String, id: String = "output") = testReply(text, id = id)
        val displayed = mutableStateOf(reply("First chunk"))
        val nextReply = mutableStateOf<HistoryMessage?>(null)
        compose.setOkouContent {
            val message =
                conversationTurns(listOfNotNull(displayed.value, nextReply.value), emptySet())
                    .messages
                    .single()
            Column(Modifier.padding(horizontal = 16.dp)) {
                ConversationMessageRow(message)
                val copyReply = message.turnActions?.reply?.results.orEmpty()
                ConversationReplyActions(actions = ResolvedTurnActions(copyReply = copyReply))
            }
        }
        val row = tag("conversation_reply_header").bounds()
        val avatar = tag("conversation_reply_avatar").bounds()
        val copy = node(hasDesc(ConversationR.string.conversation_copy_reply) and hasClickAction())
        copy.assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
        // iOS: the 28dp avatar alone on its line; it names the speaker for TalkBack.
        assertEquals(28.dp, row.bottom - row.top)
        assertEquals(28.dp, avatar.right - avatar.left)
        assertEquals(28.dp, avatar.bottom - avatar.top)
        tag("conversation_reply_avatar").assertContentDescriptionEquals(str(UiR.string.app_name))
        text(str(UiR.string.app_name)).assertDoesNotExist()
        val rendered = "First chunk and the release notes (https://example.org/releases)."
        onIdle {
            displayed.value =
                reply("First chunk and the [release notes](https://example.org/releases).")
        }
        awaitLabel(rendered, 5_000).assertIsDisplayed()
        assertEquals(avatar, tag("conversation_reply_avatar").bounds())
        // A following reply can receive whitespace before its usable body arrives.
        onIdle { nextReply.value = reply(" ", id = "next-output") }
        copy.assertIsDisplayed().performTouchInput { click() }
        val clipboard = compose.activity.clipboardManager()
        compose.waitUntil(5_000) { clipboard.primaryClip != null }
        assertEquals(rendered, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
    }

    @Test
    fun visibleVisitsTrackSelectionLifecycleAndReadRecovery() {
        val originalRows =
            listOf(
                seqEvent(23, CHAT_IN_PROJECT),
                completedEventWire(HISTORY_LAST_EVENT, 37, thread = CHAT_IN_PROJECT),
                seqEvent(38, CHAT_IN_PROJECT, "usage.recorded", "null"),
            )
        fixture.setHistoryEvents(CHAT_IN_PROJECT, originalRows)
        val readBoundaries = CopyOnWriteArrayList<String?>()
        fixture.beforeHistoryResponse = { request ->
            val url = checkNotNull(request.requestUrl)
            if (url.pathSegments.last() == "mark-read")
                readBoundaries += url.queryParameter("throughEventId")
        }
        val visible = mutableStateOf(true)
        val model = createChatModels()
        val h = model.history
        fun setVisible(shown: Boolean) {
            onIdle { visible.value = shown }
            if (!shown) compose.waitForIdle()
        }
        fun awaitReads(count: Int, confirmed: Boolean = false) {
            waitIdle {
                fixture.readRequests.get() >= count &&
                    (!confirmed || h.uiState.value.confirmation != null)
            }
            assertEquals(count, fixture.readRequests.get())
        }
        setRouteContent(model) {
            ConversationRoute(
                h,
                CHAT_IN_PROJECT,
                rememberWorkspaceConversationThreadState(it, CHAT_IN_PROJECT),
                visible = visible.value,
            )
        }
        advanceAndExpect(300) { desc(ConversationR.string.history_loading).assertDoesNotExist() }
        openThread(model, CHAT_IN_PROJECT, waitReady = true)
        awaitReadAcknowledgment(model, 1)
        partialText("Native history").assertIsDisplayed()
        val rows = originalRows + seqEvent(39, CHAT_IN_PROJECT, "usage.recorded", "null")
        fixture.setHistoryEvents(CHAT_IN_PROJECT, rows)
        onIdle { h.refresh() }
        waitIdle { h.uiState.value.confirmation?.cursor?.seqId == 39L }
        compose.expectAfterIdle { assertEquals(1, fixture.readRequests.get()) }
        onIdle {
            val threads = model.list.uiState.value.threads
            h.open(threads.single { it.id == CHAT_PERSONAL })
            h.open(threads.single { it.id == CHAT_IN_PROJECT })
        }
        waitHistoryPhase(model, HistoryPhase.Ready)
        partialText("Native history").assertExists()
        awaitReads(2)
        setVisible(false)
        onIdle { h.refresh() }
        waitHistoryPhase(model, HistoryPhase.Ready)
        compose.expectAfterIdle { assertEquals(2, fixture.readRequests.get()) }
        setVisible(true)
        awaitReads(3, confirmed = true)
        val beforeBackground = checkNotNull(h.uiState.value.confirmation).revision
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.runOnUiThread { h.refresh() }
        compose.waitUntil("history refresh while stopped", 10_000) {
            // The stopped activity has no resumed Compose root, but refresh posts to main.
            shadowOf(Looper.getMainLooper()).idle()
            (h.uiState.value.confirmation?.revision ?: 0) > beforeBackground
        }
        assertEquals(3, fixture.readRequests.get())
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        awaitReads(4, confirmed = true)
        tag("conversation").performScrollToIndex(0)
        setVisible(false)
        val successfulRead = fixture.historyMarkRead
        fixture.historyMarkRead = { httpStatusResponse(503) }
        setVisible(true)
        waitIdle { h.readSessionFor(CHAT_IN_PROJECT)?.readState?.value == HistoryReadState.Failed }
        text(str(UiR.string.okou_retry)).assertDoesNotExist()
        partialText("Native history").assertExists()
        assertEquals(5, fixture.readRequests.get())
        fixture.historyMarkRead = successfulRead
        onIdle { h.invalidate() }
        awaitReads(6)
        assertEquals(List(6) { HISTORY_LAST_EVENT }, readBoundaries)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun touchReturnFromAnArtifactConsumesTheRequestAfterANewReply() {
        val artifact = "/artifacts/aaaaaaaaaa.md"
        val replies =
            listOf(
                seqEvent(1, payload = replyPayload("[Release checklist]($artifact)")),
                seqEvent(2, payload = replyPayload("The rollout is now scheduled.")),
            )
        val available = AtomicInteger(1)
        fixture.historyRows = { req ->
            val last = available.get()
            rowsJson(replies.subList(sinceSeq(req).toInt(), last).joinToString(","), last)
        }
        val model = createChatModels()
        var opened: Pair<String, String>? = null
        val restoreKey = mutableStateOf<String?>(null)
        setRouteContent(model) {
            ConversationRoute(
                model.history,
                CHAT_PERSONAL,
                rememberWorkspaceConversationThreadState(it, CHAT_PERSONAL),
                artifacts =
                    ChatArtifactActions(
                            open = { link, key -> opened = link to key },
                            restoreKey = restoreKey.value,
                            restored = { restoreKey.value = null },
                        )
                        .toConversationPresentation(),
            )
        }
        openThread(model, CHAT_PERSONAL, waitReady = true, timeoutMs = 5_000)
        val card = hasText("Release checklist") and hasClickAction()
        awaitMatch(card, 5_000).performClick()
        val source = onIdle { checkNotNull(opened) }
        assertEquals(artifact, source.first)
        onIdle {
            available.set(2)
            model.history.refresh()
        }
        waitExists(hasText("The rollout is now scheduled."), 5_000)
        waitExists(card, 5_000)
        onIdle { restoreKey.value = source.second }
        node(card).assertIsDisplayed().assertIsNotFocused()
        onIdle { assertTrue(restoreKey.value == null) }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun staleHistoryRefreshesBehindItsMessagesWithoutAnyNotice() {
        var now = System.currentTimeMillis()
        val model = createChatModels(wallMillis = { now })
        val recovering = mutableStateOf(true)
        val controls = createRunControlsModel(model.history)
        setRouteContent(model) { list ->
            val state by model.history.uiState.collectAsStateWithLifecycle()
            val output by model.history.output.state.collectAsStateWithLifecycle()
            val recoveryControls =
                if (!recovering.value) null
                else
                    ConversationRunControls(
                        controls,
                        CHAT_IN_PROJECT,
                        RunControlsState(),
                        state,
                        null,
                        emptyList(),
                        conversationContent(
                            state.transcript,
                            output,
                            CHAT_IN_PROJECT,
                            emptyList(),
                            emptySet(),
                        ),
                        recoveryInProgress = true,
                        output = output,
                    )
            ConversationRoute(
                model.history,
                CHAT_IN_PROJECT,
                rememberWorkspaceConversationThreadState(list, CHAT_IN_PROJECT),
                controls = recoveryControls,
            )
        }
        openThread(model, CHAT_IN_PROJECT, waitReady = true)
        val reply = tag("message_output").assertIsDisplayed()
        val bounds = reply.bounds()
        withStaleRefresh(model, { now += 600_001 }) {
            onIdle { recovering.value = false }
            text(str(UiR.string.chat_sync_failed)).assertDoesNotExist()
            assertEquals(bounds, reply.bounds())
        }
        assertEquals(bounds, reply.bounds())
    }

    @Test
    fun staleHistoryKeepsTheEmptyStateWhileItRefreshes() {
        val usage = seqEvent(1, CHAT_IN_PROJECT, "usage.recorded", "null")
        fixture.historyRows = { req -> rowsJson(if (sinceSeq(req) == 1L) "" else usage, 1) }
        var now = System.currentTimeMillis()
        val model = openRoute(CHAT_IN_PROJECT, wallMillis = { now })
        val emptyHistory = str(ConversationR.string.history_empty)
        waitExists(hasText(emptyHistory))
        val art = tag("content-empty-illustration").assertIsDisplayed()
        withStaleRefresh(model, { now += 600_001 }) { assertDisplayed(text(emptyHistory), art) }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun staleSyncLetsTheRunningStatusProvideFeedbackWithoutMovingIt() {
        var now = System.currentTimeMillis()
        val model = openScrollHistory(wallMillis = { now })
        val (status, statusBounds) =
            verifyStaleSyncKeepsTheStatus(
                model,
                ConversationR.string.conversation_processing,
                { now += 600_001 },
            )
        waitIdle("the stale refresh is confirmed", 5_000) {
            model.history.uiState.value.phase == HistoryPhase.Ready
        }
        assertEquals(statusBounds, status.displayedBounds())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun staleSyncLetsTheQueuedTaskStatusProvideFeedback() {
        val payload = textPromptPayload("Please check the launch notes")
        val queued = seqEvent(40, CHAT_IN_PROJECT, "input.prompt", payload, run = null)
        fixture.historyRows = { req -> rowsJson(if (sinceSeq(req) < 40) queued else "", 40) }
        var now = System.currentTimeMillis()
        verifyStaleSyncKeepsTheStatus(
            openRoute(CHAT_IN_PROJECT, wallMillis = { now }),
            ConversationR.string.conversation_run_queued,
            { now += 600_001 },
            true,
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun queueScrollsThroughAutomationsInServerOrderWithoutMovingTheTranscript() {
        fun automation(seq: Int, name: String, brief: String? = null) =
            seqEvent(
                seq,
                CHAT_IN_PROJECT,
                "input.automation",
                """{"userMessage":{"version":1,"parts":[{"type":"automation","workflowName":"$name"${brief?.let { ""","automationBrief":"$it"""" }.orEmpty()}}]}}""",
                run = null,
            )
        val events =
            listOf(
                seqEvent(39, CHAT_IN_PROJECT, payload = replyPayload("Keep reading this reply")),
                seqEvent(
                    40,
                    CHAT_IN_PROJECT,
                    "input.prompt",
                    textPromptPayload("First waiting message"),
                    run = null,
                ),
                automation(41, "Morning brief", "Every day at 9:00 AM"),
            ) + (42..45).map { automation(it, "Waiting automation $it") }
        fixture.historyRows = { req ->
            val drop = (sinceSeq(req).toInt() - 38).coerceIn(0, events.size)
            rowsJson(events.drop(drop).joinToString(","), 45)
        }
        val model = createChatModels()
        val queueOpen = mutableStateOf(false)
        setRouteContent(model) {
            ConversationRoute(
                model.history,
                CHAT_IN_PROJECT,
                rememberWorkspaceConversationThreadState(it, CHAT_IN_PROJECT),
                queueOpen = queueOpen.value,
                dismissQueue = { queueOpen.value = false },
            )
        }
        openThread(model, CHAT_IN_PROJECT)
        val reply = awaitLabel("Keep reading this reply").assertIsDisplayed()
        assertDisplayed("First waiting message")
        val beforeScroll = reply.bounds()
        onIdle { queueOpen.value = true }
        val queue = awaitTagNode("conversation_queue").assertIsDisplayed()
        assertDisplayed("Queue (5)", "Morning brief")
        unmergedNode(
                hasText(str(ConversationR.string.conversation_queue_automation)) and
                    inTag(messageTag(41)),
            )
            .assertIsDisplayed()
        desc("Skip this automation, Morning brief").assertIsDisplayed()
        queue.performScrollToIndex(3)
        assertDisplayed("Waiting automation 44")
        onIdle { queueOpen.value = false }
        assertEquals(beforeScroll, reply.displayedBounds())
        assertDisplayed("First waiting message")
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun conversationKeepsOneSkeletonAcrossTheFirstReadAndVisitRetry() {
        val visible = mutableStateOf(false)
        val mounted = mutableStateOf(false)
        val model = createChatModels()
        val historyRows = fixture.historyRows
        fixture.historyRows = { httpStatusResponse(503) }
        fixture.historyCatchUp = { httpStatusResponse(503) }
        compose.setContent {
            val list = model.list.uiState.collectAsStateWithLifecycle()
            if (mounted.value)
                OkouTheme {
                    ConversationRoute(
                        model.history,
                        CHAT_IN_PROJECT,
                        rememberWorkspaceConversationThreadState(list, CHAT_IN_PROJECT),
                        visible = visible.value,
                    )
                }
        }
        openThread(model, CHAT_IN_PROJECT)
        val retryLabel = str(UiR.string.okou_retry)
        val skeleton = hasDesc(ConversationR.string.history_loading)
        waitHistoryPhase(model, HistoryPhase.Failed, 5_000)
        compose.runWithManualClock {
            onIdle {
                org.robolectric.shadows.ShadowSystemClock.advanceBy(
                    java.time.Duration.ofMillis(250),
                )
                assertTrue(
                    checkNotNull(model.history.uiState.value.readRound)
                        .elapsedNow()
                        .inWholeMilliseconds >= 250,
                )
                mounted.value = true
            }
            compose.mainClock.advanceTimeUntil(128) { hasAny(skeleton) }
            node(skeleton).assertIsDisplayed()
        }
        val bounds = node(skeleton).displayedBounds()
        text(retryLabel).assertDoesNotExist()
        onIdle { visible.value = true }
        waitIdle(5_000) { model.history.uiState.value.consecutiveReadFailures > 0 }
        assertEquals(bounds, node(skeleton).displayedBounds())
        text(retryLabel).assertDoesNotExist()
        compose.runWithManualClock {
            fixture.historyRows = historyRows
            compose.waitThroughRetries {
                onIdle { model.history.uiState.value.phase == HistoryPhase.Ready }
            }
            val message = hasText("Hello history")
            compose.mainClock.advanceTimeUntil(1_000) {
                if (hasAny(message)) true
                else {
                    node(skeleton).assertIsDisplayed()
                    false
                }
            }
            node(message).assertIsDisplayed()
        }
        node(skeleton).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp-notnight")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun firstReplyPreservesAnOlderAnchorAndDefersReadUntilJumpingToLatest() {
        val received = AtomicInteger(12)
        val feedback = SnackbarHostState()
        val model = openScrollHistory(received, feedback = feedback)
        val readCount = fixture.readRequests.get()
        val conversation = tag("conversation")
        conversation.performScrollToIndex(7)
        val jump = tag("conversation_jump")
        val anchor = tag(messageTag(6)).assertIsDisplayed()
        val bounds = anchor.bounds()
        onIdle {
            model.list.viewModelScope.launch {
                val duration = SnackbarDuration.Indefinite
                feedback.showSnackbar("Could not stop the task", duration = duration)
            }
        }
        assertDisplayed("Could not stop the task")
        assertEquals(bounds, anchor.bounds())
        receiveFirstReply(model, received)
        // The jump control is the flat floating surface shared with the chat's floating controls.
        val okou = okouColors(dark = false)
        fun assertJumpSurface() {
            val pixels = jump.assertIsDisplayed().pixels()
            assertEquals(okou.floatingControl, pixels[pixels.width / 2, pixels.height / 6])
            // No outline: the fill runs to the circle's edge.
            assertEquals(okou.floatingControl, pixels[pixels.width / 2, 2])
        }
        assertJumpSurface()
        assertEquals(bounds, anchor.bounds())
        assertEquals(readCount, fixture.readRequests.get())
        val fade = tag("conversation_reading_fade").displayedBounds()
        assertEquals(24f, (fade.bottom - fade.top).value, 1f)
        val actual = (tag("conversation_feedback").bounds().top - jump.bounds().bottom).value
        assertEquals(8f, actual, 1f)
        jump.clickAndExpect { assertDisplayed("The first reply") }
        conversation.assertIsNotFocused()
        tag("conversation_reading_fade").assertDoesNotExist()
        awaitReadAcknowledgment(model, readCount + 1)
        jump.assertDoesNotExist()
        conversation.performScrollToIndex(7)
        jump.assertContentDescriptionEquals(str(ConversationR.string.conversation_jump_latest))
        assertJumpSurface()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun newReplyKeepsTheCurrentMessageAfterASmallScrollAwayFromTheEnd() {
        val received = AtomicInteger(12)
        val model = openScrollHistory(received)
        val readCount = fixture.readRequests.get()
        val anchor = tag(messageTag(12)).assertIsDisplayed()
        val atEnd = anchor.bounds()
        val density = compose.activity.resources.displayMetrics.density
        tag("conversation").performSemanticsAction(SemanticsActions.ScrollBy) {
            assertTrue(it(0f, 8f * density))
        }
        val reading = anchor.bounds()
        assertEquals(8.dp.value, (reading.bottom - atEnd.bottom).value, 1f)
        receiveFirstReply(model, received)
        assertEquals(reading, anchor.bounds())
        assertEquals(readCount, fixture.readRequests.get())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun reopeningAnOlderPositionOnlyShowsNewReplyForUnreadContent() {
        val showConversation = mutableStateOf(true)
        val unread = AtomicBoolean(false)
        val received = AtomicInteger(12)
        val model =
            openScrollHistory(
                received,
                showConversation,
                indicators = {
                    if (unread.get())
                        """{"threads":{"$CHAT_IN_PROJECT":"unread"},"unreadAt":{"$CHAT_IN_PROJECT":"$CHAT_DATE"}}"""
                            .toJsonResponse()
                    else emptyIndicatorsResponse()
                },
            )
        val jump = hasTestTag("conversation_jump")
        val readCountBeforeReply = fixture.readRequests.get()
        received.incrementAndGet()
        onIdle { model.history.refresh() }
        assertDisplayedWithout(awaitLabel("The first reply"), node(jump))
        awaitReadAcknowledgment(model, readCountBeforeReply + 1)
        val newReply = jump and hasDesc(ConversationR.string.conversation_new_reply)
        tag("conversation").performScrollToIndex(7)
        waitExists(jump)
        val anchorTag = messageTag(6)
        val anchor = tag(anchorTag).assertIsDisplayed()
        val bounds = anchor.bounds()
        waitIdle("the older anchor is recorded", 5_000) {
            runBlocking { model.history.restoreReadingAnchor(CHAT_IN_PROJECT) } != null
        }
        fun hideConversation() {
            onIdle { showConversation.value = false }
            waitGone(hasTestTag("conversation"), 5_000)
        }
        hideConversation()
        compose.runWithManualClock {
            onIdle { showConversation.value = true }
            compose.mainClock.advanceTimeUntil(1_000) {
                text("The first reply").assertIsNotDisplayed()
                hasAny(hasTestTag(anchorTag))
            }
        }
        waitExists(jump)
        assertEquals(bounds, anchor.bounds())
        node(newReply).assertDoesNotExist()
        assertEquals(readCountBeforeReply + 1, fixture.readRequests.get())
        hideConversation()
        // The first reopen can restore the anchor while its history refresh is still running.
        waitIdle {
            model.list.uiState.value.indicatorsPhase != ChatReadPhase.Loading &&
                model.history.uiState.value.confirmation?.cursor?.seqId == 13L
        }
        received.incrementAndGet()
        unread.set(true)
        onIdle { model.list.refreshIndicators() }
        waitIdle { model.list.uiState.value.isUnread(CHAT_IN_PROJECT) }
        onIdle { showConversation.value = true }
        waitExists(newReply)
        waitIdle { model.history.uiState.value.confirmation?.cursor?.seqId == 14L }
        assertEquals(bounds, anchor.bounds())
        assertEquals(readCountBeforeReply + 1, fixture.readRequests.get())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun firstReplyPreservesTheMessageUnderAnActiveDrag() {
        val received = AtomicInteger(12)
        val model = openScrollHistory(received)
        fun imageViewCount() = onIdle {
            (compose.activity.window.decorView as ViewGroup)
                .descendants
                .filterIsInstance<ImageView>()
                .count()
        }
        val readCount = fixture.readRequests.get()
        val conversation = tag("conversation")
        val anchor = tag(messageTag(12)).assertIsDisplayed()
        val latest = anchor.bounds()
        val afterDrag =
            withActiveDrag(conversation) {
                val reading = anchor.bounds()
                assertTrue(reading.bottom > latest.bottom)
                assertEquals(0, imageViewCount())
                receiveFirstReply(model, received)
                assertEquals(reading, anchor.bounds())
                assertEquals(0, imageViewCount())
                conversation.performTouchInput { moveBy(Offset(x = 0f, y = 4.dp.toPx())) }
                val moved = anchor.bounds()
                assertEquals(4f, (moved.bottom - reading.bottom).value, 1f)
                moved
            }
        assertEquals(afterDrag, anchor.bounds())
        assertEquals(readCount, fixture.readRequests.get())
        compose.runWithManualClock {
            tag("conversation_jump").performClick()
            advanceAndSettle(400)
            assertDisplayed("The first reply")
            awaitReadAcknowledgment(model, readCount + 1)
            assertEquals(0, imageViewCount())
            val replyAvatar =
                node(hasTestTag("conversation_reply_avatar") and inTag(messageTag(13)))
                    .assertIsDisplayed()
            val settledStart = replyAvatar.pixels().buffer.copyOf()
            advanceAndSettle(2_000)
            val settledAfter = replyAvatar.pixels().buffer
            val diagnostic = "Expected the newest answer's avatar to keep moving after its run ends"
            assertFalse(diagnostic, settledStart.contentEquals(settledAfter))
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun losingConversationAccessClearsAnActivelyDraggedTimeline() {
        val model = openScrollHistory()
        val conversation = tag("conversation")
        val working = text(str(ConversationR.string.conversation_processing))
        conversation.performScrollToIndex(1)
        withActiveDrag(conversation) {
            working.assertIsDisplayed()
            fixture.historyDetail = { httpStatusResponse(403) }
            onIdle { model.history.invalidateDetail(CHAT_IN_PROJECT) }
            waitHistoryPhase(model, HistoryPhase.Missing, 5_000)
            assertDisplayedWithout(text(str(UiR.string.history_missing)), working)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun confirmedAccessLossRemainsVisibleUntilAnAuthorizedHistoryRead() {
        val model = openScrollHistory()
        val originalRows = fixture.historyRows
        val missing = hasText(str(UiR.string.history_missing))
        val lastMessage = hasText("Prompt number 12")
        fixture.historyRows = { httpStatusResponse(403) }
        onIdle { model.history.invalidate(CHAT_IN_PROJECT) }
        waitExists(missing, 5_000)
        fixture.historyRows = originalRows
        withGatedHistoryRows(
            trigger = { model.history.invalidate(CHAT_IN_PROJECT) },
            awaitDescription = "the history recheck has reached the server",
        ) {
            assertDisplayedWithout(node(missing), node(lastMessage))
        }
        waitExists(lastMessage, 5_000)
        node(missing).assertDoesNotExist()
    }

    private fun str(resId: Int): String = compose.activity.getString(resId)

    private fun hasDesc(resId: Int) = hasContentDescription(str(resId))

    private fun messageTag(seq: Int) = "message_${scrollEventId(seq)}"

    private fun seqEvent(
        seq: Int,
        thread: String = CHAT_PERSONAL,
        type: String = "output.message",
        payload: String = "{\"content\":\"**Native history** reply\"}",
        run: String? = HISTORY_RUN,
    ) = historyEventWire(scrollEventId(seq), seq.toLong(), thread, type, payload, run)

    private fun replyPayload(content: String) = """{"content":${JsonPrimitive(content)}}"""

    private fun textPromptPayload(content: String) =
        """{"userMessage":{"version":1,"parts":[{"type":"text","text":${JsonPrimitive(content)}}]}}"""

    private fun sinceSeq(request: RecordedRequest) =
        request.requestUrl?.queryParameter("sinceSeqId")?.toLongOrNull() ?: 0L

    private fun rowsJson(rows: String, lastSeqId: Int) =
        historyRowsResponse(rows, scrollEventId(lastSeqId), lastSeqId.toLong())

    private fun setRouteContent(
        model: WorkspaceChatModels,
        content: @Composable (State<ChatListUiState>) -> Unit,
    ) = compose.setOkouContent { content(model.list.uiState.collectAsStateWithLifecycle()) }

    private fun openRoute(
        threadId: String,
        wallMillis: () -> Long = System::currentTimeMillis,
        timeoutMs: Long = 10_000,
    ): WorkspaceChatModels =
        createChatModels(wallMillis).also { model ->
            setRouteContent(model) {
                ConversationRoute(
                    model.history,
                    threadId,
                    rememberWorkspaceConversationThreadState(it, threadId),
                )
            }
            openThread(model, threadId, waitReady = true, timeoutMs = timeoutMs)
        }

    private fun openThread(
        model: WorkspaceChatModels,
        threadId: String,
        waitReady: Boolean = false,
        timeoutMs: Long = 10_000,
    ) {
        waitIdle(timeoutMs) { model.list.uiState.value.listPhase == ChatReadPhase.Ready }
        onIdle { model.history.open(model.list.uiState.value.threads.single { it.id == threadId }) }
        if (waitReady) {
            waitIdle(timeoutMs) { model.history.uiState.value.phase != HistoryPhase.Loading }
            assertEquals(HistoryPhase.Ready, model.history.uiState.value.phase)
        }
    }

    private fun waitHistoryPhase(
        model: WorkspaceChatModels,
        phase: HistoryPhase,
        timeoutMs: Long = 10_000,
    ) = waitIdle(timeoutMs) { model.history.uiState.value.phase == phase }

    private fun <T> withActiveDrag(conversation: SemanticsNodeInteraction, block: () -> T): T {
        conversation.performTouchInput {
            down(center)
            moveBy(Offset(x = 0f, y = 22.dp.toPx()))
        }
        return try {
            block()
        } finally {
            conversation.performTouchInput { cancel() }
        }
    }

    private fun withStaleRefresh(
        model: WorkspaceChatModels,
        advanceClock: () -> Unit,
        interceptBeforeResponse: Boolean = false,
        block: () -> Unit,
    ) =
        withGatedHistoryRows(
            trigger = {
                advanceClock()
                model.history.refresh()
            },
            interceptBeforeResponse = interceptBeforeResponse,
            block = block,
        )

    private fun verifyStaleSyncKeepsTheStatus(
        model: WorkspaceChatModels,
        statusRes: Int,
        advanceClock: () -> Unit,
        interceptBeforeResponse: Boolean = false,
    ) =
        text(str(statusRes)).assertIsDisplayed().let { status ->
            val bounds = status.bounds()
            withStaleRefresh(model, advanceClock, interceptBeforeResponse) {
                assertTrue(model.history.uiState.value.refreshStartedStale)
                assertEquals(bounds, status.displayedBounds())
            }
            status to bounds
        }

    private fun withGatedHistoryRows(
        trigger: () -> Unit,
        awaitDescription: String = "history refresh reached server",
        interceptBeforeResponse: Boolean = false,
        block: () -> Unit,
    ) {
        val requestGate = LatchGate()
        if (interceptBeforeResponse) {
            fixture.beforeHistoryResponse = { request ->
                if (request.requestUrl?.pathSegments?.lastOrNull() == "event-rows")
                    requestGate.hold()
            }
        } else {
            val previous = fixture.historyRows
            fixture.historyRows = { request ->
                requestGate.started.signalAndAwait { requestGate.release.await() }
                previous(request)
            }
        }
        releaseLatches(requestGate.release) {
            onIdle(trigger)
            waitIdle(awaitDescription, 5_000) { requestGate.started.count == 0L }
            block()
        }
    }

    private fun openScrollHistory(
        received: AtomicInteger = AtomicInteger(12),
        showConversation: State<Boolean>? = null,
        wallMillis: () -> Long = System::currentTimeMillis,
        indicators: () -> MockResponse = { emptyIndicatorsResponse() },
        feedback: SnackbarHostState? = null,
    ): WorkspaceChatModels {
        fixture.indicators = indicators
        fixture.historyRows = { request ->
            val last = received.get()
            val rows =
                ((sinceSeq(request).toInt() + 1)..last).joinToString(",") { seq ->
                    seqEvent(
                        seq,
                        CHAT_IN_PROJECT,
                        if (seq == 1 || seq > 12) "run.completed" else "input.prompt",
                        when (seq) {
                            1 -> "null"
                            13 -> replyPayload("The first reply")
                            14 -> replyPayload("The next reply")
                            else -> textPromptPayload("Prompt number $seq")
                        },
                        "bbbbbbbb-bbbb-4bbb-8bbb-${seq.toString().padStart(12, '0')}",
                    )
                }
            rowsJson(rows, last)
        }
        val model = createChatModels(wallMillis)
        setRouteContent(model) { list ->
            if (showConversation?.value != false)
                ConversationRoute(
                    model.history,
                    CHAT_IN_PROJECT,
                    rememberWorkspaceConversationThreadState(list, CHAT_IN_PROJECT),
                    feedback = feedback,
                )
        }
        openThread(model, CHAT_IN_PROJECT, waitReady = true)
        assertDisplayed("Prompt number 12")
        awaitReadAcknowledgment(model, 1)
        return model
    }

    private fun awaitReadAcknowledgment(model: WorkspaceChatModels, expectedRequests: Int) {
        var requests = 0
        var readState: HistoryReadState? = null
        try {
            waitIdle("mark-read request $expectedRequests is acknowledged", 10_000) {
                // Advancing the Compose clock alone does not drain Robolectric's main looper.
                requests = fixture.readRequests.get()
                readState = model.history.readSessionFor(CHAT_IN_PROJECT)?.readState?.value
                requests >= expectedRequests && readState == HistoryReadState.Confirmed
            }
        } catch (error: ComposeTimeoutException) {
            throw AssertionError(
                "Expected $expectedRequests mark-read requests and a confirmed receipt, " +
                    "observed $requests requests and receipt state $readState.",
                error,
            )
        }
        assertEquals(expectedRequests, requests)
    }

    private fun receiveFirstReply(model: WorkspaceChatModels, received: AtomicInteger) {
        received.incrementAndGet()
        onIdle { model.history.invalidateLive(CHAT_IN_PROJECT) }
        waitExists(
            hasTestTag("conversation_jump") and
                hasDesc(ConversationR.string.conversation_new_reply),
        )
    }

    @Test
    fun anEffectCannotAcknowledgeContentThatArrivedAfterItsComposition() {
        var sequence = 37L
        val markedSequences = mutableListOf<Long>()
        val advanceAfterComposition = AtomicBoolean()
        val service =
            directHistoryService(
                onMarkRead = { _, through ->
                    markedSequences += checkNotNull(through).substringAfterLast('-').toLong()
                    ReadState(CHAT_DATE)
                },
            ) { threadId, cursor ->
                if (cursor.seqId >= sequence) HistoryPage(emptyList(), cursor, false)
                else {
                    val id = scrollEventId(sequence.toInt())
                    val rows = listOf(testHistoryEvent(id, sequence, threadId, "run.completed"))
                    HistoryPage(rows, HistoryCursor(id, sequence), false)
                }
            }
        val thread = testConfirmedChat(CHAT_PERSONAL, "History thread")
        // Real, immediate IO failure lets the fixture deliver results during composition apply.
        withDirectHistoryModel(service, Dispatchers.Unconfined, Dispatchers.Unconfined) { model ->
            compose.runOnUiThread { model.open(thread) }
            compose.setContent {
                val confirmation = model.uiState.collectAsStateWithLifecycle().value.confirmation
                DisposableEffect(confirmation) {
                    if (advanceAfterComposition.getAndSet(false)) {
                        sequence = 73
                        model.refresh()
                    }
                    onDispose {}
                }
                OkouTheme {
                    ConversationRoute(model, CHAT_PERSONAL, EmptyConversationThreadState)
                }
            }
            compose.waitForIdle()
            onIdle { assertEquals(listOf(37L), markedSequences) }
            compose.runWithManualClock {
                onIdle {
                    sequence = 53
                    advanceAfterComposition.set(true)
                    model.refresh()
                }
                advanceFrame()
                onIdle { assertEquals(listOf(37L), markedSequences) }
                advanceFrame()
                onIdle { assertEquals(listOf(37L, 73L), markedSequences) }
            }
        }
    }

    @Test
    fun switchingThreadRebindsUsageViewportAndHidingDismissesTheUsagePanel() {
        val runByThread = mapOf(CHAT_PERSONAL to "run-personal", CHAT_IN_PROJECT to "run-project")
        val creditsByThread = mapOf(CHAT_PERSONAL to 11L, CHAT_IN_PROJECT to 29L)
        val usageReads = CopyOnWriteArrayList<Pair<String, List<String>>>()
        val service = directHistoryService { threadId, cursor ->
            if (cursor.seqId >= 2L) HistoryPage(emptyList(), cursor, false)
            else {
                val run = runByThread.getValue(threadId)
                val prefix = if (threadId == CHAT_PERSONAL) "1" else "2"
                val replyId = "bbbbbbbb-bbbb-4bbb-8bbb-0000000000${prefix}1"
                val usageId = "bbbbbbbb-bbbb-4bbb-8bbb-0000000000${prefix}2"
                val payload = replyPayload("Reply for $threadId")
                val historyEvents =
                    listOf(
                        testHistoryEvent(replyId, 1, threadId, payload = payload, run = run),
                        testHistoryEvent(usageId, 2, threadId, "run.completed", "null", run),
                    )
                HistoryPage(historyEvents, HistoryCursor(usageId, 2), false)
            }
        }
        val confirmedChat = testConfirmedChat(CHAT_PERSONAL, "First")
        val threads = listOf(confirmedChat, testConfirmedChat(CHAT_IN_PROJECT, "Second"))
        val activeThreadId = mutableStateOf(CHAT_PERSONAL)
        val visible = mutableStateOf(true)
        withDirectHistoryModel(
            service,
            Dispatchers.IO,
            Dispatchers.Main.immediate,
            runUsageService = { threadId, runIds ->
                usageReads += threadId to runIds
                val total = creditsByThread.getValue(threadId)
                runIds.associateWith {
                    SettledRunUsage(CanonicalInteger1, total, CHAT_DATE, emptyList())
                }
            },
        ) { model ->
            compose.runOnUiThread { model.open(threads[0]) }
            compose.setOkouContent {
                ConversationRoute(
                    model,
                    activeThreadId.value,
                    EmptyConversationThreadState,
                    visible = visible.value,
                )
            }
            waitExists(hasText("11"))
            desc("Credit usage").performClick()
            val usagePanel = awaitTagNode("conversation_credit_usage_panel")
            onIdle { visible.value = false }
            usagePanel.assertDoesNotExist()
            onIdle { visible.value = true }
            usagePanel.assertDoesNotExist()
            onIdle {
                activeThreadId.value = CHAT_IN_PROJECT
                model.open(threads[1])
            }
            waitExists(hasText("29"))
            assertTrue(usageReads.any { it == (CHAT_IN_PROJECT to listOf("run-project")) })
        }
    }

    private fun withDirectHistoryModel(
        service: ConversationHistoryService,
        ioDispatcher: CoroutineDispatcher,
        scopeDispatcher: CoroutineDispatcher,
        runUsageService: ConversationRunUsageService? = null,
        block: (ConversationHistoryModel) -> Unit,
    ) {
        val storage =
            ChatCacheStore(compose.activity.application, temporary.newFile(), ioDispatcher).also {
                cache = it
            }
        val lease = storage.open(fixture.identity) { true }
        val scope = CoroutineScope(Job() + scopeDispatcher)
        val model =
            ConversationHistoryModel(
                service,
                lease,
                scope,
                { true },
                {},
                {},
                ioDispatcher,
                runUsageService = runUsageService,
            )
        try {
            block(model)
        } finally {
            compose.runOnUiThread {
                model.close()
                scope.cancel()
                lease.close()
            }
        }
    }
}

private fun ConversationRouteTest.desc(@StringRes resId: Int) =
    desc(compose.activity.getString(resId))
