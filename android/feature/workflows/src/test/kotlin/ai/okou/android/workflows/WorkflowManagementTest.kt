package ai.okou.android.workflows

import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.workflows.CreateSkillImportSessionRequestProvider
import ai.okou.android.api.generated.workflows.SkillImportSession
import ai.okou.android.api.generated.workflows.SkillImportSessionLimits
import ai.okou.android.api.generated.workflows.UpdateWorkflowAccessRequest
import ai.okou.android.api.generated.workflows.UpdateWorkflowAccessRequestOrganizationRole
import ai.okou.android.api.generated.workflows.UpdateWorkflowAccessRequestVisibility
import ai.okou.android.api.generated.workflows.WorkflowAccess
import ai.okou.android.api.generated.workflows.WorkflowAccessOrganizationRole
import ai.okou.android.api.generated.workflows.WorkflowAccessVisibility
import ai.okou.android.api.generated.workflows.WorkflowDetailFileContentsItem
import ai.okou.android.api.generated.workflows.WorkflowDetailFilesItem
import ai.okou.android.api.generated.workflows.WorkflowDetailVisibility
import ai.okou.android.api.generated.workflows.WorkflowSummaryVisibility
import ai.okou.android.feature.workflows.R
import ai.okou.android.state.WorkflowTab
import java.nio.charset.CharacterCodingException
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

internal fun testImportSession(sequence: Int, now: Instant) =
    SkillImportSession(
        "test-$sequence",
        "https://example.org/upload",
        "temporary-$sequence",
        now.plusSeconds(60).toString(),
        SkillImportSessionLimits(1, 2, 3, 4, 5, 6),
    )

internal class WorkflowManagementTest : WorkflowModelTestFixture() {
    @Test
    fun deletingARuleOnlyRemovesTheConfirmedRule() = workflowTest {
        val rule = openRule()
        service.deleteRule = { throw httpError(500) }
        model.deleteAutomation(workflowId, rule.id)
        runCurrent()
        assertEquals(listOf(rule), automations)
        assertTrue(ui.issue != null)
        service.deleteRule = { id -> assertEquals(rule.id, id) }
        model.deleteAutomation(workflowId, rule.id)
        runCurrent()
        assertTrue(automations.orEmpty().isEmpty())
        assertTrue(rulesFor().orEmpty().isEmpty())
        assertNull(ui.issue)
    }

    @Test
    fun confirmedDeletionEvictsTheDirectoryAndSelectedDetail() = workflowTest {
        openWorkflow()
        service.deleteFlow = { id ->
            assertEquals(workflowId, id)
            service.catalogRead = { emptyList() }
        }
        model.deleteWorkflow(workflowId)
        runCurrent()
        assertEquals(workflowId, ui.deletedId)
        assertTrue(ui.catalog.orEmpty().isEmpty())
        assertNull(ui.detail)
        assertNull(ui.detailFailure)
        assertFalse(ui.writing)
        // A resume or catalog refresh can precede the composable that closes the detail.
        val reads = service.detailReads
        reforeground()
        assertEquals(reads, service.detailReads)
        assertEquals(workflowId, ui.deletedId)
        assertNull(ui.detailFailure)
    }

    @Test
    fun privateDetailUsesTheRoleOfANewerSharedCatalog() = workflowTest {
        val detail = service.holdDetail()
        val catalog = service.holdCatalog()
        openWorkflow()
        val shared = service.summary.copy(visibility = WorkflowSummaryVisibility.PUBLIC)
        completeAndRun(catalog, listOf(shared))
        completeAndRun(detail, service.detail)
        assertEquals(WorkflowDetailVisibility.PUBLIC, ui.detail?.visibility)
        assertEquals(WorkflowAccessOrganizationRole.VIEWER, ui.access?.organizationRole)
        assertEquals(1, service.detailReads)
    }

    @Test
    fun lateSharedCatalogReadsOnlyTheMissingRole() = workflowTest {
        val catalog = service.holdCatalog()
        openWorkflow()
        assertEquals(WorkflowDetailVisibility.PRIVATE, ui.detail?.visibility)
        assertNull(ui.access)
        val shared = service.summary.copy(visibility = WorkflowSummaryVisibility.PUBLIC)
        completeAndRun(catalog, listOf(shared))
        assertEquals(WorkflowDetailVisibility.PUBLIC, ui.detail?.visibility)
        assertEquals(WorkflowAccessOrganizationRole.VIEWER, ui.access?.organizationRole)
        assertEquals(1, service.detailReads)
    }

