package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.CreateProjectRequest
import ai.okou.android.api.httpError
import ai.okou.android.auth.WorkspaceIdentity
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.Dispatchers
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h840dp-mdpi")
internal class ChatListMenuUiTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun cancellingAnInflightPathKeepsTheFailedReopenAndRevocationDiscardsTheEdit() {
        val page = ProjectFolderBrowser.Page("host", "Studio", "/saved")
        page.complete(checkNotNull(page.request), FolderRead.Failure.Missing)
        assertNull(page.request)
        page.edit()
        page.open("/other")
        val cancelled = checkNotNull(page.request)
        page.cancelEdit()
        page.complete(cancelled, FolderRead.Listing("/other", "/", "/home", emptyList(), false))
        assertNull(page.selection)
        assertNull(page.request)
        page.retry()
        val retry = checkNotNull(page.request)
        assertEquals("/saved", retry.path)
        page.complete(retry, FolderRead.Listing("/saved", "/", "/home", emptyList(), false))
        assertEquals("/saved", page.selection?.path)
        page.edit()
        page.open("/private")
        page.complete(checkNotNull(page.request), FolderRead.Failure.Access)
        page.cancelEdit()
        assertNull(page.input)
        assertNull(page.read?.listing)
        assertNull(page.selection)
    }

    private val studio =
        ProjectComputer(
            "studio",
            "Studio",
            false,
            false,
            ai.okou.android.core.ui.R.drawable.okou_ic_computer,
        )

    @Test
    fun onlyLosingAccessToTheSavedComputerInvalidatesTheDraftFolder() {
        val folder = ProjectFolder("studio", "/home/Atlas", "/home", "Studio")
        val editor =
            ProjectCreationEditor(false, initialName = "Field notes", initialFolder = folder)
        val laptop = studio.copy(connectionId = "laptop", name = "Laptop")
        var devices by mutableStateOf<List<ProjectComputer>?>(null)
        var lost: ProjectFolder? = null
        compose.setOkouContent {
            val computers =
                ProjectComputers(
                    devices,
                    failed = devices == null,
                    retry = { devices = listOf(studio, laptop) },
                ) { _, path ->
                    if (path == folder.path) FolderRead.Failure.Denied
                    else FolderRead.Failure.Access
                }
            ProjectDestinationDialog(
                editor,
                computers,
                selectedName = "Field notes",
                selectedFolder = folder,
                isActive = { true },
                onFolderAccessLost = { lost = it },
                select = { _, _ -> fail("Browsing must not confirm edits") },
                dismiss = {},
            )
        }
        text("~/Atlas").assertIsDisplayed()
        text("Studio").performClick()
        text("Couldn’t load computers.").assertIsDisplayed()
        text("Try again").performClick()
        text("You don’t have permission to open this folder.").assertIsDisplayed()
        text("Back").performClick()
        text("Laptop").performClick()
        val accessLost =
            "You no longer have access to this computer. Choose another or clear the folder."
        text(accessLost).assertIsDisplayed()
        onIdle { assertNull(lost) }
        text("Back").performClick()
        text("Studio").performClick()
        text(accessLost).assertIsDisplayed()
        onIdle { assertEquals(folder, lost) }
    }

    private fun ViewModelStore.projectList(service: FakeChatListService) = testModel {
        listOnlyModel(
            service = service,
            cache = InMemoryChatListCache(),
            identity =
                WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member"),
            dispatcher = Dispatchers.Unconfined,
            readDetail = { null },
        )
    }

    private fun SemanticsNodeInteraction.clickAction() =
        checkNotNull(assertIsEnabled().fetchSemanticsNode().config[SemanticsActions.OnClick].action)

    private fun projectComputers(devices: () -> List<ProjectComputer>) =
        ProjectComputers(
            devices(),
            failed = false,
            retry = {},
            removed = { id -> devices().none { it.connectionId == id } },
        ) { _, _ ->
            error("Unexpected folder read")
        }

    @Test
    fun aShareRevokedDuringCreationHidesThePathAndKeepsTheName() {
        val store = ViewModelStore()
        try {
            val service =
                FakeChatListService().apply {
                    createProjectWrite = { throw httpError(404) }
                }
            val chats = store.projectList(service)
            val names = store.testModel { WorkspaceNamePresentation() }
            names.openProjectCreation(restoreFocus = false)
            val computer =
                ProjectComputer(
                    "host",
                    "Studio",
                    true,
                    false,
                    ai.okou.android.core.ui.R.drawable.okou_ic_computer,
                )
            var devices by mutableStateOf(listOf(computer))
            compose.setOkouContent {
                ProjectCreationHost(
                    chats,
                    names,
                    null,
                    chats.uiState.collectAsState(),
                    workspaceReady = { true },
                ) {
                    ProjectComputers(
                        devices,
                        failed = false,
                        retry = { devices = emptyList() },
                    ) { _, _ ->
                        FolderRead.Listing("/home/Atlas", "/home", "/home", emptyList(), false)
                    }
                }
            }
            desc("Project name").performTextReplacement("Field notes")
            text("Computer folder").performClick()
            text("Studio").performClick()
            text("Select “Atlas”").performClick()
            text("~/Atlas").assertIsDisplayed()
            text("Create").performClick()
            text("~/Atlas").assertDoesNotExist()
            text("Create").assertIsNotEnabled()
            desc("Clear folder").performClick()
            desc("Project name").assertTextContains("Field notes")
            text("Create").assertIsEnabled()
        } finally {
            store.clear()
        }
    }

    @Test
    fun revokedFolderCannotBeSubmittedOrSilentlyDropped() {
        val store = ViewModelStore()
        try {
            val writes = mutableListOf<CreateProjectRequest>()
            val service =
                FakeChatListService().apply {
                    createProjectWrite = {
                        writes += it
                        confirmedProject(it.name, it.id)
                    }
                }
            val chats = store.projectList(service)
            val names = store.testModel { WorkspaceNamePresentation() }
            names.openProjectCreation(false)
            val editor = checkNotNull(names.projectCreation)
            val folder = ProjectFolder("studio", "/private", "/home", "Studio")
            editor.selectFolder(folder)
            var directoryReady by mutableStateOf(false)
            var devices by mutableStateOf(listOf(studio))
            compose.setOkouContent {
                ProjectCreationHost(chats, names, null, chats.uiState.collectAsState(), { true }) {
                    if (directoryReady) projectComputers { devices } else null
                }
            }
            val create = text("Create")
            create.assertIsNotEnabled()
            onIdle { directoryReady = true }
            text("/private").assertIsDisplayed()
            val submit = create.clickAction()
            onIdle {
                devices = emptyList()
                assertTrue(submit())
            }
            text("/private").assertDoesNotExist()
            onIdle { devices = listOf(studio) }
            create.assertIsNotEnabled()
            desc("Project name").performClick().performImeAction()
            onIdle { editor.selectFolder(folder) }
            val clear = desc("Clear folder").clickAction()
            val withFolder = create.clickAction()
            onIdle {
                assertTrue(clear())
                assertTrue(withFolder())
                assertTrue(writes.isEmpty())
            }
            desc("Project name").assertTextContains("private")
            create.assertIsEnabled().performClick()
            onIdle {
                val request = writes.single()
                assertEquals("private", request.name)
                assertNull(request.fromThreadId)
                assertNull(request.connectionId)
                assertNull(request.path)
            }
        } finally {
            store.clear()
        }
    }
}
