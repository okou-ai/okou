package ai.okou.android.chat

import ai.okou.android.TestOkouApplication
import android.content.ClipData
import android.content.ClipDescription
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.Process
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = TestOkouApplication::class)
internal class ChatComposerReceiveContentTest {
    private val app: TestOkouApplication
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun singleImageVideoPdfOrDocumentContentUriIsConsumedAndRetainsPermissionHandle() {
        val authority = "com.external.receive.single"
        val types =
            mapOf(
                "photo.png" to "image/png",
                "clip.mp4" to "video/mp4",
                "spec.pdf" to "application/pdf",
                "report.docx" to
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            )
        registerTypedProvider(authority, types)
        val retainer = Any()

        for ((name, mime) in types) {
            val uri = Uri.parse("content://$authority/$name")
            val clip = ClipData(ClipDescription("file", arrayOf(mime)), ClipData.Item(uri))
            val partition = partitionReceivedClipData(app, clip, permissionRetainer = retainer)
            assertEquals(1, partition.attachments.size)
            assertEquals(uri, partition.attachments.single().uri)
            assertEquals(mime, partition.attachments.single().clipMimeHint)
            assertSame(retainer, partition.attachments.single().permissionRetainer)
            assertEquals(setOf(0), partition.consumedItemIndices)
        }
    }

    @Test
    fun multipleFileUrisAreConsumedInOrder() {
        val authority = "com.external.receive.multi"
        val first = Uri.parse("content://$authority/1.png")
        val second = Uri.parse("content://$authority/2.pdf")
        val third = Uri.parse("content://$authority/3.mp3")
        registerTypedProvider(
            authority,
            mapOf("1.png" to "image/png", "2.pdf" to "application/pdf", "3.mp3" to "audio/mpeg"),
        )
        val clip =
            ClipData(ClipDescription("files", arrayOf("*/*")), ClipData.Item(first)).apply {
                addItem(ClipData.Item(second))
                addItem(ClipData.Item(third))
            }

        val partition = partitionReceivedClipData(app, clip)
        assertEquals(listOf(first, second, third), partition.attachments.map { it.uri })
        assertEquals(setOf(0, 1, 2), partition.consumedItemIndices)
    }

    @Test
    fun mixedMultiItemClipAttachesFilesAndLeavesTextItemUnconsumed() {
        val authority = "com.external.receive.mixed"
        val image = Uri.parse("content://$authority/chart.png")
        val pdf = Uri.parse("content://$authority/notes.pdf")
        registerTypedProvider(
            authority,
            mapOf("chart.png" to "image/png", "notes.pdf" to "application/pdf"),
        )
        val clip =
            ClipData(
                    ClipDescription("mixed", arrayOf("text/plain", "image/png", "application/pdf")),
                    ClipData.Item("Review these files"),
                )
                .apply {
                    addItem(ClipData.Item(image))
                    addItem(ClipData.Item(pdf))
                }

        val partition = partitionReceivedClipData(app, clip)
        assertEquals(listOf(image, pdf), partition.attachments.map { it.uri })
        assertEquals(setOf(1, 2), partition.consumedItemIndices)
        assertNull(partition.attachments.first().clipMimeHint)
    }

    @Test
    fun singleItemWithDistinctTextAndUriAttachesFileAndLeavesItemForTextInsertion() {
        val authority = "com.external.receive.singlemixed"
        val image = Uri.parse("content://$authority/photo.png")
        registerTypedProvider(authority, mapOf("photo.png" to "image/png"))
        val clip =
            ClipData(
                ClipDescription("mixed", arrayOf("text/plain", "image/png")),
                ClipData.Item("Photo caption", null, image),
            )

        val partition = partitionReceivedClipData(app, clip)
        assertEquals(listOf(image), partition.attachments.map { it.uri })
        assertEquals("image/png", partition.attachments.single().clipMimeHint)
        assertTrue(partition.consumedItemIndices.isEmpty())
    }

