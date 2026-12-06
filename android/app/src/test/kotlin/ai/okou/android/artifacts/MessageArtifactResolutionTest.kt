package ai.okou.android.artifacts

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.TestOkouApplication
import androidx.lifecycle.ViewModelStore
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class MessageArtifactResolutionTest {
    @Test
    fun authenticatedWebFileResolvesAndSavesViaExistingFileUrlEndpoint() = runTest {
        ChatListApiFixture().use { api ->
            val payload = "quarterly-summary".toByteArray()
            val fileEndpoint = api.server.url("/downloads/report.txt").toString()
            val seenPaths = mutableListOf<String>()
            val imageEndpoint = api.server.url("/downloads/architecture-diagram.png").toString()
            api.commandResponse = { request ->
                val path = request.path.orEmpty()
                seenPaths += path
                when {
                    path == "/api/web/file-url?file_id=file-42" ->
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody(
                                """{"url":"$fileEndpoint","expiresAt":"2027-01-01T00:00:00.000Z","downloadUrl":"$fileEndpoint","publicUrl":null,"previewImageUrl":null}""",
                            )
                    path == "/api/web/file-url?file_id=file-bare-img" ->
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody(
                                """{"url":"$imageEndpoint?sig=1","expiresAt":"2027-01-01T00:00:00.000Z","downloadUrl":"$imageEndpoint","publicUrl":null,"previewImageUrl":null}""",
                            )
                    path == "/downloads/report.txt" ->
                        MockResponse().setBody(payload.decodeToString())
                    else -> null
                }
            }
            val link = "/api/web/file-url?file_id=file-42&filename=report.txt"
            val info = api.service.artifacts.info(link)
            assertEquals("report.txt", info.item.title)
            assertEquals(ArtifactKind.File, info.item.kind)
            assertTrue(info.resource is ArtifactResource.File)
            assertEquals(fileEndpoint, info.resolvedAccess?.url?.toString())
            val save = checkNotNull(info.resolvedAccess?.save)

            val output = ByteArrayOutputStream()
            api.service.artifacts.save(save) { output }
            assertArrayEquals(payload, output.toByteArray())

            val bareImageInfo =
                api.service.artifacts.info("/api/web/file-url?file_id=file-bare-img")
            assertEquals("architecture-diagram.png", bareImageInfo.item.title)
            assertEquals(ArtifactKind.Image, bareImageInfo.item.kind)
            assertEquals("image/png", bareImageInfo.resolvedAccess?.type)

            assertTrue(seenPaths.any { it == "/api/web/file-url?file_id=file-42" })
            assertTrue(seenPaths.none { it.startsWith("/api/artifact-references") })
            assertTrue(seenPaths.none { it.startsWith("/api/host/sites") })
        }
    }

    @Test
    fun publishedFileResolvesDirectlyWithoutArtifactDetailOrSitePreviewCalls() = runTest {
        ChatListApiFixture().use { api ->
            val seenPaths = mutableListOf<String>()
            api.commandResponse = { request ->
                seenPaths += request.path.orEmpty()
                null
            }
            val url = "https://a.okou.io/j0cekeay38.png"
            val info = api.service.artifacts.info(url)
            assertEquals("j0cekeay38.png", info.item.title)
            assertEquals(ArtifactKind.Image, info.item.kind)
            assertTrue(info.resource is ArtifactResource.File)
            assertEquals(url, info.resolvedAccess?.url?.toString())
            assertEquals("image/png", info.resolvedAccess?.type)
            assertNotNull(info.resolvedAccess?.save)
            assertTrue(seenPaths.isEmpty())
        }
    }

    @Test
    fun publishedSiteResolvesAsResolvedHtmlWithBrowserUrlAndStaticCover() = runTest {
        ChatListApiFixture().use { api ->
            val seenPaths = mutableListOf<String>()
            api.commandResponse = { request ->
                seenPaths += request.path.orEmpty()
                null
            }
            val welcome = "https://sproutpop-launch-deck-p9jk.okou.app/"
            val info = api.service.artifacts.info(welcome)
            assertEquals(ArtifactKind.Website, info.item.kind)
            assertTrue(info.resource is ArtifactResource.ResolvedHtml)
            assertEquals(welcome, info.browserUrl?.toString())
            assertNotNull(info.item.thumbnail)
            assertTrue(seenPaths.isEmpty())

            val presentationEmbed =
                "https://static.vm0.io/vm0/artifact-templates/presentation/920c6119-1833-4902-bda9-327af1bd8f7f/data-report-presentation.html"
            val embedInfo = api.service.artifacts.info(presentationEmbed)
            assertEquals(ArtifactKind.Website, embedInfo.item.kind)
            assertTrue(embedInfo.resource is ArtifactResource.ResolvedHtml)
            assertEquals(presentationEmbed, embedInfo.browserUrl?.toString())
            assertTrue(seenPaths.isEmpty())
        }
    }

    @Test
    fun hostedSiteContinuesToReturnSiteResourceForSitePreview() = runTest {
        ChatListApiFixture().use { api ->
            val url = "https://launch.okou.app/"
            val info = api.service.artifacts.info(url)
            assertEquals(ArtifactKind.Website, info.item.kind)
            assertEquals(
                ArtifactResource.Site(
                    okhttp3.HttpUrl.Builder().scheme("https").host("launch.okou.app").build(),
                ),
                info.resource,
            )
            assertNotNull(info.linkSource)
        }
    }

    @Test
    fun privateHostedSiteUsesSignedPreviewUrlForBrowserActionWhilePublicKeepsSiteUrl() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val signedPreview = "https://pv-signed-grant.okou.app/"
                api.commandResponse = { request ->
                    when (request.requestUrl?.encodedPath) {
                        "/api/host/sites/private-deck/preview" ->
                            MockResponse()
                                .setHeader("Content-Type", "application/json")
                                .setBody(
                                    """{"url":"$signedPreview","expiresAt":"2099-01-01T00:00:00.000Z","previewImageUrl":null}""",
                                )
                        "/api/host/sites/public-deck/preview" ->
                            MockResponse()
                                .setHeader("Content-Type", "application/json")
                                .setBody(
                                    """{"url":"https://public-deck.okou.app/","expiresAt":null,"previewImageUrl":null}""",
                                )
                        else -> null
                    }
                }
                val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                owners.put("catalog", model)
                model.setActive(true, showCatalog = false)

                model.select("https://private-deck.okou.app/")
                val resolvedPrivate =
                    model.state.first {
                        it.preview?.id == "https://private-deck.okou.app/" &&
                            it.preview.info?.browserUrl != null
                    }
                assertEquals(signedPreview, resolvedPrivate.preview?.info?.browserUrl?.toString())

                model.select("https://public-deck.okou.app/")
                val resolvedPublic =
                    model.state.first {
                        it.preview?.id == "https://public-deck.okou.app/" &&
                            it.preview.info?.browserUrl != null
                    }
                assertEquals(
                    "https://public-deck.okou.app/",
                    resolvedPublic.preview?.info?.browserUrl?.toString(),
                )
            }
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun missingPublishedFilePreviewClearsUnverifiedMetadataAndRevokesInlineImage() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                owners.put("catalog", model)
                model.setActive(true, showCatalog = false)
                val missingUrl = api.server.url("/artifacts/j0cekeay38.v1.md").toString()
                model.select(missingUrl)
                val failed =
                    model.state.first {
                        it.preview?.id == missingUrl &&
                            it.preview.problem == ArtifactProblem.Missing
                    }
                assertNull(failed.preview?.item)
                assertNull(failed.preview?.info)
                assertNull(failed.preview?.access)
                assertEquals(
                    setOf("$ExternalImagePreviewPrefix$missingUrl"),
                    model.inlineImages.unavailableSources(CHAT_PERSONAL),
                )
            }
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }
}
