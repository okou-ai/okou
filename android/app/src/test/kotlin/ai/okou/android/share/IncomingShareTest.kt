package ai.okou.android.share

import ai.okou.android.*
import android.content.*
import android.content.pm.*
import android.net.Uri
import android.os.Process
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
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
    fun multipleShareForwardsOnlyHeldGrantsAndDoesNotReplayOnRecreation() {
        val files =
            arrayListOf(
                Uri.parse("content://com.external.files/denied.pdf"),
                Uri.parse("content://com.external.files/granted.pdf"),
                Uri.parse("content://10@com.external.files/cross-user.pdf"),
            )
        val intent =
            sendIntent("application/pdf", Intent.ACTION_SEND_MULTIPLE) {
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, files)
            }
        val entry = Robolectric.buildActivity(ShareEntryActivity::class.java, intent).create()
        val forwarded = checkNotNull(shadowOf(entry.get()).nextStartedActivity)
        entry.destroy()
        val share = app.incomingShares.pending.value.single()
        assertEquals(files, share.uris)
        val clip = checkNotNull(forwarded.clipData)
        assertEquals(1, clip.itemCount)
        assertEquals(files[1], clip.getItemAt(0).uri)
        assertTrue(forwarded.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals(share, app.incomingShares.consume(share.id))

        val restored =
            Robolectric.buildActivity(ShareEntryActivity::class.java, intent)
                .create(android.os.Bundle())
        assertTrue(app.incomingShares.pending.value.isEmpty())
        assertNull(shadowOf(restored.get()).nextStartedActivity)
        restored.destroy()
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
