package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.SaveThreadDraft
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.api.generated.SendRequestVariant4
import ai.okou.android.api.generated.SendRequestVariant4DestinationVariant1
import ai.okou.android.api.generated.SendRequestVariant4DestinationVariant1Kind
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

class CanonicalChatComposerServiceTest {
    @get:Rule val files = TemporaryFolder()
    private val cached = mutableListOf<Pair<ChatAttachmentReference, File>>()

    private fun withComposer(test: suspend MockWebServer.(CanonicalChatComposerService) -> Unit) =
        runTest {
            withMockApiTransport { server, transport ->
                SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                    server.test(
                        CanonicalChatComposerService(
                            ApiClient(transport),
                            transfers,
                            allowLoopbackCleartext = true,
                            onUploaded = { reference, file -> cached += reference to file },
                        ),
                    )
                }
            }
        }

    @Test
    fun newChatReadyChecksOnlyActiveOrganizationMembership() = withComposer { service ->
        enqueueBody(
            """{"needsOnboarding":true,"onboardingComplete":false,"isAdmin":true,"hasOrg":true}""",
            """{"needsOnboarding":false,"onboardingComplete":true,"isAdmin":false,"hasOrg":true}""",
            """{"needsOnboarding":true,"onboardingComplete":false,"isAdmin":false,"hasOrg":false}""",
        )
        assertTrue(service.newChatReady())
        assertTrue(service.newChatReady())
        assertFalse(service.newChatReady())
        repeat(3) { requireRequest("GET", "/api/onboarding/status") }
    }

    @Test
    fun templatesAndProjectSkillsUseTheWorkspaceClient() = withComposer { service ->
        enqueueJson(ComposerTemplateFixture.Builtins, ComposerTemplateFixture.Workspace)
        val templates = service.templateService
        assertEquals("deck:review", templates.builtins().choices().first().id)
        assertEquals(ComposerTemplateFixture.CustomId, templates.workspace().choices().single().id)
        enqueueJson("""{"projectId":"$CHAT_PROJECT","revision":"r1","skills":[]}""")
        assertEquals(CHAT_PROJECT, service.projectSkills(CHAT_PROJECT).projectId)
        for (path in
            listOf(
                "/api/builtin-templates",
                "/api/user-templates",
                "/api/projects/$CHAT_PROJECT/skills",
            )) {
            assertEquals("Bearer token", requireRequest("GET", path).getHeader("Authorization"))
        }
    }

    @Test
    fun realtimeDraftPutPreservesTheSignedSnapshotAndReturnsTheReceipt() = withComposer { service ->
        val jsonText = """{"epoch":3,"revision":4,"ydoc":"AAA=","signature":"${"a".repeat(64)}"}"""
        val sync = parseJsonObject(jsonText)

        val body =
            parseJsonObject(
                """{"draftUserMessage":{"version":1,"parts":[
                    {"type":"text","text":"hello"},
                    {"type":"workspace_file","workspaceId":"$CHAT_PROJECT","path":"docs","entryKind":"directory"}
                ]},"draftAttachments":null,"sync":$sync,"sent":false}""",
            )

        for ((target, path) in
            listOf(
                ServerDraftTarget() to "/api/chat-drafts/composer",
                ServerDraftTarget(CHAT_PERSONAL) to "/api/chat-threads/$CHAT_PERSONAL/draft",
            )) {
            enqueueJson(body.toString(), """{"sync":$sync,"refresh":true}""")
            assertEquals(body, service.composerDraft(target))
            requireRequest("GET", path)
            val result = service.commitDraft(target, body)
            assertEquals(sync, Json.encodeToJsonElement(result.sync))
            assertTrue(result.refresh)
            assertEquals(body, parseJsonObject(requireRequest("PUT", path).body.readUtf8()))
        }
    }

    @Test
    fun attachmentDraftPreservesTheUploadedReferenceAndText() = withComposer { service ->
        val file =
            ChatAttachmentReference(CHAT_EVENT, "doc.txt", "text/plain", 3, "/artifacts/doc.txt")
        enqueue(MockResponse().setResponseCode(204))
        service.attachmentService.saveAttachmentDraft(
            ServerDraftTarget(CHAT_PERSONAL),
            "read",
            listOf(file),
        )
        val patch = requireRequest("PATCH", "/api/chat-threads/$CHAT_PERSONAL")
        val body = parseJsonObject(patch.body.readUtf8())
        val expected =
            parseJsonObject(
                """{"draftUserMessage":{"version":1,"parts":[
                    {"type":"text","text":"read"},
                    {"type":"file","fileId":"$CHAT_EVENT","filenameSnapshot":"doc.txt","contentType":"text/plain"}
                ]},"draftAttachments":[
                    {"id":"$CHAT_EVENT","url":"/artifacts/doc.txt","filename":"doc.txt","contentType":"text/plain","size":3}
                ]}""",
            )
        assertEquals(
            Json.decodeFromJsonElement<SaveThreadDraft>(expected),
            Json.decodeFromJsonElement<SaveThreadDraft>(body),
        )
    }

    @Test
    fun directAndMultipartUploadsUseCanonicalCompletionWithoutSigningApiCredentials() =
        withComposer { service ->
            val id = UUID.randomUUID().toString()
            val artifact = "/artifacts/de14229e13894503b4f8bb96d59656d6.bin"
            val base = url("/").toString().trimEnd('/')
            val chunk = 5 * 1024 * 1024L
            val sizeFor = mapOf("direct.bin" to 3L, "multipart.bin" to chunk + 3L)
            fun metadata(name: String) =
                """"id":"$id","filename":"$name","contentType":"application/octet-stream","size":${sizeFor.getValue(name)},"url":"$artifact""""
            enqueueJson(
                """{${metadata("direct.bin")},"uploadUrl":"$base/put/direct","uploadHeaders":{"x-amz-meta-chat":"android"}}""",
                "",
                "{${metadata("direct.bin")}}",
                """{${metadata("multipart.bin")},"multipart":{"uploadId":"test-upload","partSize":$chunk,"parts":[{"partNumber":1,"uploadUrl":"$base/put/part1"},{"partNumber":2,"uploadUrl":"$base/put/part2"}]}}""",
                "",
                "",
                """{"id":"$id","url":"$artifact"}""",
            )
            for ((name, size) in sizeFor) {
                val key = UUID.randomUUID().toString()
                val staged = files.newFile(key)
                RandomAccessFile(staged, "rw").use {
                    it.setLength(size)
                    it.seek(size - 1)
                    it.write(42)
                }
                val uploaded =
                    service.attachmentService.uploadChatAttachment(
                        staged,
                        DraftChatAttachment(
                            key,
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
                assertEquals(uploaded to staged, cached.last())
            }
            assertEquals(2, cached.size)
            val requests = List(requestCount) { requireRequest() }
            val prepares =
                requests
                    .filter { it.path == "/api/uploads/prepare" }
                    .map { parseJsonObject(it.body.readUtf8()) }
            assertEquals(
                listOf(
                    parseJsonObject(
                        """{"filename":"direct.bin","contentType":"application/octet-stream","size":3}""",
                    ),
                    parseJsonObject(
                        """{"filename":"multipart.bin","contentType":"application/octet-stream","size":${chunk + 3},"multipart":true}""",
                    ),
                ),
                prepares,
            )
            val transfers = requests.filter { it.method == "PUT" }
            val transfersByPath = transfers.associateBy { it.requestUrl!!.encodedPath }
            assertEquals(setOf("/put/direct", "/put/part1", "/put/part2"), transfersByPath.keys)
            assertEquals(3L, transfersByPath.getValue("/put/direct").bodySize)
            assertEquals(chunk, transfersByPath.getValue("/put/part1").bodySize)
            assertEquals(3L, transfersByPath.getValue("/put/part2").bodySize)
            assertEquals(42, transfersByPath.getValue("/put/direct").body[2].toInt())
            assertEquals(0, transfersByPath.getValue("/put/part1").body[chunk - 1].toInt())
            assertEquals(42, transfersByPath.getValue("/put/part2").body[2].toInt())
            assertEquals(
                "android",
                transfersByPath.getValue("/put/direct").getHeader("x-amz-meta-chat"),
            )
            assertTrue(transfers.all { it.getHeader("Authorization") == null })
            assertTrue(
                requests
                    .filter { it.method == "POST" }
                    .all { it.getHeader("Authorization")?.startsWith("Bearer ") == true },
            )
            val paths = requests.map { it.requestUrl!!.encodedPath }
            assertEquals(7, paths.size)
            assertEquals(
                listOf(
                    "/api/uploads/prepare",
                    "/put/direct",
                    "/api/uploads/complete",
                    "/api/uploads/prepare",
                ),
                paths.subList(0, 4),
            )
            assertEquals(setOf("/put/part1", "/put/part2"), paths.subList(4, 6).toSet())
            assertEquals("/api/uploads/multipart/complete", paths[6])
        }

    @Test
    fun voiceRequiresPrivateStorageAndOnlyConfirmedUploadsReachTheCache() =
        withComposer { service ->
            val file = files.newFile("clip.ogg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val clip =
                DraftChatAttachment(
                    CHAT_EVENT,
                    file.name,
                    "audio/ogg",
                    file.length(),
                    staged = true,
                    voice = true,
                )
            val metadata =
                """"id":"$CHAT_EVENT","filename":"clip.ogg","contentType":"audio/ogg","size":3,"url":"/artifacts/clip.ogg""""
            val prepare = """{$metadata,"uploadUrl":"${url("/put/clip")}","uploadHeaders":{}}"""
            enqueueJson(prepare, "", "{${metadata.replace(CHAT_EVENT, HISTORY_LAST_EVENT)}}")
            expectFailure<ApiFailure.IncompatibleResponse> {
                service.attachmentService.uploadChatAttachment(file, clip) {}
            }
            assertTrue(cached.isEmpty())

            enqueueJson(prepare, "", "{$metadata}")
            val progress = mutableListOf<Int>()
            val uploaded =
                service.attachmentService.uploadChatAttachment(file, clip) { progress += it }
            assertEquals(listOf(uploaded to file), cached)
            assertEquals(0, progress.first())
            assertEquals(100, progress.last())
            val expectedPrepare =
                parseJsonObject(
                    """{"filename":"clip.ogg","contentType":"audio/ogg","size":3,"requirePrivateArtifact":true}""",
                )
            repeat(2) {
                val body = requireRequest("POST", "/api/uploads/prepare").body.readUtf8()
                assertEquals(expectedPrepare, parseJsonObject(body))
                assertNull(requireRequest("PUT", "/put/clip").getHeader("Authorization"))
                requireRequest("POST", "/api/uploads/complete")
            }
        }

    @Test
    fun firstAndExistingMessagesPreserveTheirOriginalDeliveryIds() = withComposer { service ->
        val message = wireMessage(listOf(textDraftPart("hello")))
        val first =
            SendRequestVariant4(
                prompt = "hello",
                clientThreadId = CHAT_PERSONAL,
                chatThreadEventId = HISTORY_LAST_EVENT,
                chatThreadSortEventId = CHAT_PROJECT,
                clientEventId = CHAT_EVENT,
                userMessage = message,
                hasTextContent = true,
                destination =
                    SendRequestVariant4DestinationVariant1(
                        SendRequestVariant4DestinationVariant1Kind.OUTSIDE,
                    ),
            )
        val existing =
            SendRequestVariant1(
                prompt = "hello",
                threadId = CHAT_IN_PROJECT,
                clientEventId = HISTORY_RUN,
                chatThreadSortEventId = CHAT_EVENT,
                userMessage = message,
                hasTextContent = true,
            )
        enqueue("""{"threadId":"$CHAT_PERSONAL"}""".toJsonResponse(201))
        enqueue("""{"threadId":"$CHAT_IN_PROJECT"}""".toJsonResponse(201))
        assertEquals(CHAT_PERSONAL, service.sendFirstInput(first).threadId)
        assertEquals(CHAT_IN_PROJECT, service.sendInput(existing).threadId)
        for (body in listOf(Json.encodeToJsonElement(first), Json.encodeToJsonElement(existing))) {
            val sent = requireRequest("POST", "/api/chat/events")
            assertEquals("Bearer token", sent.getHeader("Authorization"))
            assertEquals(body, parseJsonObject(sent.body.readUtf8()))
        }
    }

    private fun statusBody(
        status: String,
        thread: String = CHAT_PERSONAL,
        event: String = CHAT_EVENT,
    ): String {
        val terminal = status in setOf("completed", "failed", "cancelled")
        val run = if (terminal || status == "consumed") JsonPrimitive(HISTORY_RUN) else JsonNull
        val end =
            if (terminal)
                """{"eventId":"$HISTORY_LAST_EVENT","seqId":42,"createdAt":"$CHAT_DATE"}"""
            else "null"
        return """{"threadId":"$thread","eventId":"$event","input":null,"replacement":null,"status":"$status","runId":$run,"terminal":$end}"""
    }

    @Test
    fun unavailableIsDistinctFromRejectionsAndTerminalDispositions() = withComposer { service ->
        for ((status, disposition) in
            mapOf(
                "unavailable" to null,
                "queued" to TextDisposition.Queued,
                "rejected" to TextDisposition.Rejected,
                "revoked" to TextDisposition.Revoked,
                "consumed" to TextDisposition.Consumed,
                "completed" to TextDisposition.Completed,
                "failed" to TextDisposition.Failed,
                "cancelled" to TextDisposition.Cancelled,
            )) {
            enqueueJson(statusBody(status))
            assertEquals(
                InputObservation(CHAT_PERSONAL, CHAT_EVENT, disposition),
                service.observeInput(CHAT_PERSONAL, CHAT_EVENT),
            )
            requireRequest("GET", "/api/chat-threads/$CHAT_PERSONAL/inputs/$CHAT_EVENT/status")
        }
    }

    @Test
    fun observationsForAnotherThreadOrEventCannotConfirmThePendingSend() = withComposer { service ->
        enqueueJson(
            statusBody("queued", thread = CHAT_IN_PROJECT),
            statusBody("completed", event = HISTORY_LAST_EVENT),
        )
        repeat(2) {
            expectFailure<ApiFailure.IncompatibleResponse> {
                service.observeInput(CHAT_PERSONAL, CHAT_EVENT)
            }
        }
    }
}
