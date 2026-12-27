package ai.okou.android.workflows

import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.workflows.*
import ai.okou.android.api.generated.workflows.WorkflowAccessOrganizationRole as OrgRole
import ai.okou.android.api.generated.workflows.WorkflowDetailFilesItem as FileItem
import ai.okou.android.api.generated.workflows.WorkflowSummaryVisibility as Visibility
import ai.okou.android.api.httpError
import ai.okou.android.feature.workflows.R
import ai.okou.android.state.WorkflowTab
import ai.okou.android.workflows.WorkflowFileConflict as FileConflict
import androidx.compose.ui.text.TextRange
import java.nio.charset.CharacterCodingException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

internal fun organizationEditorAccess(canManage: Boolean) =
    WorkflowAccess(
        WorkflowAccessVisibility.ORGANIZATION,
        OrgRole.EDITOR,
        canEdit = true,
        canManage = canManage,
    )

private val privateOwnerAccess =
    WorkflowAccess(
        WorkflowAccessVisibility.PRIVATE,
        OrgRole.VIEWER,
        canEdit = true,
        canManage = true,
    )

private fun WorkflowModelTestFixture.Service.installFile(
    path: String,
    text: String,
): WorkflowDetailFileContentsItem {
    val file = WorkflowDetailFileContentsItem(path, text)
    val files = listOf(FileItem(path, text.toByteArray().size.toDouble()))
    detail = detail.copy(files = files, fileContents = listOf(file))
    return file
}

internal class WorkflowManagementTest : WorkflowModelTestFixture() {
    @Test
    fun confirmedDeletionEvictsTheDirectoryAndSelectedDetail() = workflowTest {
        openWorkflow()
        service.deleteFlow = { id ->
            assertEquals(workflowId, id)
            service.catalogRead = { emptyList() }
        }
        act { model.deleteWorkflow(workflowId) }
        assertEquals(workflowId, ui.deletedId)
        assertTrue(ui.catalog.orEmpty().isEmpty())
        assertNull(ui.detail)
        assertNull(ui.detailFailure)
        assertTrue(commands.orEmpty().isEmpty())
        assertFalse(ui.writing)
        // A resume or catalog refresh can precede the composable that closes the detail.
        val reads = service.detailReads
        reforeground()
        assertEquals(reads, service.detailReads)
        assertEquals(workflowId, ui.deletedId)
        assertNull(ui.detailFailure)
    }

    @Test
    fun rejectedDeletionKeepsTheWorkflowRulesAndCommandAvailable() = workflowTest {
        val rule = openRule()
        service.deleteFlow = { throw httpError(409) }
        act { model.deleteWorkflow(workflowId) }
        assertNull(ui.deletedId)
        assertEquals(workflowId, ui.detail?.id)
        assertEquals(WorkflowWriteFailure.Conflict, ui.issue?.failure)
        assertTrue(checkNotNull(ui.issue).confirmedFailure)
        assertEquals(listOf(rule), rulesFor())
        assertEquals(catalogList, ui.catalog)
        assertEquals(workflowId, commands?.single()?.id)
    }

    @Test
    fun ownerChangesSharingWithoutEditingFilesOrInstructions() = workflowTest {
        openWorkflow()
        val editor = UpdateWorkflowAccessRequestOrganizationRole.EDITOR
        val request =
            UpdateWorkflowAccessRequest(UpdateWorkflowAccessRequestVisibility.ORGANIZATION, editor)
        val shared = organizationEditorAccess(canManage = true)
        val catalog = service.holdCatalog()
        service.share = {
            assertEquals(request, it)
            shared
        }
        act { model.share(workflowId, WorkflowSharing.Private, request) }
        assertEquals(shared, ui.access)
        assertEquals(WorkflowVisibility.Public, ui.catalog?.single()?.visibility)
        assertEquals(WorkflowDetailVisibility.PUBLIC, ui.detail?.visibility)
        assertTrue(service.workflowUpdates.isEmpty())
        completeAndRun(catalog, listOf(service.summary.copy(visibility = Visibility.PUBLIC)))
        assertEquals(shared, ui.access)
    }

    private fun WorkflowTestScope.assertSharedDetail() {
        assertEquals(WorkflowDetailVisibility.PUBLIC, ui.detail?.visibility)
        assertEquals(OrgRole.VIEWER, ui.access?.organizationRole)
        assertEquals(1, service.detailReads)
    }

    @Test
    fun privateDetailUsesTheRoleOfANewerSharedCatalog() = workflowTest {
        val detail = service.holdDetail()
        val catalog = service.holdCatalog()
        openWorkflow()
        val shared = service.summary.copy(visibility = Visibility.PUBLIC)
        completeAndRun(catalog, listOf(shared))
        completeAndRun(detail, service.detail)
        assertSharedDetail()
    }

    @Test
    fun lateSharedCatalogReadsOnlyTheMissingRole() = workflowTest {
        val catalog = service.holdCatalog()
        openWorkflow()
        assertEquals(WorkflowDetailVisibility.PRIVATE, ui.detail?.visibility)
        assertNull(ui.access)
        val shared = service.summary.copy(visibility = Visibility.PUBLIC)
        completeAndRun(catalog, listOf(shared))
        assertSharedDetail()
    }

