package ai.okou.android.workflows

import ai.okou.android.*
import ai.okou.android.api.generated.workflows.*
import ai.okou.android.api.generated.workflows.WorkflowAccessOrganizationRole as OrgRole
import ai.okou.android.api.generated.workflows.WorkflowDetailFileContentsItem as FileContents
import ai.okou.android.api.generated.workflows.WorkflowDetailFilesItem as FileItem
import ai.okou.android.api.httpError
import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.input.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.*
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

internal fun testWorkflowDetail(
    id: String = "wf-1",
    name: String = "release-check",
    displayName: String? = "Release Check",
    description: String? = null,
    ownerUserId: String = "user-1",
    createdAt: String = "2026-04-01T12:00:00.000Z",
    canPublish: Boolean = false,
    instruction: String? = null,
    emptyFiles: Boolean = false,
    automations: List<WorkflowAutomation> = emptyList(),
): WorkflowDetail =
    WorkflowDetail(
        id = id,
        name = name,
        displayName = displayName,
        description = description,
        visibility = WorkflowDetailVisibility.PRIVATE,
        ownerUserId = ownerUserId,
        createdAt = createdAt,
        canManage = true,
        canPublish = canPublish,
        official = null,
        importSource = null,
        createdByUserId = ownerUserId,
        updatedByUserId = ownerUserId,
        updatedAt = createdAt,
        instruction = instruction,
        files = if (emptyFiles) emptyList() else null,
        recap = null,
        fileContents = if (emptyFiles) emptyList() else null,
        automations = automations,
    )

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w440dp-h800dp")
class WorkflowHostUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun importCopiesSensitiveInstructionsAndRetriesResultsWithoutACreate() {
        val service = WorkflowModelTestFixture.Service()
        val imports = WorkflowImports(service, { true }, { throw it }, {})
        service.startImport = { importSession("clip") }
        service.results = { error("offline") }
        imports.open()
        compose.setContent { OkouTheme { WorkflowImportDialog(imports) } }
        compose.onNodeWithText("Codex").performClick()
        compose.onNodeWithText("Copy instructions").performClick()
        compose.onNodeWithText("Couldn’t refresh imported skills.").assertExists()
        compose.runOnIdle {
            val clip =
                checkNotNull(
                    compose.activity.getSystemService(ClipboardManager::class.java).primaryClip,
                )
            assertTrue(
                clip.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true,
            )
            val text = clip.getItemAt(0).text.toString()
            assertTrue(text.contains("temporary-clip"))
            assertTrue(text.contains("~/.codex/skills/"))
            service.startImport = { throw AssertionError("unexpected renewal") }
            service.results = { listOf(service.summary) }
        }
        compose.onNodeWithText("temporary-clip", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Try again").performClick()
        compose.onNodeWithText("Release review").assertExists()
        compose.onNodeWithText("Copy again").assertIsEnabled()
    }

    @Test
    fun resumedImportDialogShowsCompletedSkillsEvenAfterUploadExpiry() {
        val service = WorkflowModelTestFixture.Service()
        var now = java.time.Instant.parse("2026-10-01T09:00:00Z")
        val imports = WorkflowImports(service, { true }, { throw it }, {}, { now })
        service.startImport = { importSession("expired", now) }
        service.results = { listOf(service.summary) }
        imports.open()
        runBlocking {
            imports.copy {}
            now = now.plusSeconds(61)
        }
        compose.setContent { OkouTheme { WorkflowImportDialog(imports) } }
        compose.onNodeWithText("Session expired. Copy new instructions to continue.").assertExists()
        compose.onNodeWithText("Release review").assertExists()
        compose.onNodeWithText("Copy instructions").assertIsEnabled()
    }

    private fun withModel(
        service: WorkflowModelTestFixture.Service = WorkflowModelTestFixture.Service(),
        test: (WorkflowModel) -> Unit,
    ) {
        val store = ViewModelStore()
        try {
            val factory = viewModelFactory {
                initializer { WorkflowModel(WorkflowService(service), { true }, {}) }
            }
            test(ViewModelProvider(store, factory)[WorkflowModel::class.java])
        } finally {
            store.clear()
        }
    }

