package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.chat.ComposerTarget as Target
import ai.okou.android.share.SharePackageManagerShadow
import ai.okou.android.share.rejectedPickerUris
import android.content.*
import android.content.pm.*
import android.net.Uri
import java.util.concurrent.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@Config(qualifiers = "en-rUS")
internal class ChatComposerShareTest : ChatComposerModelTestFixture() {
    @Test
    fun emptyDraftPopulatesSharedTextAndResetsStaleDestination() = check { service, _, model ->
        val composer = openIdle(model, Target())
        composer.selectDestination(Target(), DraftSendDestination(projectId = "proj-1"))
        advanceUntilIdle()

        composer.receiveShare("Check this article\nhttps://example.com", emptyList())
        advanceUntilIdle()

        val state = composer.uiState.value
        assertEquals("Check this article\nhttps://example.com", state.entry(Target()).text)
        assertNull(state.entry(Target()).sendDestination)
        assertEquals("Check this article\nhttps://example.com", service.saves.last().second)
    }

    @Test
    fun coldStartDraftComposerStagesLocallyAndAutoUploadsWhenReadyAttaches() =
        checkStagedUpload(
            Uri.parse("content://com.external.gallery/cold.png"),
            ByteArray(128),
            sharedText = "Cold start share",
        ) { composer, uri ->
            composer.receiveShare("Cold start share", listOf(uri))
        }

    @Test
    fun lateRemoteDraftReadDoesNotOverwriteSharedDraft() = check { service, _, model ->
        val remoteReadGate = CompletableDeferred<Unit>()
        service.draftRead = {
            remoteReadGate.await()
            plainDraftDocument("Stale remote draft")
        }
        val composer = openModel(model, Target())

        settleAfter { composer.receiveShare("Fresh local share", emptyList()) }
        settleAfter { remoteReadGate.complete(Unit) }

        assertEquals("Fresh local share", composer.uiState.value.entry(Target()).text)
        assertEquals("Fresh local share", service.drafts[ServerDraftTarget()]?.plainText())
    }

    @Test
    fun clearsStaleCreatedThreadIdBeforeApplyingShare() = check { service, _, model ->
        val composer = openIdle(model, Target())

        settleAfter { composer.edit(Target(), "First chat") }
        settleAfter { composer.send(Target()) }
        val createdThreadId = checkNotNull(composer.uiState.value.entry(Target()).createdThreadId)

        settleAfter { composer.receiveShare("Second shared chat", emptyList()) }

        val state = composer.uiState.value
        assertNull(state.entry(Target()).createdThreadId)
        assertEquals("Second shared chat", state.entry(Target()).text)
        assertEquals("", state.entry(Target(threadId = createdThreadId)).text)
    }

    @Test
    fun singleItemWhoseTextMatchesUriStringIsFullyConsumedWithoutLeakingUriText() {
        val authority = "com.external.receive.uritext"
        val image = Uri.parse("content://$authority/photo.png")
        for (text in listOf(image.toString(), "")) {
            val partition =
                partitionReceivedClipData(
                    app.packageName,
                    clip("image/png", ClipData.Item(text, null, image)),
                )
            assertEquals(text, listOf(image), partition.attachments.map { it.uri })
            assertEquals(text, setOf(0), partition.consumedItemIndices)
        }
    }