    @Test
    fun tabChangesDuringARoleReadRefreshDetailOnceUnlessAccessWasDenied() {
        for (denied in listOf(false, true)) workflowTest {
            val catalog = service.holdCatalog()
            val role = CompletableDeferred<Unit>()
            val access = service.access
            service.access = {
                role.await()
                access(it)
            }
            openWorkflow()
            val shared = service.summary.copy(visibility = Visibility.PUBLIC)
            completeAndRun(catalog, listOf(shared))
            assertNull(ui.access)
            selectAndRun(workflowId, WorkflowTab.Automations)
            selectAndRun(workflowId, WorkflowTab.Instructions)
            assertEquals(1, service.detailReads)

            if (denied) {
                failAndRun(role, httpError(403))
                assertNull(ui.detail)
                assertEquals(1, service.detailReads)
            } else {
                service.detail =
                    service.detail.copy(
                        visibility = WorkflowDetailVisibility.PUBLIC,
                        instruction = "Updated elsewhere",
                    )
                release(role)
                assertEquals(2, service.detailReads)
                assertEquals("Updated elsewhere", ui.detail?.instruction)
                assertEquals(OrgRole.VIEWER, ui.access?.organizationRole)
            }
            assertNull(ui.detailReadStart)
        }
    }

    @Test
    fun contentSaveThatConfirmsSharingLoadsOnlyTheRole() = workflowTest {
        openWorkflow()
        service.updateInstructions = { _, _ ->
            service.detail.copy(
                displayName = "Saved",
                visibility = WorkflowDetailVisibility.PUBLIC,
                files = emptyList(),
            )
        }
        val edit = editableInstructions()
        editAndSave(edit.copy(value = edit.value.copy(title = "Saved")))
        assertEquals("Saved", ui.detail?.displayName)
        assertEquals(OrgRole.VIEWER, ui.access?.organizationRole)
        assertEquals(1, service.detailReads)
    }

    @Test
    fun aPrivateRoleResponseCannotUndoSharingFromANewerCatalog() = workflowTest {
        service.detail = service.detail.copy(visibility = WorkflowDetailVisibility.PUBLIC)
        val catalog = service.holdCatalog()
        val first = CompletableDeferred<WorkflowAccess>()
        val latest = CompletableDeferred<WorkflowAccess>()
        var reads = 0
        service.access = {
            reads++
            if (reads == 1) first.await() else latest.await()
        }
        openWorkflow()
        assertEquals(1, reads)

        // The catalog retry starts after the first role request and confirms workspace sharing.
        val shared = service.summary.copy(visibility = Visibility.PUBLIC, displayName = "Renamed")
        service.catalogRead = { listOf(shared) }
        failAndRun(catalog, httpError(503, retryAfter = 0))
        assertEquals(2, service.catalogReads)
        assertEquals("Renamed", ui.detail?.displayName)

        val privateAccess = privateOwnerAccess
        completeAndRun(first, privateAccess)
        assertEquals(WorkflowDetailVisibility.PUBLIC, ui.detail?.visibility)
        assertEquals(WorkflowVisibility.Public, ui.catalog?.single()?.visibility)
        assertNull(ui.access)
        assertEquals(2, reads)
        val organization = WorkflowAccessVisibility.ORGANIZATION
        val sharedAccess =
            privateAccess.copy(visibility = organization, organizationRole = OrgRole.EDITOR)
        completeAndRun(latest, sharedAccess)
        assertEquals(sharedAccess, ui.access)
        assertEquals(1, service.detailReads)
        assertNull(ui.detailReadStart)

        val _ = service.holdCatalog()
        selectAndRun(null)
        val _ = service.holdDetail()
        selectAndRun()
        assertEquals(WorkflowDetailVisibility.PUBLIC, ui.detail?.visibility)
        assertEquals("Renamed", ui.detail?.displayName)
    }

    @Test
    fun privateAccessUpdatesTheCacheWithoutOverwritingALaterTitle() = workflowTest {
        val detail = service.holdDetail()
        val catalog = service.holdCatalog()
        service.access = { privateOwnerAccess }
        openWorkflow()
        completeAndRun(detail, service.detail.copy(visibility = WorkflowDetailVisibility.PUBLIC))
        val shared = service.summary.copy(displayName = "Renamed", visibility = Visibility.PUBLIC)
        completeAndRun(catalog, listOf(shared))
        assertEquals("Renamed", ui.detail?.displayName)
        assertEquals(WorkflowDetailVisibility.PRIVATE, ui.detail?.visibility)
        assertEquals(WorkflowVisibility.Private, ui.catalog?.single()?.visibility)

        val _ = service.holdCatalog()
        selectAndRun(null)
        val _ = service.holdDetail()
        selectAndRun()
        assertEquals(WorkflowDetailVisibility.PRIVATE, ui.detail?.visibility)
        assertEquals("Renamed", ui.detail?.displayName)
    }

    @Test
    fun olderCatalogOmissionKeepsTheDraftUntilANewerReadRevokesAccess() = workflowTest {
        val detail = service.holdDetail()
        val catalog = service.holdCatalog()
        service.access = { organizationEditorAccess(canManage = false) }
        openWorkflow()
        // The role request starts after the catalog and confirms this member can still edit.
        completeAndRun(
            detail,
            service.detail.copy(visibility = WorkflowDetailVisibility.PUBLIC, canManage = false),
        )
        val draft = editableInstructions().withInstruction("Local changes")
        model.edit(draft)
        assertTrue(ui.hasUnsavedEdits)
        completeAndRun(catalog, emptyList())
        assertEquals(draft, ui.editor)
        assertTrue(ui.contentEditable)
        assertEquals(workflowId, ui.catalog?.single()?.id)
        assertTrue(commands.orEmpty().isEmpty())

        val _ = service.holdDetail()
        service.catalogRead = { emptyList() }
        reforeground()
        assertEquals(WorkflowReadFailure.Unavailable, ui.detailFailure)
        assertNull(ui.detail)
        assertNull(ui.editor)
        assertNull(ui.access)
        assertTrue(ui.catalog.orEmpty().isEmpty())
    }

    private fun WorkflowTestScope.openSharedEditor() {
        service.detail =
            service.detail.copy(visibility = WorkflowDetailVisibility.PUBLIC, canManage = false)
        service.catalogRead = {
            listOf(
                service.summary.copy(
                    displayName = service.detail.displayName,
                    description = service.detail.description,
                    visibility = Visibility.PUBLIC,
                    canManage = false,
                ),
            )
        }
        service.access = { organizationEditorAccess(canManage = false) }
        openWorkflow()
        assertTrue(ui.contentEditable)
    }

