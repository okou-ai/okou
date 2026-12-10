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

    @Test
    fun extractsPlainTextAndPrependsDistinctSubject() {
        val intent =
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "Quarterly Report")
                putExtra(Intent.EXTRA_TEXT, "https://example.com/report")
            }
        val share = extractIncomingShare(app, intent)
        assertNotNull(share)
        assertEquals("Quarterly Report\nhttps://example.com/report", share?.text)
        assertTrue(share?.uris.orEmpty().isEmpty())
    }

    @Test
    fun avoidsDuplicatingSubjectAlreadyContainedInText() {
        val intent =
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "quarterly report")
                putExtra(Intent.EXTRA_TEXT, "Quarterly Report - https://example.com/report")
            }
        val share = extractIncomingShare(app, intent)
        assertEquals("Quarterly Report - https://example.com/report", share?.text)
    }

    @Test
    fun usesTitleForTextOnlySharesButIgnoresChooserTitleForMediaShares() {
        val linkIntent =
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TITLE, "Shared Doc")
                putExtra(Intent.EXTRA_TEXT, "https://example.com/doc")
            }
        assertEquals(
            "Shared Doc\nhttps://example.com/doc",
            extractIncomingShare(app, linkIntent)?.text,
        )

        val uri = Uri.parse("content://com.external.gallery/media/1")
        val mediaIntent =
            Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_TITLE, "IMG_001.png")
                putExtra(Intent.EXTRA_STREAM, uri)
            }
        val mediaShare = extractIncomingShare(app, mediaIntent)
        assertNotNull(mediaShare)
        assertEquals("", mediaShare?.text)
        assertEquals(listOf(uri), mediaShare?.uris)
    }

    @Test
    fun extractsCombinedTextAndSingleStream() {
        val uri = Uri.parse("content://com.external.notes/photo.jpg")
        val intent =
            Intent(Intent.ACTION_SEND).apply {
                type = "image/jpeg"
                putExtra(Intent.EXTRA_TEXT, "Summarize this receipt")
                putExtra(Intent.EXTRA_STREAM, uri)
            }
        val share = extractIncomingShare(app, intent)
        assertNotNull(share)
        assertEquals("Summarize this receipt", share?.text)
        assertEquals(listOf(uri), share?.uris)
    }

    @Test
    fun extractsCombinedClipDataTextAndUriWithoutExtraText() {
        val uri = Uri.parse("content://com.external.notes/clip.jpg")
        val clip =
            ClipData.newPlainText("caption", "Clip caption").apply { addItem(ClipData.Item(uri)) }
        val intent =
            Intent(Intent.ACTION_SEND).apply {
                type = "*/*"
                clipData = clip
            }
        val share = extractIncomingShare(app, intent)
        assertNotNull(share)
        assertEquals("Clip caption", share?.text)
        assertEquals(listOf(uri), share?.uris)
    }

    @Test
    fun extractsMultipleStreamsInOrderAndDeduplicatesClipData() {
        val first = Uri.parse("content://com.external.files/1")
        val second = Uri.parse("content://com.external.files/2")
        val intent =
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(first, second))
                clipData =
                    ClipData.newRawUri("shared", first).apply { addItem(ClipData.Item(second)) }
            }
        val share = extractIncomingShare(app, intent)
        assertNotNull(share)
        assertEquals("", share?.text)
        assertEquals(listOf(first, second), share?.uris)
    }

    @Test
    fun extractsMultipleTextListExtrasForActionSendMultiple() {
        val intent =
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "text/plain"
                putCharSequenceArrayListExtra(
                    Intent.EXTRA_TEXT,
                    arrayListOf("First note", "   ", "Second note"),
                )
            }
        val share = extractIncomingShare(app, intent)
        assertNotNull(share)
        assertEquals("First note\nSecond note", share?.text)
        assertTrue(share?.uris.orEmpty().isEmpty())
    }

    @Test
    fun rejectsFileSchemeOwnPackagePrefixUserPrefixedAndSelfUidProviders() {
        val external = Uri.parse("content://com.external.unlisted/item/42")
        val ownPrefix = Uri.parse("content://${app.packageName}.chat-attachments/secret")
        val userPrefixedOwn = Uri.parse("content://10@${app.packageName}.updates/apk")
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
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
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
    fun returnsNullForBlankOrWhollyRejectedShare() {
        val blankIntent =
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, "   \n\t ")
            }
        assertNull(extractIncomingShare(app, blankIntent))

        val rejectedOnlyIntent =
            Intent(Intent.ACTION_SEND).apply {
                type = "*/*"
                putExtra(Intent.EXTRA_STREAM, Uri.parse("file:///tmp/secret.txt"))
            }
        assertNull(extractIncomingShare(app, rejectedOnlyIntent))
    }

    @Test
    @Config(shadows = [ShareUriPermissionsShadow::class])
    fun shareEntryPublishesBothSourcesBeforeLaunchingMainWithOnlyTheHeldGrant() {
        val granted = Uri.parse("content://com.external.docs/granted.pdf")
        val unreadable = Uri.parse("content://com.external.docs/unreadable.pdf")
        val incoming =
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "application/pdf"
                putExtra(Intent.EXTRA_TEXT, "Review this spec")
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(granted, unreadable))
            }
        val controller = Robolectric.buildActivity(ShareEntryActivity::class.java, incoming)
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
            assertEquals(listOf(granted, unreadable), pending?.uris)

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
            controller.destroy()
        }
    }

    @Test
    @Config(shadows = [ShareUriPermissionsShadow::class])
    fun shareEntryTreatsSecurityExceptionFromUriPermissionCheckAsUngrantable() {
        val granted = Uri.parse("content://com.external.docs/granted.pdf")
        val crossUser = Uri.parse("content://10@com.external.docs/cross-user.pdf")
        val incoming =
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "application/pdf"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(granted, crossUser))
            }
        val controller = Robolectric.buildActivity(ShareEntryActivity::class.java, incoming)
        try {
            controller.create()
            val activity = controller.get()
            assertTrue(activity.isFinishing)
            assertEquals(listOf(granted, crossUser), app.incomingShares.pending.value?.uris)
            val forwarded = shadowOf(activity).nextStartedActivity
            assertNotNull(forwarded)
            assertEquals(1, forwarded.clipData?.itemCount)
            assertEquals(granted, forwarded.clipData?.getItemAt(0)?.uri)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun failedMainLaunchClearsThePublishedShare() {
        val appShadow = shadowOf(app)
        shadowOf(app.packageManager).removeActivity(ComponentName(app, MainActivity::class.java))
        appShadow.checkActivities(true)
        val incoming =
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, "Do not reopen this share after launch failure")
            }
        val controller = Robolectric.buildActivity(ShareEntryActivity::class.java, incoming)
        var published: IncomingShare? = null
        val observation =
            CoroutineScope(Dispatchers.Unconfined).launch {
                published = app.incomingShares.pending.filterNotNull().first()
            }
        try {
            val failure = assertThrows(RuntimeException::class.java) { controller.create() }
            assertTrue(
                generateSequence<Throwable>(failure) { it.cause }
                    .any {
                        it is ActivityNotFoundException
                    },
            )
            assertEquals("Do not reopen this share after launch failure", published?.text)
            assertNull(app.incomingShares.pending.value)
            assertTrue(controller.get().isFinishing)
        } finally {
            observation.cancel()
            appShadow.checkActivities(false)
            controller.destroy()
        }
    }

    @Test
    fun shareEntryActivityFinishesSilentlyWithoutLaunchingMainOnRejectedShare() {
        val incoming =
            Intent(Intent.ACTION_SEND).apply {
                type = "*/*"
                putExtra(
                    Intent.EXTRA_STREAM,
                    Uri.parse("content://${app.packageName}.artifact-shares/internal"),
                )
            }
        val controller = Robolectric.buildActivity(ShareEntryActivity::class.java, incoming)
        try {
            controller.create()
            val activity = controller.get()
            assertTrue(activity.isFinishing)
            assertNull(app.incomingShares.pending.value)
            assertNull(shadowOf(activity).nextStartedActivity)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun shareEntryActivityIgnoresRecreatedInstanceWithNonNullSavedState() {
        val incoming =
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, "Should not resubmit on recreate")
            }
        val controller = Robolectric.buildActivity(ShareEntryActivity::class.java, incoming)
        try {
            controller.create(Bundle())
            val activity = controller.get()
            assertTrue(activity.isFinishing)
            assertNull(app.incomingShares.pending.value)
            assertNull(shadowOf(activity).nextStartedActivity)
        } finally {
            controller.destroy()
        }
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