    @Test
    fun tabChangesDuringARoleReadRefreshDetailOnceUnlessAccessWasDenied() {
        for (denied in listOf(false, true)) {
            workflowTest {
                val catalog = service.holdCatalog()
                val role = CompletableDeferred<Unit>()
                val access = service.access
                service.access = {
                    role.await()
                    access(it)
                }
                openWorkflow()
                val shared = service.summary.copy(visibility = WorkflowSummaryVisibility.PUBLIC)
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
                    assertEquals(WorkflowAccessOrganizationRole.VIEWER, ui.access?.organizationRole)
                }
                assertNull(ui.detailReadStart)
            }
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
        assertEquals(WorkflowAccessOrganizationRole.VIEWER, ui.access?.organizationRole)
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
        val shared =
            service.summary.copy(
                visibility = WorkflowSummaryVisibility.PUBLIC,
                displayName = "Renamed",
            )
        service.catalogRead = { listOf(shared) }
        failAndRun(catalog, httpError(503, retryAfter = 0))
        assertEquals(2, service.catalogReads)
        assertEquals("Renamed", ui.detail?.displayName)

        val privateAccess =
            WorkflowAccess(
                WorkflowAccessVisibility.PRIVATE,
                WorkflowAccessOrganizationRole.VIEWER,
                true,
                true,
            )
        completeAndRun(first, privateAccess)
        assertEquals(WorkflowDetailVisibility.PUBLIC, ui.detail?.visibility)
        assertEquals(WorkflowVisibility.Public, ui.catalog?.single()?.visibility)
        assertNull(ui.access)
        assertEquals(2, reads)
        val sharedAccess =
            privateAccess.copy(
                visibility = WorkflowAccessVisibility.ORGANIZATION,
                organizationRole = WorkflowAccessOrganizationRole.EDITOR,
            )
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
        service.access = {
            WorkflowAccess(
                WorkflowAccessVisibility.PRIVATE,
                WorkflowAccessOrganizationRole.VIEWER,
                true,
                true,
            )
        }
        openWorkflow()
        completeAndRun(detail, service.detail.copy(visibility = WorkflowDetailVisibility.PUBLIC))
        val shared =
            service.summary.copy(
                displayName = "Renamed",
                visibility = WorkflowSummaryVisibility.PUBLIC,
            )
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

    private fun WorkflowTestScope.openSharedEditor() {
        service.detail =
            service.detail.copy(
                visibility = WorkflowDetailVisibility.PUBLIC,
                canManage = false,
            )
        service.catalogRead = {
            listOf(
                service.summary.copy(
                    displayName = service.detail.displayName,
                    description = service.detail.description,
                    visibility = WorkflowSummaryVisibility.PUBLIC,
                    canManage = false,
                ),
            )
        }
        service.access = {
            WorkflowAccess(
                WorkflowAccessVisibility.ORGANIZATION,
                WorkflowAccessOrganizationRole.EDITOR,
                true,
                false,
            )
        }
        openWorkflow()
        assertTrue(ui.contentEditable)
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
        model.share(
            workflowId,
            UpdateWorkflowAccessRequest(
                UpdateWorkflowAccessRequestVisibility.PRIVATE,
                UpdateWorkflowAccessRequestOrganizationRole.VIEWER,
            ),
        )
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
        service.access = {
            editorAccess.copy(
                organizationRole = WorkflowAccessOrganizationRole.VIEWER,
                canEdit = false,
            )
        }
        saveAndRun(draft)
        assertEquals(2, service.workflowUpdates.size)
        assertFalse(ui.contentEditable)
        assertFalse(ui.isEditing)
        assertEquals(workflowId, ui.detail?.id)
    }
}

internal class WorkflowFilesTest : WorkflowModelTestFixture() {
    @Test
    fun titleSaveWaitsForFreshBodiesBeforeOfferingFileActions() = workflowTest {
        val old = WorkflowDetailFileContentsItem("notes.txt", "old")
        service.detail =
            service.detail.copy(
                files = listOf(WorkflowDetailFilesItem(old.path, 3.0)),
                fileContents = listOf(old),
            )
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
        model.deleteFile(workflowId, old.path, old.content)
        runCurrent()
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
                files = listOf(WorkflowDetailFilesItem("notes.txt", 3.0)),
                fileContents = listOf(WorkflowDetailFileContentsItem("notes.txt", "old")),
            )
        openWorkflow()
        service.updateInstructions = { _, _ ->
            service.detail.copy(
                displayName = "Renamed",
                files = listOf(WorkflowDetailFilesItem("notes.txt", 6.0)),
                fileContents = null,
            )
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
        val existing = WorkflowDetailFileContentsItem("notes.txt", "one")
        service.detail =
            service.detail.copy(
                files = listOf(WorkflowDetailFilesItem(existing.path, 3.0)),
                fileContents = listOf(existing),
            )
        openWorkflow()
        val upload = WorkflowEdit.File(existing.path, "two")
        model.edit(upload)
        model.save(upload)
        model.save(upload, replacing = existing.copy(content = "stale"))
        runCurrent()
        assertTrue(ui.isEditing)
        assertFalse(ui.writing)
        assertTrue(service.workflowUpdates.isEmpty())
        assertEquals(existing, ui.detail?.fileContents?.single())
    }