    @Test
    fun reopeningFromChatWaitsForTheNewRoleAndReleasesClosedFileBodies() = workflowTest {
        val file = service.installFile("notes.txt", "one")
        openSharedEditor()
        val editor = checkNotNull(ui.access)
        // Closing a direct link hides Workflows without selecting a different ID.
        showDirectory(false)
        assertNull(ui.detail?.fileContents)
        val role = CompletableDeferred<WorkflowAccess>()
        service.access = { role.await() }
        openWorkflow()
        assertEquals(file, ui.detail?.fileContents?.single())
        assertFalse(ui.contentEditable)
        editAndSave(editableInstructions().withInstruction("Cannot edit"))
        model.deleteFile(workflowId, file.path, file.content)
        assertFalse(ui.isEditing)
        assertFalse(ui.writing)
        assertTrue(service.workflowUpdates.isEmpty())
        model.edit(WorkflowEdit.File(file))
        val session = checkNotNull(ui.editing)
        assertTrue(ui.viewingFile)
        assertFalse(model.canEdit(session))
        completeAndRun(role, editor)
        assertEquals(session, ui.editing)
        assertFalse(ui.viewingFile)
        assertTrue(model.canEdit(session))

        service.access = { editor.copy(organizationRole = OrgRole.VIEWER, canEdit = false) }
        reforeground()
        assertEquals(session, ui.editing)
        assertTrue(ui.viewingFile)
        assertFalse(model.canEdit(session))
        service.access = { editor }
        reforeground()
        assertEquals(session, ui.editing)
        assertFalse(ui.viewingFile)
        assertTrue(model.canEdit(session))
    }

    @Test
    fun privateSharingDoesNotAssumeOnlyMeAfterALostResponse() = workflowTest {
        openWorkflow()
        assertEquals(WorkflowSharing.Private, ui.sharing)
        val readback = service.holdDetail()
        service.share = { throw networkError("Lost sharing response") }
        val accessRequest =
            UpdateWorkflowAccessRequest(
                UpdateWorkflowAccessRequestVisibility.ORGANIZATION,
                UpdateWorkflowAccessRequestOrganizationRole.EDITOR,
            )
        model.share(workflowId, WorkflowSharing.Private, accessRequest)
        runCurrent()
        assertNull(ui.sharing)
        completeAndRun(readback, service.detail)
        assertEquals(WorkflowSharing.Private, ui.sharing)
    }

    @Test
    fun lostSharingReceiptRequiresConfirmationBeforeAnotherChange() = workflowTest {
        val owner = organizationEditorAccess(canManage = true)
        service.detail = service.detail.copy(visibility = WorkflowDetailVisibility.PUBLIC)
        service.catalogRead = { listOf(service.summary.copy(visibility = Visibility.PUBLIC)) }
        service.access = { owner }
        openWorkflow()
        assertEquals(owner, ui.access)
        val viewer = UpdateWorkflowAccessRequestOrganizationRole.VIEWER
        val request =
            UpdateWorkflowAccessRequest(UpdateWorkflowAccessRequestVisibility.ORGANIZATION, viewer)
        var attempts = 0
        service.share = {
            attempts++
            throw networkError("Lost sharing response")
        }
        service.access = { throw networkError() }
        val reviewed = checkNotNull(ui.sharing)
        act { model.share(workflowId, reviewed, request) }
        assertNull(ui.access)
        advance(6_000)
        assertTrue(ui.detailFailure is WorkflowReadFailure.Failed)
        assertNull(ui.access)
        act { model.share(workflowId, reviewed, request) }
        assertEquals(1, attempts)
        val confirmed = owner.copy(organizationRole = OrgRole.VIEWER)
        service.access = { confirmed }
        reforeground()
        assertEquals(confirmed, ui.access)
        assertFalse(model.share(workflowId, reviewed, request))
        assertEquals(1, attempts)
    }

    @Test
    fun replacementKeepsTheNewlyReadFileIfTheNetworkDropsAfterPreflight() = workflowTest {
        val file = service.installFile("notes", "one")
        openSharedEditor()
        val reads = service.detailReads
        val changed = file.copy(content = "two")
        service.detailRead = {
            if (service.detailReads > reads + 1) throw networkError()
            service.detail.copy(fileContents = listOf(changed))
        }
        service.access = { throw networkError() }
        val draft = WorkflowEdit.File(file.path, "mine")
        model.edit(draft)
        model.save(draft, replacing = file)
        model.state.first { !it.writing }
        advance(6000)

        assertEquals(changed, ui.detail?.fileContents?.single())
        assertEquals(reads + 1, service.detailReads)
        assertEquals(WorkflowWriteFailure.Conflict, ui.issue?.failure)
        assertEquals(draft, ui.editor)
        assertTrue(service.workflowUpdates.isEmpty())
    }

    @Test
    fun viewerCanReadFilesButCannotSubmitChangesAfterLosingTheEditorRole() = workflowTest {
        val existing = service.installFile("notes.txt", "one")
        openSharedEditor()
        val draft = WorkflowEdit.File(existing, "my edit")
        model.edit(draft)
        val editor = checkNotNull(ui.access)
        service.access = { editor.copy(organizationRole = OrgRole.VIEWER, canEdit = false) }
        reforeground()
        assertFalse(ui.contentEditable)
        assertEquals(draft, ui.editor)
        assertFalse(ui.viewingFile)
        assertFalse(model.canEdit(checkNotNull(ui.editing)))
        saveAndRun(draft)
        model.clearEdit()
        val reads = service.detailReads
        model.deleteFile(workflowId, existing.path, existing.content)
        model.edit(editableInstructions())
        assertNull(ui.editor)
        val reader = WorkflowEdit.File(existing)
        model.edit(reader)
        assertEquals(reader, ui.editor)
        assertTrue(ui.viewingFile)
        saveAndRun(reader)
        assertEquals(reads, service.detailReads)
        assertTrue(service.workflowUpdates.isEmpty())
    }