    @Test
    fun singleItemWhoseTextMatchesUriStringIsFullyConsumedWithoutLeakingUriText() {
        val authority = "com.external.receive.uritext"
        val image = Uri.parse("content://$authority/photo.png")
        registerTypedProvider(authority, mapOf("photo.png" to "image/png"))
        val clip =
            ClipData(
                ClipDescription("image", arrayOf("image/png")),
                ClipData.Item(image.toString(), null, image),
            )

        val partition = partitionReceivedClipData(app, clip)
        assertEquals(listOf(image), partition.attachments.map { it.uri })
        assertEquals(setOf(0), partition.consumedItemIndices)

        val emptyTextClip =
            ClipData(
                ClipDescription("image", arrayOf("image/png")),
                ClipData.Item("", null, image),
            )
        val emptyTextPartition = partitionReceivedClipData(app, emptyTextClip)
        assertEquals(listOf(image), emptyTextPartition.attachments.map { it.uri })
        assertEquals(setOf(0), emptyTextPartition.consumedItemIndices)
    }

    @Test
    fun plainTextAndWebUrlsAreLeftUntouched() {
        val plain = ClipData.newPlainText("text", "Just plain text")
        val httpsUri =
            ClipData(
                ClipDescription("url", arrayOf(ClipDescription.MIMETYPE_TEXT_URILIST)),
                ClipData.Item(Uri.parse("https://example.com/report.pdf")),
            )
        val httpUri =
            ClipData(
                ClipDescription("url", arrayOf(ClipDescription.MIMETYPE_TEXT_URILIST)),
                ClipData.Item(Uri.parse("http://example.com/image.png")),
            )

        for (clip in listOf(plain, httpsUri, httpUri)) {
            val partition = partitionReceivedClipData(app, clip)
            assertTrue(partition.attachments.isEmpty())
            assertTrue(partition.consumedItemIndices.isEmpty())
        }
    }

    @Test
    fun fileSchemeOwnAppProvidersAndIntentsAreRejected() {
        val externalAuthority = "com.external.receive.intentcheck"
        val external = Uri.parse("content://$externalAuthority/doc.pdf")
        registerTypedProvider(externalAuthority, mapOf("doc.pdf" to "application/pdf"))

        val customSelfAuthority = "com.custom.receive.internal"
        val selfProvider =
            ProviderInfo().apply {
                name = "com.custom.receive.InternalProvider"
                authority = customSelfAuthority
                packageName = "com.other.alias"
                applicationInfo = ApplicationInfo().apply { uid = Process.myUid() }
            }
        shadowOf(app.packageManager).addOrUpdateProvider(selfProvider)

        val rejectedItems =
            listOf(
                ClipData.Item(Uri.parse("file:///data/data/${app.packageName}/files/secret.txt")),
                ClipData.Item(Uri.parse("content://${app.packageName}.chat-attachments/secret")),
                ClipData.Item(Uri.parse("content://10@${app.packageName}.updates/app.apk")),
                ClipData.Item(Uri.parse("content://$customSelfAuthority/private")),
                ClipData.Item(null, Intent(Intent.ACTION_VIEW), external),
            )
        for (item in rejectedItems) {
            val clip = ClipData(ClipDescription("rejected", arrayOf("*/*")), item)
            val partition = partitionReceivedClipData(app, clip)
            assertTrue(partition.attachments.isEmpty())
            assertTrue(partition.consumedItemIndices.isEmpty())
        }
    }

    @Test
    fun securityAndIllegalArgumentFromGetTypeRejectUriSafely() {
        val authority = "com.external.receive.throwing"
        ShadowContentResolver.registerProviderInternal(
            authority,
            object : StubContentProvider() {
                override fun getType(uri: Uri): String? =
                    when (uri.lastPathSegment) {
                        "denied" -> throw SecurityException("Permission denied")
                        "invalid" -> throw IllegalArgumentException("Malformed URI")
                        else -> null
                    }
            },
        )
        for (path in listOf("denied", "invalid")) {
            val uri = Uri.parse("content://$authority/$path")
            val clip = ClipData(ClipDescription("file", arrayOf("*/*")), ClipData.Item(uri))
            val partition = partitionReceivedClipData(app, clip)
            assertTrue(partition.attachments.isEmpty())
            assertTrue(partition.consumedItemIndices.isEmpty())
        }
    }

