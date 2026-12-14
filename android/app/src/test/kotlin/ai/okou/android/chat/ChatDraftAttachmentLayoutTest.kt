package ai.okou.android.chat

import ai.okou.android.ComposerApiFixture
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = TestOkouApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ChatDraftAttachmentLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private val restoration = StateRestorationTester(compose)
    private val interactive = mutableStateOf(true)
    private val opened = mutableListOf<ChatAttachmentReference>()

    private fun withAttachment(
        attachment: DraftChatAttachment,
        fontScale: Float = 1f,
        check: (ChatComposerModel) -> Unit,
    ) {
        ComposerApiFixture().use { fixture ->
            val journal = ComposerJournalStore(compose.activity, temporary.root)
            val viewModels = ViewModelStore()
            try {
                // Seed the tested attachment into the journal so ChatComposerOwner.restoreJournal()
                // retains its cache file when pruning unreferenced attachment files.
                assertEquals(
                    ComposerCommit.Committed,
                    runBlocking {
                        journal
                            .persist(
                                fixture.identity,
                                ComposerJournal(
                                    format = CURRENT_COMPOSER_JOURNAL_FORMAT,
                                    drafts =
                                        mapOf(
                                            ServerDraftTarget().key to
                                                EditableComposerDraft(
                                                    attachments = listOf(attachment),
                                                ),
                                        ),
                                ),
                            )
                            .await()
                    },
                )
                val model =
                    ViewModelProvider.create(
                            viewModels,
                            viewModelFactory {
                                initializer {
                                    ChatComposerModel(
                                        fixture.service,
                                        journal,
                                        fixture.identity,
                                        { true },
                                        {},
                                        {},
                                    )
                                }
                            },
                        )[ChatComposerModel::class]
                restoration.setContent {
                    val density = Density(LocalDensity.current.density, fontScale)
                    CompositionLocalProvider(
                        LocalDensity provides density,
                        LocalDestinationInteractive provides interactive.value,
                    ) {
                        OkouTheme {
                            ChatDraftAttachments(
                                model,
                                listOf(attachment),
                                emptyMap(),
                                reselect = {},
                                openUploaded = { opened.add(it) },
                                remoteImages = null,
                                threadId = "",
                                openLocalImages = { _, _ -> error("Unexpected image viewer") },
                                restoreImage = null,
                                onImageFocusRestored = {},
                            )
                        }
                    }
                }
                check(model)
            } finally {
                viewModels.clear()
                runBlocking { journal.close() }
            }
        }
    }

    @Test
    fun returningToTheDraftDoesNotReplayAnUploadedFileTap() {
        val reference = ChatAttachmentReference("file-1", "notes.txt", "text/plain")
        withAttachment(reference.restoredAttachment()) {
            val file = compose.onNodeWithContentDescription(reference.filename)
            file.performSemanticsAction(SemanticsActions.OnClick) { click ->
                assertTrue(click())
                interactive.value = false
            }
            compose.runOnIdle {
                assertTrue(opened.isEmpty())
                interactive.value = true
            }
            compose.runOnIdle { assertTrue(opened.isEmpty()) }

            file.performClick()
            compose.runOnIdle { assertEquals(listOf(reference), opened) }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun restoringAnOpenFileAfterEvictionDoesNotNavigateToTheUpload() {
        val reference = ChatAttachmentReference("file-1", "notes.txt", "text/plain")
        val attachment = reference.restoredAttachment().copy(staged = true)
        withAttachment(attachment) { model ->
            val local = model.attachmentFile(attachment.key)
            local.parentFile!!.mkdirs()
            local.writeText("Draft contents")
            try {
                val file = compose.onNodeWithContentDescription(reference.filename)
                file.performClick()
                try {
                    compose.waitUntilExactlyOneExists(hasText("Draft contents"), 5_000)
                } catch (timeout: ComposeTimeoutException) {
                    val diagnostics = runCatching {
                        val draftTextNodes =
                            compose.onAllNodes(hasText("Draft contents")).fetchSemanticsNodes().size
                        val unavailableNodes =
                            compose
                                .onAllNodes(hasText("Preview unavailable"))
                                .fetchSemanticsNodes()
                                .size
                        val closeNodes =
                            compose.onAllNodes(hasText("Close")).fetchSemanticsNodes().size
                        val openedSnapshot = compose.runOnIdle { opened.toList() }
                        "localExists=${local.isFile}, localReadable=${local.canRead()}, " +
                            "draftTextNodes=$draftTextNodes, " +
                            "unavailableNodes=$unavailableNodes, " +
                            "closeNodes=$closeNodes, opened=$openedSnapshot"
                    }
                        .getOrElse { error ->
                            "localExists=${local.isFile}, localReadable=${local.canRead()}, " +
                                "diagnosticError=${error.javaClass.simpleName}: ${error.message}"
                        }
                    throw AssertionError(
                        "Local attachment preview did not appear ($diagnostics)",
                        timeout,
                    )
                }
                assertTrue(local.delete())
                restoration.emulateSavedInstanceStateRestore()
                compose.waitUntilExactlyOneExists(hasText("Preview unavailable"), 5_000)
                compose.runOnIdle { assertTrue(opened.isEmpty()) }

                compose.onNodeWithText("Close").performClick()
                file.performClick()
                compose.waitUntil(5_000) { compose.runOnIdle { opened.isNotEmpty() } }
                compose.runOnIdle { assertEquals(listOf(reference), opened) }
            } finally {
                local.delete()
            }
        }
    }

    @Test
    fun oversizedImageKeepsTheFullSizeLimitAtLargeFontScale() {
        val oversized =
            DraftChatAttachment(
                "c2ce9b6b-aacd-47ac-b905-dcba972ddce2",
                "cover.png",
                "image/png",
                failure = AttachmentFailure.TooLarge,
            )
        withAttachment(oversized, fontScale = 2f) {
            val filename = compose.onNodeWithText("cover.png", useUnmergedTree = true)
            val status = compose.onNodeWithText("File exceeds 512 MiB", useUnmergedTree = true)
            val layouts = mutableListOf<TextLayoutResult>()
            status.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertFalse(layouts.single().hasVisualOverflow)
            assertTrue(
                filename.getUnclippedBoundsInRoot().bottom <= status.getUnclippedBoundsInRoot().top,
            )
        }
    }
}