    @Test
    fun editorCanEditContentButCannotDeleteOrReshare() = workflowTest {
        openSharedEditor()
        var ownerWrites = 0
        service.deleteFlow = { ownerWrites++ }
        service.share = {
            ownerWrites++
            error("Not an owner")
        }
        model.deleteWorkflow(workflowId)
        val accessRequest =
            UpdateWorkflowAccessRequest(
                UpdateWorkflowAccessRequestVisibility.PRIVATE,
                UpdateWorkflowAccessRequestOrganizationRole.VIEWER,
            )
        model.share(workflowId, checkNotNull(ui.sharing), accessRequest)
        runCurrent()
        assertEquals(0, ownerWrites)
        model.edit(checkNotNull(ui.detail).editableInstructions())
        assertTrue(ui.isEditing)
    }

    @Test
    fun sharedEditorKeepsAnExplicitClearAndSavesOnlyOutstandingChanges() = workflowTest {
        service.detail = service.detail.copy(instruction = "Initial steps")
        openSharedEditor()
        model.edit(editableInstructions())
        val editing = ui.editing as WorkflowEditSession.Instructions
        editing.title.edit { replace(0, length, "Draft title") }
        editing.instruction.edit { replace(0, length, "") }
        service.detail = service.detail.copy(displayName = "Draft title", instruction = "New steps")
        reforeground()
        assertEquals("", editing.draft.value.instruction)
        assertTrue(editing.draft.canSave)

        service.detail =
            service.detail.copy(displayName = "Final title", description = "New purpose")
        reforeground()
        assertEquals("Final title", editing.title.text.toString())
        assertEquals("New purpose", editing.purpose.text.toString())
        saveAndRun(editing.draft)
        val sent = service.workflowUpdates.single()
        assertEquals(CanonicalOptional.Absent, sent.displayName)
        assertEquals(CanonicalOptional.Absent, sent.description)
        assertEquals(CanonicalOptional.Present(""), sent.instruction)
        assertEquals("", ui.detail?.instruction)
        assertNull(ui.editor)
    }

    @Test
    fun rejectedSharedEditFreezesUntilAccessIsConfirmed() = workflowTest {
        openSharedEditor()
        val editorAccess = checkNotNull(ui.access)
        val access = CompletableDeferred<WorkflowAccess>()
        service.access = { access.await() }
        service.updateInstructions = { _, _ -> throw httpError(403) }
        val original = editableInstructions()
        val draft = original.copy(value = original.value.copy(instruction = "Local changes"))
        editAndSave(draft)
        assertFalse(ui.contentEditable)
        assertEquals(draft, ui.editor)
        saveAndRun(draft)
        assertEquals(1, service.workflowUpdates.size)

        completeAndRun(access, editorAccess)
        assertTrue(ui.contentEditable)
        assertEquals(draft, ui.editor)
        service.access = { editorAccess.copy(organizationRole = OrgRole.VIEWER, canEdit = false) }
        saveAndRun(draft)
        assertEquals(2, service.workflowUpdates.size)
        assertFalse(ui.contentEditable)
        assertEquals(draft, ui.editor)
        assertEquals(workflowId, ui.detail?.id)
        saveAndRun(draft)
        assertEquals(2, service.workflowUpdates.size)
        service.access = { editorAccess }
        reforeground()
        assertTrue(ui.contentEditable)
        assertEquals(draft, ui.editor)
    }
}

internal class WorkflowFilesTest : WorkflowModelTestFixture() {
    @Test
    fun deniedFilePreflightClearsContentWithoutAnotherRead() = workflowTest {
        val file = service.installFile("notes", "old")
        openWorkflow()
        val reads = service.detailReads
        service.detailRead = {
            if (service.detailReads == reads + 1) throw httpError(403)
            throw networkError()
        }
        editAndSave(WorkflowEdit.File(file, "new"))

        assertEquals(WorkflowReadFailure.Unavailable, ui.detailFailure)
        assertNull(ui.detail)
        assertNull(ui.editor)
        assertTrue(ui.catalog.orEmpty().isEmpty())
        assertTrue(commands.orEmpty().isEmpty())
        assertTrue(service.workflowUpdates.isEmpty())
        assertEquals(reads + 1, service.detailReads)
    }

    @Test
    fun fileSaveUsesOnlyFreshSiblingsAndStopsAtAChangedTarget() = workflowTest {
        val file = WorkflowDetailFileContentsItem("notes", "one")
        val sibling = WorkflowDetailFileContentsItem("more", "old")
        service.detail =
            service.detail.copy(
                files = listOf(FileItem(file.path, 3.0), FileItem(sibling.path, 3.0)),
                fileContents = listOf(file, sibling),
            )
        openWorkflow()
        val draft = WorkflowEdit.File(file, "my edit")
        val changed = file.copy(content = "two")
        val freshSibling = sibling.copy(content = "new")
        service.detail = service.detail.copy(fileContents = listOf(changed, freshSibling))
        val reads = service.detailReads
        editAndSave(draft)
        model.state.first { !it.writing }
        runCurrent()
        assertEquals(reads + 1, service.detailReads)
        assertTrue(service.workflowUpdates.isEmpty())
        assertEquals(WorkflowWriteFailure.Conflict, ui.issue?.failure)
        val retained = ui.editor as WorkflowEdit.File
        assertEquals(draft.text, retained.text)
        assertNull((ui.editing as WorkflowEditSession.File).path)
        assertEquals(changed, retained.replacementIn(ui.detail))
        act { model.save(retained, replacing = file) }
        assertTrue(service.workflowUpdates.isEmpty())

        service.detail = service.detail.copy(fileContents = listOf(changed, sibling))
        model.save(retained, replacing = changed)
        model.state.first { !it.writing }
        val update = service.workflowUpdates.single()
        val expected = mapOf(file.path to draft.text, sibling.path to sibling.content)
        assertEquals(expected, update.files?.associate { it.path to it.content })
        assertEquals(CanonicalOptional.Absent, update.instruction)
        assertNull(ui.editor)
    }

