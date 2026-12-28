package ai.okou.android

import android.content.ClipboardManager
import androidx.compose.ui.test.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals

internal const val PRIVATE_LINK_CONFIRMATION =
    "Link copied. Only you and invited people can open it."
private const val OWNER_LINK = "https://app.okou.ai/artifacts/ownerlink1"
internal const val SHARED_LINK = "https://app.okou.ai/artifacts/sharedlnk1"

internal fun ArtifactCatalogRootTestFixture.interceptArtifactVisibility(
    id: String,
    handler: (RecordedRequest) -> MockResponse,
) = interceptCommands { request, previous ->
    if (request.path == "/api/artifacts/$id/visibility") handler(request) else previous(request)
}

internal fun ArtifactCatalogRootTestFixture.openArtifactMenu(
    action: String,
    awaitButton: Boolean = false,
) {
    if (awaitButton) waitDesc("More actions")
    desc("More actions").performClick()
    clickAfter(action)
}

internal fun ArtifactCatalogRootTestFixture.installPreviewOnlyImage() =
    ArtifactApiFixture(app.fixture, imageDownloadAllowed = false).apply { install() }

internal fun ArtifactCatalogRootTestFixture.copyPreviewOnlyImageLink() {
    waitDesc("Image actions")
    assertMissing(text("Preview only"), desc("Share image"))
    desc("Image actions").clickAndExpect { awaitText("Copy link") }
    assertMissing("Open with", "Save image", "Share link")
    text("Copy link").performClick()
    val clipboard = testClipboard()
    compose.waitUntil(5_000) { clipboard.primaryClip != null }
    assertEquals(OWNER_LINK, clipboardText(clipboard))
}

internal fun ArtifactCatalogRootTestFixture.testClipboard() = onIdle {
    compose.activity.clipboardManager()
}

internal fun ArtifactCatalogRootTestFixture.clipboardText(clipboard: ClipboardManager) = onIdle {
    clipboard.primaryClip?.getItemAt(0)?.text?.toString()
}

internal fun artifactPolicy(
    id: String,
    audience: String = "private",
    role: String? = null,
    kind: String = "file",
    ownerUrl: String = OWNER_LINK,
    sharedUrl: String = SHARED_LINK,
    orgId: String = "org",
    version: Int? = null,
): MockResponse {
    val url = if (audience != "private") "\"$sharedUrl\"" else "null"
    val grant = role?.let { ""","audienceRole":"$it"""" }.orEmpty()
    val dep = version?.let { ""","deploymentVersion":$it""" }.orEmpty()
    return """{"artifactId":"$id","kind":"$kind","visibility":"$audience"$grant,"ownerUrl":"$ownerUrl","shareUrl":$url,"shortUrl":$url$dep,"organization":{"id":"$orgId","name":"Launch team"}}"""
        .toJsonResponse()
}
