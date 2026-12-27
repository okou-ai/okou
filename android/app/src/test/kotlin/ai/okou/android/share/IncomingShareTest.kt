package ai.okou.android.share

import ai.okou.android.*
import android.content.*
import android.content.pm.*
import android.net.Uri
import android.os.Bundle
import android.os.Process
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowContextImpl

@Implements(className = "android.app.ContextImpl")
class ShareUriPermissionsShadow : ShadowContextImpl() {
    @Implementation
    protected fun checkUriPermission(uri: Uri, pid: Int, uid: Int, modeFlags: Int): Int =
        when (uri.lastPathSegment) {
            "granted.pdf" -> PackageManager.PERMISSION_GRANTED
            "cross-user.pdf" -> throw SecurityException("Permission Denial: interact across users")
            else -> PackageManager.PERMISSION_DENIED
        }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
class IncomingShareTest {
    private val app: TestOkouApplication
        get() = ApplicationProvider.getApplicationContext()

    private fun sendIntent(
        mimeType: String = "text/plain",
        action: String = Intent.ACTION_SEND,
        block: Intent.() -> Unit = {},
    ): Intent =
        Intent(action).apply {
            type = mimeType
            block()
        }

    private fun extractShare(
        mimeType: String = "text/plain",
        action: String = Intent.ACTION_SEND,
        block: Intent.() -> Unit,
    ) = extractIncomingShare(app, sendIntent(mimeType, action, block))

    @Test
    fun extractsTextSubjectTitleListExtrasAndIgnoresBlankOrRejectedShares() {
        val withSubject = extractShare {
            putExtra(Intent.EXTRA_SUBJECT, "Quarterly Report")
            putExtra(Intent.EXTRA_TEXT, "https://example.com/report")
        }
        assertEquals("Quarterly Report\nhttps://example.com/report", withSubject?.text)
        assertTrue(withSubject?.uris.orEmpty().isEmpty())

        val duplicateSubject = extractShare {
            putExtra(Intent.EXTRA_SUBJECT, "quarterly report")
            putExtra(Intent.EXTRA_TEXT, "Quarterly Report - https://example.com/report")
        }
        assertEquals("Quarterly Report - https://example.com/report", duplicateSubject?.text)

        val textTitle = extractShare {
            putExtra(Intent.EXTRA_TITLE, "Shared Doc")
            putExtra(Intent.EXTRA_TEXT, "https://example.com/doc")
        }
        assertEquals("Shared Doc\nhttps://example.com/doc", textTitle?.text)

        val mediaUri = Uri.parse("content://com.external.gallery/media/1")
        val mediaShare =
            extractShare(mimeType = "image/png") {
                putExtra(Intent.EXTRA_TITLE, "IMG_001.png")
                putExtra(Intent.EXTRA_STREAM, mediaUri)
            }
        assertEquals("", mediaShare?.text)
        assertEquals(listOf(mediaUri), mediaShare?.uris)

        val multiText =
            extractShare(action = Intent.ACTION_SEND_MULTIPLE) {
                putCharSequenceArrayListExtra(
                    Intent.EXTRA_TEXT,
                    arrayListOf("First note", "   ", "Second note"),
                )
            }
        assertEquals("First note\nSecond note", multiText?.text)
        assertTrue(multiText?.uris.orEmpty().isEmpty())

        assertNull(extractShare { putExtra(Intent.EXTRA_TEXT, "   \n\t ") })
        assertNull(
            extractShare(mimeType = "*/*") {
                putExtra(Intent.EXTRA_STREAM, Uri.parse("file:///tmp/secret.txt"))
            },
        )
    }

    @Test
    fun extractsSingleClipDataAndDeduplicatedMultipleStreams() {
        val photo = Uri.parse("content://com.external.notes/photo.jpg")
        val combined =
            extractShare(mimeType = "image/jpeg") {
                putExtra(Intent.EXTRA_TEXT, "Summarize this receipt")
                putExtra(Intent.EXTRA_STREAM, photo)
            }
        assertEquals("Summarize this receipt", combined?.text)
        assertEquals(listOf(photo), combined?.uris)

        val clipUri = Uri.parse("content://com.external.notes/clip.jpg")
        val clipShare =
            extractShare(mimeType = "*/*") {
                clipData =
                    ClipData.newPlainText("caption", "Clip caption").apply {
                        addItem(ClipData.Item(clipUri))
                    }
            }
        assertEquals("Clip caption", clipShare?.text)
        assertEquals(listOf(clipUri), clipShare?.uris)

        val first = Uri.parse("content://com.external.files/1")
        val second = Uri.parse("content://com.external.files/2")
        val multiStream =
            extractShare(mimeType = "*/*", action = Intent.ACTION_SEND_MULTIPLE) {
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(first, second))
                clipData =
                    ClipData.newRawUri("shared", first).apply { addItem(ClipData.Item(second)) }
            }
        assertEquals("", multiStream?.text)
        assertEquals(listOf(first, second), multiStream?.uris)
    }