    @Test
    fun fileDeletionDistinguishesReadFailuresFromRejectedUpdates() = workflowTest {
        val file = service.installFile("notes.txt", "old")
        openWorkflow()
        for (status in listOf(500, 429)) {
            service.detailRead = {
                service.detailRead = { service.detail }
                throw httpError(status)
            }
            assertTrue(model.deleteFile(workflowId, file.path, file.content))
            model.state.first { !it.writing }
            runCurrent()
            assertFalse(checkNotNull(ui.issue).confirmedFailure)
            assertTrue(service.workflowUpdates.isEmpty())
            assertEquals(file, ui.detail?.fileContents?.single())
        }

        service.updateInstructions = { _, _ -> throw httpError(429) }
        assertTrue(model.deleteFile(workflowId, file.path, file.content))
        model.state.first { !it.writing }
        runCurrent()
        assertTrue(checkNotNull(ui.issue).confirmedFailure)
        assertEquals(1, service.workflowUpdates.size)
        assertEquals(file, ui.detail?.fileContents?.single())
    }

    @Test
    fun fileDeletionRechecksReviewedTextAndKeepsNewSiblings() = workflowTest {
        val target = WorkflowDetailFileContentsItem("a", "old")
        service.detail =
            service.detail.copy(files = listOf(FileItem("a", 3.0)), fileContents = listOf(target))
        openWorkflow()
        val newer = target.copy(content = "new")
        service.detail = service.detail.copy(fileContents = listOf(newer))
        val reads = service.detailReads
        assertTrue(model.deleteFile(workflowId, target.path, target.content))
        model.state.first { !it.writing }
        runCurrent()
        assertEquals(reads + 1, service.detailReads)
        assertTrue(service.workflowUpdates.isEmpty())
        assertEquals(newer, ui.detail?.fileContents?.single())
        assertFalse(model.deleteFile(workflowId, target.path, target.content))
        assertFalse(ui.writing)
        val sibling = WorkflowDetailFileContentsItem("b", "added")
        service.detail =
            service.detail.copy(
                files = service.detail.files.orEmpty() + FileItem("b", 5.0),
                fileContents = listOf(newer, sibling),
            )
        assertTrue(model.deleteFile(workflowId, newer.path, newer.content))
        model.state.first { !it.writing }
        val kept = checkNotNull(service.workflowUpdates.single().files).single()
        assertEquals(sibling.path, kept.path)
        assertEquals(sibling.content, kept.content)
    }

    @Test
    fun titleSaveWaitsForFreshBodiesBeforeOfferingFileActions() = workflowTest {
        val old = service.installFile("notes.txt", "old")
        openWorkflow()
        val reads = service.detailReads
        val pending = service.holdDetail()
        val metadata = service.detail.copy(displayName = "Renamed", fileContents = null)
        service.updateInstructions = { _, request ->
            assertNull(request.files)
            metadata
        }
        val original = editableInstructions()
        editAndSave(original.copy(value = original.value.copy(title = "Renamed")))

        assertEquals(reads + 1, service.detailReads)
        assertEquals("Renamed", ui.detail?.displayName)
        assertFalse(ui.isEditing)
        assertFalse(ui.writing)
        assertNull(checkNotNull(ui.detail).completeFiles())
        act { model.deleteFile(workflowId, old.path, old.content) }
        assertEquals(1, service.workflowUpdates.size)
        assertEquals(reads + 1, service.detailReads)
        val latest = old.copy(content = "new")
        completeAndRun(pending, metadata.copy(fileContents = listOf(latest)))
        assertEquals(listOf(latest), ui.detail?.completeFiles())
    }

    @Test
    fun failedFileRefreshKeepsTheSavedTitleAndReportsAReadFailure() = workflowTest {
        service.detail =
            service.detail.copy(
                files = listOf(FileItem("notes.txt", 3.0)),
                fileContents = listOf(WorkflowDetailFileContentsItem("notes.txt", "old")),
            )
        openWorkflow()
        service.updateInstructions = { _, _ ->
            val files = listOf(FileItem("notes.txt", 6.0))
            service.detail.copy(displayName = "Renamed", files = files, fileContents = null)
        }
        service.detailRead = { throw networkError() }
        val original = editableInstructions()
        editAndSave(original.copy(value = original.value.copy(title = "Renamed")))
        advance(6_000)
        assertTrue(ui.detailFailure is WorkflowReadFailure.Failed)
        assertEquals("Renamed", ui.detail?.displayName)
        assertNull(checkNotNull(ui.detail).completeFiles())
        assertFalse(ui.isEditing)
        assertNull(ui.issue)
        assertEquals(1, service.workflowUpdates.size)
    }

    @Test
    fun emptyAttachmentSetNeedsNoExtraRead() = workflowTest {
        service.detail = service.detail.copy(files = emptyList(), fileContents = null)
        openWorkflow()
        val reads = service.detailReads
        val original = editableInstructions()
        editAndSave(original.copy(value = original.value.copy(instruction = "Updated")))
        assertEquals("Updated", ui.detail?.instruction)
        assertTrue(checkNotNull(ui.detail?.completeFiles()).isEmpty())
        assertEquals(reads, service.detailReads)
    }

