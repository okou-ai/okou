package ai.okou.android.share

import ai.okou.android.MainActivity
import ai.okou.android.ShareEntryActivity
import ai.okou.android.TestOkouApplication
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Bundle
import android.os.Process
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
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
@Config(sdk = [35], qualifiers = "en-rUS", application = TestOkouApplication::class)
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

    @Test
    fun extractsTextSubjectTitleListExtrasAndIgnoresBlankOrRejectedShares() {
        val withSubject =
            extractIncomingShare(
                app,
                sendIntent {
                    putExtra(Intent.EXTRA_SUBJECT, "Quarterly Report")
                    putExtra(Intent.EXTRA_TEXT, "https://example.com/report")
                },
            )
        assertNotNull(withSubject)
        assertEquals("Quarterly Report\nhttps://example.com/report", withSubject?.text)
        assertTrue(withSubject?.uris.orEmpty().isEmpty())

        val duplicateSubject =
            extractIncomingShare(
                app,
                sendIntent {
                    putExtra(Intent.EXTRA_SUBJECT, "quarterly report")
                    putExtra(Intent.EXTRA_TEXT, "Quarterly Report - https://example.com/report")
                },
            )
        assertEquals("Quarterly Report - https://example.com/report", duplicateSubject?.text)

        val textTitle =
            extractIncomingShare(
                app,
                sendIntent {
                    putExtra(Intent.EXTRA_TITLE, "Shared Doc")
                    putExtra(Intent.EXTRA_TEXT, "https://example.com/doc")
                },
            )
        assertEquals("Shared Doc\nhttps://example.com/doc", textTitle?.text)

        val mediaUri = Uri.parse("content://com.external.gallery/media/1")
        val mediaShare =
            extractIncomingShare(
                app,
                sendIntent(mimeType = "image/png") {
                    putExtra(Intent.EXTRA_TITLE, "IMG_001.png")
                    putExtra(Intent.EXTRA_STREAM, mediaUri)
                },
            )
        assertNotNull(mediaShare)
        assertEquals("", mediaShare?.text)
        assertEquals(listOf(mediaUri), mediaShare?.uris)

        val multiText =
            extractIncomingShare(
                app,
                sendIntent(action = Intent.ACTION_SEND_MULTIPLE) {
                    putCharSequenceArrayListExtra(
                        Intent.EXTRA_TEXT,
                        arrayListOf("First note", "   ", "Second note"),
                    )
                },
            )
        assertNotNull(multiText)
        assertEquals("First note\nSecond note", multiText?.text)
        assertTrue(multiText?.uris.orEmpty().isEmpty())

        assertNull(
            extractIncomingShare(app, sendIntent { putExtra(Intent.EXTRA_TEXT, "   \n\t ") }),
        )
        assertNull(
            extractIncomingShare(
                app,
                sendIntent(mimeType = "*/*") {
                    putExtra(Intent.EXTRA_STREAM, Uri.parse("file:///tmp/secret.txt"))
                },
            ),
        )
    }

    @Test
    fun extractsSingleClipDataAndDeduplicatedMultipleStreams() {
        val photo = Uri.parse("content://com.external.notes/photo.jpg")
        val combined =
            extractIncomingShare(
                app,
                sendIntent(mimeType = "image/jpeg") {
                    putExtra(Intent.EXTRA_TEXT, "Summarize this receipt")
                    putExtra(Intent.EXTRA_STREAM, photo)
                },
            )
        assertNotNull(combined)
        assertEquals("Summarize this receipt", combined?.text)
        assertEquals(listOf(photo), combined?.uris)

        val clipUri = Uri.parse("content://com.external.notes/clip.jpg")
        val clipShare =
            extractIncomingShare(
                app,
                sendIntent(mimeType = "*/*") {
                    clipData =
                        ClipData.newPlainText("caption", "Clip caption").apply {
                            addItem(ClipData.Item(clipUri))
                        }
                },
            )
        assertNotNull(clipShare)
        assertEquals("Clip caption", clipShare?.text)
        assertEquals(listOf(clipUri), clipShare?.uris)

        val first = Uri.parse("content://com.external.files/1")
        val second = Uri.parse("content://com.external.files/2")
        val multiStream =
            extractIncomingShare(
                app,
                sendIntent(mimeType = "*/*", action = Intent.ACTION_SEND_MULTIPLE) {
                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(first, second))
                    clipData =
                        ClipData.newRawUri("shared", first).apply { addItem(ClipData.Item(second)) }
                },
            )
        assertNotNull(multiStream)
        assertEquals("", multiStream?.text)
        assertEquals(listOf(first, second), multiStream?.uris)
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
        val share = extractIncomingShare(app, intent)
        assertNotNull(share)
        assertEquals(listOf(external), share?.uris)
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
                    app.incomingShares.pending.filterNotNull().first()
                    publishedBeforeLaunch = shadowOf(activity).peekNextStartedActivity() == null
                }
            try {
                controller.create()
                assertTrue(activity.isFinishing)
                assertTrue(publishedBeforeLaunch)

                val pending = app.incomingShares.pending.value
                assertNotNull(pending)
                assertEquals("Review this spec", pending?.text)
                assertEquals(listOf(granted, unreadable, crossUser), pending?.uris)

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
                    published = app.incomingShares.pending.filterNotNull().first()
                }
            try {
                val failure = assertThrows(RuntimeException::class.java) { controller.create() }
                assertTrue(
                    generateSequence<Throwable>(failure) { it.cause }
                        .any { it is ActivityNotFoundException },
                )
                assertEquals("Do not reopen this share after launch failure", published?.text)
                assertNull(app.incomingShares.pending.value)
                assertTrue(controller.get().isFinishing)
            } finally {
                observation.cancel()
                appShadow.checkActivities(false)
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
        launchShareEntry(incoming) { activity ->
            assertTrue(activity.isFinishing)
            assertNull(app.incomingShares.pending.value)
            assertNull(shadowOf(activity).nextStartedActivity)
        }
    }

    @Test
    fun shareEntryActivityIgnoresRecreatedInstanceWithNonNullSavedState() {
        val incoming = sendIntent { putExtra(Intent.EXTRA_TEXT, "Should not resubmit on recreate") }
        launchShareEntry(incoming, savedState = Bundle()) { activity ->
            assertTrue(activity.isFinishing)
            assertNull(app.incomingShares.pending.value)
            assertNull(shadowOf(activity).nextStartedActivity)
        }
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

    private fun launchShareEntry(
        intent: Intent,
        savedState: Bundle? = null,
        block: (ShareEntryActivity) -> Unit,
    ) =
        withShareEntry(intent) { controller ->
            if (savedState == null) controller.create() else controller.create(savedState)
            block(controller.get())
        }

    @Test
    fun inboxConsumeIsIdempotentAndClearsOnlyMatchingId() {
        val inbox = IncomingShareInbox()
        val first = IncomingShare(id = "share-1", text = "first")
        val second = IncomingShare(id = "share-2", text = "second")
        inbox.submit(first)
        assertNull(inbox.consume("other"))
        assertEquals(first, inbox.consume("share-1"))
        assertNull(inbox.consume("share-1"))
        inbox.submit(second)
        assertNull(inbox.consume(first.id))
        assertEquals(second, inbox.pending.value)
        inbox.clear()
        assertNull(inbox.pending.value)
    }
}