    @Test
    fun matchingUploadNeedsNeitherSaveNorDiscardUntilThePathOrTextDiffers() = workflowTest {
        val existing = WorkflowDetailFileContentsItem("notes.txt", "one")
        service.detail =
            service.detail.copy(
                files = listOf(WorkflowDetailFilesItem(existing.path, 3.0)),
                fileContents = listOf(existing),
            )
        openWorkflow()
        model.edit(WorkflowEdit.File(existing.path, existing.content))
        val editing = ui.editing as WorkflowEditSession.File
        fun checkChanges(expected: Boolean) {
            val status = WorkflowEditStatus(ui, checkNotNull(ui.detail), editing.draft)
            assertEquals(expected, status.canSave)
            assertEquals(expected, ui.hasUnsavedEdits)
        }

        checkChanges(false)
        val reads = service.detailReads
        model.save(editing.draft, replacing = existing)
        runCurrent()
        assertEquals(reads, service.detailReads)
        assertTrue(service.workflowUpdates.isEmpty())

        editing.path.edit { replace(0, length, "copy.txt") }
        checkChanges(true)
        editing.path.edit { replace(0, length, existing.path) }
        checkChanges(false)
        editing.content.edit { replace(0, length, "two") }
        checkChanges(true)
        service.detail = service.detail.copy(fileContents = listOf(existing.copy(content = "two")))
        reforeground()
        checkChanges(false)
        assertEquals("two", editing.content.text.toString())
        assertNull(editing.draft.original)
    }

    @Test
    fun fileDraftSurvivesAnIncompleteReadAndAConcurrentRemoval() {
        val draft = WorkflowEdit.File("notes.txt", "unsaved", "one")
        val session = WorkflowEditSession.File(draft)
        val missing =
            testWorkflowDetail()
                .copy(files = listOf(WorkflowDetailFilesItem(draft.path, 3.0)), fileContents = null)
        assertTrue(session.receiveConfirmed(missing))
        assertEquals(draft, session.draft)
        assertFalse(missing.canEdit(session.draft))
        val deleted = missing.copy(files = emptyList(), fileContents = emptyList())
        assertTrue(session.receiveConfirmed(deleted))
        assertEquals(draft.copy(original = null), session.draft)
        val state = WorkflowState().copy(detail = deleted)
        assertTrue(WorkflowEditStatus(state, deleted, session.draft).canSave)
        assertFalse(session.receiveConfirmed(deleted, contentEditable = false))
    }

    @Test
    fun invalidAdditionStaysEditableWithoutAReadOrWrite() = workflowTest {
        service.detail =
            service.detail.copy(
                files = listOf(WorkflowDetailFilesItem("notes", 3.0)),
                fileContents = listOf(WorkflowDetailFileContentsItem("notes", "one")),
            )
        openWorkflow()
        val initialReads = service.detailReads
        val draft = WorkflowEdit.File("notes/child", "two")
        val status = WorkflowEditStatus(ui, checkNotNull(ui.detail), draft)
        assertEquals(R.string.workflow_file_path_conflict, status.pathError)
        assertFalse(status.canSave)
        model.edit(draft)
        saveAndRun(draft)
        assertEquals(draft, ui.editor)
        assertEquals(initialReads, service.detailReads)
        assertTrue(service.workflowUpdates.isEmpty())
    }

    @Test
    fun fileLimitsUseUtf8BytesAndCreditOnlyThePathBeingReplaced() {
        val files =
            listOf(
                WorkflowDetailFilesItem("notes", 3.0),
                WorkflowDetailFilesItem("other", MAX_WORKFLOW_BYTES - 3.0),
            )
        val upload = WorkflowEdit.File("notes", "文")
        assertTrue(upload.fitsFileLimits(files))
        assertFalse(upload.copy(text = "文a").fitsFileLimits(files))
        assertFalse(upload.copy(path = "new").fitsFileLimits(files))
        val full = List(MAX_WORKFLOW_FILES) { WorkflowDetailFilesItem("file-$it", 0.0) }
        assertFalse(upload.fitsFileLimits(full))
        assertTrue(upload.copy(path = "file-0").fitsFileLimits(full))
    }