    @Test
    fun uploadCannotReplaceAnExistingFileWithoutConfirmingThatContent() = workflowTest {
        val existing = service.installFile("notes.txt", "one")
        openWorkflow()
        val upload = WorkflowEdit.File(existing.path, "two")
        model.edit(upload)
        model.save(upload)
        act { model.save(upload, replacing = existing.copy(content = "stale")) }
        assertTrue(ui.isEditing)
        assertFalse(ui.writing)
        assertTrue(service.workflowUpdates.isEmpty())
        assertEquals(existing, ui.detail?.fileContents?.single())
    }

    @Test
    fun hiddenWhitespaceInAnAddedPathStillRequiresReplacementConfirmation() = workflowTest {
        val existing = service.installFile("notes.txt", "one")
        openWorkflow()
        model.edit(WorkflowEdit.File("", "two"))
        val editing = ui.editing as WorkflowEditSession.File
        val reads = service.detailReads
        for (input in listOf(" notes.txt", "notes.txt ", "notes.txt\n", "note\rs.txt")) {
            checkNotNull(editing.path).edit { replace(0, length, input) }
            val status = WorkflowEditStatus(ui, editing)
            assertEquals(existing, status.replacement)
            assertTrue(status.canSave)
            saveAndRun(editing.draft)
            assertFalse(ui.writing)
        }
        assertEquals(reads, service.detailReads)
        model.save(editing.draft, replacing = existing)
        model.state.first { !it.writing }
        val sent = checkNotNull(service.workflowUpdates.single().files).single()
        assertEquals(existing.path, sent.path)
        assertEquals("two", sent.content)
    }

    @Test
    fun pastedLineBreaksMatchTheDisplayedNameWithoutChangingFileContent() = workflowTest {
        val existing = service.installFile("release notes.txt", "one")
        openWorkflow()
        val body = "first\r\nsecond\n"
        model.edit(WorkflowEdit.File("release\nnotes.txt", body))
        val editing = ui.editing as WorkflowEditSession.File
        assertEquals(existing, editing.draft.replacementIn(ui.detail))
        checkNotNull(editing.path).edit { replace(0, length, "release\r\nnotes.txt") }
        saveAndRun(editing.draft)
        assertFalse(ui.writing)
        assertTrue(service.workflowUpdates.isEmpty())
        model.save(editing.draft, replacing = existing)
        model.state.first { !it.writing }
        val sent = checkNotNull(service.workflowUpdates.single().files).single()
        assertEquals(existing.path, sent.path)
        assertEquals(body, sent.content)
    }

    @Test
    fun refreshedFileKeepsItsExactPathWhenASiblingMatchesTheDraft() = workflowTest {
        val stored = WorkflowDetailFileContentsItem("notes.txt ", "one")
        val sibling = WorkflowDetailFileContentsItem("notes.txt", "mine")
        service.detail =
            service.detail.copy(
                files = listOf(FileItem(stored.path, 3.0), FileItem(sibling.path, 4.0)),
                fileContents = listOf(stored, sibling),
            )
        openWorkflow()
        model.edit(WorkflowEdit.File(stored, "mine"))
        val changed = stored.copy(content = "two")
        service.detail = service.detail.copy(fileContents = listOf(changed, sibling))
        reforeground()
        val draft = ui.editor as WorkflowEdit.File
        assertTrue(ui.hasUnsavedEdits)
        assertEquals(changed, draft.replacementIn(ui.detail))
        model.save(draft, replacing = sibling)
        assertFalse(ui.writing)
        model.save(draft, replacing = changed)
        model.state.first { !it.writing }
        assertEquals(
            mapOf(stored.path to "mine", sibling.path to sibling.content),
            service.workflowUpdates.single().files?.associate { it.path to it.content },
        )
    }

    @Test
    fun matchingUploadNeedsNeitherSaveNorDiscardUntilThePathOrTextDiffers() = workflowTest {
        val existing = service.installFile("notes.txt", "one")
        openWorkflow()
        model.edit(WorkflowEdit.File(existing.path, existing.content))
        val editing = ui.editing as WorkflowEditSession.File
        fun checkChanges(expected: Boolean) {
            val status = WorkflowEditStatus(ui, editing)
            assertEquals(expected, status.canSave)
            assertEquals(expected, ui.hasUnsavedEdits)
        }

        checkChanges(false)
        val reads = service.detailReads
        act { model.save(editing.draft, replacing = existing) }
        assertEquals(reads, service.detailReads)
        assertTrue(service.workflowUpdates.isEmpty())

        val path = checkNotNull(editing.path)
        path.edit { replace(0, length, "copy.txt") }
        checkChanges(true)
        path.edit { replace(0, length, existing.path) }
        checkChanges(false)
        editing.content.edit { replace(0, length, "two") }
        checkChanges(true)
        service.detail = service.detail.copy(fileContents = listOf(existing.copy(content = "two")))
        reforeground()
        checkChanges(false)
        assertEquals("two", editing.content.text.toString())
        assertTrue(editing.draft.target is WorkflowFileTarget.New)
    }

    @Test
    fun fileInputAndSaveFollowBothConfirmedListsWithoutLosingTheDraft() = workflowTest {
        val file = WorkflowDetailFileContentsItem("notes", "one")
        val sibling = WorkflowDetailFileContentsItem("other", "two")
        val metadata = FileItem(file.path, 3.0)
        val complete =
            service.detail.copy(
                files = listOf(metadata, FileItem(sibling.path, 3.0)),
                fileContents = listOf(file, sibling),
            )
        service.detail = complete
        openWorkflow()
        model.edit(WorkflowEdit.File(file))
        val editing = ui.editing as WorkflowEditSession.File
        assertTrue(model.canEdit(editing))
        editing.content.edit { replace(0, length, "unsaved") }

        fun refresh(detail: WorkflowDetail, editable: Boolean) {
            service.detail = detail
            reforeground()
            assertEquals(WorkflowEdit.File(file, "unsaved"), ui.editor)
            assertEquals(editable, model.canEdit(editing))
            assertEquals(editable, WorkflowEditStatus(ui, editing).canSave)
        }

        for (incomplete in
            listOf(
                complete.copy(fileContents = null),
                complete.copy(fileContents = listOf(file, sibling.copy(path = "mismatch"))),
                complete.copy(fileContents = listOf(file, file)),
                complete.copy(files = listOf(metadata, metadata)),
            )) {
            refresh(incomplete, editable = false)
            refresh(complete, editable = true)
        }
    }

