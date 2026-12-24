@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.MentionArtifactId
import ai.okou.android.MentionDeviceId
import ai.okou.android.testConfirmedChat
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ComposerMentionResourceTest {
    private val computer = ComposerMentionTarget.Computer(MentionDeviceId, "Weekly")
    private val artifact = ComposerMentionTarget.Artifact(MentionArtifactId, "Weekly")

    @Test
    fun aProjectNeedsVisibleConfirmedMembershipAndAnExistingChatUsesItself() {
        val thread = testConfirmedChat(CHAT_IN_PROJECT, title = null, projectId = CHAT_PROJECT)
        val other = thread.copy(id = CHAT_PERSONAL)
        val project = ConfirmedProject(CHAT_PROJECT, "Research", CHAT_DATE, CHAT_DATE)
        val chats =
            ChatListUiState(
                projectList = ProjectListUiState(rows = listOf(project)),
                confirmedThreads = listOf(other, thread),
            )
        val new = MentionDestination(null, DraftSendDestination(CHAT_PROJECT), false)
        val existing = new.copy(threadId = CHAT_IN_PROJECT, destination = DraftSendDestination())
        assertEquals(CHAT_IN_PROJECT, chats.mentionProject(existing)?.anchor)
        assertEquals(CHAT_PERSONAL, chats.mentionProject(new)?.anchor)
        assertNull(chats.mentionProject(new.copy(unavailable = true)))
        assertNull(
            chats.mentionProject(
                new.copy(destination = DraftSendDestination(projectName = "Research")),
            ),
        )
        assertNull(chats.copy(projectList = ProjectListUiState()).mentionProject(existing))
        val hidden = thread.copy(hidden = true)
        assertNull(chats.copy(confirmedThreads = listOf(other, hidden)).mentionProject(existing))
        assertNull(chats.copy(confirmedThreads = listOf(hidden)).mentionProject(new))
    }

    @Test
    fun sameNameResourcesKeepBothIdsAndDoNotDisplaceLocalMatches() {
        val source =
            ComposerMentionSource(
                projects =
                    (1..6).map { ComposerMentionTarget.Project(CHAT_PROJECT, "My weekly $it") },
                chats = (1..6).map { ComposerMentionTarget.Chat(CHAT_IN_PROJECT, "Weekly $it") },
            )
        val second = artifact.copy(artifactId = CHAT_PERSONAL)
        val combined =
            source.copy(
                computers = listOf(computer),
                artifacts = listOf(artifact, second),
                sourceChats = mapOf(MentionArtifactId to "First", CHAT_PERSONAL to "Second"),
            )
        val matches = combined.candidates("WEEK")
        assertEquals(
            source.candidates("WEEK"),
            matches.filter {
                it.target is ComposerMentionTarget.Project ||
                    it.target is ComposerMentionTarget.Chat
            },
        )
        assertEquals(listOf(computer, artifact, second), matches.drop(3).take(3).map { it.target })
        assertEquals(listOf("First", "Second"), matches.mapNotNull { it.sourceChat })
        assertEquals(emptyList<MentionCandidate>(), combined.candidates("unrelated"))

        val paths =
            listOf("week.pdf", "docs/weekly.md").map {
                val file = ComposerMentionTarget.WorkspaceFile(CHAT_PROJECT, it, "file")
                MentionCandidate(file, it.indexOf("week"), null)
            }
        val connected = combined.copy(workspace = WorkspaceMentions(candidates = paths))
        assertEquals(matches + paths, connected.candidates("WEEK"))
    }

    @Test
    fun insertingAmongVoiceFilesAndAnExcerptPreservesTheDistinctWireParts() {
        val original =
            Json.parseToJsonElement(
                    """{
            "draftUserMessage":{"version":1,"parts":[
                {"type":"voice","clips":[{"fileId":"$CHAT_PERSONAL"}]},
                {"type":"text","text":"@Weekly @we"},
                {"type":"feedback","quote":"Weekly","note":[{"type":"text","text":"@we"}],
                 "source":{"type":"artifact","fileId":"$CHAT_IN_PROJECT","filenameSnapshot":"Weekly"}},
                {"type":"file","fileId":"file-1","filenameSnapshot":"Weekly","contentType":"text/plain"}
            ]},
            "draftAttachments":[{"id":"file-1","filename":"Weekly","contentType":"text/plain","size":8,"url":"/artifacts/note"}]
        }""",
                )
                .jsonObject
        val content = checkNotNull(original.editableContent())
        val gap = content.textGaps.first()
        val quote = content.feedbackBlocks.single()
        fun ComposerInlineContent.choose(target: ComposerMentionTarget): ComposerInlineContent {
            val token = checkNotNull(atSelection(TextRange(text.length)).mentionToken())
            return insertMention(token, target).content
        }
        val draft =
            EditableComposerDraft(
                textGaps = content.textGaps,
                feedbackBlocks = content.feedbackBlocks,
                attachments = content.restoreAttachments(emptyList()),
            )
        val updatedGap =
            checkNotNull(draft.withEditedBlock(gap.id, gap.inlineContent.choose(artifact)))
        val updated =
            checkNotNull(updatedGap.withEditedBlock(quote.id, quote.note.choose(computer)))
        val saved = checkNotNull(updated.draftDocument().editableContent())
        assertEquals(artifact, saved.textGaps.first().mentions.single().target)
        assertEquals(computer, saved.feedbackBlocks.single().noteMentions.single().target)
        val expected =
            Json.parseToJsonElement(
                """{"version":1,"parts":[
            {"type":"voice","clips":[{"fileId":"$CHAT_PERSONAL"}]},
            {"type":"text","text":"@Weekly "},
            {"type":"artifact","artifactId":"$MentionArtifactId","titleSnapshot":"Weekly"},
            {"type":"feedback","quote":"Weekly","note":[
                {"type":"remote_device","deviceId":"$MentionDeviceId","nameSnapshot":"Weekly"}
            ],"source":{"type":"artifact","fileId":"$CHAT_IN_PROJECT","filenameSnapshot":"Weekly"}},
            {"type":"file","fileId":"file-1","filenameSnapshot":"Weekly","contentType":"text/plain"}
        ]}""",
            )
        assertEquals(expected, Json.encodeToJsonElement(wireMessage(updated.sendMessageParts())))
    }

    @Test
    fun workspaceMentionDirectoryDerivesAnchorMembersAndReactsToChangedDestination() = runTest {
        val secondProjectId = "6b50469e-8fd4-4c5c-96f9-473cc58df1a2"
        val hiddenThreadId = "86e4a8f1-9222-4a2b-85a6-a3d33b86d421"
        val untitledMember =
            testConfirmedChat(CHAT_IN_PROJECT, title = null, projectId = CHAT_PROJECT)
        val hiddenMember =
            testConfirmedChat(
                hiddenThreadId,
                title = "Hidden note",
                projectId = CHAT_PROJECT,
                hidden = true,
            )
        val secondMember =
            testConfirmedChat(CHAT_PERSONAL, title = "Design chat", projectId = secondProjectId)
        val projectOne = ConfirmedProject(CHAT_PROJECT, "Research", CHAT_DATE, CHAT_DATE)
        val projectTwo = ConfirmedProject(secondProjectId, "Design", CHAT_DATE, CHAT_DATE)
        val listState =
            MutableStateFlow(
                ChatListUiState(
                    projectList = ProjectListUiState(rows = listOf(projectOne, projectTwo)),
                    confirmedThreads = listOf(hiddenMember, untitledMember, secondMember),
                ),
            )
        val directory = listState.composerMentionDirectory()
        val firstDest = MentionDestination(null, DraftSendDestination(CHAT_PROJECT), false)
        val secondDest = MentionDestination(null, DraftSendDestination(secondProjectId), false)

        val observed = mutableListOf<ComposerMentionCatalog>()
        val job =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                directory.catalog(firstDest).collect { observed += it }
            }
        try {
            assertEquals(1, observed.size)
            assertEquals(
                MentionProject(CHAT_PROJECT, CHAT_IN_PROJECT, setOf(CHAT_IN_PROJECT)),
                observed.single().project,
            )
            assertEquals(
                listOf(ComposerMentionTarget.Chat(CHAT_PERSONAL, "Design chat")),
                observed.single().chats,
            )
            assertEquals(
                MentionProject(secondProjectId, CHAT_PERSONAL, setOf(CHAT_PERSONAL)),
                directory.currentCatalog(secondDest).project,
            )
            assertNull(directory.currentCatalog(secondDest.copy(unavailable = true)).project)

            // Unrelated chat-list state updates must not emit duplicate mention snapshots.
            listState.value = listState.value.copy(filter = ChatListFilter.Archived)
            assertEquals(1, observed.size)

            // Hiding the only visible member clears the derived project anchor immediately.
            listState.value =
                listState.value.copy(
                    confirmedThreads =
                        listOf(hiddenMember, untitledMember.copy(hidden = true), secondMember),
                )
            assertEquals(2, observed.size)
            assertNull(observed.last().project)
            assertNull(directory.currentCatalog(firstDest).project)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun workspaceMentionInvalidationsOnlyForwardDeviceAndArtifactSignals() = runTest {
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 4)
        val received = mutableListOf<ComposerMentionInvalidation>()
        val job =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                changes.composerMentionInvalidations().collect { received += it }
            }
        try {
            val researchProject =
                MentionProject(CHAT_PROJECT, CHAT_IN_PROJECT, setOf(CHAT_IN_PROJECT))
            val otherProject = MentionProject(CHAT_PROJECT, CHAT_PERSONAL, setOf(CHAT_PERSONAL))

            changes.tryEmit(ChatChanges(billing = true, runModels = true, wallet = true))
            assertTrue(received.isEmpty())

            changes.tryEmit(ChatChanges(remoteDevices = true))
            assertEquals(1, received.size)
            assertTrue(received.last().refreshDevices)
            assertFalse(received.last().invalidatesArtifacts(researchProject))

            changes.tryEmit(ChatChanges(artifactThreads = setOf(CHAT_IN_PROJECT)))
            assertEquals(2, received.size)
            assertFalse(received.last().refreshDevices)
            assertTrue(received.last().invalidatesArtifacts(researchProject))
            assertFalse(received.last().invalidatesArtifacts(otherProject))

            changes.tryEmit(ChatChanges(resync = true))
            assertEquals(3, received.size)
            assertTrue(received.last().refreshDevices)
            assertTrue(received.last().invalidatesArtifacts(otherProject))
        } finally {
            job.cancel()
        }
    }

    @Test
    fun composerSkillWorkspacesTracksDestinationAndIgnoresUnrelatedListChanges() = runTest {
        val project =
            ConfirmedProject(
                CHAT_PROJECT,
                "Research",
                CHAT_DATE,
                CHAT_DATE,
                connectionId = "conn-1",
                path = "/repo",
            )
        val thread = testConfirmedChat(CHAT_IN_PROJECT, title = "Chat", projectId = CHAT_PROJECT)
        val listState =
            MutableStateFlow(
                ChatListUiState(
                    projectList = ProjectListUiState(rows = listOf(project)),
                    confirmedThreads = listOf(thread),
                ),
            )
        val workspaces = listState.composerSkillWorkspaces()
        val existingDest = MentionDestination(CHAT_IN_PROJECT, DraftSendDestination(), false)
        val newChatDest = MentionDestination(null, DraftSendDestination(CHAT_PROJECT), false)
        val observed = mutableListOf<SkillProject?>()
        val job =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                workspaces.observe(existingDest).collect { observed += it }
            }
        try {
            val expected = SkillProject(CHAT_PROJECT, "conn-1", "/repo")
            assertEquals(listOf(expected), observed)
            assertEquals(expected, workspaces.current(existingDest))
            assertEquals(expected, workspaces.current(newChatDest))
            assertNull(workspaces.current(newChatDest.copy(unavailable = true)))

            // Unrelated filter changes do not re-emit the skill workspace.
            listState.value = listState.value.copy(filter = ChatListFilter.Archived)
            assertEquals(1, observed.size)

            // An in-flight move hides the existing chat's skill workspace until confirmed.
            listState.value =
                listState.value.copy(
                    inFlightProjectMoves = mapOf(CHAT_IN_PROJECT to setOf(CHAT_PROJECT)),
                )
            assertEquals(listOf(expected, null), observed)
            assertNull(workspaces.current(existingDest))

            // Deleting the project also clears availability.
            listState.value =
                listState.value.copy(
                    inFlightProjectMoves = emptyMap(),
                    projectList =
                        ProjectListUiState(
                            rows = listOf(project),
                            pendingDeletes = mapOf(CHAT_PROJECT to "op-1"),
                        ),
                )
            assertEquals(2, observed.size)
            assertNull(workspaces.current(existingDest))
            assertNull(workspaces.current(newChatDest))

            // Archiving blocks new-chat skills while keeping existing chats accessible.
            listState.value =
                listState.value.copy(
                    projectList = ProjectListUiState(rows = listOf(project.copy(archived = true))),
                )
            assertEquals(listOf(expected, null, expected), observed)
            assertEquals(expected, workspaces.current(existingDest))
            assertNull(workspaces.current(newChatDest))
        } finally {
            job.cancel()
        }
    }
}