    @Test
    fun filePathsRespectSegmentBytesReservedDirectoriesAndSiblingFiles() {
        assertNull(workflowPathError("文".repeat(85)))
        assertEquals(R.string.workflow_file_segment_limit, workflowPathError("文".repeat(86)))
        assertEquals(R.string.workflow_invalid_path, workflowPathError("SKILL.md/notes"))
        val files = listOf(WorkflowDetailFilesItem("docs/notes", 0.0))
        assertEquals(R.string.workflow_file_path_conflict, workflowPathError("docs", files))
        assertEquals(
            R.string.workflow_file_path_conflict,
            workflowPathError("docs/notes/child", files),
        )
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
                    files =
                        listOf(
                            WorkflowDetailFilesItem(file.path, 3.0),
                            WorkflowDetailFilesItem(sibling.path, 5.0),
                        ),
                    fileContents = listOf(file, sibling),
                )
        val update = detail.fileUpdate(file.path, file.content, "two")
        assertEquals(
            mapOf(file.path to "two", sibling.path to "newer"),
            update.files?.associate { it.path to it.content },
        )
        assertEquals(
            sibling.path,
            detail.fileUpdate(file.path, file.content, null).files?.single()?.path,
        )
        assertThrows(WorkflowFileConflict::class.java) {
            detail.copy(fileContents = listOf(file)).fileUpdate(file.path, file.content, null)
        }
        assertThrows(WorkflowFileConflict::class.java) {
            detail.fileUpdate(file.path, "stale", "overwrite")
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

internal class WorkflowImportsTest : WorkflowModelTestFixture() {
    @Test
    fun importResultsSurviveExpiryButStayBoundToTheCopiedSession() = runTest {
        val service = Service()
        var now = Instant.parse("2026-10-01T09:00:00Z")
        var created = 0
        var changed = 0
        val imports =
            WorkflowImports(service, emptyFlow(), { true }, { throw it }, { changed++ }, { now })
        service.startImport = {
            created++
            testImportSession(created, now)
        }
        imports.open()
        imports.copy {}
        service.results = { id ->
            assertEquals("test-1", id)
            // The upload expires before this authenticated read completes.
            now = now.plusSeconds(61)
            imports.expire()
            listOf(service.summary)
        }
        imports.observe()
        val expired = checkNotNull(imports.progress.value)
        assertTrue(expired.expired)
        assertEquals(service.summary.displayName, expired.imported[service.summary.id])
        assertEquals(1, created)
        assertEquals(1, changed)

        service.results = { id ->
            assertEquals("test-1", id)
            // Renew the session before the old result arrives.
            imports.copy {}
            listOf(service.summary.copy(displayName = "Late result"))
        }
        imports.observe()
        val renewed = checkNotNull(imports.progress.value)
        assertFalse(renewed.expired)
        assertTrue(renewed.imported.isEmpty())
        assertEquals(2, created)
        assertEquals(1, changed)
    }

    @Test
    fun importCopiesOnlyOnRequestAndRenewsAnExpiredSession() = runTest {
        val service = Service()
        var now = Instant.parse("2026-10-01T09:00:00Z")
        var created = 0
        var changed = 0
        val imports =
            WorkflowImports(service, emptyFlow(), { true }, { throw it }, { changed++ }, { now })
        service.startImport = { request ->
            created++
            assertEquals(CreateSkillImportSessionRequestProvider.CODEX, request.provider)
            testImportSession(created, now)
        }
        service.results = { id ->
            assertEquals("test-1", id)
            listOf(service.summary)
        }
        imports.open(CreateSkillImportSessionRequestProvider.CODEX)
        assertEquals(0, created)
        repeat(2) { index ->
            imports.copy { text ->
                assertTrue(text.contains("temporary-1"))
                assertTrue(text.contains("~/.codex/skills/"))
                assertTrue(text.contains("https://example.org/upload"))
                // An in-flight read can return while the second clipboard write suspends.
                if (index == 1) imports.observe()
            }
        }
        assertFalse(checkNotNull(imports.progress.value).copying)
        assertEquals(1, changed)
        assertEquals(1, created)
        assertEquals(
            service.summary.displayName,
            imports.progress.value?.imported?.get(service.summary.id),
        )
        assertFalse(imports.progress.value.toString().contains("temporary-1"))
        imports.copy {
            now = now.plusSeconds(61)
            imports.expire()
        }
        assertFalse(checkNotNull(imports.progress.value).copying)
        assertTrue(imports.progress.value?.expired == true)
        imports.copy { assertTrue(it.contains("temporary-2")) }
        assertEquals(2, created)
        assertTrue(imports.progress.value?.imported?.isEmpty() == true)
        imports.copy {
            imports.close()
            imports.open()
        }
        assertEquals(ImportProgress(), imports.progress.value)
        imports.close()
        assertNull(imports.progress.value)
    }
}