    @Test
    fun nonStreamableCursorUrisAreRejectedWhileStreamableCursorUrisAreAccepted() {
        val authority = "com.external.receive.cursor"
        registerProvider(
            authority,
            object : StubContentProvider() {
                override fun getType(uri: Uri): String? =
                    when (uri.lastPathSegment) {
                        "contact" -> "vnd.android.cursor.item/contact"
                        "wildcard" -> "vnd.android.cursor.dir/image"
                        "streamable" -> "vnd.android.cursor.item/photo"
                        else -> null
                    }

                override fun getStreamTypes(uri: Uri, mimeTypeFilter: String): Array<String>? =
                    when (uri.lastPathSegment) {
                        "contact" -> null
                        "wildcard" -> arrayOf("image/*")
                        "streamable" -> arrayOf("image/*", "image/jpeg")
                        else -> null
                    }
            },
        )

        for (rejected in listOf("contact", "wildcard")) {
            val uri = Uri.parse("content://$authority/$rejected")
            val clip = ClipData(ClipDescription("cursor", arrayOf("*/*")), ClipData.Item(uri))
            val partition = partitionReceivedClipData(app, clip)
            assertTrue(partition.attachments.isEmpty())
            assertTrue(partition.consumedItemIndices.isEmpty())
        }

        val streamable = Uri.parse("content://$authority/streamable")
        val clip = ClipData(ClipDescription("cursor", arrayOf("*/*")), ClipData.Item(streamable))
        val partition = partitionReceivedClipData(app, clip)
        assertEquals(listOf(streamable), partition.attachments.map { it.uri })
        assertEquals(setOf(0), partition.consumedItemIndices)
    }

    @Test
    fun clipDescriptionMimeHintIsForwardedOnlyWhenConcreteAndUnambiguous() {
        val authority = "com.external.receive.hints"
        val uri = Uri.parse("content://$authority/payload")
        registerTypedProvider(authority, mapOf("payload" to "image/*"))

        val concrete = ClipData(ClipDescription("img", arrayOf("image/webp")), ClipData.Item(uri))
        assertEquals(
            "image/webp",
            partitionReceivedClipData(app, concrete).attachments.single().clipMimeHint,
        )

        val mixedWithText =
            ClipData(
                    ClipDescription("mixed", arrayOf("text/plain", "image/png")),
                    ClipData.Item("Caption"),
                )
                .apply { addItem(ClipData.Item(uri)) }
        assertEquals(
            "image/png",
            partitionReceivedClipData(app, mixedWithText).attachments.single().clipMimeHint,
        )

        val conflicting =
            ClipData(
                ClipDescription("conflict", arrayOf("image/png", "application/pdf")),
                ClipData.Item(uri),
            )
        assertNull(partitionReceivedClipData(app, conflicting).attachments.single().clipMimeHint)

        val wildcard = ClipData(ClipDescription("any", arrayOf("image/*")), ClipData.Item(uri))
        assertNull(partitionReceivedClipData(app, wildcard).attachments.single().clipMimeHint)
    }

    @Test
    fun mixedAcceptedAndRejectedUrisConsumeOnlyAcceptedItems() {
        val authority = "com.external.receive.partial"
        val valid = Uri.parse("content://$authority/ok.pdf")
        registerTypedProvider(authority, mapOf("ok.pdf" to "application/pdf"))
        val fileUri = Uri.parse("file:///tmp/nope.txt")
        val ownUri = Uri.parse("content://${app.packageName}.chat-attachments/private")

        val clip =
            ClipData(ClipDescription("partial", arrayOf("*/*")), ClipData.Item(fileUri)).apply {
                addItem(ClipData.Item(valid))
                addItem(ClipData.Item(ownUri))
            }
        val partition = partitionReceivedClipData(app, clip)
        assertEquals(listOf(valid), partition.attachments.map { it.uri })
        assertEquals(setOf(1), partition.consumedItemIndices)
    }

    @Test
    fun multiUriOrMixedNonTextClipsDoNotForwardSharedClipMimeHint() {
        val authority = "com.external.receive.multihint"
        val first = Uri.parse("content://$authority/photo.png")
        val second = Uri.parse("content://$authority/report.pdf")
        registerTypedProvider(authority, mapOf("photo.png" to "image/png"))

        val multiUriClip =
            ClipData(ClipDescription("files", arrayOf("image/png")), ClipData.Item(first)).apply {
                addItem(ClipData.Item(second))
            }
        val multiPartition = partitionReceivedClipData(app, multiUriClip)
        assertEquals(listOf(first, second), multiPartition.attachments.map { it.uri })
        assertTrue(multiPartition.attachments.all { it.clipMimeHint == null })

        val mixedRejectedUriClip =
            ClipData(
                    ClipDescription("mixed", arrayOf("image/png")),
                    ClipData.Item(Uri.parse("file:///tmp/photo.png")),
                )
                .apply { addItem(ClipData.Item(second)) }
        val rejectedPartition = partitionReceivedClipData(app, mixedRejectedUriClip)
        assertEquals(listOf(second), rejectedPartition.attachments.map { it.uri })
        assertNull(rejectedPartition.attachments.single().clipMimeHint)
    }

