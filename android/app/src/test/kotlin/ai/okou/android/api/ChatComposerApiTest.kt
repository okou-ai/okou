package ai.okou.android.api

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.chat.*
import java.util.UUID
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*

class ChatComposerApiTest {
    @Test
    fun canonicalDraftsRoundTripBothTargetsAndAcceptActualEmpty204Responses() =
        runComposerApiTest { fixture ->
            for (target in listOf(ServerDraftTarget(), ServerDraftTarget(CHAT_PERSONAL))) {
                assertEquals("", fixture.service.composerDraft(target).plainText())
                val text = "  Web ↔ Android 你好 👋\n**literal**  "
                fixture.service.saveComposerDraft(target, text)
                assertEquals(text, fixture.service.composerDraft(target).plainText())
                val patch = fixture.requests.last { it.method == "PATCH" }
                assertEquals(
                    if (target.threadId != null) "/api/chat-threads/${target.threadId}"
                    else "/api/chat-drafts/composer",
                    patch.requestUrl!!.encodedPath,
                )
                val wire = Json.parseToJsonElement(patch.body.clone().readUtf8())
                assertEquals(
                    Json.parseToJsonElement(
                        """{"draftUserMessage":{"version":1,"parts":[{"type":"text","text":${JsonPrimitive(text)}}]},"draftAttachments":null}""",
                    ),
                    wire,
                )
                assertTrue(patch.getHeader("Authorization")!!.startsWith("Bearer "))
                for (verbatim in listOf("\u001c", "\u200b")) {
                    fixture.service.saveComposerDraft(target, verbatim)
                    assertEquals(verbatim, fixture.service.composerDraft(target).plainText())
                }
                for (blank in listOf("", " \t\n", "\u00a0\ufeff")) {
                    fixture.service.saveComposerDraft(target, blank)
                    assertEquals(
                        Json.parseToJsonElement(
                            """{"draftUserMessage":null,"draftAttachments":null}""",
                        ),
                        JsonObject(fixture.service.composerDraft(target)),
                    )
                }
            }
        }

    private fun input(thread: String, text: String = "你好 👋\n**verbatim**") =
        Json.decodeFromJsonElement<SendRequestVariant1>(
            Json.parseToJsonElement(
                """{"threadId":"$thread","clientEventId":"${UUID.randomUUID()}","chatThreadSortEventId":"${UUID.randomUUID()}","prompt":${JsonPrimitive(text)},"userMessage":{"version":1,"parts":[{"type":"text","text":${JsonPrimitive(text)}}]},"hasTextContent":true}""",
            ),
        )

    private suspend fun createNewThread(fixture: ComposerApiFixture): String =
        fixture.service
            .createThread(
                CreateThreadRequest(
                    clientThreadId = UUID.randomUUID().toString(),
                    eventId = UUID.randomUUID().toString(),
                ),
            )
            .id

    private suspend fun assertCaughtUp(
        fixture: ComposerApiFixture,
        cursors: Map<String, HistoryCursor>,
    ) {
        val caughtUp = fixture.workspace.historyWarming.historyCatchUp(cursors)
        assertEquals(cursors.mapValues { emptyList<HistoryEvent>() }, caughtUp.events)
        assertTrue(caughtUp.notFoundThreads.isEmpty())
        cursors.forEach { (id, cursor) ->
            val page = fixture.workspace.conversation.historyRows(id, cursor)
            assertTrue(page.rows.isEmpty())
            assertEquals(cursor, page.cursor)
            assertFalse(page.hasMore)
        }
    }

    @Test
    fun batchAndPerThreadHistoryShareAcceptedInputsAndContinueTheSameCursor() =
        runComposerApiTest { fixture ->
            val thread = createNewThread(fixture)
            val cold =
                listOf(CHAT_PERSONAL, CHAT_IN_PROJECT, thread).associateWith { HistoryCursor() }
            assertCaughtUp(fixture, cold)

            val first = input(CHAT_PERSONAL)
            val other = input(thread, "Created conversation")
            fixture.service.sendInput(first)
            fixture.service.sendInput(other)
            val initial = fixture.workspace.conversation.historyRows(CHAT_PERSONAL, HistoryCursor())
            assertEquals(listOf(first.clientEventId), initial.rows.map { it.id })
            val second = input(CHAT_PERSONAL, "Next message after the cursor")
            fixture.service.sendInput(second)

            val cursors = cold + (CHAT_PERSONAL to initial.cursor)
            val batch = fixture.workspace.historyWarming.historyCatchUp(cursors)
            val expected =
                mapOf(
                    CHAT_PERSONAL to listOf(second.clientEventId),
                    CHAT_IN_PROJECT to emptyList<String>(),
                    thread to listOf(other.clientEventId),
                )
            assertEquals(expected, batch.events.mapValues { (_, rows) -> rows.map { it.id } })
            val tails = cursors.mapValues { (id, cursor) ->
                val page = fixture.workspace.conversation.historyRows(id, cursor)
                assertEquals(batch.events.getValue(id), page.rows)
                assertFalse(page.hasMore)
                page.cursor
            }
            val full = fixture.workspace.conversation.historyRows(CHAT_PERSONAL, HistoryCursor())
            assertEquals(listOf(first.clientEventId, second.clientEventId), full.rows.map { it.id })
            for ((request, row) in
                listOf(
                    first to full.rows[0],
                    second to full.rows[1],
                    other to batch.events.getValue(thread).single(),
                )) {
                assertEquals(request.threadId, row.threadId)
                assertEquals("input.prompt", row.type)
                assertEquals(Json.encodeToJsonElement(request.userMessage), row.userMessage)
            }
            assertCaughtUp(fixture, tails)
        }