    @Test
    fun mixedAcceptedAndRejectedUrisConsumeOnlyAcceptedItems() {
        val authority = "com.external.receive.partial"
        val valid = Uri.parse("content://$authority/ok.pdf")
        val fileUri = Uri.parse("file:///tmp/nope.txt")
        val ownUri = Uri.parse("content://${app.packageName}.chat-attachments/private")

        val clip = clip("*/*", ClipData.Item(fileUri), ClipData.Item(valid), ClipData.Item(ownUri))
        val partition = partitionReceivedClipData(app.packageName, clip)
        assertEquals(listOf(valid), partition.attachments.map { it.uri })
        assertEquals(setOf(1), partition.consumedItemIndices)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@Config(qualifiers = "en-rUS")
internal class ChatComposerShareOrderingTest : ChatComposerModelTestFixture() {
    @Test
    fun textOnlyShareWaitsBehindInFlightAttachmentShareInArrivalOrder() {
        val gate = StorageGate()
        check(storageDispatcher = gate::wrap) { service, store, create ->
            service.enableAttachments()
            val firstUri = store.registerAttachment("first.png", "first-image")
            val composer = openIdle(create, Target())

            gate.holdingNextRead(
                start = { runStep { composer.receiveShare("First share", listOf(firstUri)) } },
            ) {
                runStep { composer.receiveShare("Second share", emptyList()) }
                assertEquals("", composer.uiState.value.entry(Target()).text)
                assertTrue(composer.uiState.value.attachments(Target()).isEmpty())
                assertFalse(composer.uiState.value.canSend(Target()))
            }

            val ready = composer.uiState.first { it.canSend(Target()) }
            advanceUntilIdle()
            assertEquals("First share\n\nSecond share", ready.entry(Target()).text)
            assertEquals(listOf("first.png"), ready.attachments(Target()).map { it.filename })
            assertEquals(
                "First share\n\nSecond share",
                service.drafts[ServerDraftTarget()]?.editableContent()?.text,
            )
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@Config(qualifiers = "en-rUS")
internal class ChatComposerReceiveContentMetadataTest : ChatComposerModelTestFixture() {
    private fun AttachmentMetadataProvider.assertReads(types: Int, streams: Int, queries: Int) {
        assertEquals("getType", types, getTypeCalls.get())
        assertEquals("getStreamTypes", streams, getStreamTypesCalls.get())
        assertEquals("query", queries, queryCalls.get())
    }

    @Test
    @Config(shadows = [SharePackageManagerShadow::class])
    fun defersOwnershipAndMimeChecksButPrefersProviderTypeToClipHint() = check { _, store, _ ->
        val authority = "com.external.receive.reuse.precedence"
        val uri = Uri.parse("content://$authority/item")
        val provider = AttachmentMetadataProvider("image/png; charset=utf-8", "photo.jpg", 42L)
        registerStubProvider(authority, provider)

        val packages = shadowOf(app.packageManager) as SharePackageManagerShadow
        packages.resetCounts()
        val grant = Any()
        val partition =
            partitionReceivedClipData(
                app.packageName,
                clip("image/webp", ClipData.Item(uri)),
                grant,
            )
        assertEquals(0, packages.providerQueries)
        assertTrue(packages.resolutions.isEmpty())
        provider.assertReads(types = 0, streams = 0, queries = 0)

        val resolved = store.readAttachmentMetadataSources(partition.attachments).single()
        assertSame(grant, resolved.source.clip?.permissionRetainer)
        assertEquals("image/webp", resolved.source.clip?.mimeHint)
        assertEquals(listOf(authority), packages.resolutions)
        assertEquals("image/png", resolved.attachment.contentType)
        assertEquals("photo.jpg.png", resolved.attachment.filename)
        provider.assertReads(types = 1, streams = 0, queries = 1)
    }

    @Test
    @Config(shadows = [SharePackageManagerShadow::class])
    fun checksOwnershipOncePerBatchButResolvesEachFileAndSkipsNonStreamableRows() =
        check { _, store, _ ->
            val authority = "com.external.receive.rows"
            val first = Uri.parse("content://$authority/photo")
            val row = Uri.parse("content://$authority/row")
            val last = Uri.parse("content://$authority/doc")
            registerStubProvider(
                authority,
                object : StubContentProvider() {
                    override fun getType(uri: Uri) =
                        if (uri == last) "application/pdf" else "vnd.android.cursor.item/photo"

                    override fun getStreamTypes(uri: Uri, mimeTypeFilter: String) =
                        if (uri == first) arrayOf("image/png") else arrayOf("*/*")
                },
            )
            val packages = shadowOf(app.packageManager) as SharePackageManagerShadow
            packages.resetCounts()
            val items =
                clip(
                    "*/*",
                    ClipData.Item("caption", null, first),
                    ClipData.Item(row),
                    ClipData.Item(last),
                )
            val partition = partitionReceivedClipData(app.packageName, items)
            assertEquals(setOf(1, 2), partition.consumedItemIndices)
            assertTrue(packages.resolutions.isEmpty())
            val files = store.readAttachmentMetadataSources(partition.attachments)
            assertEquals(listOf(first, last), files.map { it.source.uri })
            assertEquals(
                listOf("image/png", "application/pdf"),
                files.map { it.attachment.contentType },
            )
            assertEquals(listOf(authority), packages.resolutions)

            packages.addOrUpdateProvider(
                ProviderInfo().apply {
                    name = "com.other.PrivateProvider"
                    this.authority = authority
                    packageName = "com.other"
                    applicationInfo = ApplicationInfo().apply { uid = android.os.Process.myUid() }
                },
            )
            assertTrue(store.readAttachmentMetadataSources(partition.attachments).isEmpty())
        }

    @Test
    fun invalidClipCannotReplaceAFileOrReadAnAppProvider() = check { service, store, create ->
        service.enableAttachments()
        val composer = openIdle(create, text = "Keep this")
        composer.addAttachments(
            existing.key,
            existing.key,
            listOf(store.registerAttachment("keep.txt")),
        )
        val before = composer.uiState.first { it.canSend(existing) }.attachments(existing).single()
        val authority = "com.external.receive.nonfile"
        val row = Uri.parse("content://$authority/contact")
        val provider = AttachmentMetadataProvider("vnd.android.cursor.dir/contact", null, null)
        registerStubProvider(authority, provider)
        val malformed = Uri.parse("content://$authority.invalid/malformed")
        val invalidProvider =
            AttachmentMetadataProvider(
                null,
                null,
                null,
                failure = IllegalArgumentException("Invalid URI"),
            )
        registerStubProvider("$authority.invalid", invalidProvider)
        val denied = Uri.parse("content://$authority.denied/contact")
        registerStubProvider(
            "$authority.denied",
            object : StubContentProvider() {
                override fun getType(uri: Uri) = "vnd.android.cursor.item/contact"

                override fun getStreamTypes(uri: Uri, mimeTypeFilter: String): Array<String>? =
                    throw SecurityException("Cannot read contact streams")
            },
        )
        val items =
            clip("image/png", ClipData.Item(row)).apply {
                addItem(ClipData.Item(malformed))
                addItem(ClipData.Item(denied))
                rejectedPickerUris(app).forEach { addItem(ClipData.Item(it)) }
            }
        val partition = partitionReceivedClipData(app.packageName, items)
        composer.addAttachmentSources(existing.key, existing.key, partition.attachments, before.key)
        val after = composer.uiState.first { it.canSend(existing) }
        assertEquals(listOf(before), after.attachments(existing))
        assertEquals("Keep this", after.entry(existing).text)
        provider.assertReads(types = 1, streams = 1, queries = 0)
        invalidProvider.assertReads(types = 1, streams = 0, queries = 0)
    }

    @Test
    fun clearingDuringMimeLookupStopsFurtherProviderReads() = check { service, _, create ->
        service.enableAttachments()
        val composer = openIdle(create)
        for ((index, type) in listOf("image/png", null).withIndex()) {
            val authority = "com.external.receive.cancel$index"
            val uri = Uri.parse("content://$authority/item")
            val provider =
                object : AttachmentMetadataProvider(type, "photo.png", 42L) {
                    override fun getType(uri: Uri): String? =
                        super.getType(uri).also { composer.clearAttachments(existing) }
                }
            registerStubProvider(authority, provider)
            val incoming =
                partitionReceivedClipData(app.packageName, clip("image/png", ClipData.Item(uri)))
            composer.addAttachmentSources(existing.key, existing.key, incoming.attachments)
            advanceUntilIdle()

            provider.assertReads(types = 1, streams = 0, queries = 0)
            assertTrue(composer.attachments(existing).isEmpty())
        }
    }

    @Test
    fun revokedGrantAfterPartitionStillMarksSourceUnavailableAndSkipsStaging() =
        check { service, store, model ->
            service.enableAttachments()
            val authority = "com.external.receive.reuse.revoked"
            val uri = Uri.parse("content://$authority/revoked.png")
            val provider = AttachmentMetadataProvider("image/png", "revoked.png", 64L)
            registerStubProvider(authority, provider)
            shadowOf(store.contentResolver).registerInputStream(uri, "png".byteInputStream())

            val partition =
                partitionReceivedClipData(app.packageName, clip("image/png", ClipData.Item(uri)))
            provider.assertReads(types = 0, streams = 0, queries = 0)

            provider.failure = SecurityException("Permission revoked")
            val composer = openIdle(model, Target())
            composer.addAttachmentSources("new:", "new:", partition.attachments)
            composer.uiState.first { it.attachments(Target()).size == 1 }
            advanceUntilIdle()

            val attachment = composer.uiState.value.attachments(Target()).single()
            assertEquals(AttachmentFailure.SourceUnavailable, attachment.failure)
            assertFalse(attachment.staged)
            assertNull(attachment.reference)
            provider.assertReads(types = 1, streams = 0, queries = 0)
        }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class ChatComposerDeferredAttachmentTest : ChatComposerModelTestFixture() {
    @Test
    fun finishingASuggestionDropsItsFirstFileBeforeTheDraftExists() {
        val gate = StorageGate()
        check(storageDispatcher = gate::wrap) { service, store, create ->
            val uploads = mutableListOf<String>()
            service.enableAttachments { uploads += it.filename }
            val direction = Target(threadId = existing.threadId, suggestionId = "card")
            val composer = openIdle(create, direction)
            val item = ClipData.Item(store.registerAttachment("discarded.txt"))
            val incoming = partitionReceivedClipData(app.packageName, clip("text/plain", item))
            gate.holdingNextRead(
                start = {
                    runStep {
                        composer.addAttachmentSources(
                            direction.key,
                            direction.key,
                            incoming.attachments,
                        )
                    }
                },
            ) {
                assertTrue(composer.uiState.value.isReadingAttachments(direction))
                composer.finishSuggestion(Target(suggestionId = "card"))
                assertFalse(composer.uiState.value.isReadingAttachments(direction))
            }
            advanceUntilIdle()
            assertTrue(composer.attachments(direction).isEmpty())
            assertTrue(uploads.isEmpty())
        }
    }

    @Test
    fun closingAForkCancelsTheReadButTheSourceChatCanStillAttachTheFile() {
        val gate = StorageGate()
        check(storageDispatcher = gate::wrap) { service, store, create ->
            service.enableAttachments()
            val composer = openIdle(create)
            val authority = "com.external.receive.fork"
            val uri = store.registerAttachment("file.txt", authority = authority)
            val provider = AttachmentMetadataProvider("text/plain", "file.txt", 5L)
            registerStubProvider(authority, provider)
            assertTrue(
                composer.startFork(ReplyForkOrigin(CHAT_PERSONAL, null, HISTORY_RUN, CHAT_EVENT)),
            )
            val fork = checkNotNull(composer.replyFork)
            gate.holdingNextRead(
                start = { runStep { composer.addAttachments(fork.key, fork.key, listOf(uri)) } },
            ) {
                composer.closeFork(fork)
            }
            advanceUntilIdle()
            assertEquals(0, provider.getTypeCalls.get())
            assertTrue(composer.attachments(fork).isEmpty())

            composer.addAttachments(existing.key, existing.key, listOf(uri))
            val ready = composer.uiState.first { it.canSend(existing) }
            assertEquals("file.txt", ready.attachments(existing).single().filename)
            assertEquals(1, provider.getTypeCalls.get())
        }
    }

    @Test
    fun clearingOnlyTheReceivingDraftDropsTheSlowClipAndQueuedShare() {
        val gate = StorageGate()
        check(storageDispatcher = gate::wrap) { service, store, create ->
            val uploads = mutableListOf<String>()
            service.enableAttachments { uploads += it.filename }
            val home = Target()
            val composer = openIdle(create, home, text = "Caption")
            advanceUntilIdle()
            val item = ClipData.Item(store.registerAttachment("stale.txt"))
            val incoming = partitionReceivedClipData(app.packageName, clip("text/plain", item))
            gate.holdingNextRead(
                start = {
                    runStep {
                        composer.addAttachmentSources(home.key, home.key, incoming.attachments)
                    }
                },
            ) {
                runStep { composer.receiveShare("Queued", emptyList()) }
                composer.clearAttachments(existing)
                assertFalse(composer.uiState.value.canSend(home))
                runStep {
                    composer.clearAttachments(home)
                    composer.edit(home, "")
                    composer.edit(home, "New draft")
                }
                assertTrue(composer.uiState.value.canSend(home))
            }
            composer.addAttachments(home.key, home.key, listOf(store.registerAttachment("new.txt")))
            val ready = composer.uiState.first { it.canSend(home) }
            assertEquals("New draft", ready.entry(home).text)
            assertEquals(listOf("new.txt"), ready.attachments(home).map { it.filename })
            assertEquals(listOf("new.txt"), uploads)
        }
    }

    @Test
    fun slowClipKeepsItsDraftAndSelectionOrderThroughEditsAndANewerShare() {
        val gate = StorageGate()
        check(storageDispatcher = gate::wrap) { service, store, create ->
            service.enableAttachments()
            val composer = openIdle(create, Target())
            val first = store.registerAttachment("first.txt")
            val second = store.registerAttachment("second.txt")
            val incoming =
                partitionReceivedClipData(app.packageName, clip("text/plain", ClipData.Item(first)))
            gate.holdingNextRead(
                start = {
                    runStep { composer.addAttachmentSources("new:", "new:", incoming.attachments) }
                },
            ) {
                runStep {
                    composer.edit(Target(), "Typed")
                    composer.receiveShare("Shared", listOf(second))
                    composer.open(existing)
                    composer.edit(existing, "Another draft")
                }
                assertFalse(composer.uiState.value.canSend(Target()))
                assertTrue(composer.uiState.value.attachments(Target()).isEmpty())
            }
            val ready = composer.uiState.first { it.canSend(Target()) }
            assertEquals(
                listOf("first.txt", "second.txt"),
                ready.attachments(Target()).map { it.filename },
            )
            assertEquals("Typed\n\nShared", ready.entry(Target()).text)
            assertEquals("Another draft", ready.entry(existing).text)
            assertTrue(ready.attachments(existing).isEmpty())
        }
    }

    @Test
    fun retiredWorkspaceCancelsAnUnfinishedReadBeforeReopening() {
        val gate = StorageGate()
        check(storageDispatcher = gate::wrap) { service, store, create ->
            val uploads = mutableListOf<String>()
            service.enableAttachments { uploads += it.filename }
            val composer = openIdle(create)
            val item = ClipData.Item(store.registerAttachment("stale.txt"))
            val incoming = partitionReceivedClipData(app.packageName, clip("text/plain", item))
            gate.holdingNextRead(
                start = {
                    runStep {
                        composer.addAttachmentSources(
                            existing.key,
                            existing.key,
                            incoming.attachments,
                        )
                    }
                },
            ) {
                val other =
                    openModel(create, replace = true, scope = identity.copy(workspaceId = "org-b"))
                assertTrue(other.uiState.value.attachments(existing).isEmpty())
            }
            val reopened = openIdle(create, replace = true)
            assertTrue(reopened.uiState.value.attachments(existing).isEmpty())
            assertTrue(uploads.isEmpty())
        }
    }

    @Test
    fun removingAReplacementTargetLetsTheTextSendBeforeTheReadReturns() {
        val gate = StorageGate()
        check(storageDispatcher = gate::wrap) { service, store, create ->
            val uploads = mutableListOf<String>()
            service.enableAttachments { uploads += it.filename }
            val composer = openIdle(create, text = "Keep this")
            composer.addAttachments(
                existing.key,
                existing.key,
                listOf(store.registerAttachment("old.txt")),
            )
            val old = composer.uiState.first { it.canSend(existing) }.attachments(existing).single()
            advanceUntilIdle()
            val replacement = store.registerAttachment("replacement.txt")
            gate.holdingNextRead(
                start = {
                    runStep {
                        composer.addAttachments(
                            existing.key,
                            existing.key,
                            listOf(replacement),
                            old.key,
                        )
                    }
                },
            ) {
                assertFalse(composer.canSend())
                runStep { composer.removeAttachment(old.key) }
                assertTrue(composer.canSend())
                assertEquals("Keep this", composer.uiState.value.entry(existing).text)
            }
            advanceUntilIdle()
            assertTrue(composer.uiState.value.attachments(existing).isEmpty())
            assertEquals(listOf("old.txt"), uploads)
        }
    }

    @Test
    fun refreshingAwayAFileReleasesItsPendingReplacementBeforeTheProviderRuns() {
        val gate = StorageGate()
        check(storageDispatcher = gate::wrap) { service, store, create ->
            service.enableAttachments()
            val remote = ServerDraftTarget(CHAT_PERSONAL)
            service.drafts[remote] = plainDraftDocument("", listOf(attachmentRef()))
            val composer = openIdle(create)
            val row = composer.attachments().single()
            val authority = "com.external.receive.refresh"
            val uri = store.registerAttachment("obsolete.txt", authority = authority)
            val provider = AttachmentMetadataProvider("text/plain", "obsolete.txt", 5L)
            registerStubProvider(authority, provider)
            gate.holdingNextRead(
                start = {
                    runStep {
                        composer.addAttachments(existing.key, existing.key, listOf(uri), row.key)
                    }
                },
            ) {
                assertFalse(composer.canSend())
                service.drafts[remote] = plainDraftDocument("Updated elsewhere")
                runStep { composer.draftChanged(CHAT_PERSONAL) }
                assertEquals("Updated elsewhere", composer.entry().text)
                assertTrue(composer.canSend())
            }
            advanceUntilIdle()
            assertEquals(0, provider.getTypeCalls.get())
            assertTrue(composer.attachments().isEmpty())
        }
    }

    private fun TestScope.addUnreadableFile(composer: ChatComposerModel): DraftChatAttachment {
        val authority = "com.external.receive.reselect"
        val provider = AttachmentMetadataProvider("text/plain", null, null)
        provider.failure = SecurityException("Permission revoked")
        registerStubProvider(authority, provider)
        val uri = Uri.parse("content://$authority/old.txt")
        settleAfter { composer.addAttachments(existing.key, existing.key, listOf(uri)) }
        val row = composer.attachments().single()
        assertEquals(AttachmentFailure.SourceUnavailable, row.failure)
        return row
    }

    @Test
    fun replacingAFileReleasesOtherPicksForThatRowButKeepsTheNextFile() {
        val gate = StorageGate()
        check(storageDispatcher = gate::wrap) { service, store, create ->
            service.enableAttachments()
            val composer = openIdle(create)
            val row = addUnreadableFile(composer)

            fun pick(name: String, replacing: String?) =
                composer.addAttachments(
                    existing.key,
                    existing.key,
                    listOf(store.registerAttachment(name)),
                    replacing,
                )

            // Both picks target the same failed row before either result is applied.
            pick("first.txt", row.key)
            val expected = listOf("first.txt", "extra.txt")
            gate.holdingNextRead(start = { pick("obsolete.txt", row.key) }) {
                runStep { pick("extra.txt", null) }
                assertEquals(expected, composer.attachments(existing).map { it.filename })
            }
            val ready = composer.uiState.first { it.canSend(existing) }
            assertEquals(expected, ready.attachments(existing).map { it.filename })
            assertTrue(ready.attachments(existing).all { it.reference != null })
        }
    }

    @Test
    fun aPickerResultForAnAlreadyReplacedFileDoesNotBlockTheDraftOrReadTheSource() =
        check { service, store, create ->
            service.enableAttachments()
            val composer = openIdle(create)
            val row = addUnreadableFile(composer)

            val first = store.registerAttachment("first.txt")
            composer.addAttachments(existing.key, existing.key, listOf(first), row.key)
            val picker = composer.draftInput(existing.key, existing.key)
            val ready = composer.uiState.first { it.canSend(existing) }
            assertEquals("first.txt", ready.attachments(existing).single().filename)

            val authority = "com.external.receive.expired"
            val provider = AttachmentMetadataProvider("text/plain", "late.txt", 4L)
            registerStubProvider(authority, provider)
            val late = store.registerAttachment("late.txt", authority = authority)
            composer.addAttachments(picker, listOf(late), row.key)
            assertTrue(composer.canSend())
            advanceUntilIdle()
            assertEquals(ready.attachments(existing), composer.attachments())
            assertEquals(0, provider.getTypeCalls.get())
        }

    @Test
    fun retryAfterUploadFailureUsesTheStagedCopyWithoutReopeningTheProvider() =
        check { service, store, create ->
            var fail = true
            service.enableAttachments { if (fail) throw networkError() }
            val composer = openIdle(create)
            val authority = "com.external.receive.retry"
            val uri = store.registerAttachment("retry.txt", authority = authority)
            val provider = AttachmentMetadataProvider("text/plain", "retry.txt", null)
            registerStubProvider(authority, provider)
            val incoming =
                partitionReceivedClipData(app.packageName, clip("text/plain", ClipData.Item(uri)))
            composer.addAttachmentSources(existing.key, existing.key, incoming.attachments)
            val failed =
                composer.uiState
                    .first {
                        it.attachments(existing).singleOrNull()?.failure ==
                            AttachmentFailure.UploadFailed
                    }
                    .attachments(existing)
                    .single()
            assertTrue(failed.staged)
            provider.failure = SecurityException("Grant expired")
            fail = false
            composer.retryAttachment(failed.key)
            val uploaded =
                composer.uiState.first { it.canSend(existing) }.attachments(existing).single()
            assertEquals(failed.key, uploaded.key)
            assertNotNull(uploaded.reference)
            assertEquals(1, provider.getTypeCalls.get())
        }
}

private fun clip(label: String, mimeTypes: Array<String>, vararg items: ClipData.Item): ClipData =
    ClipData(ClipDescription(label, mimeTypes), items.first()).apply {
        for (index in 1 until items.size) addItem(items[index])
    }

private fun clip(mime: String, vararg items: ClipData.Item): ClipData =
    clip("clip", arrayOf(mime), *items)
