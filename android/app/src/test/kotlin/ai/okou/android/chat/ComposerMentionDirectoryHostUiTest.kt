package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.artifacts.refreshArtifactDirectory
import ai.okou.android.auth.WorkspaceFeatureSwitches
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.AnnotatedString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ComposerMentionDirectoryHostUiTest : ActivityFileFixture() {
    private fun openComposerField(model: ChatComposerModel, target: ComposerTarget) {
        compose.runOnUiThread { model.open(target) }
        compose.setOkouContent {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                ChatComposerField(model, target)
            }
        }
    }

    private fun localMentions(
        chats: List<ConfirmedChat> = listOf(testConfirmedChat(CHAT_PERSONAL, "Alpha chat")),
    ): ComposerMentions {
        return ComposerMentions(
            directory =
                MutableStateFlow(ChatListUiState(confirmedThreads = chats))
                    .composerMentionDirectory(),
            loadComputers = null,
            invalidations = emptyFlow(),
            authorized = { true },
            sessionFailure = { throw it },
        )
    }

    @Test
    fun switchingToSlashAndDismissingBlockQueuedTapsAndReopeningAcceptsOnlyOne() {
        val target = ComposerTarget()
        withDraftComposer(mentionSource = localMentions()) { model ->
            openComposerField(model, target)
            waitMainIdle { model.uiState.value.journal != null }
            val input = tag("message_input")
            input.performClick().performTextInput("@al")
            waitDesc("Alpha chat, chat")
            val queuedTap = desc("Alpha chat, chat").clickAction()
            input.performSemanticsAction(SemanticsActions.SetText) { setText ->
                assertTrue(setText(AnnotatedString("/al")))
                assertTrue(queuedTap())
            }
            waitGone(hasTestTag("composer-mention-popup"))
            input.assertTextContains("/al")
            input.performTextReplacement("@al")
            waitDesc("Alpha chat, chat")
            clickBeforeNextFrame(tag("dismiss-suggestions"), desc("Alpha chat, chat"))
            waitGone(hasTestTag("composer-mention-popup"))
            input.assertTextContains("@al")
            input.performTextReplacement("@alp")
            waitDesc("Alpha chat, chat")
            val row = desc("Alpha chat, chat")
            clickBeforeNextFrame(row, row)
            assertEquals(
                ComposerMentionTarget.Chat(CHAT_PERSONAL, "Alpha chat"),
                model.uiState.value.mentions(target).single().target,
            )
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h180dp")
    fun compactPickerRejectsThePreviousResultWhenSearchTextJustChanged() {
        val target = ComposerTarget()
        val chats =
            listOf(
                testConfirmedChat(CHAT_PERSONAL, "Alpha chat"),
                testConfirmedChat(CHAT_IN_PROJECT, "Beta chat"),
            )
        withDraftComposer(mentionSource = localMentions(chats)) { model ->
            openComposerField(model, target)
            waitMainIdle { model.uiState.value.journal != null }
            tag("message_input").performClick().performTextInput("@al")
            waitDesc("Alpha chat, chat")
            val queuedTap = desc("Alpha chat, chat").clickAction()
            tag("composer-mention-search").performSemanticsAction(SemanticsActions.SetText) {
                setText ->
                assertTrue(setText(AnnotatedString("be")))
                assertTrue(queuedTap())
            }
            waitDesc("Beta chat, chat")
            assertTrue(model.uiState.value.mentions(target).isEmpty())
            desc("Beta chat, chat").performClick()
            assertEquals(
                ComposerMentionTarget.Chat(CHAT_IN_PROJECT, "Beta chat"),
                model.uiState.value.mentions(target).single().target,
            )
        }
    }

    @Test
    fun aChatTapBelongsToTheActiveQuoteAndDestination() {
        val target = ComposerTarget()
        val draft =
            EditableComposerDraft(
                dirty = true,
                textGaps = listOf(ComposerTextGap("body", "@al"), ComposerTextGap("end")),
                feedbackBlocks = listOf(ComposerFeedbackBlock("q", "Quote", "@al")),
            )
        withDraftComposer(draft, mentionSource = localMentions()) { model ->
            openComposerField(model, target)
            waitTag("composer_feedback_blocks")
            tag("composer_gap_body").performClick().performTextReplacement("@al")
            waitDesc("Alpha chat, chat")
            val bodyTap = desc("Alpha chat, chat").clickAction()
            val note = tag("composer_quote_note_q")
            note.performSemanticsAction(SemanticsActions.RequestFocus) { focus ->
                assertTrue(focus())
                assertTrue(bodyTap())
            }
            note.assertIsFocused()
            assertEquals(draft.textGaps, checkNotNull(model.uiState.value.draft(target)).textGaps)
            note.performTextReplacement("@al")
            waitDesc("Alpha chat, chat")
            val previous = desc("Alpha chat, chat").clickAction()
            onIdle {
                model.selectDestination(target, DraftSendDestination(CHAT_PROJECT))
                assertTrue(previous())
            }
            note.assertTextContains("@al")
            desc("Alpha chat, chat").performClick()
            val current = checkNotNull(model.uiState.value.draft(target))
            assertEquals(draft.textGaps, current.textGaps)
            val changed = current.feedbackBlocks.single()
            assertEquals("@Alpha chat ", changed.noteText)
            assertEquals(
                ComposerMentionTarget.Chat(CHAT_PERSONAL, "Alpha chat"),
                changed.noteMentions.single().target,
            )
        }
    }

    @Test
    @KeyboardInput
    fun obsoletePathAndFailedSearchLeaveTheHighlightedChatUsable() {
        val target = ComposerTarget(projectId = CHAT_PROJECT)
        val started = CompletableDeferred<Unit>()
        val old = CompletableDeferred<Unit>()
        val returned = CompletableDeferred<Unit>()
        val latest = CompletableDeferred<Unit>()
        val files =
            ComposerWorkspaceFiles(
                resolveFolder = { ComposerWorkspaceFolder(CHAT_IN_PROJECT, "/reports") },
                search =
                    WorkspaceFileSearch { _, _, query, _ ->
                        if (query == "a") {
                            started.complete(Unit)
                            withContext(NonCancellable) {
                                old.await()
                                returned.complete(Unit)
                            }
                            listOf(ComposerWorkspaceFile("a.txt", "file"))
                        } else {
                            latest.await()
                            throw java.io.IOException("Search unavailable")
                        }
                    },
                invalidations = emptyFlow(),
                authorized = { true },
                onFailure = { throw it },
            )
        val chats = CountingMentionChats(listOf(testConfirmedChat(CHAT_PERSONAL, "Alpha chat")))
        val mentions = localMentions(chats)
        try {
            withDraftComposer(workspaceFiles = files, mentionSource = mentions) { model ->
                openComposerField(model, target)
                waitMainIdle { model.uiState.value.journal != null }
                val input = tag("message_input")
                input.performClick().performTextInput("@a")
                advance(300)
                waitMainIdle { started.isCompleted }
                input.performTextInput("l")
                waitDesc("Alpha chat, chat")
                input.press(Key.DirectionDown)
                val row = desc("Alpha chat, chat")
                row.assertIsSelected()
                advance(300)
                val reads = chats.reads
                latest.complete(Unit)
                waitExists(hasText("Couldn’t search files and folders"))
                old.complete(Unit)
                waitMainIdle { returned.isCompleted }
                node(hasContentDescription("File, a.txt")).assertDoesNotExist()
                row.assertIsSelected()
                assertEquals("Path updates must not rescan the chat list", reads, chats.reads)
                input.assertIsFocused().press(Key.Enter)
                assertEquals(
                    ComposerMentionTarget.Chat(CHAT_PERSONAL, "Alpha chat"),
                    model.uiState.value.mentions(target).single().target,
                )
            }
        } finally {
            old.complete(Unit)
            latest.complete(Unit)
        }
    }

    private fun ChatListApiFixture.artifactMentions(chats: MutableStateFlow<ChatListUiState>) =
        composerMentions(
            chats = chats,
            computers = null,
            artifacts = service.artifacts,
            switches = WorkspaceFeatureSwitches({ emptySet() }),
            invalidations = emptyFlow(),
            authorized = { true },
            sessionFailure = { throw it },
        )

    @Test
    fun artifactsUseChatsConfirmedWhileWaitingForTheFirstDirectorySync() {
        ChatListApiFixture().use { api ->
            val files = ArtifactApiFixture(api)
            files.install()
            val source = testConfirmedChat(CHAT_PERSONAL, title = null)
            val chats = MutableStateFlow(ChatListUiState(confirmedThreads = listOf(source)))
            val target = ComposerTarget()
            withDraftComposer(mentionSource = api.artifactMentions(chats)) { model ->
                openComposerField(model, target)
                waitMainIdle { model.uiState.value.journal != null }
                val input = tag("message_input")
                input.performClick().performTextInput("@Product")
                waitExists(hasText("Loading references…"))
                advance(300)

                chats.value =
                    ChatListUiState(confirmedThreads = listOf(source.copy(title = "Source")))
                assertTrue(runBlocking { api.refreshArtifactDirectory() })
                val summary = "${files.summary.title}, Artifact · Source"
                waitDesc(summary)
                val beforeRename = desc(summary).clickAction()
                onIdle {
                    chats.value =
                        ChatListUiState(confirmedThreads = listOf(source.copy(title = "Renamed")))
                    assertTrue(beforeRename())
                }
                val renamed = "${files.summary.title}, Artifact · Renamed"
                waitGone(hasContentDescription(summary))
                waitDesc(renamed)
                input.assertIsFocused().assertTextContains("@Product")
                desc(renamed).performClick()
                assertEquals(
                    ComposerMentionTarget.Artifact(files.summary.id, files.summary.title),
                    model.uiState.value.mentions(target).single().target,
                )
            }
        }
    }

    @Test
    fun aMissingArtifactSourceCanArriveAfterOtherChatsWithoutAnotherEdit() {
        ChatListApiFixture().use { api ->
            val files = ArtifactApiFixture(api)
            files.install()
            assertTrue(runBlocking { api.refreshArtifactDirectory() })
            val cached = testConfirmedChat(CHAT_IN_PROJECT, "Other chat")
            val source = testConfirmedChat(CHAT_PERSONAL, "Source")
            val chats = MutableStateFlow(ChatListUiState(confirmedThreads = listOf(cached)))
            val target = ComposerTarget()
            withDraftComposer(mentionSource = api.artifactMentions(chats)) { model ->
                openComposerField(model, target)
                waitMainIdle { model.uiState.value.journal != null }
                val input = tag("message_input")
                input.performClick().performTextInput("@Product")
                waitExists(hasText("No matching references"))

                chats.value = ChatListUiState(confirmedThreads = listOf(source, cached))
                val summary = "${files.summary.title}, Artifact · Source"
                waitDesc(summary)
                input.assertIsFocused().assertTextContains("@Product")
                desc(summary).performClick()
                assertEquals(
                    ComposerMentionTarget.Artifact(files.summary.id, files.summary.title),
                    model.uiState.value.mentions(target).single().target,
                )
            }
        }
    }

    @Test
    fun hidingTheFirstOfFourMatchesRejectsItsTapAndFillsTheVacancyWithoutAnEdit() {
        ChatListApiFixture().use { api ->
            val files = ArtifactApiFixture(api, includeCoverlessSite = true)
            files.catalogThreads = mapOf(files.coverlessSite.id to CHAT_IN_PROJECT)
            files.install()
            assertTrue(runBlocking { api.refreshArtifactDirectory() })
            val first = testConfirmedChat(CHAT_IN_PROJECT, "First")
            val other = testConfirmedChat(CHAT_PERSONAL, "Other")
            val chats = MutableStateFlow(ChatListUiState(confirmedThreads = listOf(first, other)))
            val target = ComposerTarget()
            withDraftComposer(mentionSource = api.artifactMentions(chats)) { model ->
                openComposerField(model, target)
                waitMainIdle { model.uiState.value.journal != null }
                val input = tag("message_input")
                input.performClick().performTextInput("@launch")
                val preview = "${files.coverlessSite.title}, Artifact · First"
                val slides = "${files.slides.title}, Artifact · Other"
                val summary = "${files.summary.title}, Artifact · Other"
                val site = "${files.site.title}, Artifact · Other"
                waitDesc(preview)
                waitDesc(slides)
                waitDesc(summary)
                desc(site).assertDoesNotExist()
                val queued = desc(preview).clickAction()
                onIdle {
                    chats.value =
                        ChatListUiState(confirmedThreads = listOf(first.copy(hidden = true), other))
                    assertTrue(queued())
                }

                waitGone(hasContentDescription(preview))
                waitDesc(site)
                waitDesc(slides)
                waitDesc(summary)
                input.assertIsFocused().assertTextContains("@launch")
                desc(site).performClick()
                assertEquals(
                    ComposerMentionTarget.Artifact(files.site.id, files.site.title),
                    model.uiState.value.mentions(target).single().target,
                )
            }
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun artifactSearchReusesSourcesAndOnlyRepeatsWhenRankingInputsChange() = runTest {
        ChatListApiFixture().use { api ->
            val files = ArtifactApiFixture(api)
            files.install()
            assertTrue(api.refreshArtifactDirectory())
            val source = testConfirmedChat(CHAT_PERSONAL, "Original")
            val other = testConfirmedChat(CHAT_IN_PROJECT, "Other", CHAT_PROJECT)
            val rows = CountingMentionChats(listOf(source, other))
            val chats = MutableStateFlow(ChatListUiState(confirmedThreads = rows))
            val directory =
                chats.composerMentionDirectory(
                    api.service.artifacts,
                    dispatcher = StandardTestDispatcher(testScheduler),
                )
            val visit =
                directory.observe(
                    MentionDestination(null, DraftSendDestination(CHAT_PROJECT), false),
                )
            visit.updates.launchIn(backgroundScope)
            val search = checkNotNull(visit.initial.artifacts)
            val hits = search.reads("Product", false).first().load()
            val reads = rows.reads
            assertEquals(
                listOf(files.summary.id),
                search.reads("summary", false).first().load().map { it.target.artifactId },
            )
            assertEquals(reads, rows.reads)
            var unranked = 0
            var ranked = 0
            search.reads("Product", false).onEach { unranked++ }.launchIn(backgroundScope)
            search.reads("Product", true).onEach { ranked++ }.launchIn(backgroundScope)
            runCurrent()
            assertEquals(1, chats.subscriptionCount.value)

            // A new checkpoint can replay the same rows into a different list.
            val replay = CountingMentionChats(listOf(source.copy(), other.copy()))
            chats.value = ChatListUiState(confirmedThreads = replay, confirmedAt = 1L)
            runCurrent()
            val afterReplay = replay.reads
            assertEquals("Original", hits.first().currentSource()?.title)
            val next = search.reads("summary", false).first().load()
            assertEquals("Original", next.single().currentSource()?.title)
            assertEquals(afterReplay, replay.reads)

            fun update(vararg threads: ConfirmedChat) {
                chats.value = ChatListUiState(confirmedThreads = threads.toList())
                runCurrent()
            }
            update(other, source)
            val renamed = source.copy(title = "Renamed")
            update(other, renamed)
            assertEquals("Renamed", hits.first().currentSource()?.title)
            assertEquals(1, unranked)
            assertEquals(1, ranked)

            update(other, renamed.copy(projectId = CHAT_PROJECT))
            assertEquals(1, unranked)
            assertEquals(2, ranked)
            update(other)
            assertNull(hits.first().currentSource())
            assertEquals(2, unranked)
            assertEquals(3, ranked)
        }
    }

    @Test
    fun artifactsFollowSourceVisibilityAndDirectoryRemovalWithoutAnotherEdit() {
        ChatListApiFixture().use { api ->
            val files = ArtifactApiFixture(api)
            files.install()
            assertTrue(runBlocking { api.refreshArtifactDirectory() })
            val source = testConfirmedChat(CHAT_PERSONAL, "Source")
            val local = testConfirmedChat(CHAT_IN_PROJECT, "Product chat")
            val visible = ChatListUiState(confirmedThreads = listOf(source, local))
            val chats = MutableStateFlow(ChatListUiState())
            val target = ComposerTarget()
            withDraftComposer(mentionSource = api.artifactMentions(chats)) { model ->
                openComposerField(model, target)
                waitMainIdle { model.uiState.value.journal != null }
                val input = tag("message_input")
                input.performClick().performTextInput("@Product")
                waitExists(hasText("No references available"))
                chats.value =
                    ChatListUiState(confirmedThreads = listOf(source.copy(title = null), local))
                val untitled = "${files.summary.title}, Artifact"
                waitDesc(untitled)
                chats.value = visible
                waitGone(hasContentDescription(untitled))
                val summary = "${files.summary.title}, Artifact · Source"
                val site = "${files.site.title}, Artifact · Source"
                waitDesc(summary)
                val queued = desc(summary).clickAction()
                onIdle {
                    chats.value =
                        ChatListUiState(
                            confirmedThreads = listOf(source.copy(hidden = true), local),
                        )
                    assertTrue(queued())
                }
                waitGone(hasContentDescription(summary))
                waitGone(hasContentDescription(site))
                input.assertTextContains("@Product")
                waitDesc("Product chat, chat")

                chats.value = visible
                waitDesc(summary)
                files.removedCatalogIds = setOf(files.summary.id)
                assertTrue(runBlocking { api.refreshArtifactDirectory() })
                waitGone(hasContentDescription(summary))
                waitDesc(site)
                input.assertIsFocused().assertTextContains("@Product")
                waitDesc("Product chat, chat")
                val siteTap = desc(site).clickAction()
                onIdle {
                    chats.value =
                        ChatListUiState(
                            confirmedThreads = listOf(source, local.copy(archived = true)),
                        )
                    assertTrue(siteTap())
                }
                assertEquals(
                    ComposerMentionTarget.Artifact(files.site.id, files.site.title),
                    model.uiState.value.mentions(target).single().target,
                )
            }
        }
    }

    @Test
    fun inlineMentionPickerReusesInitialSnapshotDeliversPreCollectionChangesAndRevalidatesRevocation() {
        verifyMentionPickerPreCollectionAndRevocation(compactSheet = false)
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h180dp")
    fun compactMentionSheetDeliversPreCollectionChangesAndRejectsRevokedSelection() {
        verifyMentionPickerPreCollectionAndRevocation(compactSheet = true)
    }

    private fun verifyMentionPickerPreCollectionAndRevocation(compactSheet: Boolean) {
        val gammaId = "a1b2c3d4-0000-4000-8000-000000000003"
        val alphaChat = testConfirmedChat(CHAT_PERSONAL, title = "Alpha chat")
        val gammaChat = testConfirmedChat(gammaId, title = "Gamma chat")
        val listState = MutableStateFlow(ChatListUiState(confirmedThreads = listOf(alphaChat)))
        val rawDirectory = listState.composerMentionDirectory()
        val pauseUpdates = MutableStateFlow<CompletableDeferred<Unit>?>(null)
        var injectedBeforeCollection = false
        val directory =
            object : ComposerMentionDirectory by rawDirectory {
                override fun observe(
                    destination: MentionDestination,
                ): ComposerMentionCatalogObservation {
                    val base = rawDirectory.observe(destination)
                    if (!injectedBeforeCollection) {
                        injectedBeforeCollection = true
                        // Mutate after initial read and before collection starts.
                        listState.value =
                            listState.value.withUpdates(
                                confirmedThreads = listOf(gammaChat, alphaChat),
                            )
                    }
                    return ComposerMentionCatalogObservation(
                        initial = base.initial,
                        updates = base.updates.onEach { pauseUpdates.value?.await() },
                    )
                }
            }
        val mentions =
            ComposerMentions(
                directory = directory,
                loadComputers = null,
                invalidations = emptyFlow(),
                authorized = { true },
                sessionFailure = { throw it },
            )
        val target = ComposerTarget()
        val gate = CompletableDeferred<Unit>()
        try {
            withDraftComposer(mentionSource = mentions) { model ->
                openComposerField(model, target)
                waitMainIdle { model.uiState.value.journal != null }
                assertEquals(0, listState.subscriptionCount.value)

                tag("message_input").performClick().performTextInput("@")
                if (compactSheet) waitExists(hasTestTag("composer-mention-search"))
                // Change published between initial read and flow collection reaches the picker.
                waitDesc("Gamma chat, chat")
                if (!compactSheet) waitDesc("Alpha chat, chat")
                assertEquals(1, listState.subscriptionCount.value)

                // Pause UI update delivery, then hide Gamma chat before tapping it.
                pauseUpdates.value = gate
                listState.value =
                    listState.value.withUpdates(
                        confirmedThreads = listOf(gammaChat.copy(hidden = true), alphaChat),
                    )
                desc("Gamma chat, chat").clickAndSettle()
                assertTrue(model.uiState.value.mentions(target).isEmpty())

                val _ = gate.complete(Unit)
                pauseUpdates.value = null
                waitMainIdle {
                    compose
                        .onAllNodesWithContentDescription("Gamma chat, chat")
                        .fetchSemanticsNodes()
                        .isEmpty()
                }
                waitDesc("Alpha chat, chat")
                desc("Alpha chat, chat").performClick()
                waitMainIdle {
                    model.uiState.value.mentions(target).singleOrNull()?.target ==
                        ComposerMentionTarget.Chat(CHAT_PERSONAL, "Alpha chat")
                }
                waitMainIdle { listState.subscriptionCount.value == 0 }
            }
        } finally {
            val _ = gate.complete(Unit)
        }
    }
}