    @Test
    fun fileDraftSurvivesAnIncompleteReadAndAConcurrentRemoval() {
        val draft =
            WorkflowEdit.File(WorkflowDetailFileContentsItem("notes.txt ", "one"), "unsaved")
        val session = WorkflowEditSession.File(draft)
        val missing =
            testWorkflowDetail()
                .copy(files = listOf(FileItem(draft.path, 3.0)), fileContents = null)
        assertTrue(session.receiveConfirmed(missing))
        assertEquals(draft, session.draft)
        assertFalse(WorkflowState().copy(detail = missing).canEdit(session.draft))
        val deleted = missing.copy(files = emptyList(), fileContents = emptyList())
        assertTrue(session.receiveConfirmed(deleted))
        assertEquals(draft.path, session.draft.path)
        assertEquals(draft.text, session.draft.text)
        assertNull(session.path)
        assertNull(session.draft.replacementIn(deleted))
        val state = WorkflowState().copy(detail = deleted)
        assertTrue(WorkflowEditStatus(state, session).canSave)
        assertFalse(session.receiveConfirmed(deleted, contentEditable = false))
    }

    @Test
    fun invalidAdditionStaysEditableWithoutAReadOrWrite() = workflowTest {
        service.detail =
            service.detail.copy(
                files = listOf(FileItem("notes", 3.0)),
                fileContents = listOf(WorkflowDetailFileContentsItem("notes", "one")),
            )
        openWorkflow()
        val initialReads = service.detailReads
        val draft = WorkflowEdit.File("notes/child", "two")
        model.edit(draft)
        val status = WorkflowEditStatus(ui, checkNotNull(ui.editing))
        assertEquals(R.string.workflow_file_path_conflict, status.pathError)
        assertFalse(status.canSave)
        saveAndRun(draft)
        assertEquals(draft, ui.editor)
        assertEquals(initialReads, service.detailReads)
        assertTrue(service.workflowUpdates.isEmpty())
    }

    @Test
    fun incompleteUnicodeCannotChangeThePathOrTextOnSave() = workflowTest {
        val sibling = WorkflowDetailFileContentsItem("?.txt", "keep")
        service.detail =
            service.detail.copy(
                files = listOf(FileItem(sibling.path, 4.0)),
                fileContents = listOf(sibling),
            )
        openWorkflow()
        model.edit(WorkflowEdit.File("💬.txt", "copy"))
        val editing = ui.editing as WorkflowEditSession.File
        val reads = service.detailReads
        // Removing half the emoji would encode the new path as the sibling's name.
        val path = checkNotNull(editing.path)
        path.edit { replace(1, 2, "") }
        saveAndRun(editing.draft)
        assertEquals(reads, service.detailReads)
        path.edit { replace(0, length, "💬.txt") }
        editing.content.edit { replace(0, length, "\uDC00") }
        saveAndRun(editing.draft)
        assertEquals(reads, service.detailReads)
        assertTrue(service.workflowUpdates.isEmpty())

        editing.content.edit { replace(0, length, "😀") }
        model.save(editing.draft)
        model.state.first { !it.writing }
        assertEquals(
            mapOf(sibling.path to sibling.content, "💬.txt" to "😀"),
            service.workflowUpdates.single().files?.associate { it.path to it.content },
        )
    }
}

internal class WorkflowFileValidationTest {
    private var scans = 0

    private fun measure(text: String): Long? {
        scans++
        return workflowFileByteCount(text)
    }

    @Test
    fun renamingAnUploadAndMovingTheCaretReuseTheValidatedSize() {
        val text = "a".repeat(64 * 1024)
        val editing = WorkflowEditSession.File(WorkflowEdit.File("", text), ::measure)
        val state = WorkflowState().copy(detail = testWorkflowDetail(emptyFiles = true))
        val path = checkNotNull(editing.path)
        assertEquals(text, editing.draft.text)
        assertEquals(0, scans)
        repeat(24) {
            val name = "a".repeat(it + 1) + ".txt"
            path.edit { replace(0, length, name) }
            assertEquals(name, editing.draft.path)
            assertTrue(WorkflowEditStatus(state, editing).canSave)
            editing.content.edit { selection = TextRange(it + 1) }
            assertTrue(WorkflowEditStatus(state, editing).canSave)
        }
        assertEquals(text.length.toLong(), editing.byteCount)
        assertEquals(1, scans)

        editing.content.edit { replace(0, 1, "文") }
        assertTrue(WorkflowEditStatus(state, editing).canSave)
        assertEquals(text.length + 2L, editing.byteCount)
        assertEquals(2, scans)

        editing.content.edit { replace(0, 1, "\uD800") }
        repeat(24) { assertFalse(WorkflowEditStatus(state, editing).canSave) }
        assertEquals(3, scans)
    }