    @Test
    @Config(shadows = [SharePackageManagerShadow::class])
    fun looksUpEachProviderOncePerShareAndRechecksOwnershipOnTheNextShare() {
        val packages = shadowOf(app.packageManager) as SharePackageManagerShadow
        packages.resetCounts()
        val text = extractShare { putExtra(Intent.EXTRA_TEXT, "Notes") }
        assertEquals("Notes", text?.text)
        assertEquals(0, packages.providerQueries)
        assertTrue(packages.resolutions.isEmpty())

        val authority = "com.external.files"
        val first = Uri.parse("content://$authority/first")
        val other = Uri.parse("content://com.external.photos/photo")
        val last = Uri.parse("content://10@$authority/last")
        val intent =
            sendIntent(mimeType = "*/*", action = Intent.ACTION_SEND_MULTIPLE) {
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(first, other, last))
            }
        assertEquals(listOf(first, other, last), extractIncomingShare(app, intent)?.uris)
        assertEquals(1, packages.providerQueries)
        assertEquals(listOf(authority, other.authority), packages.resolutions)

        packages.addOrUpdateProvider(
            ProviderInfo().apply {
                name = "com.other.InternalProvider"
                this.authority = authority
                packageName = "com.other"
                applicationInfo = ApplicationInfo().apply { uid = Process.myUid() }
            },
        )
        packages.resetCounts()
        assertEquals(listOf(other), extractIncomingShare(app, intent)?.uris)
        assertEquals(1, packages.providerQueries)
        assertEquals(listOf(authority, other.authority), packages.resolutions)
    }

    @Test
    fun rejectsFileSchemeOwnPackagePrefixUserPrefixedAndSelfUidProviders() {
        val external = Uri.parse("content://com.external.unlisted/item/42")
        val ownPrefix = Uri.parse("content://${app.packageName}.chat-attachments/secret")
        val userPrefixedOwn = Uri.parse("content://10@${app.packageName}.artifact-shares/private")
        val fileUri = Uri.parse("file:///data/data/${app.packageName}/files/private.json")

        val customSelfAuthority = "com.custom.sdk.internal"
        val selfProvider =
            ProviderInfo().apply {
                name = "com.custom.sdk.InternalProvider"
                authority = customSelfAuthority
                packageName = "com.other.alias"
                applicationInfo = ApplicationInfo().apply { uid = Process.myUid() }
            }
        shadowOf(app.packageManager).addOrUpdateProvider(selfProvider)
        val selfUidUri = Uri.parse("content://$customSelfAuthority/token")

        val intent =
            sendIntent(mimeType = "*/*", action = Intent.ACTION_SEND_MULTIPLE) {
                putParcelableArrayListExtra(
                    Intent.EXTRA_STREAM,
                    arrayListOf(fileUri, ownPrefix, userPrefixedOwn, selfUidUri, external),
                )
            }
        assertEquals(listOf(external), extractIncomingShare(app, intent)?.uris)
    }

    @Test
    @Config(shadows = [ShareUriPermissionsShadow::class])
    fun shareEntryPublishesAllSourcesBeforeLaunchingMainWithOnlyTheHeldGrant() {
        val granted = Uri.parse("content://com.external.docs/granted.pdf")
        val unreadable = Uri.parse("content://com.external.docs/unreadable.pdf")
        val crossUser = Uri.parse("content://10@com.external.docs/cross-user.pdf")
        val incoming =
            sendIntent(mimeType = "application/pdf", action = Intent.ACTION_SEND_MULTIPLE) {
                putExtra(Intent.EXTRA_TEXT, "Review this spec")
                putParcelableArrayListExtra(
                    Intent.EXTRA_STREAM,
                    arrayListOf(granted, unreadable, crossUser),
                )
            }
        withShareEntry(incoming) { controller ->
            val activity = controller.get()
            var publishedBeforeLaunch = false
            val observation =
                CoroutineScope(Dispatchers.Unconfined).launch {
                    app.incomingShares.pending.first { it.isNotEmpty() }
                    publishedBeforeLaunch = shadowOf(activity).peekNextStartedActivity() == null
                }
            try {
                controller.create()
                assertAllTrue(activity.isFinishing, publishedBeforeLaunch)

                val pending = app.incomingShares.pending.value.single()
                assertEquals("Review this spec", pending.text)
                assertEquals(listOf(granted, unreadable, crossUser), pending.uris)

                val forwarded = shadowOf(activity).nextStartedActivity
                assertNotNull(forwarded)
                assertEquals(ComponentName(app, MainActivity::class.java), forwarded.component)
                val expectedFlags =
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                assertEquals(expectedFlags, forwarded.flags and expectedFlags)
                assertEquals(1, forwarded.clipData?.itemCount)
                assertEquals(granted, forwarded.clipData?.getItemAt(0)?.uri)
            } finally {
                observation.cancel()
            }
        }
    }

    @Test
    fun failedMainLaunchClearsThePublishedShare() {
        val appShadow = shadowOf(app)
        shadowOf(app.packageManager).removeActivity(ComponentName(app, MainActivity::class.java))
        appShadow.checkActivities(true)
        val incoming = sendIntent {
            putExtra(Intent.EXTRA_TEXT, "Do not reopen this share after launch failure")
        }
        withShareEntry(incoming) { controller ->
            var published: IncomingShare? = null
            val observation =
                CoroutineScope(Dispatchers.Unconfined).launch {
                    published = app.incomingShares.pending.first { it.isNotEmpty() }.single()
                }
            try {
                val failure = assertThrows(RuntimeException::class.java) { controller.create() }
                assertTrue(
                    generateSequence<Throwable>(failure) { it.cause }
                        .any { it is ActivityNotFoundException },
                )
                assertEquals("Do not reopen this share after launch failure", published?.text)
                assertTrue(app.incomingShares.pending.value.isEmpty())
                assertTrue(controller.get().isFinishing)
            } finally {
                observation.cancel()
                appShadow.checkActivities(false)
            }
        }
    }

    @Test
    fun failedMainLaunchForSecondSharePreservesFirstPendingShare() {
        val firstUri = Uri.parse("content://com.external.gallery/first.png")
        val first =
            IncomingShare(id = "share-1", text = "First pending share", uris = listOf(firstUri))
        app.incomingShares.submit(first)
        val appShadow = shadowOf(app)
        shadowOf(app.packageManager).removeActivity(ComponentName(app, MainActivity::class.java))
        appShadow.checkActivities(true)
        val incoming = sendIntent {
            putExtra(Intent.EXTRA_TEXT, "Second share fails to launch MainActivity")
        }
        withShareEntry(incoming) { controller ->
            var observedDuringLaunch: List<IncomingShare> = emptyList()
            val observation =
                CoroutineScope(Dispatchers.Unconfined).launch {
                    observedDuringLaunch = app.incomingShares.pending.first { it.size == 2 }
                }
            try {
                val failure = assertThrows(RuntimeException::class.java) { controller.create() }
                assertTrue(
                    generateSequence<Throwable>(failure) { it.cause }
                        .any { it is ActivityNotFoundException },
                )
                assertEquals(
                    listOf("First pending share", "Second share fails to launch MainActivity"),
                    observedDuringLaunch.map { it.text },
                )
                assertEquals(listOf(first), app.incomingShares.pending.value)
                assertNull(app.incomingShares.consume(observedDuringLaunch.last().id))
                assertTrue(controller.get().isFinishing)
            } finally {
                observation.cancel()
                appShadow.checkActivities(false)
                app.incomingShares.clear()
            }
        }
    }

    @Test
    fun shareEntryActivityFinishesSilentlyWithoutLaunchingMainOnRejectedShare() {
        val incoming =
            sendIntent(mimeType = "*/*") {
                putExtra(
                    Intent.EXTRA_STREAM,
                    Uri.parse("content://${app.packageName}.artifact-shares/internal"),
                )
            }
        assertShareDismissed(incoming)
    }

    @Test
    fun shareEntryActivityIgnoresRecreatedInstanceWithNonNullSavedState() {
        val incoming = sendIntent { putExtra(Intent.EXTRA_TEXT, "Should not resubmit on recreate") }
        assertShareDismissed(incoming, savedState = Bundle())
    }

    private fun withShareEntry(
        intent: Intent,
        block: (ActivityController<ShareEntryActivity>) -> Unit,
    ) {
        val controller = Robolectric.buildActivity(ShareEntryActivity::class.java, intent)
        try {
            block(controller)
        } finally {
            controller.destroy()
        }
    }

    private fun assertShareDismissed(intent: Intent, savedState: Bundle? = null) =
        withShareEntry(intent) { controller ->
            if (savedState == null) controller.create() else controller.create(savedState)
            val activity = controller.get()
            assertTrue(activity.isFinishing)
            assertTrue(app.incomingShares.pending.value.isEmpty())
            assertNull(shadowOf(activity).nextStartedActivity)
        }

    @Test
    fun inboxQueuesInArrivalOrderConsumesIdempotentlyByIdAndClearsAll() {
        val inbox = IncomingShareInbox()
        val first = IncomingShare(id = "share-1", text = "first")
        val second = IncomingShare(id = "share-2", text = "second")
        val third = IncomingShare(id = "share-3", text = "third")
        inbox.submit(first)
        inbox.submit(second)
        assertEquals(listOf(first, second), inbox.pending.value)
        assertNull(inbox.consume("other"))
        assertEquals(second, inbox.consume(second.id))
        assertNull(inbox.consume(second.id))
        assertEquals(listOf(first), inbox.pending.value)
        inbox.submit(third)
        assertEquals(listOf(first, third), inbox.pending.value)
        assertEquals(first, inbox.consume(first.id))
        assertNull(inbox.consume(first.id))
        assertEquals(listOf(third), inbox.pending.value)
        inbox.submit(second)
        inbox.clear()
        assertTrue(inbox.pending.value.isEmpty())
    }
}
