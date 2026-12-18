package ai.okou.android.api

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ComposerApiFixture
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.HISTORY_RUN
import ai.okou.android.api.generated.CreateThreadRequest
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.chat.BrowserSessionStatus
import ai.okou.android.chat.DraftChatAttachment
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.ServerDraftTarget
import ai.okou.android.chat.TextDisposition
import ai.okou.android.chat.plainText
import ai.okou.android.historyEventWire
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChatComposerApiTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun directAndMultipartUploadsUseCanonicalCompletionWithoutSigningApiCredentials() = runTest {
        ComposerApiFixture().use { fixture ->
            val requests = CopyOnWriteArrayList<RecordedRequest>()
            val id = UUID.randomUUID().toString()
            val artifact = "/artifacts/de14229e13894503b4f8bb96d59656d6.bin"
            val base = fixture.chats.server.url("/").toString().trimEnd('/')
            val chunk = 5 * 1024 * 1024L
            val sizeFor = mapOf("direct.bin" to 3L, "multipart.bin" to chunk + 3L)
            fun metadata(name: String) =
                """"id":"$id","filename":"$name","contentType":"application/octet-stream","size":${sizeFor.getValue(name)},"url":"$artifact""""
            fixture.chats.commandResponse = { request ->
                val path = request.requestUrl!!.encodedPath
                requests += request
                val response =
                    when (path) {
                        "/api/uploads/prepare" -> {
                            val body =
                                Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                            val name = body.getValue("filename").jsonPrimitive.content
                            val up =
                                if (name == "direct.bin")
                                    """"uploadUrl":"$base/put/direct","uploadHeaders":{"x-amz-meta-chat":"android"}"""
                                else
                                    """"multipart":{"uploadId":"test-upload","partSize":$chunk,"parts":[{"partNumber":1,"uploadUrl":"$base/put/part1"},{"partNumber":2,"uploadUrl":"$base/put/part2"}]}"""
                            "{${metadata(name)},$up}"
                        }
                        "/api/uploads/complete" -> "{${metadata("direct.bin")}}"
                        "/api/uploads/multipart/complete" -> """{"id":"$id","url":"$artifact"}"""
                        "/put/direct",
                        "/put/part1",
                        "/put/part2" -> ""
                        else -> error("Unexpected upload route $path")
                    }
                MockResponse().setHeader("Content-Type", "application/json").setBody(response)
            }
            for ((name, size) in sizeFor) {
                val staged = files.newFile(name)
                RandomAccessFile(staged, "rw").use {
                    it.setLength(size)
                    it.seek(size - 1)
                    it.write(42)
                }
                val uploaded =
                    fixture.service.uploadChatAttachment(
                        staged,
                        DraftChatAttachment(
                            UUID.randomUUID().toString(),
                            name,
                            "application/octet-stream",
                            size,
                            staged = true,
                        ),
                    ) {}
                assertEquals(id, uploaded.id)
                assertEquals(name, uploaded.filename)
                assertEquals(size, uploaded.size)
                assertEquals(artifact, uploaded.url)
            }
            val transfers = requests.filter { it.method == "PUT" }
            assertEquals(listOf(3L, chunk, 3L), transfers.map { it.bodySize })
            assertEquals(
                listOf(42, 0, 42),
                transfers.map { it.body[it.bodySize - 1].toInt() },
            )
            assertEquals("android", transfers.first().getHeader("x-amz-meta-chat"))
            assertTrue(transfers.all { it.getHeader("Authorization") == null })
            assertTrue(
                requests
                    .filter { it.method == "POST" }
                    .all {
                        it.getHeader("Authorization")?.startsWith("Bearer ") == true
                    },
            )
            assertEquals(
                listOf(
                    "/api/uploads/prepare",
                    "/put/direct",
                    "/api/uploads/complete",
                    "/api/uploads/prepare",
                    "/put/part1",
                    "/put/part2",
                    "/api/uploads/multipart/complete",
                ),
                requests.map { it.requestUrl!!.encodedPath },
            )
        }
    }

    @Test
    fun realtimeDraftPatchPreservesTheSignedSnapshotAndReturnsTheReceipt() = runTest {
        ComposerApiFixture().use { fixture ->
            val sync =
                Json.parseToJsonElement(
                        """{"epoch":3,"revision":4,"ydoc":"AAA=","signature":"${"a".repeat(64)}"}""",
                    )
                    .jsonObject
            val body =
                JsonObject(
                    ai.okou.android.chat.plainDraftDocument("hello") +
                        mapOf("sync" to sync, "sent" to JsonPrimitive(false)),
                )
            val writes = CopyOnWriteArrayList<JsonObject>()
            fixture.chats.commandResponse = { request ->
                writes += Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"sync":$sync,"refresh":true}""")
            }
            for (target in listOf(ServerDraftTarget(), ServerDraftTarget(CHAT_PERSONAL))) {
                val result = fixture.service.commitDraft(target, body)
                assertEquals(sync, Json.encodeToJsonElement(result.sync))
                assertTrue(result.refresh)
                assertEquals(body, writes.last())
            }
        }
    }

    @Test
    fun sharedChatFixtureServesCanonicalDraftsAlongsideConversationHistory() = runTest {
        ChatListApiFixture().use { fixture ->
            for (target in listOf(ServerDraftTarget(), ServerDraftTarget(CHAT_PERSONAL))) {
                assertEquals("", fixture.service.composerDraft(target).plainText())
                fixture.service.saveComposerDraft(target, "A healthy realtime composer draft")
                assertEquals(
                    "A healthy realtime composer draft",
                    fixture.service.composerDraft(target).plainText(),
                )
            }
            assertTrue(
                fixture.service.historyRows(CHAT_PERSONAL, HistoryCursor()).rows.isNotEmpty(),
            )
        }
    }

    @Test
    fun canonicalDraftsRoundTripBothTargetsAndAcceptActualEmpty204Responses() = runTest {
        ComposerApiFixture().use { fixture ->
            val targets = listOf(ServerDraftTarget(), ServerDraftTarget(CHAT_PERSONAL))
            for (target in targets) {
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
    }

    private fun input(thread: String, text: String = "你好 👋\n**verbatim**") =
        Json.decodeFromJsonElement<SendRequestVariant1>(
            Json.parseToJsonElement(
                """{"threadId":"$thread","clientEventId":"${UUID.randomUUID()}","chatThreadSortEventId":"${UUID.randomUUID()}","prompt":${JsonPrimitive(text)},"userMessage":{"version":1,"parts":[{"type":"text","text":${JsonPrimitive(text)}}]},"hasTextContent":true}""",
            ),
        )

    @Test
    fun batchAndPerThreadHistoryShareAcceptedInputsAndContinueTheSameCursor() = runTest {
        ComposerApiFixture().use { fixture ->
            val thread =
                fixture.service
                    .createThread(
                        CreateThreadRequest(
                            clientThreadId = UUID.randomUUID().toString(),
                            eventId = UUID.randomUUID().toString(),
                        ),
                    )
                    .id
            val cold =
                listOf(CHAT_PERSONAL, CHAT_IN_PROJECT, thread).associateWith { HistoryCursor() }
            val empty = fixture.service.historyCatchUp(cold)
            assertEquals(cold.mapValues { emptyList<HistoryEvent>() }, empty.events)
            assertTrue(empty.notFoundThreads.isEmpty())
            cold.forEach { (id, cursor) ->
                val page = fixture.service.historyRows(id, cursor)
                assertTrue(page.rows.isEmpty())
                assertEquals(cursor, page.cursor)
                assertFalse(page.hasMore)
            }

            val first = input(CHAT_PERSONAL)
            val other = input(thread, "Created conversation")
            fixture.service.sendInput(first)
            fixture.service.sendInput(other)
            val initial = fixture.service.historyRows(CHAT_PERSONAL, HistoryCursor())
            assertEquals(listOf(first.clientEventId), initial.rows.map { it.id })
            val second = input(CHAT_PERSONAL, "Next message after the cursor")
            fixture.service.sendInput(second)

            val cursors = cold + (CHAT_PERSONAL to initial.cursor)
            val batch = fixture.service.historyCatchUp(cursors)
            assertEquals(
                mapOf(
                    CHAT_PERSONAL to listOf(second.clientEventId),
                    CHAT_IN_PROJECT to emptyList<String>(),
                    thread to listOf(other.clientEventId),
                ),
                batch.events.mapValues { (_, rows) -> rows.map { it.id } },
            )
            val tails = cursors.mapValues { (id, cursor) ->
                val page = fixture.service.historyRows(id, cursor)
                assertEquals(batch.events.getValue(id), page.rows)
                assertFalse(page.hasMore)
                page.cursor
            }
            val full = fixture.service.historyRows(CHAT_PERSONAL, HistoryCursor())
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
            val caughtUp = fixture.service.historyCatchUp(tails)
            assertEquals(tails.mapValues { emptyList<HistoryEvent>() }, caughtUp.events)
            tails.forEach { (id, cursor) ->
                val page = fixture.service.historyRows(id, cursor)
                assertTrue(page.rows.isEmpty())
                assertEquals(cursor, page.cursor)
                assertFalse(page.hasMore)
            }
        }
    }

    @Test
    fun createdAndSeededHistoryStayConsistentAcrossCatchUpAndEventRows() = runTest {
        ComposerApiFixture(simulateHistory = false).use { fixture ->
            val simulated =
                fixture.service
                    .createThread(
                        CreateThreadRequest(
                            clientThreadId = UUID.randomUUID().toString(),
                            eventId = UUID.randomUUID().toString(),
                        ),
                    )
                    .id
            val seeded =
                fixture.service
                    .createThread(
                        CreateThreadRequest(
                            clientThreadId = UUID.randomUUID().toString(),
                            eventId = UUID.randomUUID().toString(),
                        ),
                    )
                    .id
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
                    historyEventWire(thread = seeded, type = "run.completed", payload = "null"),
                )
            fixture.chats.setHistoryEvents(seeded, automationRows)

            val threads = listOf(CHAT_PERSONAL, simulated, seeded)
            val cold = threads.associateWith { HistoryCursor() }
            val batch = fixture.service.historyCatchUp(cold)
            assertTrue(batch.notFoundThreads.isEmpty())
            assertEquals(
                listOf("input", "output", HISTORY_LAST_EVENT),
                batch.events.getValue(CHAT_PERSONAL).map { it.id },
            )
            assertEquals(listOf(sent.clientEventId), batch.events.getValue(simulated).map { it.id })
            assertEquals(
                listOf(HISTORY_RUN, HISTORY_LAST_EVENT),
                batch.events.getValue(seeded).map { it.id },
            )
            val tails = cold.mapValues { (id, cursor) ->
                val page = fixture.service.historyRows(id, cursor)
                assertEquals(batch.events.getValue(id), page.rows)
                assertFalse(page.hasMore)
                page.cursor
            }
            val caughtUp = fixture.service.historyCatchUp(tails)
            assertEquals(tails.mapValues { emptyList<HistoryEvent>() }, caughtUp.events)
            tails.forEach { (id, cursor) ->
                val page = fixture.service.historyRows(id, cursor)
                assertTrue(page.rows.isEmpty())
                assertEquals(cursor, page.cursor)
                assertFalse(page.hasMore)
            }

            assertTrue(
                fixture.service.artifacts.relatedChats(seeded, communicating = false).isEmpty(),
            )
            assertTrue(
                fixture.service.artifacts.relatedChats(seeded, communicating = true).isEmpty(),
            )
            assertTrue(
                fixture.service.conversationRunUsage.read(seeded, listOf(HISTORY_RUN)).isEmpty(),
            )
            assertNull(fixture.service.summarizeRunActivity(seeded, HISTORY_RUN))
            assertNull(fixture.service.suggestFollowup(seeded, HISTORY_RUN))
            assertNull(fixture.service.threadDetail(seeded).lastReadAt)
            assertEquals(CHAT_DATE, fixture.service.markRead(seeded, null).lastReadAt)
            assertEquals(1, fixture.chats.readRequests.get())
            assertEquals(
                BrowserSessionStatus.Stopped,
                fixture.service.browserSessions.read(seeded).status,
            )
        }
        ComposerApiFixture(simulateHistory = true).use { fixture ->
            fixture.chats.setHistoryEvents(
                CHAT_PERSONAL,
                listOf(
                    historyEventWire(
                        id = HISTORY_RUN,
                        seq = 1,
                        thread = CHAT_PERSONAL,
                        type = "input.automation",
                        payload =
                            """{"userMessage":{"version":1,"parts":[{"type":"automation","workflowName":"Release checklist"}]}}""",
                    ),
                ),
            )
            val batch = fixture.service.historyCatchUp(mapOf(CHAT_PERSONAL to HistoryCursor()))
            val page = fixture.service.historyRows(CHAT_PERSONAL, HistoryCursor())
            assertEquals(listOf(HISTORY_RUN), batch.events.getValue(CHAT_PERSONAL).map { it.id })
            assertEquals(batch.events.getValue(CHAT_PERSONAL), page.rows)
        }
    }

    @Test
    fun installedCreateAndSendUse201CanonicalDefaultsAndOriginalInputStatus() = runTest {
        ComposerApiFixture().use { fixture ->
            assertTrue(fixture.service.newChatReady())
            val thread = UUID.randomUUID().toString()
            val created =
                fixture.service.createThread(
                    CreateThreadRequest(
                        projectId = CHAT_PROJECT,
                        clientThreadId = thread,
                        eventId = UUID.randomUUID().toString(),
                    ),
                )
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
            assertEquals(send.prompt, wire.getValue("prompt").jsonPrimitive.content)
            val observed = fixture.service.observeInput(thread, checkNotNull(send.clientEventId))
            assertEquals(TextDisposition.Queued, observed.disposition)
            assertEquals(send.clientEventId, observed.eventId)
            assertTrue(
                fixture.requests.all { it.getHeader("Authorization") == "Bearer fixture-token" },
            )
        }
    }

    @Test
    fun disconnectedAcceptanceIsObservedWithoutAutomaticPostReplay() = runTest {
        ComposerApiFixture().use { fixture ->
            fixture.disconnectSend = true
            val request = input(CHAT_PERSONAL)
            try {
                fixture.service.sendInput(request)
                fail("Response should disconnect")
            } catch (_: ApiFailure.Network) {}
            assertEquals(1, fixture.inputs.size)
            assertEquals(1, fixture.requests.count { it.method == "POST" })
            assertEquals(
                TextDisposition.Queued,
                fixture.service
                    .observeInput(CHAT_PERSONAL, checkNotNull(request.clientEventId))
                    .disposition,
            )
            fixture.disconnectSend = false
            assertEquals(CHAT_PERSONAL, fixture.service.sendInput(request).threadId)
            assertEquals(1, fixture.inputs.size)
            assertEquals(2, fixture.requests.count { it.method == "POST" })
        }
    }

    @Test
    fun unavailableStatusAndRejectedInputRemainDifferentCanonicalObservations() = runTest {
        ComposerApiFixture().use { fixture ->
            val request = input(CHAT_PERSONAL)
            assertNull(
                fixture.service
                    .observeInput(CHAT_PERSONAL, checkNotNull(request.clientEventId))
                    .disposition,
            )
            fixture.service.sendInput(request)
            fixture.inputDisposition = "rejected"
            assertEquals(
                TextDisposition.Rejected,
                fixture.service
                    .observeInput(CHAT_PERSONAL, checkNotNull(request.clientEventId))
                    .disposition,
            )
            for ((wire, expected) in
                mapOf(
                    "consumed" to TextDisposition.Consumed,
                    "completed" to TextDisposition.Completed,
                    "failed" to TextDisposition.Failed,
                    "cancelled" to TextDisposition.Cancelled,
                    "revoked" to TextDisposition.Revoked,
                )) {
                fixture.inputDisposition = wire
                val observed =
                    fixture.service.observeInput(CHAT_PERSONAL, checkNotNull(request.clientEventId))
                assertEquals(request.clientEventId, observed.eventId)
                assertEquals(expected, observed.disposition)
            }
        }
    }
}
