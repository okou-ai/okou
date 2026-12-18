package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ComposerApiFixture
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.jsonResponse
import ai.okou.android.preferences.languageTag
import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = TestOkouApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class AnimatedImageBadgeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private val animatedGif: ByteArray =
        Base64.decode(
            "R0lGODlhAQABAIAAAP8AAAAA/yH5BAAKAAAALAAAAAABAAEAAAICRAEAIfkEAAoAAAAsAAAAAAEAAQAAAgJMAQA7",
            Base64.DEFAULT,
        )
    private val staticGif: ByteArray =
        Base64.decode(
            "R0lGODlhAQABAIAAAP8AAAAA/yH5BAAKAAAALAAAAAABAAEAAAICRAEAOw==",
            Base64.DEFAULT,
        )
    private val animatedWebP: ByteArray =
        Base64.decode(
            "UklGRsAAAABXRUJQVlA4WAoAAAACAAAAAQAAAQAAQU5JTQYAAAD/////AABBTk1GSAAAAAAAAAAAAAEAAAEAAGQAAAJWUDggMAAAANABAJ0BKgIAAgACADQloAJ0ugH4AAOwAP7w6Pf/ILlhdcjX/yA/5Af8gP/48gAAAEFOTUZEAAAAAAAAAAAAAQAAAQAAZAAAAFZQOCAsAAAAlAEAnQEqAgACAAAANCWgAnS6AAOYAP75k2//kB//kB//kB//ID/iF3sgMAA=",
            Base64.DEFAULT,
        )

    private data class InlineSpecimen(
        val reference: String,
        val alt: String,
        val filename: String,
        val contentType: String,
        val bytes: ByteArray,
        val fileId: String,
    )

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun conversationInlineImagesShowGifAndAnimatedBadgesAndHideOnStaticImages() {
        val specimens =
            listOf(
                InlineSpecimen(
                    reference = "anim-gif.gif",
                    alt = "Animated GIF",
                    filename = "anim.gif",
                    contentType = "image/gif",
                    bytes = animatedGif,
                    fileId = "20000000-1000-4000-8000-000000000001",
                ),
                InlineSpecimen(
                    reference = "transcoded-gif.gif",
                    alt = "Transcoded GIF",
                    filename = "transcoded.gif",
                    contentType = "image/gif",
                    bytes = animatedWebP,
                    fileId = "20000000-1000-4000-8000-000000000002",
                ),
                InlineSpecimen(
                    reference = "anim-webp.webp",
                    alt = "Animated WebP",
                    filename = "sticker.webp",
                    contentType = "image/webp",
                    bytes = animatedWebP,
                    fileId = "20000000-1000-4000-8000-000000000003",
                ),
                InlineSpecimen(
                    reference = "static-gif.gif",
                    alt = "Static GIF",
                    filename = "still.gif",
                    contentType = "image/gif",
                    bytes = staticGif,
                    fileId = "20000000-1000-4000-8000-000000000004",
                ),
            )
        val byRef = specimens.associateBy { it.reference }

        ChatListApiFixture().use { api ->
            val previous = api.commandResponse
            api.commandResponse = { request ->
                val path = checkNotNull(request.requestUrl).encodedPath
                val name = path.substringAfterLast('/')
                val specimen = byRef[name]
                when {
                    path.startsWith("/api/artifact-references/") && specimen != null -> {
                        val original = api.server.url("/inline-orig/${specimen.reference}")
                        val thumb = api.server.url("/inline-thumb/${specimen.reference}")
                        jsonResponse(
                            """{"url":"$original","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$original","filename":"${specimen.filename}","contentType":"${specimen.contentType}","downloadAllowed":false,"target":{"kind":"file","id":"${specimen.fileId}"},"previewImageUrl":"$thumb"}""",
                        )
                    }
                    path.startsWith("/inline-thumb/") && specimen != null ->
                        MockResponse()
                            .setHeader("Content-Type", specimen.contentType)
                            .setBody(Buffer().write(specimen.bytes))
                    else -> previous(request)
                }
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            try {
                val images = InlineArtifactImages(api.service.artifacts, scope) { throw it }
                val artifacts =
                    ChatArtifactActions(
                        threadId = CHAT_PERSONAL,
                        open = { _, _ -> },
                        restoreKey = null,
                        restored = {},
                        images = images,
                    )
                val active = mutableStateOf(specimens.first())
                compose.setContent {
                    OkouTheme(dark = false) {
                        CompositionLocalProvider(LocalDestinationInteractive provides true) {
                            Box(Modifier.width(240.dp)) {
                                ConversationInlineImage(
                                    alt = active.value.alt,
                                    source = "/artifacts/${active.value.reference}",
                                    outerLink = null,
                                    focusKey = active.value.reference,
                                    artifacts = artifacts,
                                    links = null,
                                    find = null,
                                )
                            }
                        }
                    }
                }

                fun assertAnimated(specimen: InlineSpecimen, badgeText: String, stateDesc: String) {
                    compose.runOnIdle { active.value = specimen }
                    compose.waitUntilExactlyOneExists(
                        hasContentDescription(specimen.alt) and
                            SemanticsMatcher.expectValue(
                                SemanticsProperties.StateDescription,
                                stateDesc,
                            ),
                        5_000,
                    )
                    compose
                        .onNodeWithTag("inline_image_animated_badge", useUnmergedTree = true)
                        .assertIsDisplayed()
                    compose.onNodeWithText(badgeText, useUnmergedTree = true).assertIsDisplayed()
                    compose.onNodeWithText(badgeText).assertDoesNotExist()
                }

                assertAnimated(specimens[0], badgeText = "GIF", stateDesc = "Animated GIF")
                assertAnimated(specimens[1], badgeText = "GIF", stateDesc = "Animated GIF")
                assertAnimated(specimens[2], badgeText = "Animated", stateDesc = "Animated image")

                val staticSpecimen = specimens[3]
                compose.runOnIdle { active.value = staticSpecimen }
                compose.waitUntilExactlyOneExists(
                    hasContentDescription(staticSpecimen.alt) and
                        SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription),
                    5_000,
                )
                compose
                    .onAllNodesWithTag("inline_image_animated_badge", useUnmergedTree = true)
                    .assertCountEquals(0)
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun chatMessageAttachmentsShowLocalAnimatedBadgesAndMergeStateDescription() {
        val gifFile = File(temporary.root, "loop.gif").apply { writeBytes(animatedGif) }
        val webpFile = File(temporary.root, "dance.webp").apply { writeBytes(animatedWebP) }
        val staticFile = File(temporary.root, "still.gif").apply { writeBytes(staticGif) }

        val gifAttachment =
            ChatAttachmentReference(
                id = "att-gif",
                filename = "loop.gif",
                contentType = "image/gif",
                size = animatedGif.size.toLong(),
            )
        val webpAttachment =
            ChatAttachmentReference(
                id = "att-webp",
                filename = "dance.webp",
                contentType = "image/webp",
                size = animatedWebP.size.toLong(),
            )
        val staticAttachment =
            ChatAttachmentReference(
                id = "att-static",
                filename = "still.gif",
                contentType = "image/gif",
                size = staticGif.size.toLong(),
            )
        val actions =
            ChatArtifactActions(
                open = { _, _ -> },
                restoreKey = null,
                restored = {},
                threadId = CHAT_PERSONAL,
            )

        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    Box(Modifier.width(320.dp).padding(16.dp)) {
                        ChatMessageAttachments(
                            messageId = "msg-anim",
                            attachments = listOf(gifAttachment, webpAttachment, staticAttachment),
                            actions = actions,
                            localFiles =
                                mapOf(
                                    gifAttachment.id to gifFile,
                                    webpAttachment.id to webpFile,
                                    staticAttachment.id to staticFile,
                                ),
                        )
                    }
                }
            }
        }

        compose.waitUntilExactlyOneExists(
            hasContentDescription("loop.gif") and
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Animated GIF"),
            5_000,
        )
        compose.waitUntilExactlyOneExists(
            hasContentDescription("dance.webp") and
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    "Animated image",
                ),
            5_000,
        )
        compose
            .onAllNodesWithTag("chat_attachment_animated_badge", useUnmergedTree = true)
            .assertCountEquals(2)
        compose.onNodeWithText("GIF", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Animated", useUnmergedTree = true).assertIsDisplayed()
        compose
            .onNodeWithContentDescription("still.gif")
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun chatAttachmentImageShowsRemoteAnimatedBadgeAndMergesStateDescription() {
        val attachment =
            ChatAttachmentReference(
                id = "att-remote-webp",
                filename = "remote.webp",
                contentType = "image/webp",
                size = animatedWebP.size.toLong(),
            )

        ChatListApiFixture().use { api ->
            val previous = api.commandResponse
            api.commandResponse = { request ->
                val url = checkNotNull(request.requestUrl)
                when {
                    url.encodedPath == "/api/web/file-url" &&
                        url.queryParameter("file_id") == attachment.id -> {
                        val signed = api.server.url("/remote-files/remote.webp?X-Amz-Signature=s1")
                        jsonResponse(
                            """{"url":"$signed","downloadUrl":"$signed","previewImageUrl":null,"expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}""",
                        )
                    }
                    url.encodedPath == "/remote-files/remote.webp" ->
                        MockResponse()
                            .setHeader("Content-Type", "image/webp")
                            .setBody(Buffer().write(animatedWebP))
                    else -> previous(request)
                }
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            try {
                val images = InlineArtifactImages(api.service.artifacts, scope) { throw it }
                compose.setContent {
                    OkouTheme(dark = false) {
                        CompositionLocalProvider(LocalDestinationInteractive provides true) {
                            ChatAttachmentImage(
                                file = attachment,
                                images = images,
                                threadId = CHAT_PERSONAL,
                                localFile = null,
                                modifier = Modifier.size(180.dp),
                            )
                        }
                    }
                }

                compose.waitUntilExactlyOneExists(
                    hasContentDescription("remote.webp") and
                        SemanticsMatcher.expectValue(
                            SemanticsProperties.StateDescription,
                            "Animated image",
                        ),
                    5_000,
                )
                compose
                    .onNodeWithTag("chat_attachment_animated_badge", useUnmergedTree = true)
                    .assertIsDisplayed()
                compose.onNodeWithText("Animated", useUnmergedTree = true).assertIsDisplayed()
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun draftImageAttachmentShowsAnimatedBadgeOnlyAfterUploadCompletes() {
        val animatedDraft =
            DraftChatAttachment(
                key = "draft-anim-gif",
                filename = "party.gif",
                contentType = "image/gif",
                size = animatedGif.size.toLong(),
                staged = true,
            )
        val staticDraft =
            DraftChatAttachment(
                key = "draft-static-gif",
                filename = "still.gif",
                contentType = "image/gif",
                size = staticGif.size.toLong(),
                staged = true,
                reference =
                    ChatAttachmentReference(
                        id = "uploaded-static",
                        filename = "still.gif",
                        contentType = "image/gif",
                        size = staticGif.size.toLong(),
                    ),
            )
        val displayed = mutableStateOf(listOf(animatedDraft, staticDraft))

        ComposerApiFixture().use { fixture ->
            val journal = ComposerJournalStore(compose.activity, temporary.root)
            val viewModels = ViewModelStore()
            try {
                assertEquals(
                    ComposerCommit.Committed,
                    runBlocking {
                        journal
                            .persist(
                                fixture.identity,
                                ComposerJournal(
                                    format = CURRENT_COMPOSER_JOURNAL_FORMAT,
                                    drafts =
                                        mapOf(
                                            ServerDraftTarget().key to
                                                EditableComposerDraft(
                                                    attachments = displayed.value,
                                                ),
                                        ),
                                ),
                            )
                            .await()
                    },
                )
                val model =
                    ViewModelProvider.create(
                            viewModels,
                            viewModelFactory {
                                initializer {
                                    ChatComposerModel(
                                        fixture.service,
                                        journal,
                                        fixture.identity,
                                        { true },
                                        {},
                                        {},
                                    )
                                }
                            },
                        )[ChatComposerModel::class]
                model.attachmentFile(animatedDraft.key).apply {
                    parentFile?.mkdirs()
                    writeBytes(animatedGif)
                }
                model.attachmentFile(staticDraft.key).apply {
                    parentFile?.mkdirs()
                    writeBytes(staticGif)
                }

                compose.setContent {
                    OkouTheme(dark = false) {
                        CompositionLocalProvider(LocalDestinationInteractive provides true) {
                            ChatDraftAttachments(
                                model = model,
                                attachments = displayed.value,
                                progress = mapOf(animatedDraft.key to 45),
                                reselect = {},
                                openUploaded = {},
                                remoteImages = null,
                                threadId = CHAT_PERSONAL,
                                openLocalPreview = { error("Unexpected preview") },
                                restoreImage = null,
                                onImageFocusRestored = {},
                            )
                        }
                    }
                }

                compose.waitForIdle()
                compose
                    .onAllNodesWithTag("chat_draft_animated_badge", useUnmergedTree = true)
                    .assertCountEquals(0)

                val uploadedAnimated =
                    animatedDraft.copy(
                        reference =
                            ChatAttachmentReference(
                                id = "uploaded-anim",
                                filename = "party.gif",
                                contentType = "image/gif",
                                size = animatedGif.size.toLong(),
                            ),
                    )
                compose.runOnIdle { displayed.value = listOf(uploadedAnimated, staticDraft) }
                compose.waitUntil(5_000) {
                    compose
                        .onAllNodesWithTag("chat_draft_animated_badge", useUnmergedTree = true)
                        .fetchSemanticsNodes()
                        .size == 1
                }
                compose.onNodeWithText("GIF", useUnmergedTree = true).assertIsDisplayed()
            } finally {
                viewModels.clear()
                runBlocking { journal.close() }
            }
        }
    }

    @Test
    fun animatedImageCopyResolvesAcrossAllTwelveAndroidLocales() {
        fun resourcesFor(tag: String) =
            ApplicationProvider.getApplicationContext<Context>()
                .let { context ->
                    val configuration =
                        Configuration(context.resources.configuration).apply {
                            setLocales(LocaleList.forLanguageTags(tag))
                        }
                    context.createConfigurationContext(configuration).resources
                }

        val localizedExpected =
            mapOf(
                MediaR.string.artifact_image_animated_badge to "Animated",
                MediaR.string.artifact_image_gif_state to "Animated GIF",
                MediaR.string.artifact_image_animated_state to "Animated image",
            )
        val english = resourcesFor("en-US")
        assertEquals("GIF", english.getString(MediaR.string.artifact_image_gif_badge))
        for ((id, label) in localizedExpected) {
            assertEquals(label, english.getString(id))
        }

        for (locale in UserPreferencesLocale.entries) {
            if (locale == UserPreferencesLocale.EN_US) continue
            val tag = locale.languageTag()
            val localized = resourcesFor(tag)
            assertEquals("GIF", localized.getString(MediaR.string.artifact_image_gif_badge))
            for ((id, englishLabel) in localizedExpected) {
                val value = localized.getString(id)
                assertTrue(
                    "$tag ${english.getResourceEntryName(id)}: $value",
                    value.isNotBlank() && value != englishLabel,
                )
            }
        }
    }
}