    @Test
    fun confirmingAnEditOnlyRescansWhenTheServerTextChanges() {
        val original = WorkflowDetailFileContentsItem("notes", "old")
        val editing = WorkflowEditSession.File(WorkflowEdit.File(original), ::measure)
        fun refresh(text: String) {
            val detail =
                testWorkflowDetail()
                    .copy(
                        files = listOf(FileItem(original.path, text.toByteArray().size.toDouble())),
                        fileContents = listOf(original.copy(content = text)),
                    )
            assertTrue(editing.receiveConfirmed(detail))
            assertFalse(editing.draft.changed)
            assertFalse(WorkflowEditStatus(WorkflowState().copy(detail = detail), editing).canSave)
        }

        editing.content.edit { replace(0, length, "文") }
        val typed = editing.draft
        assertTrue(typed.changed)
        assertEquals(3L, editing.byteCount)
        repeat(24) { refresh("文") }
        assertEquals(1, scans)

        refresh("😀")
        assertEquals("😀", editing.draft.text)
        assertEquals(4L, editing.byteCount)
        assertEquals(2, scans)
        assertEquals("文", typed.text)
    }

    @Test
    fun fileSaveTracksUtf8EditsAndCreditsOnlyThePathBeingReplaced() {
        val existing = WorkflowDetailFileContentsItem("notes", "old")
        val sibling = WorkflowDetailFileContentsItem("other", "a".repeat(MAX_WORKFLOW_BYTES - 3))
        val detail =
            testWorkflowDetail()
                .copy(
                    files =
                        listOf(
                            FileItem(existing.path, 3.0),
                            FileItem(sibling.path, MAX_WORKFLOW_BYTES - 3.0),
                        ),
                    fileContents = listOf(existing, sibling),
                )
        val state = WorkflowState().copy(detail = detail)
        val editing = WorkflowEditSession.File(WorkflowEdit.File(existing.path, "文"))
        fun status() = WorkflowEditStatus(state, editing)

        assertTrue(status().canSave)
        assertEquals(existing, status().replacement)
        val path = checkNotNull(editing.path)
        path.edit { replace(0, length, "new") }
        assertFalse(status().canSave)
        assertNull(status().replacement)
        path.edit { replace(0, length, existing.path) }
        assertTrue(status().canSave)

        for (invalid in listOf("文a", "\u0000", "\uD800")) {
            editing.content.edit { replace(0, length, invalid) }
            assertFalse(status().canSave)
        }
        editing.content.edit { replace(0, length, "字") }
        assertTrue(status().canSave)
    }

    @Test
    fun onlyAReplacementFitsAtTheFileCountLimit() {
        val editing = WorkflowEditSession.File(WorkflowEdit.File("notes", "文"))
        val full = List(MAX_WORKFLOW_FILES) { FileItem("file-$it", 0.0) }
        assertFalse(editing.fitsFileLimits(full))
        checkNotNull(editing.path).edit { replace(0, length, "file-0") }
        assertTrue(editing.fitsFileLimits(full))
    }

    @Test
    fun filePathsRespectSegmentBytesReservedDirectoriesAndSiblingFiles() {
        assertNull(workflowPathError("文".repeat(85)))
        assertEquals(R.string.workflow_file_segment_limit, workflowPathError("文".repeat(86)))
        assertEquals(R.string.workflow_invalid_path, workflowPathError("SKILL.md/notes"))
        val files = listOf(FileItem("docs/notes", 0.0))
        assertEquals(R.string.workflow_file_path_conflict, workflowPathError("docs", files))
        val expected = R.string.workflow_file_path_conflict
        assertEquals(expected, workflowPathError("docs/notes/child", files))
        assertNull(workflowPathError("docs/notes", files))
        assertNull(workflowPathError("docs/notes.txt", files))
    }

    @Test
    fun fileChangesRequireCompleteContentsAndKeepOtherFiles() {
        val file = WorkflowDetailFileContentsItem("src/example.txt", "one")
        val sibling = WorkflowDetailFileContentsItem("README.md", "newer")
        val detail =
            testWorkflowDetail()
                .copy(
                    files = listOf(FileItem(file.path, 3.0), FileItem(sibling.path, 5.0)),
                    fileContents = listOf(file, sibling),
                )
        val update = detail.fileUpdate(file.path, file.content, "two")
        val expected = mapOf(file.path to "two", sibling.path to "newer")
        assertEquals(expected, update.files?.associate { it.path to it.content })
        assertEquals(
            sibling.path,
            detail.fileUpdate(file.path, file.content, null).files?.single()?.path,
        )
        assertThrows(FileConflict::class.java) {
            detail.copy(fileContents = listOf(file)).fileUpdate(file.path, file.content, null)
        }
        val changed =
            assertThrows(FileConflict::class.java) {
                detail.fileUpdate(file.path, "stale", "overwrite")
            }
        assertEquals(detail, changed.latest)
        val directoryConflict =
            assertThrows(FileConflict::class.java) { detail.fileUpdate("src", null, "new file") }
        assertEquals(detail, directoryConflict.latest)
        val incomplete =
            assertThrows(FileConflict::class.java) {
                detail
                    .copy(fileContents = listOf(file, sibling.copy(content = "n")))
                    .fileUpdate(file.path, "stale", null)
            }
        assertNull(incomplete.latest)
        assertThrows(FileConflict::class.java) {
            val duplicate = FileItem(file.path, 3.0)
            detail
                .copy(files = listOf(duplicate, duplicate))
                .fileUpdate(file.path, file.content, null)
        }
        assertEquals(
            emptyList<Any>(),
            testWorkflowDetail()
                .copy(files = detail.files?.take(1), fileContents = listOf(file))
                .fileUpdate(file.path, "one", null)
                .files,
        )
        for (path in listOf("SKILL.md", "../note", "a//b", "/home", "a/./b", "a\\b")) assertEquals(
            R.string.workflow_invalid_path,
            workflowPathError(path),
        )
        assertEquals("测试", "测试".byteInputStream().readWorkflowText())
        assertThrows(CharacterCodingException::class.java) {
            byteArrayOf(-1).inputStream().readWorkflowText()
        }
    }
}
