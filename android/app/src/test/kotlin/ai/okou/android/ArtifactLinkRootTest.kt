package ai.okou.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ArtifactLinkRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    @Config(sdk = [32, 35])
    fun previewOnlyImageCopiesTheOwnerLinkWhileAnotherArtifactsPolicyIsPending() {
        grantApi32ReceiverPermission()
        val fixture = installFixture(imageDownloadAllowed = false)
        val reads = CopyOnWriteArrayList<String>()
        val releaseChecklist = CountDownLatch(1)
        interceptCommands { request, previous ->
            val match =
                Regex("^/api/artifacts/([^/]+)/visibility$").matchEntire(request.path.orEmpty())
            if (match != null) {
                assertEquals("GET", request.method)
                val id = match.groupValues[1]
                reads += id
                if (id == fixture.checklist.id) check(releaseChecklist.await(15, TimeUnit.SECONDS))
                policy(id)
            } else previous(request)
        }
        openArtifact(fixture, fixture.checklist.title)
        fixture.checklistBody.lines().forEach { awaitText(it.substringAfter(". ")) }
        try {
            compose.waitUntil(5_000) { reads == listOf(fixture.checklist.id) }
            desc("More actions").performClick()
            awaitText("Checking access…")
            assertEquals(listOf(fixture.checklist.id), reads)
            closeArtifactActions()
            desc("Back to artifacts").performClick()
            clickAfter(fixture.image.title)
            compose.waitUntilExactlyOneExists(hasContentDescription("Image actions"), 10_000)
            awaitText("Preview only")
            desc("Image actions").performClick()
            awaitText("Copy link")
            assertMissing("Save image", "Share link")
            text("Copy link").performClick()
            val clipboard = testClipboard()
            compose.waitUntil(5_000) { clipboard.primaryClip != null }
            assertEquals(ownerLink, clipboardText(clipboard))
            val confirmation = "Link copied. Only you and invited people can open it."
            if (Build.VERSION.SDK_INT == 32) {
                compose.waitUntilExactlyOneExists(hasText(confirmation), 5_000)
                val notice = text("Preview only").getUnclippedBoundsInRoot()
                val feedback =
                    compose.onNodeWithTag("artifact_action_feedback").getUnclippedBoundsInRoot()
                assertTrue(
                    "Image status must remain above the Snackbar",
                    notice.bottom < feedback.top,
                )
            } else text(confirmation).assertDoesNotExist()
        } finally {
            releaseChecklist.countDown()
        }
        assertEquals(listOf(fixture.checklist.id, fixture.image.id), reads)
        assertNull(shadowOf(compose.activity).nextStartedActivity)
    }

    @Test
    @Config(sdk = [32, 35], shadows = [ConversationClipboardShadow::class])
    fun overflowCopyFailurePreemptsConfirmationAndCanBeRetried() {
        grantApi32ReceiverPermission()
        val fixture = installFixture()
        interceptVisibility(fixture.checklist.id) { policy(fixture.checklist.id, "public") }
        openArtifact(fixture, fixture.checklist.title)
        val clipboard = testClipboard()
        val shadow = Shadow.extract<ConversationClipboardShadow>(clipboard)
        val confirmation = text("Link copied")
        val error =
            compose.onNode(
                hasText("Couldn’t copy link.") and
                    hasAnyAncestor(hasTestTag("artifact_action_feedback")),
            )
        fun assertLinkCopied() {
            openMenu("Copy link", awaitButton = true)
            assertEquals(sharedLink, clipboardText(clipboard))
            if (Build.VERSION.SDK_INT == 32) confirmation.assertIsDisplayed()
            else confirmation.assertDoesNotExist()
        }

        assertLinkCopied()
        compose.runOnIdle {
            clipboard.setPrimaryClip(ClipData.newPlainText(null, "previous"))
            shadow.rejection = CancellationException("Copy cancelled")
        }
        openMenu("Copy link", awaitButton = true)
        error.assertDoesNotExist()
        if (Build.VERSION.SDK_INT == 32) confirmation.assertIsDisplayed()
        assertEquals("previous", clipboardText(clipboard))
        compose.runOnIdle { shadow.rejection = SecurityException("Clipboard write rejected") }
        openMenu("Copy link", awaitButton = true)
        error.assertIsDisplayed()
        confirmation.assertDoesNotExist()
        assertEquals("previous", clipboardText(clipboard))
        compose.mainClock.advanceTimeBy(5_500)
        error.assertDoesNotExist()
        confirmation.assertDoesNotExist()
        compose.runOnIdle { shadow.rejection = null }
        assertLinkCopied()
    }

    @Test
    fun savesTheDraftOnlyAfterTheServerConfirmsItsAudienceAndAddress() {
        val fixture = installFixture()
        val writes = CopyOnWriteArrayList<String>()
        val respond = CountDownLatch(1)
        val saved = AtomicBoolean()
        interceptVisibility(fixture.checklist.id) { request ->
            if (request.method == "GET") {
                policy(fixture.checklist.id, if (saved.get()) "organization" else "private")
            } else {
                assertEquals("PATCH", request.method)
                writes += request.body.readUtf8()
                check(respond.await(15, TimeUnit.SECONDS))
                saved.set(true)
                policy(fixture.checklist.id, "organization")
            }
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            openAccess(fixture)
            val save = text("Save").assertIsNotEnabled()
            val idleBounds = save.getUnclippedBoundsInRoot()
            val invited = text(INVITED)
            val workspace = text(MEMBERS)
            listOf(
                    INVITED to "Only you and invited people can open this link.",
                    MEMBERS to
                        "Members of Launch team and invited people can open this link. The previous workspace role may allow editing.",
                    ANYONE to "Anyone with this link can open it.",
                )
                .forEach { (title, subtitle) -> option(title, subtitle).assertIsDisplayed() }
            invited.assertIsSelected().assertIsFocused().performKeyInput {
                pressKey(Key.DirectionDown)
            }
            workspace.assertIsFocused().assertIsNotSelected().performKeyInput {
                pressKey(Key.Enter)
            }
            workspace.assertIsSelected()
            text("Workspace role").assertDoesNotExist()
            invited.assertIsNotSelected()
            text("Current access · $INVITED").assertIsDisplayed()
            assertEquals(emptyList<String>(), writes)
            saveAndAwait("Saving…")
            text("Saving…")
                .assertIsNotEnabled()
                .assertWidthIsEqualTo(idleBounds.width)
                .assertHeightIsEqualTo(idleBounds.height)
            text("Current access · $INVITED").assertIsDisplayed()
        } finally {
            respond.countDown()
            instrumentation.resetInTouchMode()
        }
        val current = "Current access · $MEMBERS · Launch team"
        awaitText(current)
        assertEquals(patch("organization"), parse(writes.single()))
        desc("Back").performClick()
        openMenu("Share link")
        awaitText(current)
        // A recipient URL is a text payload, distinct from the original export.
        assertSharedLink(sharedLink)
    }

    @Test
    fun restoringWorkspaceAccessRequiresAnExplicitRoleAndExplainsIndividualEditorGrants() {
        val fixture = installFixture()
        val writes = CopyOnWriteArrayList<String>()
        interceptVisibility(fixture.checklist.id) { request ->
            // An individual editor grant is independent of this file's audience.
            // Only the owner visibility resource participates in these transitions.
            if (request.method == "GET") policy(fixture.checklist.id, "organization", "editor")
            else {
                writes += request.body.readUtf8()
                when (writes.size) {
                    1 -> policy(fixture.checklist.id, "private", "viewer")
                    2 -> policy(fixture.checklist.id, "organization", "viewer")
                    else -> error("Unexpected write")
                }
            }
        }
        val summary = "Current access · $MEMBERS · Launch team · Workspace role"
        openAccess(fixture, "$summary · Editor")
        val save = text("Save")
        val viewer = text("Viewer")
        val editor = text("Editor").assertIsSelected()
        viewer.pick()
        save.assertIsEnabled()
        pick(INVITED)
        viewer.assertDoesNotExist()
        saveAndAwait("Current access · $INVITED")
        text(INVITED).assertIsSelected()
        pick(MEMBERS)
        save.assertIsNotEnabled()
        editor.assertIsNotSelected()
        option("Viewer", "Members can view. Invited editors can edit.").assertIsNotSelected().pick()
        saveAndAwait("$summary · Viewer")
        viewer.assertIsSelected()
        save.assertIsNotEnabled()
        assertEquals(
            listOf(patch("private", "organization"), patch("organization", "private", "viewer")),
            writes.map(::parse),
        )
    }

    @Test
    fun publicAccessStartsWithViewingAndDoesNotReopenARestrictedFileOnRoleChange() {
        val fixture = installFixture()
        val writes = CopyOnWriteArrayList<String>()
        val restricted = AtomicBoolean()
        interceptVisibility(fixture.checklist.id) { request ->
            if (request.method == "PATCH") writes += request.body.readUtf8()
            when {
                restricted.get() -> policy(fixture.checklist.id, "private", "viewer")
                writes.isEmpty() -> policy(fixture.checklist.id, "organization", "editor")
                writes.size == 1 -> policy(fixture.checklist.id, "public", "viewer")
                else -> policy(fixture.checklist.id, "public", "editor")
            }
        }
        openAccess(fixture, "Current access · $MEMBERS · Launch team · Workspace role · Editor")
        val save = text("Save")
        val editor = text("Editor")
        pick("Viewer")
        val anyone = text(ANYONE)
        val viewOnlyNote =
            "The link starts as view-only, even for invited editors. Save before choosing Editor."
        option(ANYONE, viewOnlyNote).pick()
        editor.assertDoesNotExist()
        pick(MEMBERS)
        editor.assertIsSelected()
        save.assertIsNotEnabled()
        anyone.pick()
        val summary = "Current access · $ANYONE · Link role"
        saveAndAwait("$summary · Viewer")
        option("Viewer", "View only, even for invited editors.").assertIsSelected()
        val editAgainNote =
            "Only you and invited people can open this link. Invited editors can edit again."
        option(INVITED, editAgainNote).pick()
        save.assertIsEnabled()
        pick(MEMBERS)
        save.assertIsNotEnabled()
        option("Viewer", "Members can view. Invited editors can edit.").assertIsNotSelected()
        anyone.pick()
        save.assertIsNotEnabled()
        editor.assertIsNotSelected().pick()
        save.assertIsEnabled()
        saveAndAwait("$summary · Editor")
        option(INVITED, "Only you and invited people can open this link.").assertExists()
        restricted.set(true)
        pick("Viewer")
        assertSaveReportsRestricted()
        assertEquals(
            listOf(patch("public", "organization", "viewer"), patch("public", "public", "editor")),
            writes.map(::parse),
        )
    }

    @Test
    fun roleRetryDoesNotRestoreWorkspaceAccessRestrictedAfterRateLimiting() {
        val fixture = installFixture()
        val writes = CopyOnWriteArrayList<String>()
        val failNextRead = AtomicBoolean()
        interceptVisibility(fixture.checklist.id) { request ->
            when {
                request.method == "PATCH" -> {
                    writes += request.body.readUtf8()
                    // Another client restricts the file before the retry.
                    MockResponse().setResponseCode(429).setHeader("Retry-After", "0")
                }
                writes.isNotEmpty() -> policy(fixture.checklist.id, "private", "viewer")
                failNextRead.getAndSet(false) ->
                    MockResponse().setResponseCode(502).setHeader("Retry-After", "0")
                else -> policy(fixture.checklist.id, "organization", "viewer")
            }
        }
        openAccess(fixture, "Current access · $MEMBERS · Launch team · Workspace role · Viewer")
        pick("Editor")
        failNextRead.set(true)
        assertSaveReportsRestricted()
        assertEquals(patch("organization", "organization", "editor"), parse(writes.single()))
    }

    @Test
    fun unknownAccessSaveKeepsTheDraftAndReenablesSave() {
        val fixture = installFixture()
        val calls = CopyOnWriteArrayList<String>()
        interceptVisibility(fixture.checklist.id) { request ->
            if (request.method == "GET") {
                calls += "read"
                policy(fixture.checklist.id, if ("write" in calls) "public" else "private")
            } else {
                calls += "write"
                MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
            }
        }
        openAccess(fixture)
        text(ANYONE).performClick()
        saveAndAwait("Couldn’t confirm access.")
        text("Current access · $INVITED").assertDoesNotExist()
        text("Last confirmed access · $INVITED").assertIsDisplayed()
        text(ANYONE).assertIsSelected()
        text("Save").assertIsEnabled()
        pick(INVITED)
        text("Last confirmed access · $INVITED").assertExists()
        text("Save").assertIsEnabled()
        assertEquals(listOf("read", "write"), calls)

        desc("Back").performClick()
        openMenu("Share link")
        awaitText("Current access · $ANYONE")
        assertEquals(listOf("read", "write", "read"), calls)
    }

    @Test
    fun websiteSharesItsAddressAndKeepsTheDraftRoleOnFailure() {
        val fixture = installFixture()
        val workspaceId = app.fixture.identity.workspaceId
        val writes = CopyOnWriteArrayList<String>()
        val reassigned = AtomicBoolean()
        val releaseRoleSave = CountDownLatch(1)
        val siteAddress = "https://launch.example.com/"
        fun sitePolicy(audience: String, role: String) =
            policy(
                fixture.site.id,
                audience,
                role,
                "hosted-site",
                siteAddress,
                siteAddress,
                workspaceId,
            )
        interceptCommands { request, previous ->
            when (request.requestUrl?.encodedPath) {
                "/api/host/sites/fixture/url" -> {
                    assertEquals("fixture.okou.app", request.requestUrl?.queryParameter("hostname"))
                    val siteId = if (reassigned.get()) fixture.slides.id else fixture.site.id
                    jsonResponse(
                        """{"siteId":"$siteId","publicSlug":"fixture","url":"https://fixture.okou.app/","isActive":true,"effectiveUrl":"$siteAddress"}""",
                    )
                }
                "/api/artifacts/${fixture.site.id}/visibility" ->
                    if (request.method == "GET") sitePolicy("public", "viewer")
                    else {
                        assertEquals("PATCH", request.method)
                        writes += request.body.readUtf8()
                        when (writes.size) {
                            1 ->
                                MockResponse().setResponseCode(409).also {
                                    check(releaseRoleSave.await(15, TimeUnit.SECONDS))
                                }
                            2 -> sitePolicy("public", "editor")
                            else -> sitePolicy("private", "viewer")
                        }
                    }
                else -> previous(request)
            }
        }
        openWebsite(fixture)
        openShareLinkPanel()
        awaitText("${fixture.site.title} · Current version")
        text("${fixture.site.title} · Version 1").assertDoesNotExist()
        val current = "Current access · $ANYONE · Link role · Viewer"
        awaitText(current)
        assertSharedLink(siteAddress)
        openMenu("Manage access")
        awaitText(current)
        val editor = text("Editor")
        try {
            editor.pick()
            saveAndAwait("Saving…")
            editor.assertIsSelected().assertIsNotEnabled()
            text(INVITED).assertIsNotEnabled()
            text(current).assertExists()
        } finally {
            releaseRoleSave.countDown()
        }
        awaitText("Couldn’t confirm access.")
        editor.assertIsSelected()
        text(current).assertDoesNotExist()
        text("Last confirmed access · $ANYONE · Link role · Viewer").assertExists()
        text("Save").assertIsEnabled()
        saveAndAwait("Current access · $ANYONE · Link role · Editor")
        pick(INVITED)
        saveAndAwait("Current access · $INVITED")
        val edit = patch("public", "public", "editor")
        assertEquals(listOf(edit, edit, patch("private", "public")), writes.map(::parse))
        desc("Back").performClick()
        reassigned.set(true)
        openShareLinkPanel()
        awaitText("Couldn’t check link access.")
        assertMissing(siteAddress, "Try again")
        assertNull(shadowOf(compose.activity).nextStartedActivity)

        reassigned.set(false)
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        awaitText(siteAddress)
    }

    @Test
    fun legacyDeploymentLinkReadsUnifiedVisibilityEndpoint() {
        val deploymentId = "22222222-2222-4222-8222-222222222222"
        val legacyPath = "/artifacts/legacy0001.html"
        val legacyOwnerUrl = "https://app.okou.ai$legacyPath"
        val legacyPreviewUrl = "https://legacy-preview.okou.app/index.html"
        val legacySharedUrl = "https://legacy-share.okou.app/"
        app.fixture.historyReply = "Legacy site ready.\n\n[Legacy deck]($legacyPath)"
        val fixture = installFixture()
        interceptCommands { request, previous ->
            when (request.requestUrl?.encodedPath.orEmpty()) {
                "/api/artifact-references/legacy0001.html" ->
                    jsonResponse(
                        """{"url":"$legacyPreviewUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$legacyPreviewUrl","downloadAllowed":false,"filename":"index.html","contentType":"text/html","target":{"kind":"html","id":"$deploymentId"}}""",
                    )
                "/api/artifacts/$deploymentId/visibility" ->
                    policy(
                        deploymentId,
                        "public",
                        null,
                        "hosted-site",
                        legacyOwnerUrl,
                        legacySharedUrl,
                        version = 2,
                    )
                else -> previous(request)
            }
        }
        app.responseGate.countDown()
        clickAfter(fixture.sourceTitle)
        clickAfter("Legacy deck")
        openShareLinkPanel()
        awaitText("index.html · Version 2")
        awaitText("Current access · $ANYONE")
        assertSharedLink(legacySharedUrl)
        desc("More actions").performClick()
        awaitText("Copy link")
        text("Manage access").assertDoesNotExist()
    }

    @Test
    fun reopeningMenuAndPreviewShowsConfirmedActionsWithoutLoadingWhileRevalidating() {
        val fixture = installFixture()
        val reads = AtomicInteger()
        val releaseSecond = CountDownLatch(1)
        val releaseThird = CountDownLatch(1)
        interceptVisibility(fixture.checklist.id) { request ->
            assertEquals("GET", request.method)
            when (reads.incrementAndGet()) {
                1 -> policy(fixture.checklist.id, "private")
                2 ->
                    policy(fixture.checklist.id, "public").also {
                        check(releaseSecond.await(15, TimeUnit.SECONDS))
                    }
                else ->
                    MockResponse().setResponseCode(404).also {
                        check(releaseThird.await(15, TimeUnit.SECONDS))
                    }
            }
        }
        try {
            openArtifact(fixture, fixture.checklist.title)
            fixture.checklistBody.lines().forEach { awaitText(it.substringAfter(". ")) }
            compose.waitUntil(5_000) { reads.get() == 1 }
            compose.waitForIdle()
            fun assertConfirmedMenu(action: String) {
                text(action).assertIsDisplayed()
                text("Checking access…").assertDoesNotExist()
            }
            // First menu open reuses the prefetched access without a duplicate read.
            desc("More actions").performClick()
            awaitText("Copy link")
            assertConfirmedMenu("Manage access")
            assertEquals(1, reads.get())
            closeArtifactActions()
            // Reopening the menu keeps confirmed actions usable while revalidating in the
            // background.
            desc("More actions").performClick()
            compose.waitUntil(5_000) { reads.get() == 2 }
            assertConfirmedMenu("Copy link")
            releaseSecond.countDown()
            awaitText("Share link")
            closeArtifactActions()
            // Leaving and reopening the preview keeps confirmed access while revalidating.
            desc("Back to artifacts").performClick()
            clickAfter(fixture.checklist.title)
            compose.waitUntil(5_000) { reads.get() == 3 }
            desc("More actions").performClick()
            assertConfirmedMenu("Share link")
            // Background revocation clears stale actions immediately.
            releaseThird.countDown()
            awaitText("Link access is unavailable.")
            assertMissing("Copy link", "Share link")
        } finally {
            releaseSecond.countDown()
            releaseThird.countDown()
        }
    }

    private fun text(label: String) = compose.onNodeWithText(label)

    private fun desc(label: String) = compose.onNodeWithContentDescription(label)

    private fun clickAfter(label: String) {
        awaitText(label)
        text(label).performClick()
    }

    private fun option(title: String, subtitle: String) =
        compose.onNode(hasText(title) and hasText(subtitle))

    private fun SemanticsNodeInteraction.pick() = performScrollTo().performClick()

    private fun pick(label: String) = text(label).pick()

    private fun assertMissing(vararg labels: String) = labels.forEach {
        text(it).assertDoesNotExist()
    }

    private fun installFixture(imageDownloadAllowed: Boolean? = null) =
        ArtifactApiFixture(app.fixture, imageDownloadAllowed = imageDownloadAllowed).apply {
            install()
        }

    private fun interceptCommands(
        handler: (RecordedRequest, (RecordedRequest) -> MockResponse?) -> MockResponse?,
    ) {
        val previous = app.fixture.commandResponse
        app.fixture.commandResponse = { request -> handler(request, previous) }
    }

    private fun interceptVisibility(id: String, handler: (RecordedRequest) -> MockResponse) =
        interceptCommands { request, previous ->
            if (request.path == "/api/artifacts/$id/visibility") handler(request)
            else previous(request)
        }

    private fun openMenu(action: String, awaitButton: Boolean = false) {
        if (awaitButton)
            compose.waitUntilExactlyOneExists(hasContentDescription("More actions"), 10_000)
        desc("More actions").performClick()
        clickAfter(action)
    }

    private fun openShareLinkPanel() {
        awaitFileAction("Share link")
        text("Share link").performClick()
    }

    private fun saveAndAwait(expected: String) {
        text("Save").performClick()
        awaitText(expected)
    }

    private fun assertSaveReportsRestricted() {
        saveAndAwait("Access changed. Review the current settings.")
        text("Current access · $INVITED").assertExists()
        text("Save").assertIsNotEnabled()
    }

    private fun openArtifact(fixture: ArtifactApiFixture, title: String) {
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        clickAfter(title)
    }

    private fun openAccess(
        fixture: ArtifactApiFixture,
        current: String = "Current access · $INVITED",
    ) {
        openArtifact(fixture, fixture.checklist.title)
        openMenu("Manage access", awaitButton = true)
        awaitText(current)
    }

    private fun grantApi32ReceiverPermission() {
        if (Build.VERSION.SDK_INT == 32) {
            // Robolectric does not grant Core's manifest-declared receiver permission on API 32.
            shadowOf(app)
                .grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        }
    }

    private fun testClipboard() = compose.runOnIdle {
        checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java))
    }

    private fun clipboardText(clipboard: ClipboardManager) = compose.runOnIdle {
        clipboard.primaryClip?.getItemAt(0)?.text?.toString()
    }

    private fun assertSharedLink(url: String) {
        awaitText(url)
        compose
            .onNode(
                hasText("Share link") and
                    hasAnyAncestor(hasTestTag("artifact_share_link_panel")) and
                    hasClickAction(),
            )
            .performClick()
        val chooser = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send =
            checkNotNull(
                IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java),
            )
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("text/plain", send.type)
        assertNull(send.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        assertEquals(url, send.getStringExtra(Intent.EXTRA_TEXT))
    }

    private fun policy(
        id: String,
        audience: String = "private",
        role: String? = null,
        kind: String = "file",
        ownerUrl: String = ownerLink,
        sharedUrl: String = sharedLink,
        orgId: String = "org",
        version: Int? = null,
    ): MockResponse {
        val url = if (audience != "private") "\"$sharedUrl\"" else "null"
        val grant = role?.let { ""","audienceRole":"$it"""" }.orEmpty()
        val dep = version?.let { ""","deploymentVersion":$it""" }.orEmpty()
        return jsonResponse(
            """{"artifactId":"$id","kind":"$kind","visibility":"$audience"$grant,"ownerUrl":"$ownerUrl","shareUrl":$url,"shortUrl":$url$dep,"organization":{"id":"$orgId","name":"Launch team"}}""",
        )
    }

    private fun patch(visibility: String, expected: String? = null, role: String? = null) =
        parse(
            """{"visibility":"$visibility"${expected?.let { ""","expectedVisibility":"$it"""" }.orEmpty()}${role?.let { ""","audienceRole":"$it"""" }.orEmpty()}}""",
        )

    private fun parse(body: String) = Json.parseToJsonElement(body)

    private companion object {
        const val ownerLink = "https://app.okou.ai/artifacts/ownerlink1"
        const val sharedLink = "https://app.okou.ai/artifacts/sharedlnk1"
        const val INVITED = "Invited people"
        const val MEMBERS = "Workspace members and invited people"
        const val ANYONE = "Anyone with the link"
    }
}