    @Test
    fun createdAndSeededHistoryStayConsistentAcrossCatchUpAndEventRows() =
        runComposerApiTest(simulateHistory = false) { fixture ->
            val simulated = createNewThread(fixture)
            val seeded = createNewThread(fixture)
            val sent = input(simulated, "Created without simulated existing history")
            fixture.service.sendInput(sent)
            val automationRows =
                listOf(
                    historyEventWire(
                        id = HISTORY_RUN,
                        seq = 1,
                        thread = seeded,
                        type = "input.automation",
                        payload =
                            """{"userMessage":{"version":1,"parts":[{"type":"automation","workflowName":"Release follow-up"}]}}""",
                    ),
                    completedEventWire(thread = seeded),
                )
            fixture.chats.setHistoryEvents(seeded, automationRows)

            val cold = listOf(CHAT_PERSONAL, simulated, seeded).associateWith { HistoryCursor() }
            val batch = fixture.workspace.historyWarming.historyCatchUp(cold)
            assertTrue(batch.notFoundThreads.isEmpty())
            val expected = listOf("input", "output", HISTORY_LAST_EVENT)
            assertEquals(expected, batch.events.getValue(CHAT_PERSONAL).map { it.id })
            assertEquals(listOf(sent.clientEventId), batch.events.getValue(simulated).map { it.id })
            val expectedList = listOf(HISTORY_RUN, HISTORY_LAST_EVENT)
            assertEquals(expectedList, batch.events.getValue(seeded).map { it.id })
            val tails = cold.mapValues { (id, cursor) ->
                val page = fixture.workspace.conversation.historyRows(id, cursor)
                assertEquals(batch.events.getValue(id), page.rows)
                assertFalse(page.hasMore)
                page.cursor
            }
            assertCaughtUp(fixture, tails)

            assertTrue(
                fixture.workspace.artifacts.relatedChats(seeded, communicating = false).isEmpty(),
            )
            assertTrue(
                fixture.workspace.artifacts.relatedChats(seeded, communicating = true).isEmpty(),
            )
            assertTrue(
                fixture.workspace.conversationRunUsage.read(seeded, listOf(HISTORY_RUN)).isEmpty(),
            )
            assertNull(fixture.workspace.conversation.summarizeRunActivity(seeded, HISTORY_RUN))
            assertNull(fixture.workspace.conversation.suggestFollowup(seeded, HISTORY_RUN))
            assertNull(fixture.workspace.conversation.threadDetail(seeded).lastReadAt)
            assertEquals(
                CHAT_DATE,
                fixture.workspace.conversation.markRead(seeded, null).lastReadAt,
            )
            assertEquals(1, fixture.chats.readRequests.get())
            val actualStatus = fixture.workspace.browserSessions.read(seeded).status
            assertEquals(BrowserSessionStatus.Stopped, actualStatus)
        }

    @Test
    fun installedCreateAndSendUse201CanonicalDefaultsAndOriginalInputStatus() =
        runComposerApiTest { fixture ->
            assertTrue(fixture.service.newChatReady())
            val thread = UUID.randomUUID().toString()
            val request = CreateThreadRequest(CHAT_PROJECT, thread, UUID.randomUUID().toString())
            val created = fixture.service.createThread(request)
            assertEquals(thread, created.id)
            assertEquals(CHAT_PROJECT, created.projectId)
            val create = fixture.created.single()
            for (key in listOf("model", "serviceTier", "reasoningEffort")) {
                assertFalse(create.containsKey(key))
            }
            val send = input(thread)
            assertEquals(thread, fixture.service.sendInput(send).threadId)
            val wire = fixture.inputs.values.single()
            for (key in listOf("model", "runOptions", "computerUseHostId", "cloudBrowserEnabled")) {
                assertFalse(wire.containsKey(key))
            }
            assertEquals(send.prompt, wire.str("prompt"))
            val observed = fixture.service.observeInput(thread, checkNotNull(send.clientEventId))
            assertEquals(TextDisposition.Queued, observed.disposition)
            assertEquals(send.clientEventId, observed.eventId)
            assertTrue(
                fixture.requests.all { it.getHeader("Authorization") == "Bearer fixture-token" },
            )
        }

    @Test
    fun disconnectedAcceptanceIsObservedWithoutAutomaticPostReplay() =
        runComposerApiTest { fixture ->
            fixture.disconnectSend = true
            val request = input(CHAT_PERSONAL)
            expectFailure<ApiFailure.Network>("Response should disconnect") {
                fixture.service.sendInput(request)
            }
            assertEquals(1, fixture.inputs.size)
            assertEquals(1, fixture.requests.count { it.method == "POST" })
            val actual =
                fixture.service
                    .observeInput(CHAT_PERSONAL, checkNotNull(request.clientEventId))
                    .disposition
            assertEquals(TextDisposition.Queued, actual)
            fixture.disconnectSend = false
            assertEquals(CHAT_PERSONAL, fixture.service.sendInput(request).threadId)
            assertEquals(1, fixture.inputs.size)
            assertEquals(2, fixture.requests.count { it.method == "POST" })
        }
}
