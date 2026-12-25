@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.ChatReplayFixture.chatRow
import ai.okou.android.ChatReplayFixture.uuid
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal class ComposerMentionResourceTest {
    private val computer = ComposerMentionTarget.Computer(MentionDeviceId, "Weekly")
    private val artifact = ComposerMentionTarget.Artifact(MentionArtifactId, "Weekly")

    @Test
    fun aProjectNeedsVisibleConfirmedMembershipAndAnExistingChatUsesItself() {
        val thread = testConfirmedChat(CHAT_IN_PROJECT, title = null, projectId = CHAT_PROJECT)
        val other = thread.copy(id = CHAT_PERSONAL)
        val project = ConfirmedProject(CHAT_PROJECT, "Research", CHAT_DATE, CHAT_DATE)
        val projectList = ProjectListUiState(rows = listOf(project))
        val chats =
            ChatListUiState(projectList = projectList, confirmedThreads = listOf(other, thread))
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
        assertNull(chats.withUpdates(projectList = ProjectListUiState()).mentionProject(existing))
        val hidden = thread.copy(hidden = true)
        assertNull(
            chats.withUpdates(confirmedThreads = listOf(other, hidden)).mentionProject(existing),
        )
        assertNull(chats.withUpdates(confirmedThreads = listOf(hidden)).mentionProject(new))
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
    fun emptyQueryListsLoadedProjectsAndVisibleTitledChats() {
        val project = ComposerMentionTarget.Project(CHAT_PROJECT, "Research")
        val chat = ComposerMentionTarget.Chat(CHAT_PERSONAL, "Release plan")
        val confirmed = testConfirmedChat(title = chat.title)
        val source =
            composerMentionSource(
                listOf(ConfirmedProject(CHAT_PROJECT, project.title, CHAT_DATE, CHAT_DATE)),
                listOf(
                    confirmed.copy(id = CHAT_IN_PROJECT, hidden = true),
                    confirmed.copy(title = null),
                    confirmed.copy(title = ""),
                    confirmed,
                ),
            )
        assertEquals(listOf(project, chat), source.candidates("").map { it.target })
    }

    @Test
    fun insertingAmongVoiceFilesAndAnExcerptPreservesTheDistinctWireParts() {
        val original =
            parseJsonObject(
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
            testConfirmedChat(hiddenThreadId, "Hidden note", CHAT_PROJECT, hidden = true)
        val secondMember =
            testConfirmedChat(CHAT_PERSONAL, title = "Design chat", projectId = secondProjectId)
        val projectOne = ConfirmedProject(CHAT_PROJECT, "Research", CHAT_DATE, CHAT_DATE)
        val projectTwo = ConfirmedProject(secondProjectId, "Design", CHAT_DATE, CHAT_DATE)
        val chatListUiState =
            ChatListUiState(
                projectList = ProjectListUiState(rows = listOf(projectOne, projectTwo)),
                confirmedThreads = listOf(hiddenMember, untitledMember, secondMember),
            )
        val listState = MutableStateFlow(chatListUiState)
        val directory = listState.composerMentionDirectory()
        val firstDest = MentionDestination(null, DraftSendDestination(CHAT_PROJECT), false)
        val secondDest = MentionDestination(null, DraftSendDestination(secondProjectId), false)

        assertEquals(0, listState.subscriptionCount.value)
        val observation = directory.observe(firstDest)
        assertEquals(
            MentionProject(CHAT_PROJECT, CHAT_IN_PROJECT, setOf(CHAT_IN_PROJECT)),
            observation.initial.project,
        )
        val expectedChat = ComposerMentionTarget.Chat(CHAT_PERSONAL, "Design chat")
        assertEquals(
            listOf(expectedChat),
            observation.initial.local.rankChats("", 6).map { it.target },
        )
        val expectedProject = MentionProject(secondProjectId, CHAT_PERSONAL, setOf(CHAT_PERSONAL))
        assertEquals(expectedProject, directory.observe(secondDest).initial.project)
        assertNull(directory.observe(secondDest.copy(unavailable = true)).initial.project)

        val observed = mutableListOf<ComposerMentionCatalog>()
        val job =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                observation.updates.collect { observed += it }
            }
        try {
            // Stable initial read is not re-emitted on the first StateFlow emission.
            assertTrue(observed.isEmpty())
            assertEquals(1, listState.subscriptionCount.value)

            // Unrelated chat-list state updates must not emit duplicate mention snapshots.
            listState.value = listState.value.withUpdates(filter = ChatListFilter.Archived)
            assertTrue(observed.isEmpty())

            // Hiding the only visible member clears the derived project anchor immediately.
            listState.value =
                listState.value.withUpdates(
                    confirmedThreads =
                        listOf(hiddenMember, untitledMember.copy(hidden = true), secondMember),
                )
            assertEquals(1, observed.size)
            assertNull(observed.last().project)
            assertNull(observation.currentProject())
        } finally {
            job.cancel()
        }
        assertEquals(0, listState.subscriptionCount.value)
    }

    @Test
    fun mentionObservationDeliversPreCollectionChangesAndHandlesLifecycleRestarts() = runTest {
        val firstChat = testConfirmedChat(CHAT_PERSONAL, title = "First chat")
        val secondChat = testConfirmedChat(CHAT_IN_PROJECT, title = "Second chat")
        val thirdChat = testConfirmedChat(uuid(3), title = "Third chat")
        val initialState = ChatListUiState(confirmedThreads = listOf(firstChat))
        val secondState = initialState.withUpdates(confirmedThreads = listOf(firstChat, secondChat))
        val thirdState =
            initialState.withUpdates(confirmedThreads = listOf(firstChat, secondChat, thirdChat))
        val listState = MutableStateFlow(initialState)
        val directory = listState.composerMentionDirectory()
        val dest = MentionDestination(null, DraftSendDestination(), false)

        // Mutate after observe() and before flow collection starts.
        val observation = directory.observe(dest)
        assertEquals(
            listOf(ComposerMentionTarget.Chat(CHAT_PERSONAL, "First chat")),
            observation.initial.local.rankChats("", 6).map { it.target },
        )
        listState.value = secondState

        val observed = mutableListOf<ComposerMentionCatalog>()
        var job =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                observation.updates.collect { observed += it }
            }
        try {
            assertEquals(1, observed.size)
            assertEquals(
                listOf("First chat", "Second chat"),
                observed.last().local.rankChats("", 6).map { it.target.title },
            )

            // Replacing with a distinct list containing identical rows suppresses duplicate work.
            listState.value =
                listState.value.withUpdates(confirmedThreads = listOf(firstChat, secondChat))
            assertEquals(1, observed.size)
        } finally {
            job.cancel()
        }
        assertEquals(0, listState.subscriptionCount.value)

        // Restarting collection with unchanged state does not re-emit.
        job =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                observation.updates.collect { observed += it }
            }
        try {
            assertEquals(1, observed.size)
        } finally {
            job.cancel()
        }

        // Reverting to the original initial state while stopped must emit on resume.
        listState.value = initialState
        job =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                observation.updates.collect { observed += it }
            }
        try {
            assertEquals(2, observed.size)
            assertEquals(
                listOf("First chat"),
                observed.last().local.rankChats("", 6).map { it.target.title },
            )
            listState.value = thirdState
            assertEquals(3, observed.size)
            assertEquals(
                listOf("First chat", "Second chat", "Third chat"),
                observed.last().local.rankChats("", 6).map { it.target.title },
            )
        } finally {
            job.cancel()
        }
        assertEquals(0, listState.subscriptionCount.value)
    }

    @Test
    fun mentionDirectoryRevalidatesSelectedTargetAgainstCurrentAuthorizedState() {
        val project = ConfirmedProject(CHAT_PROJECT, "Research", CHAT_DATE, CHAT_DATE)
        val nonStrictId = "11111111-1111-0111-8111-111111111111"
        val visibleChat =
            testConfirmedChat(CHAT_IN_PROJECT, title = "Alpha chat", projectId = CHAT_PROJECT)
        val hiddenChat = testConfirmedChat(CHAT_PERSONAL, title = "Hidden chat", hidden = true)
        val nonStrictChat = testConfirmedChat(nonStrictId, title = "Legacy chat")
        val listState =
            MutableStateFlow(
                ChatListUiState(
                    projectList = ProjectListUiState(rows = listOf(project)),
                    confirmedThreads = listOf(visibleChat, hiddenChat, nonStrictChat),
                ),
            )
        val directory = listState.composerMentionDirectory()
        val dest = MentionDestination(CHAT_IN_PROJECT, DraftSendDestination(), false)
        val observation = directory.observe(dest)

        val alphaTarget = ComposerMentionTarget.Chat(CHAT_IN_PROJECT, "Alpha chat")
        val projectTarget = ComposerMentionTarget.Project(CHAT_PROJECT, "Research")
        val expectedProject = MentionProject(CHAT_PROJECT, CHAT_IN_PROJECT, setOf(CHAT_IN_PROJECT))

        assertTrue(directory.containsChat(alphaTarget))
        assertFalse(
            directory.containsChat(ComposerMentionTarget.Chat(CHAT_PERSONAL, "Hidden chat")),
        )
        assertFalse(directory.containsChat(ComposerMentionTarget.Chat(CHAT_IN_PROJECT, "")))
        assertFalse(directory.containsChat(ComposerMentionTarget.Chat(nonStrictId, "Legacy chat")))
        assertTrue(directory.containsProject(projectTarget))
        assertFalse(
            directory.containsProject(
                ComposerMentionTarget.Project(CHAT_PROJECT, "a".repeat(121)),
            ),
        )
        assertFalse(directory.containsProject(ComposerMentionTarget.Project(nonStrictId, "Bad")))
        assertEquals(expectedProject, observation.currentProject())

        // Revoking, renaming, or hiding before selection immediately fails revalidation.
        listState.value =
            listState.value.withUpdates(
                projectList =
                    ProjectListUiState(rows = listOf(project.copy(name = "Renamed research"))),
                confirmedThreads = listOf(visibleChat.copy(title = "Renamed chat")),
            )
        assertFalse(directory.containsChat(alphaTarget))
        assertTrue(
            directory.containsChat(ComposerMentionTarget.Chat(CHAT_IN_PROJECT, "Renamed chat")),
        )
        assertFalse(directory.containsProject(projectTarget))
        assertTrue(
            directory.containsProject(
                ComposerMentionTarget.Project(CHAT_PROJECT, "Renamed research"),
            ),
        )
        assertEquals(expectedProject, observation.currentProject())

        // Hiding the project thread revokes the active project anchor immediately.
        listState.value =
            listState.value.withUpdates(confirmedThreads = listOf(visibleChat.copy(hidden = true)))
        assertNull(observation.currentProject())
    }

    @Test
    fun workspaceLocalCatalogMatchesListCatalogRankingAndEmptyState() {
        val nonStrictId = "11111111-1111-0111-8111-111111111111"
        val projects =
            listOf(
                ConfirmedProject(nonStrictId, "Research invalid id", CHAT_DATE, CHAT_DATE),
                ConfirmedProject(uuid(100), "a".repeat(121), CHAT_DATE, CHAT_DATE),
                ConfirmedProject(uuid(101), "A Research", CHAT_DATE, CHAT_DATE),
                ConfirmedProject(uuid(102), "RESEARCH notes", CHAT_DATE, CHAT_DATE),
                ConfirmedProject(uuid(103), "Research archive", CHAT_DATE, CHAT_DATE),
                ConfirmedProject(uuid(104), "Fourth research", CHAT_DATE, CHAT_DATE),
                ConfirmedProject(uuid(105), "İstanbul guide", CHAT_DATE, CHAT_DATE),
            )
        val chats =
            listOf(
                testConfirmedChat(uuid(200), title = "Research hidden", hidden = true),
                testConfirmedChat(uuid(201), title = null),
                testConfirmedChat(uuid(202), title = ""),
                testConfirmedChat(nonStrictId, title = "Research bad uuid"),
                testConfirmedChat(uuid(203), title = "Prior research"),
                testConfirmedChat(uuid(204), title = "Research chat"),
                testConfirmedChat(uuid(205), title = "research notes"),
                testConfirmedChat(uuid(206), title = "Research follow-up"),
                testConfirmedChat(uuid(207), title = "Research 4"),
                testConfirmedChat(uuid(208), title = "Weekly summary"),
            )
        val workspaceSource = composerMentionSource(projects, chats)
        val expectedListSource =
            ComposerMentionSource(
                projects =
                    projects.mapNotNull {
                        ComposerMentionTarget.Project(it.id, it.name)
                            .takeIf(ComposerMentionTarget::isValidMention)
                    },
                chats =
                    chats.mapNotNull {
                        val title = it.title?.takeIf(String::isNotEmpty)
                        if (it.hidden == true || title == null) null
                        else
                            ComposerMentionTarget.Chat(it.id, title)
                                .takeIf(ComposerMentionTarget::isValidMention)
                    },
            )
        for (query in listOf("", "research", "WEEK", "guide", "istanbul", "nonexistent")) {
            assertEquals(
                "query=$query",
                expectedListSource.candidates(query),
                workspaceSource.candidates(query),
            )
        }
        val expandedMatch = workspaceSource.candidates("guide").single()
        assertEquals(
            ComposerMentionTarget.Project(uuid(105), "İstanbul guide"),
            expandedMatch.target,
        )
        assertNull(expandedMatch.match)
        assertEquals(expectedListSource.isEmpty, workspaceSource.isEmpty)
        assertTrue(
            composerMentionSource(
                    listOf(ConfirmedProject(nonStrictId, "Invalid", CHAT_DATE, CHAT_DATE)),
                    listOf(
                        testConfirmedChat(uuid(200), title = "Hidden", hidden = true),
                        testConfirmedChat(uuid(201), title = null),
                        testConfirmedChat(nonStrictId, title = "Bad uuid"),
                    ),
                )
                .isEmpty,
        )
    }

    @Test
    fun largeFixtureAvoidsFullProjectionOnOpenEmissionSelectionAndRevocation() = runTest {
        class CountingList<T>(private val delegate: List<T>) : AbstractList<T>() {
            var reads = 0
                private set

            override val size: Int
                get() = delegate.size

            override fun get(index: Int): T {
                reads++
                return delegate[index]
            }
        }

        val rows = (1..18_000).map { i -> chatRow(uuid(i), "Thread $i", CHAT_DATE) }
        val initialRows = CountingList(rows)
        val listState = MutableStateFlow(ChatListUiState(confirmedThreads = initialRows))
        val directory = listState.composerMentionDirectory()
        val dest = MentionDestination(null, DraftSendDestination(), false)

        assertEquals(0, listState.subscriptionCount.value)
        val observation = directory.observe(dest)
        val initialCandidates = ComposerMentionSource(observation.initial.local).candidates("")
        assertEquals((1..6).map { "Thread $it" }, initialCandidates.map { it.target.title })
        assertEquals(6, initialRows.reads)

        val observed = mutableListOf<ComposerMentionCatalog>()
        val job =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                observation.updates.collect { observed += it }
            }
        try {
            // Unchanged StateFlow emission reuses the initial read with zero extra row reads.
            assertTrue(observed.isEmpty())
            assertEquals(6, initialRows.reads)

            // Selecting Thread 1 validates against current state without walking unchanged rows.
            val firstTarget = ComposerMentionTarget.Chat(uuid(1), "Thread 1")
            assertTrue(directory.containsChat(firstTarget))
            assertEquals(7, initialRows.reads)

            // Replacing inputs to hide Thread 1 revokes selection and updates top candidates.
            val revokedRows =
                CountingList(
                    rows.toMutableList().apply { this[0] = this[0].copy(hidden = true) },
                )
            listState.value = listState.value.withUpdates(confirmedThreads = revokedRows)
            assertEquals(1, observed.size)
            assertTrue(
                "Expected index-0 diff without scanning 18,000 rows, got ${revokedRows.reads}",
                revokedRows.reads <= 4,
            )
            assertFalse(directory.containsChat(firstTarget))
            val readsAfterRevocationCheck = revokedRows.reads
            val updatedCandidates = ComposerMentionSource(observed.last().local).candidates("")
            assertEquals((2..7).map { "Thread $it" }, updatedCandidates.map { it.target.title })
            assertEquals(7, revokedRows.reads - readsAfterRevocationCheck)
            val readsBeforeValidSelection = revokedRows.reads
            assertTrue(directory.containsChat(ComposerMentionTarget.Chat(uuid(2), "Thread 2")))
            assertEquals(2, revokedRows.reads - readsBeforeValidSelection)
        } finally {
            job.cancel()
        }
        assertEquals(0, listState.subscriptionCount.value)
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
        val projectList = ProjectListUiState(rows = listOf(project))
        val state = ChatListUiState(projectList = projectList, confirmedThreads = listOf(thread))
        val listState = MutableStateFlow(state)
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
            listState.value = listState.value.withUpdates(filter = ChatListFilter.Archived)
            assertEquals(1, observed.size)

            // Removing the project clears availability for both existing and new chats.
            listState.value = listState.value.withUpdates(projectList = ProjectListUiState())
            assertEquals(listOf(expected, null), observed)
            assertNull(workspaces.current(existingDest))
            assertNull(workspaces.current(newChatDest))

            // Archiving blocks new-chat skills while keeping existing chats accessible.
            listState.value =
                listState.value.withUpdates(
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