    @Test
    fun sharingSequencesFollowCleanUpdatesKeepDifferentDraftAndRetryFailedSave() {
        val service = WorkflowModelTestFixture.Service()
        val viewers =
            WorkflowAccess(WorkflowAccessVisibility.ORGANIZATION, OrgRole.VIEWER, true, true)
        val editors = viewers.copy(organizationRole = OrgRole.EDITOR)
        val privateAccess =
            WorkflowAccess(WorkflowAccessVisibility.PRIVATE, OrgRole.VIEWER, true, true)
        var currentDetail = service.detail.copy(visibility = WorkflowDetailVisibility.PUBLIC)
        var currentSummary = service.summary.copy(visibility = WorkflowSummaryVisibility.PUBLIC)
        var currentAccess = viewers
        val shareWrites = mutableListOf<UpdateWorkflowAccessRequest>()
        val rejectFirstShare = CompletableDeferred<Unit>()
        service.catalogRead = { listOf(currentSummary) }
        service.detailRead = { currentDetail }
        service.access = { currentAccess }
        service.share = { request ->
            shareWrites += request
            if (shareWrites.size == 1) {
                rejectFirstShare.await()
                throw httpError(503)
            }
            currentDetail = currentDetail.copy(visibility = WorkflowDetailVisibility.PRIVATE)
            currentSummary = currentSummary.copy(visibility = WorkflowSummaryVisibility.PRIVATE)
            currentAccess = privateAccess
            privateAccess
        }

        withModel(service) { model ->
            fun deliverSharing(
                detailVisibility: WorkflowDetailVisibility,
                summaryVisibility: WorkflowSummaryVisibility,
                access: WorkflowAccess,
                expected: WorkflowSharing,
            ) {
                currentDetail = currentDetail.copy(visibility = detailVisibility)
                currentSummary = currentSummary.copy(visibility = summaryVisibility)
                currentAccess = access
                compose.runOnIdle { model.realtimeChanged(resync = true) }
                compose.waitUntil(5_000) {
                    compose.runOnIdle { model.state.value.sharing == expected }
                }
            }

            compose.setContent {
                OkouTheme {
                    val ui by model.state.collectAsStateWithLifecycle()
                    ui.detail?.let { detail ->
                        WorkflowOwnerActions(model, ui, detail, enabled = !ui.writing)
                    }
                }
            }
            compose.runOnIdle {
                model.foregroundChanged(true)
                model.visibilityChanged(true)
                model.select(service.detail.id)
            }
            compose.waitUntil(5_000) {
                compose.runOnIdle { model.state.value.sharing == WorkflowSharing.Shared(viewers) }
            }

            compose.onNodeWithContentDescription("Actions for Release review").performClick()
            compose.onNodeWithText("Sharing").performClick()

            val onlyMe = compose.onNodeWithText("Only me")
            val canView = compose.onNodeWithText("Workspace members can view")
            val canEdit = compose.onNodeWithText("Workspace members can edit")
            val save = compose.onNodeWithText("Save")
            val revokeNote =
                compose.onNodeWithText("Other members will lose access to this workflow.")
            val sharingNote =
                compose.onNodeWithText(
                    "Viewers can use the workflow. Editors can also change its instructions and files.",
                )

            canView.assertIsSelected()
            sharingNote.assertIsDisplayed()
            revokeNote.assertDoesNotExist()
            save.assertIsNotEnabled()

            // Sequence 1: select Only me, return to Viewers, then follow remote Editors.
            onlyMe.performClick()
            onlyMe.assertIsSelected()
            revokeNote.assertIsDisplayed()
            save.assertIsEnabled()
            // Both taps reach the handlers before the Save button can be disabled.
            val saveClick =
                checkNotNull(save.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            canView.performSemanticsAction(SemanticsActions.OnClick) { select ->
                assertTrue(select())
                assertTrue(saveClick())
            }
            canView.assertIsSelected()
            sharingNote.assertIsDisplayed()
            revokeNote.assertDoesNotExist()
            save.assertIsNotEnabled()
            assertTrue(shareWrites.isEmpty())
            deliverSharing(
                WorkflowDetailVisibility.PUBLIC,
                WorkflowSummaryVisibility.PUBLIC,
                editors,
                WorkflowSharing.Shared(editors),
            )
            canEdit.assertIsSelected()
            canView.assertIsNotSelected()
            sharingNote.assertIsDisplayed()
            revokeNote.assertDoesNotExist()
            save.assertIsNotEnabled()
            assertTrue(shareWrites.isEmpty())

            // Sequence 2: from Viewers, select Only me, receive Private, then receive Editors.
            deliverSharing(
                WorkflowDetailVisibility.PUBLIC,
                WorkflowSummaryVisibility.PUBLIC,
                viewers,
                WorkflowSharing.Shared(viewers),
            )
            canView.assertIsSelected()
            onlyMe.performClick()
            onlyMe.assertIsSelected()
            revokeNote.assertIsDisplayed()
            save.assertIsEnabled()
            deliverSharing(
                WorkflowDetailVisibility.PRIVATE,
                WorkflowSummaryVisibility.PRIVATE,
                privateAccess,
                WorkflowSharing.Private,
            )
            onlyMe.assertIsSelected()
            sharingNote.assertIsDisplayed()
            revokeNote.assertDoesNotExist()
            save.assertIsNotEnabled()
            deliverSharing(
                WorkflowDetailVisibility.PUBLIC,
                WorkflowSummaryVisibility.PUBLIC,
                editors,
                WorkflowSharing.Shared(editors),
            )
            canEdit.assertIsSelected()
            onlyMe.assertIsNotSelected()
            sharingNote.assertIsDisplayed()
            revokeNote.assertDoesNotExist()
            save.assertIsNotEnabled()
            assertTrue(shareWrites.isEmpty())

            // Sequence 3: from Viewers, select Only me, receive Editors directly, keep draft.
            deliverSharing(
                WorkflowDetailVisibility.PUBLIC,
                WorkflowSummaryVisibility.PUBLIC,
                viewers,
                WorkflowSharing.Shared(viewers),
            )
            canView.assertIsSelected()
            onlyMe.performClick()
            onlyMe.assertIsSelected()
            revokeNote.assertIsDisplayed()
            save.assertIsEnabled()
            deliverSharing(
                WorkflowDetailVisibility.PUBLIC,
                WorkflowSummaryVisibility.PUBLIC,
                editors,
                WorkflowSharing.Shared(editors),
            )
            onlyMe.assertIsSelected()
            canEdit.assertIsNotSelected()
            revokeNote.assertIsDisplayed()
            save.assertIsEnabled()
            assertTrue(shareWrites.isEmpty())

            // A second click before recomposition must not hide the first save's failure.
            save.performSemanticsAction(SemanticsActions.OnClick) { click ->
                assertTrue(click())
                assertTrue(click())
            }
            rejectFirstShare.complete(Unit)
            compose.waitUntil(5_000) {
                compose.runOnIdle {
                    val ui = model.state.value
                    !ui.writing && ui.issue != null && ui.sharing == WorkflowSharing.Shared(editors)
                }
            }
            compose
                .onNodeWithText("Couldn’t complete this action. Check the result before retrying.")
                .assertIsDisplayed()
            assertFalse(checkNotNull(model.state.value.issue).confirmedFailure)
            onlyMe.assertIsSelected()
            revokeNote.assertIsDisplayed()
            save.assertIsEnabled()

            save.performClick()
            compose.waitUntil(5_000) {
                compose.runOnIdle {
                    val ui = model.state.value
                    !ui.writing && ui.sharing == WorkflowSharing.Private
                }
            }
            save.assertDoesNotExist()
            val expectedRequest =
                UpdateWorkflowAccessRequest(
                    UpdateWorkflowAccessRequestVisibility.PRIVATE,
                    UpdateWorkflowAccessRequestOrganizationRole.VIEWER,
                )
            assertEquals(listOf(expectedRequest, expectedRequest), shareWrites)
        }
    }

    @Test
    fun deletingAFileRequiresNewConfirmationOnlyWhenItsOwnContentsChange() = withModel { model ->
        val path = "notes.txt"
        fun detail(notes: String, other: String) =
            testWorkflowDetail()
                .copy(
                    files = listOf(FileItem(path, 3.0), FileItem("other.txt", 3.0)),
                    fileContents =
                        listOf(FileContents(path, notes), FileContents("other.txt", other)),
                )
        val current = mutableStateOf(detail("one", "one"))
        compose.setContent {
            OkouTheme {
                val workflow = current.value
                val state = WorkflowState().copy(detail = workflow)
                WorkflowFileRow(model, state, workflow, path, enabled = true)
            }
        }
        compose.onNodeWithContentDescription("Actions for $path").performClick()
        compose.onNodeWithText("Delete").performClick()
        val dialog = compose.onNodeWithText("Delete file")
        dialog.assertExists()
        // The row is visible but the model has no active detail to mutate.
        compose.onNodeWithText("Delete").performClick()
        dialog.assertExists()
        compose.runOnIdle { current.value = detail("one", "two") }
        dialog.assertExists()
        compose.runOnIdle { current.value = detail("two", "two") }
        dialog.assertDoesNotExist()
        compose.onNodeWithText(path).assertIsEnabled()
    }
}
