package ai.okou.android.workflows

import ai.okou.android.api.generated.workflows.*
import ai.okou.android.api.generated.workflows.WorkflowAccessOrganizationRole as OrgRole
import ai.okou.android.api.generated.workflows.WorkflowDetailFilesItem as FileItem
import ai.okou.android.api.generated.workflows.WorkflowSummaryVisibility as Visibility
import ai.okou.android.api.httpError
import ai.okou.android.state.WorkflowTab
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
        act { model.deleteWorkflow(checkNotNull(ui.deleteTarget)) }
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
    fun deletionChecksTheReviewedTitleIncludingTheBlankDisplayNameFallback() = workflowTest {
        val deleted = mutableListOf<String>()
        service.deleteFlow = { deleted += it }
        openWorkflow()
        val reviewed = checkNotNull(ui.deleteTarget)
        assertEquals("Release review", reviewed.title)

        val renamed = service.summary.copy(name = "weekly-payroll", displayName = " ")
        service.catalogRead = { listOf(renamed) }
        service.detail = service.detail.copy(name = renamed.name, displayName = renamed.displayName)
        act { model.realtimeChanged(resync = true) }
        assertEquals(renamed.name, ui.detail?.name)
        assertFalse(model.deleteWorkflow(reviewed))
        assertFalse(ui.writing)
        assertTrue(deleted.isEmpty())

        service.catalogRead = { emptyList() }
        val fresh = checkNotNull(ui.deleteTarget)
        assertEquals(renamed.name, fresh.title)
        assertTrue(model.deleteWorkflow(fresh))
        runCurrent()
        assertEquals(listOf(workflowId), deleted)
    }

    @Test
    fun returningToTheOriginalWorkflowTitleRequiresANewConfirmation() = workflowTest {
        val deleted = mutableListOf<String>()
        service.deleteFlow = { deleted += it }
        openWorkflow()
        val reviewed = checkNotNull(ui.deleteTarget)
        fun refresh(title: String) {
            service.catalogRead = { listOf(service.summary.copy(displayName = title)) }
            service.detail = service.detail.copy(displayName = title)
            act { model.realtimeChanged(resync = true) }
            assertEquals(title, ui.detail?.displayName)
        }
        refresh("Weekly payroll")
        refresh(reviewed.title)
        assertFalse(model.deleteWorkflow(reviewed))
        assertTrue(deleted.isEmpty())
        service.catalogRead = { emptyList() }
        assertTrue(model.deleteWorkflow(checkNotNull(ui.deleteTarget)))
        runCurrent()
        assertEquals(listOf(workflowId), deleted)
    }

    @Test
    fun leavingTheWorkflowBeforeDispatchCancelsThePendingDelete() = workflowTest {
        val deleted = mutableListOf<String>()
        service.deleteFlow = { deleted += it }
        openWorkflow()
        assertTrue(model.deleteWorkflow(checkNotNull(ui.deleteTarget)))
        assertTrue(ui.writing)
        selectAndRun(null)
        assertTrue(deleted.isEmpty())
        assertFalse(ui.writing)
        assertNull(ui.deletedId)
    }

    @Test
    fun losingOwnershipInvalidatesDeletionEvenWhenTheEditorCanStillChangeContent() = workflowTest {
        service.detail = service.detail.copy(visibility = WorkflowDetailVisibility.PUBLIC)
        service.catalogRead = {
            listOf(
                service.summary.copy(
                    visibility = Visibility.PUBLIC,
                    canManage = service.detail.canManage,
                ),
            )
        }
        service.access = { organizationEditorAccess(canManage = service.detail.canManage) }
        openWorkflow()
        assertTrue(checkNotNull(ui.detail).canManage)
        val reviewed = checkNotNull(ui.deleteTarget)
        service.detail = service.detail.copy(canManage = false)
        act { model.realtimeChanged(resync = true) }
        assertTrue(ui.contentEditable)
        assertFalse(checkNotNull(ui.detail).canManage)
        assertFalse(model.deleteWorkflow(reviewed))
        assertFalse(ui.writing)
    }

    @Test
    fun rejectedDeletionKeepsTheWorkflowRulesAndCommandAvailable() = workflowTest {
        val rule = openRule()
        service.deleteFlow = { throw httpError(409) }
        act { model.deleteWorkflow(checkNotNull(ui.deleteTarget)) }
        assertNull(ui.deletedId)
        assertEquals(workflowId, ui.detail?.id)
        assertEquals(WorkflowWriteFailure.Conflict, ui.issue?.failure)
        assertTrue(checkNotNull(ui.issue).confirmedFailure)
        assertEquals(listOf(rule), rulesFor())
        assertEquals(catalogList, ui.catalog)
        assertEquals(workflowId, commands?.single()?.id)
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
    fun onlyAReplacementFitsAtTheFileCountLimit() {
        val editing = WorkflowEditSession.File(WorkflowEdit.File("notes", "文"))
        val full = List(MAX_WORKFLOW_FILES) { FileItem("file-$it", 0.0) }
        assertFalse(editing.fitsFileLimits(full))
        checkNotNull(editing.path).edit { replace(0, length, "file-0") }
        assertTrue(editing.fitsFileLimits(full))
    }
}