    @Test
    fun singleItemWithHtmlTextAlongsideUriPreservesSelectionWhenPlainTextEmptyAndInsertsWhenPresent() {
        val authority = "com.external.receive.htmlitem"
        val image = Uri.parse("content://$authority/photo.png")
        registerTypedProvider(authority, mapOf("photo.png" to "image/png"))

        val withPlainText =
            ClipData(
                ClipDescription("html-image", arrayOf("text/html", "text/plain", "image/png")),
                ClipData.Item("Photo caption", "<b>Photo caption</b>", null, image),
            )
        val plainPartition = partitionReceivedClipData(app, withPlainText)
        assertEquals(listOf(image), plainPartition.attachments.map { it.uri })
        assertEquals("image/png", plainPartition.attachments.single().clipMimeHint)
        assertTrue(plainPartition.consumedItemIndices.isEmpty())

        val emptyPlainText =
            ClipData(
                ClipDescription("html-only-image", arrayOf("text/html", "image/png")),
                ClipData.Item("", "<b>Photo caption</b>", null, image),
            )
        val emptyPartition = partitionReceivedClipData(app, emptyPlainText)
        assertEquals(listOf(image), emptyPartition.attachments.map { it.uri })
        assertEquals("image/png", emptyPartition.attachments.single().clipMimeHint)
        assertEquals(setOf(0), emptyPartition.consumedItemIndices)
    }

    @Test
    fun clipTransportMimeTypesAndUriTextAreFilteredFromClipMimeHint() {
        val authority = "com.external.receive.transport"
        val uri = Uri.parse("content://$authority/payload")
        registerTypedProvider(authority, mapOf("payload" to "image/*"))

        val rawUriClip = ClipData.newRawUri("photo", uri)
        assertNull(partitionReceivedClipData(app, rawUriClip).attachments.single().clipMimeHint)

        val uriListWithConcrete =
            ClipData(
                ClipDescription(
                    "photo",
                    arrayOf("image/png", ClipDescription.MIMETYPE_TEXT_URILIST),
                ),
                ClipData.Item(uri),
            )
        assertEquals(
            "image/png",
            partitionReceivedClipData(app, uriListWithConcrete).attachments.single().clipMimeHint,
        )

        val intentMimeWithConcrete =
            ClipData(
                ClipDescription(
                    "doc",
                    arrayOf(ClipDescription.MIMETYPE_TEXT_INTENT, "application/pdf"),
                ),
                ClipData.Item(uri),
            )
        assertEquals(
            "application/pdf",
            partitionReceivedClipData(app, intentMimeWithConcrete)
                .attachments
                .single()
                .clipMimeHint,
        )

        val uriWithSelfText =
            ClipData(
                ClipDescription("uri-text", arrayOf(ClipDescription.MIMETYPE_TEXT_PLAIN)),
                ClipData.Item(uri.toString(), null, uri),
            )
        assertNull(
            partitionReceivedClipData(app, uriWithSelfText).attachments.single().clipMimeHint,
        )

        val plainTextFileUri =
            ClipData(
                ClipDescription("text-file", arrayOf(ClipDescription.MIMETYPE_TEXT_PLAIN)),
                ClipData.Item(uri),
            )
        assertEquals(
            "text/plain",
            partitionReceivedClipData(app, plainTextFileUri).attachments.single().clipMimeHint,
        )
    }

    private fun registerTypedProvider(authority: String, types: Map<String, String>) {
        registerProvider(
            authority,
            object : StubContentProvider() {
                override fun getType(uri: Uri): String? = types[uri.lastPathSegment]
            },
        )
    }

    private fun registerProvider(authority: String, provider: ContentProvider) {
        provider.attachInfo(app, ProviderInfo().apply { this.authority = authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
    }

    private open class StubContentProvider : ContentProvider() {
        override fun onCreate() = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? = null

        override fun getType(uri: Uri): String? = null

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ) = 0
    }
}
