package ai.okou.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import androidx.compose.ui.input.key.Key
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
        val fixture = ArtifactApiFixture(app.fixture, imageDownloadAllowed = false)
        fixture.install()
        val previous = app.fixture.commandResponse
        val reads = CopyOnWriteArrayList<String>()
        val releaseChecklist = CountDownLatch(1)
        app.fixture.commandResponse = { request ->
            val path = request.path.orEmpty()
            val match = Regex("^/api/artifacts/([^/]+)/visibility$").matchEntire(path)
            if (match != null) {
                assertEquals("GET", request.method)
                val id = match.groupValues[1]
                reads += id
                if (id == fixture.checklist.id) check(releaseChecklist.await(15, TimeUnit.SECONDS))
                policy(id)
            } else previous(request)
        }

        openArtifact(fixture, fixture.checklist.title)
        awaitText(fixture.checklistBody, partial = true)
        try {
            compose.waitUntil(5_000) { reads == listOf(fixture.checklist.id) }
            compose.onNodeWithContentDescription("More actions").performClick()
            awaitText("Checking access…")
            assertEquals(listOf(fixture.checklist.id), reads)
            compose.onNodeWithTag("workspace_popup").performKeyInput { pressKey(Key.Escape) }
            compose.onNodeWithContentDescription("Back to artifacts").performClick()
            awaitText(fixture.image.title)
            compose.onNodeWithText(fixture.image.title).performClick()
            compose.waitUntilExactlyOneExists(
                androidx.compose.ui.test.hasContentDescription("Image actions"),
                10_000,
            )
            awaitText("Preview only")
            compose.onNodeWithContentDescription("Image actions").performClick()
            awaitText("Copy link")
            compose.onNodeWithText("Save image").assertDoesNotExist()
            compose.onNodeWithText("Share link").assertDoesNotExist()
            compose.onNodeWithText("Copy link").performClick()
            val clipboard =
                checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java))
            compose.waitUntil(5_000) { clipboard.primaryClip != null }
            assertEquals(ownerLink, clipboard.primaryClip?.getItemAt(0)?.text?.toString())

            val confirmation = "Link copied. Only you and invited people can open it."
            if (Build.VERSION.SDK_INT == 32) {
                compose.waitUntilExactlyOneExists(hasText(confirmation), 5_000)
                val notice = compose.onNodeWithText("Preview only").getUnclippedBoundsInRoot()
                val feedback =
                    compose.onNodeWithTag("artifact_action_feedback").getUnclippedBoundsInRoot()
                assertTrue(
                    "Image status must remain above the Snackbar",
                    notice.bottom < feedback.top,
                )
            } else {
                compose.onNodeWithText(confirmation).assertDoesNotExist()
            }
        } finally {
            releaseChecklist.countDown()
        }

        assertEquals(
            listOf(fixture.checklist.id, fixture.image.id),
            reads,
        )
        assertNull(shadowOf(compose.activity).nextStartedActivity)
    }

    @Test
    @Config(sdk = [32, 35], shadows = [ConversationClipboardShadow::class])
    fun overflowCopyFailurePreemptsConfirmationAndCanBeRetried() {
        grantApi32ReceiverPermission()
        val fixture = ArtifactApiFixture(app.fixture).apply { install() }
        val previous = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.path == "/api/artifacts/${fixture.checklist.id}/visibility") {
                policy(fixture.checklist.id, "public")
            } else previous(request)
        }
        openArtifact(fixture, fixture.checklist.title)
        val clipboard = testClipboard()
        val shadow = Shadow.extract<ConversationClipboardShadow>(clipboard)
        val confirmation = compose.onNodeWithText("Link copied")
        val error =
            compose.onNode(
                hasText("Couldn’t copy link.") and
                    hasAnyAncestor(hasTestTag("artifact_action_feedback")),
            )

        copyFromOverflow()
        assertEquals(sharedLink, clipboardText(clipboard))
        if (Build.VERSION.SDK_INT == 32) confirmation.assertIsDisplayed()
        else confirmation.assertDoesNotExist()

        compose.runOnIdle {
            clipboard.setPrimaryClip(ClipData.newPlainText(null, "previous"))
            shadow.rejection = CancellationException("Copy cancelled")
        }
        copyFromOverflow()
        error.assertDoesNotExist()
        if (Build.VERSION.SDK_INT == 32) confirmation.assertIsDisplayed()
        assertEquals("previous", clipboardText(clipboard))

        compose.runOnIdle { shadow.rejection = SecurityException("Clipboard write rejected") }
        copyFromOverflow()
        error.assertIsDisplayed()
        confirmation.assertDoesNotExist()
        assertEquals("previous", clipboardText(clipboard))
        compose.mainClock.advanceTimeBy(5_500)
        error.assertDoesNotExist()
        confirmation.assertDoesNotExist()

        compose.runOnIdle { shadow.rejection = null }
        copyFromOverflow()
        assertEquals(sharedLink, clipboardText(clipboard))
        if (Build.VERSION.SDK_INT == 32) confirmation.assertIsDisplayed()
        else confirmation.assertDoesNotExist()
    }

    @Test
    fun savesTheDraftOnlyAfterTheServerConfirmsItsAudienceAndAddress() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val previous = app.fixture.commandResponse
        val writes = CopyOnWriteArrayList<String>()
        val respond = CountDownLatch(1)
        val saved = AtomicBoolean()
        app.fixture.commandResponse = { request ->
            if (request.path == "/api/artifacts/${fixture.checklist.id}/visibility") {
                if (request.method == "GET") {
                    policy(
                        fixture.checklist.id,
                        if (saved.get()) "organization" else "private",
                    )
                } else {
                    assertEquals("PATCH", request.method)
                    writes += request.body.readUtf8()
                    check(respond.await(15, TimeUnit.SECONDS))
                    saved.set(true)
                    policy(fixture.checklist.id, "organization")
                }
            } else {
                previous(request)
            }
        }

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            openAccess(fixture)
            val save = compose.onNodeWithText("Save").assertIsNotEnabled()
            val idleBounds = save.getUnclippedBoundsInRoot()
            val invited = compose.onNodeWithText("Invited people")
            val workspace = compose.onNodeWithText("Workspace members and invited people")
            compose
                .onNode(
                    hasText("Invited people") and
                        hasText("Only you and invited people can open this link."),
                )
                .assertIsDisplayed()
            compose
                .onNode(
                    hasText("Workspace members and invited people") and
                        hasText(
                            "Members of Launch team and invited people can open this link. The previous workspace role may allow editing.",
                        ),
                )
                .assertIsDisplayed()
            compose
                .onNode(
                    hasText("Anyone with the link") and
                        hasText("Anyone with this link can open it."),
                )
                .assertIsDisplayed()
            invited.assertIsSelected().assertIsFocused().performKeyInput {
                pressKey(Key.DirectionDown)
            }
            workspace.assertIsFocused().assertIsNotSelected().performKeyInput {
                pressKey(Key.Enter)
            }
            workspace.assertIsSelected()
            compose.onNodeWithText("Workspace role").assertDoesNotExist()
            invited.assertIsNotSelected()
            compose.onNodeWithText("Current access · Invited people").assertIsDisplayed()
            assertEquals(emptyList<String>(), writes)
            save.performClick()
            awaitText("Saving…")
            val saving = compose.onNodeWithText("Saving…").assertIsNotEnabled()
            saving.assertWidthIsEqualTo(idleBounds.width).assertHeightIsEqualTo(idleBounds.height)
            compose.onNodeWithText("Current access · Invited people").assertIsDisplayed()
        } finally {
            respond.countDown()
            instrumentation.resetInTouchMode()
        }
        val current = "Current access · Workspace members and invited people · Launch team"
        awaitText(current)
        assertEquals(
            parse("""{"visibility":"organization"}"""),
            parse(writes.single()),
        )
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("More actions").performClick()
        awaitText("Share link")
        compose.onNodeWithText("Share link").performClick()
        awaitText(current)
        awaitText(sharedLink)
        shareFromPanel()
        // A recipient URL is a text payload, distinct from the original export.
        assertEquals(sharedLink, takeSharedText())
    }

    @Test
    fun restoringWorkspaceAccessRequiresAnExplicitRoleAndExplainsIndividualEditorGrants() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val id = fixture.checklist.id
        val previous = app.fixture.commandResponse
        val writes = CopyOnWriteArrayList<String>()
        app.fixture.commandResponse = { request ->
            // An individual editor grant is independent of this file's audience.
            // Only the owner visibility resource participates in these transitions.
            if (request.path == "/api/artifacts/$id/visibility") {
                if (request.method == "GET") policy(id, "organization", "editor")
                else {
                    writes += request.body.readUtf8()
                    when (writes.size) {
                        1 -> policy(id, "private", "viewer")
                        2 -> policy(id, "organization", "viewer")
                        else -> error("Unexpected write")
                    }
                }
            } else previous(request)
        }
        val members = "Workspace members and invited people"
        val summary = "Current access · $members · Launch team · Workspace role"
        openAccess(fixture, "$summary · Editor")
        val save = compose.onNodeWithText("Save")
        val viewer = compose.onNodeWithText("Viewer")
        val editor = compose.onNodeWithText("Editor")
        editor.assertIsSelected()
        viewer.performScrollTo().performClick()
        save.assertIsEnabled()
        compose.onNodeWithText("Invited people").performScrollTo().performClick()
        viewer.assertDoesNotExist()
        save.performClick()
        awaitText("Current access · Invited people")
        compose.onNodeWithText("Invited people").assertIsSelected()
        compose.onNodeWithText(members).performScrollTo().performClick()
        save.assertIsNotEnabled()
        editor.assertIsNotSelected()
        compose
            .onNode(hasText("Viewer") and hasText("Members can view. Invited editors can edit."))
            .assertIsNotSelected()
            .performScrollTo()
            .performClick()
        save.performClick()
        awaitText("$summary · Viewer")
        viewer.assertIsSelected()
        save.assertIsNotEnabled()
        assertEquals(
            listOf(
                parse("""{"visibility":"private","expectedVisibility":"organization"}"""),
                parse(
                    """{"visibility":"organization","expectedVisibility":"private","audienceRole":"viewer"}""",
                ),
            ),
            writes.map(::parse),
        )
    }

    @Test
    fun publicAccessStartsWithViewingAndDoesNotReopenARestrictedFileOnRoleChange() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val id = fixture.checklist.id
        val previous = app.fixture.commandResponse
        val writes = CopyOnWriteArrayList<String>()
        val restricted = AtomicBoolean()
        app.fixture.commandResponse = { request ->
            if (request.path == "/api/artifacts/$id/visibility") {
                if (request.method == "PATCH") writes += request.body.readUtf8()
                when {
                    restricted.get() -> policy(id, "private", "viewer")
                    writes.isEmpty() -> policy(id, "organization", "editor")
                    writes.size == 1 -> policy(id, "public", "viewer")
                    else -> policy(id, "public", "editor")
                }
            } else previous(request)
        }
        val members = "Workspace members and invited people"
        openAccess(fixture, "Current access · $members · Launch team · Workspace role · Editor")
        val save = compose.onNodeWithText("Save")
        val editor = compose.onNodeWithText("Editor")
        compose.onNodeWithText("Viewer").performScrollTo().performClick()
        val anyone = compose.onNodeWithText("Anyone with the link")
        compose
            .onNode(
                hasText("Anyone with the link") and
                    hasText(
                        "The link starts as view-only, even for invited editors. Save before choosing Editor.",
                    ),
            )
            .performScrollTo()
            .performClick()
        editor.assertDoesNotExist()
        compose.onNodeWithText(members).performScrollTo().performClick()
        editor.assertIsSelected()
        save.assertIsNotEnabled()
        anyone.performScrollTo().performClick()
        save.performClick()
        val summary = "Current access · Anyone with the link · Link role"
        awaitText("$summary · Viewer")
        compose
            .onNode(hasText("Viewer") and hasText("View only, even for invited editors."))
            .assertIsSelected()
        compose
            .onNode(
                hasText("Invited people") and
                    hasText(
                        "Only you and invited people can open this link. Invited editors can edit again.",
                    ),
            )
            .performScrollTo()
            .performClick()
        save.assertIsEnabled()
        compose.onNodeWithText(members).performScrollTo().performClick()
        save.assertIsNotEnabled()
        compose
            .onNode(hasText("Viewer") and hasText("Members can view. Invited editors can edit."))
            .assertIsNotSelected()
        anyone.performScrollTo().performClick()
        save.assertIsNotEnabled()
        editor.assertIsNotSelected().performScrollTo().performClick()
        save.assertIsEnabled().performClick()
        awaitText("$summary · Editor")
        compose
            .onNode(
                hasText("Invited people") and
                    hasText("Only you and invited people can open this link."),
            )
            .assertExists()
        restricted.set(true)
        compose.onNodeWithText("Viewer").performScrollTo().performClick()
        save.performClick()
        awaitText("Access changed. Review the current settings.")
        compose.onNodeWithText("Current access · Invited people").assertExists()
        save.assertIsNotEnabled()
        assertEquals(
            listOf(
                parse(
                    """{"visibility":"public","expectedVisibility":"organization","audienceRole":"viewer"}""",
                ),
                parse(
                    """{"visibility":"public","expectedVisibility":"public","audienceRole":"editor"}""",
                ),
            ),
            writes.map(::parse),
        )
    }

    @Test
    fun roleRetryDoesNotRestoreWorkspaceAccessRestrictedAfterRateLimiting() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val id = fixture.checklist.id
        val previous = app.fixture.commandResponse
        val writes = CopyOnWriteArrayList<String>()
        val failNextRead = AtomicBoolean()
        app.fixture.commandResponse = { request ->
            when {
                request.path != "/api/artifacts/$id/visibility" -> previous(request)
                request.method == "PATCH" -> {
                    writes += request.body.readUtf8()
                    // Another client restricts the file before the retry.
                    MockResponse().setResponseCode(429).setHeader("Retry-After", "0")
                }
                writes.isNotEmpty() -> policy(id, "private", "viewer")
                failNextRead.getAndSet(false) ->
                    MockResponse().setResponseCode(502).setHeader("Retry-After", "0")
                else -> policy(id, "organization", "viewer")
            }
        }
        openAccess(
            fixture,
            "Current access · Workspace members and invited people · Launch team · Workspace role · Viewer",
        )
        compose.onNodeWithText("Editor").performScrollTo().performClick()
        failNextRead.set(true)
        compose.onNodeWithText("Save").performClick()
        awaitText("Access changed. Review the current settings.")
        compose.onNodeWithText("Current access · Invited people").assertExists()
        compose.onNodeWithText("Save").assertIsNotEnabled()
        assertEquals(
            parse(
                """{"visibility":"organization","expectedVisibility":"organization","audienceRole":"editor"}""",
            ),
            parse(writes.single()),
        )
    }

    @Test
    fun unknownAccessSaveKeepsTheDraftAndReenablesSave() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val previous = app.fixture.commandResponse
        val calls = CopyOnWriteArrayList<String>()
        app.fixture.commandResponse = { request ->
            if (request.path == "/api/artifacts/${fixture.checklist.id}/visibility") {
                if (request.method == "GET") {
                    calls += "read"
                    policy(fixture.checklist.id, if ("write" in calls) "public" else "private")
                } else {
                    calls += "write"
                    MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                }
            } else {
                previous(request)
            }
        }
        openAccess(fixture)
        compose.onNodeWithText("Anyone with the link").performClick()
        compose.onNodeWithText("Save").performClick()
        awaitText("Couldn’t confirm access.")
        compose.onNodeWithText("Current access · Invited people").assertDoesNotExist()
        compose.onNodeWithText("Last confirmed access · Invited people").assertIsDisplayed()
        compose.onNodeWithText("Anyone with the link").assertIsSelected()
        compose.onNodeWithText("Save").assertIsEnabled()
        compose.onNodeWithText("Invited people").performScrollTo().performClick()
        compose.onNodeWithText("Last confirmed access · Invited people").assertExists()
        compose.onNodeWithText("Save").assertIsEnabled()
        assertEquals(listOf("read", "write"), calls)

        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("More actions").performClick()
        awaitText("Share link")
        compose.onNodeWithText("Share link").performClick()
        awaitText("Current access · Anyone with the link")
        assertEquals(listOf("read", "write", "read"), calls)
    }

    @Test
    fun websiteSharesItsAddressAndKeepsTheDraftRoleOnFailure() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val previous = app.fixture.commandResponse
        val workspaceId = app.fixture.identity.workspaceId
        val writes = CopyOnWriteArrayList<String>()
        val reassigned = AtomicBoolean()
        val releaseRoleSave = CountDownLatch(1)
        val siteAddress = "https://launch.example.com/"
        app.fixture.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/org" -> error("Unexpected /api/org lookup")
                "/api/host/sites/fixture/url" -> {
                    assertEquals("fixture.okou.app", request.requestUrl?.queryParameter("hostname"))
                    val siteId = if (reassigned.get()) fixture.slides.id else fixture.site.id
                    jsonResponse(
                        """{"siteId":"$siteId","publicSlug":"fixture","url":"https://fixture.okou.app/","isActive":true,"effectiveUrl":"$siteAddress"}""",
                    )
                }
                "/api/artifacts/${fixture.site.id}/visibility" ->
                    if (request.method == "GET") {
                        jsonResponse(
                            """{"artifactId":"${fixture.site.id}","kind":"hosted-site","visibility":"public","audienceRole":"viewer","ownerUrl":"$siteAddress","shareUrl":"$siteAddress","shortUrl":"$siteAddress","organization":{"id":"$workspaceId","name":"Launch team"}}""",
                        )
                    } else {
                        assertEquals("PATCH", request.method)
                        writes += request.body.readUtf8()
                        when (writes.size) {
                            1 -> {
                                check(releaseRoleSave.await(15, TimeUnit.SECONDS))
                                MockResponse().setResponseCode(409)
                            }
                            2 ->
                                jsonResponse(
                                    """{"artifactId":"${fixture.site.id}","kind":"hosted-site","visibility":"public","audienceRole":"editor","ownerUrl":"$siteAddress","shareUrl":"$siteAddress","shortUrl":"$siteAddress","organization":{"id":"$workspaceId","name":"Launch team"}}""",
                                )
                            else ->
                                jsonResponse(
                                    """{"artifactId":"${fixture.site.id}","kind":"hosted-site","visibility":"private","audienceRole":"viewer","ownerUrl":"$siteAddress","shareUrl":null,"shortUrl":null,"organization":{"id":"$workspaceId","name":"Launch team"}}""",
                                )
                        }
                    }
                else -> previous(request)
            }
        }
        openWebsite(fixture)
        awaitFileAction("Share link")
        compose.onNodeWithText("Share link").performClick()
        awaitText("${fixture.site.title} · Current version")
        compose.onNodeWithText("${fixture.site.title} · Version 1").assertDoesNotExist()
        val current = "Current access · Anyone with the link · Link role · Viewer"
        awaitText(current)
        awaitText(siteAddress)
        shareFromPanel()
        assertEquals(siteAddress, takeSharedText())
        compose.onNodeWithContentDescription("More actions").performClick()
        awaitText("Manage access")
        compose.onNodeWithText("Manage access").performClick()
        awaitText(current)
        val editor = compose.onNodeWithText("Editor")
        try {
            editor.performScrollTo().performClick()
            compose.onNodeWithText("Save").performClick()
            awaitText("Saving…")
            editor.assertIsSelected().assertIsNotEnabled()
            compose.onNodeWithText("Invited people").assertIsNotEnabled()
            compose.onNodeWithText(current).assertExists()
        } finally {
            releaseRoleSave.countDown()
        }
        awaitText("Couldn’t confirm access.")
        editor.assertIsSelected()
        compose.onNodeWithText(current).assertDoesNotExist()
        compose
            .onNodeWithText("Last confirmed access · Anyone with the link · Link role · Viewer")
            .assertExists()
        compose.onNodeWithText("Save").assertIsEnabled().performClick()
        awaitText("Current access · Anyone with the link · Link role · Editor")
        compose.onNodeWithText("Invited people").performScrollTo().performClick()
        compose.onNodeWithText("Save").performClick()
        awaitText("Current access · Invited people")
        val edit =
            parse(
                """{"visibility":"public","expectedVisibility":"public","audienceRole":"editor"}""",
            )
        assertEquals(
            listOf(edit, edit, parse("""{"visibility":"private","expectedVisibility":"public"}""")),
            writes.map(::parse),
        )
        compose.onNodeWithContentDescription("Back").performClick()
        reassigned.set(true)
        awaitFileAction("Share link")
        compose.onNodeWithText("Share link").performClick()
        awaitText("Couldn’t check link access.")
        compose.onNodeWithText(siteAddress).assertDoesNotExist()
        compose.onNodeWithText("Try again").assertDoesNotExist()
        assertNull(shadowOf(compose.activity).nextStartedActivity)

        reassigned.set(false)
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        awaitText(siteAddress)
    }

    @Test
    fun legacyDeploymentLinkReadsUnifiedVisibilityEndpoint() {
        val fixture = ArtifactApiFixture(app.fixture)
        val deploymentId = "22222222-2222-4222-8222-222222222222"
        val legacyPath = "/artifacts/legacy0001.html"
        val legacyOwnerUrl = "https://app.okou.ai$legacyPath"
        val legacyPreviewUrl = "https://legacy-preview.okou.app/index.html"
        val legacySharedUrl = "https://legacy-share.okou.app/"
        app.fixture.historyReply = "Legacy site ready.\n\n[Legacy deck]($legacyPath)"
        fixture.install()
        val previous = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            when (request.requestUrl?.encodedPath.orEmpty()) {
                "/api/artifact-references/legacy0001.html" ->
                    jsonResponse(
                        """{"url":"$legacyPreviewUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$legacyPreviewUrl","downloadAllowed":false,"filename":"index.html","contentType":"text/html","target":{"kind":"html","id":"$deploymentId"}}""",
                    )
                "/api/artifacts/$deploymentId/visibility" ->
                    jsonResponse(
                        """{"artifactId":"$deploymentId","kind":"hosted-site","visibility":"public","ownerUrl":"$legacyOwnerUrl","shareUrl":"$legacySharedUrl","shortUrl":"$legacySharedUrl","deploymentVersion":2,"organization":{"id":"org","name":"Launch team"}}""",
                    )
                else -> previous(request)
            }
        }

        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        compose.onNodeWithText(fixture.sourceTitle).performClick()
        awaitText("Legacy deck")
        compose.onNodeWithText("Legacy deck").performClick()
        awaitFileAction("Share link")
        compose.onNodeWithText("Share link").performClick()
        awaitText("index.html · Version 2")
        awaitText("Current access · Anyone with the link")
        awaitText(legacySharedUrl)
        shareFromPanel()
        assertEquals(legacySharedUrl, takeSharedText())
        compose.onNodeWithContentDescription("More actions").performClick()
        awaitText("Copy link")
        compose.onNodeWithText("Manage access").assertDoesNotExist()
    }

    @Test
    fun reopeningMenuAndPreviewShowsConfirmedActionsWithoutLoadingWhileRevalidating() {
        val fixture = ArtifactApiFixture(app.fixture).apply { install() }
        val previous = app.fixture.commandResponse
        val reads = AtomicInteger()
        val releaseSecond = CountDownLatch(1)
        val releaseThird = CountDownLatch(1)
        app.fixture.commandResponse = { request ->
            if (request.path == "/api/artifacts/${fixture.checklist.id}/visibility") {
                assertEquals("GET", request.method)
                when (reads.incrementAndGet()) {
                    1 -> policy(fixture.checklist.id, "private")
                    2 -> {
                        check(releaseSecond.await(15, TimeUnit.SECONDS))
                        policy(fixture.checklist.id, "public")
                    }
                    else -> {
                        check(releaseThird.await(15, TimeUnit.SECONDS))
                        MockResponse().setResponseCode(404)
                    }
                }
            } else previous(request)
        }

        try {
            openArtifact(fixture, fixture.checklist.title)
            awaitText(fixture.checklistBody, partial = true)
            compose.waitUntil(5_000) { reads.get() == 1 }
            compose.waitForIdle()

            // First menu open reuses the prefetched access without a duplicate read.
            compose.onNodeWithContentDescription("More actions").performClick()
            awaitText("Copy link")
            compose.onNodeWithText("Manage access").assertIsDisplayed()
            compose.onNodeWithText("Checking access…").assertDoesNotExist()
            assertEquals(1, reads.get())
            compose.onNodeWithTag("workspace_popup").performKeyInput { pressKey(Key.Escape) }

            // Reopening the menu keeps confirmed actions usable while revalidating in the
            // background.
            compose.onNodeWithContentDescription("More actions").performClick()
            compose.waitUntil(5_000) { reads.get() == 2 }
            compose.onNodeWithText("Copy link").assertIsDisplayed()
            compose.onNodeWithText("Checking access…").assertDoesNotExist()
            releaseSecond.countDown()
            awaitText("Share link")
            compose.onNodeWithTag("workspace_popup").performKeyInput { pressKey(Key.Escape) }

            // Leaving and reopening the preview keeps confirmed access while revalidating.
            compose.onNodeWithContentDescription("Back to artifacts").performClick()
            awaitText(fixture.checklist.title)
            compose.onNodeWithText(fixture.checklist.title).performClick()
            compose.waitUntil(5_000) { reads.get() == 3 }
            compose.onNodeWithContentDescription("More actions").performClick()
            compose.onNodeWithText("Share link").assertIsDisplayed()
            compose.onNodeWithText("Checking access…").assertDoesNotExist()

            // Background revocation clears stale actions immediately.
            releaseThird.countDown()
            awaitText("Link access is unavailable.")
            compose.onNodeWithText("Copy link").assertDoesNotExist()
            compose.onNodeWithText("Share link").assertDoesNotExist()
        } finally {
            releaseSecond.countDown()
            releaseThird.countDown()
        }
    }

    private fun openArtifact(fixture: ArtifactApiFixture, title: String) {
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(title)
        compose.onNodeWithText(title).performClick()
    }

    private fun openAccess(
        fixture: ArtifactApiFixture,
        current: String = "Current access · Invited people",
    ) {
        openArtifact(fixture, fixture.checklist.title)
        compose.waitUntilExactlyOneExists(
            androidx.compose.ui.test.hasContentDescription("More actions"),
            10_000,
        )
        compose.onNodeWithContentDescription("More actions").performClick()
        awaitText("Manage access")
        compose.onNodeWithText("Manage access").performClick()
        awaitText(current)
    }

    private fun grantApi32ReceiverPermission() {
        if (Build.VERSION.SDK_INT == 32) {
            // Robolectric does not grant Core's manifest-declared receiver permission on API 32.
            shadowOf(app)
                .grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        }
    }

    private fun copyFromOverflow() {
        compose.waitUntilExactlyOneExists(hasContentDescription("More actions"), 10_000)
        compose.onNodeWithContentDescription("More actions").performClick()
        awaitText("Copy link")
        compose.onNodeWithText("Copy link").performClick()
    }

    private fun testClipboard() = compose.runOnIdle {
        checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java))
    }

    private fun clipboardText(clipboard: ClipboardManager) = compose.runOnIdle {
        clipboard.primaryClip?.getItemAt(0)?.text?.toString()
    }

    private fun shareFromPanel() {
        compose
            .onNode(
                hasText("Share link") and
                    hasAnyAncestor(hasTestTag("artifact_share_link_panel")) and
                    androidx.compose.ui.test.hasClickAction(),
            )
            .performClick()
    }

    private fun takeSharedText(): String? {
        val chooser = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send =
            checkNotNull(
                IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java),
            )
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("text/plain", send.type)
        assertNull(send.getParcelableExtra(Intent.EXTRA_STREAM, android.net.Uri::class.java))
        return send.getStringExtra(Intent.EXTRA_TEXT)
    }

    private fun policy(
        id: String,
        audience: String = "private",
        role: String? = null,
    ): MockResponse {
        val open = audience != "private"
        val url = if (open) "\"$sharedLink\"" else "null"
        val grant = role?.let { ""","audienceRole":"$it"""" }.orEmpty()
        return jsonResponse(
            """{"artifactId":"$id","kind":"file","visibility":"$audience"$grant,"ownerUrl":"$ownerLink","shareUrl":$url,"shortUrl":$url,"organization":{"id":"org","name":"Launch team"}}""",
        )
    }

    private fun parse(body: String) = Json.parseToJsonElement(body)

    private companion object {
        const val ownerLink = "https://app.okou.ai/artifacts/ownerlink1"
        const val sharedLink = "https://app.okou.ai/artifacts/sharedlnk1"
    }
}
