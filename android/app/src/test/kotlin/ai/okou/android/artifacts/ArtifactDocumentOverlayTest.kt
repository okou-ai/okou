package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.ChatListApiFixture
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.chat.ConversationCodeTarget
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import okhttp3.mockwebserver.MockResponse
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
class ArtifactDocumentOverlayTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun documentVisit(id: String): ArtifactPreviewVisit =
        ArtifactPreviewVisit(
            null,
            listOf(
                ArtifactPreviewEntry(id, id, item = ArtifactItem(id, id, ArtifactKind.File, null)),
            ),
            0,
        )

    private fun withLoadedSummary(
        markdown: String = "~~~kotlin\n${(1..16).joinToString("\n") { "val item$it = $it" }}\n~~~",
        block: (ArtifactCatalogModel, ArtifactApiFixture) -> Unit,
    ) {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val previous = api.commandResponse
            api.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/artifact-bytes/summary") {
                    MockResponse().setBody(markdown)
                } else previous(request)
            }
            val model = compose.runOnIdle {
                ViewModelProvider(
                    compose.activity,
                    viewModelFactory {
                        initializer {
                            ArtifactCatalogModel(api.service.artifacts, sessionFailure = {})
                        }
                    },
                )[ArtifactCatalogModel::class.java]
            }
            compose.runOnIdle {
                model.setActive(true, showCatalog = false)
                model.select(fixture.summary.id)
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                (model.state.value.preview?.content as? ArtifactContent.Text)?.markdown != null
            }
            block(model, fixture)
        }
    }

    @Test
    fun replaceOverlayKeepsOriginalOpenerAndClosingRestoresFocus() {
        withLoadedSummary { model, fixture ->
            compose.runOnIdle {
                assertTrue(
                    model.openDocumentVisit(
                        fixture.summary.id,
                        "link:checklist",
                        documentVisit(fixture.checklist.id),
                    ),
                )
                val first = model.documentOverlay as ArtifactDocumentOverlay.Visit
                assertEquals(fixture.summary.id, first.openerArtifactId)
                assertEquals("link:checklist", first.openingFocus)
                assertEquals(fixture.checklist.id, first.visit.initialLink)

                assertTrue(
                    model.replaceDocumentOverlayVisit(
                        first,
                        documentVisit(fixture.site.id),
                        initiallyExpanded = true,
                    ),
                )
                val second = model.documentOverlay as ArtifactDocumentOverlay.Visit
                assertEquals(fixture.summary.id, second.openerArtifactId)
                assertEquals("link:checklist", second.openingFocus)
                assertEquals(fixture.site.id, second.visit.initialLink)
                assertTrue(second.initiallyExpanded)
                // Stale overlay handle cannot replace the current overlay.
                assertFalse(
                    model.replaceDocumentOverlayVisit(first, documentVisit(fixture.slides.id)),
                )

                model.closeDocumentOverlay(first)
                assertNotNull(model.documentOverlay)
                model.closeDocumentOverlay(second)
                assertNull(model.documentOverlay)
                assertEquals(fixture.summary.id, model.documentReturn?.artifactId)
                assertEquals("link:checklist", model.documentReturn?.openingFocus)
                assertFalse(model.documentReturn?.inOverlay == true)
            }
        }
    }

    @Test
    fun reconcileClearsOverlayAndReturnOnRevisionChangeButKeepsSameRevision() {
        withLoadedSummary { model, fixture ->
            compose.runOnIdle {
                val doc =
                    checkNotNull(
                        (model.state.value.preview?.content as? ArtifactContent.Text)?.markdown,
                    )
                val target = ConversationCodeTarget(fixture.summary.id, 0, "0")
                assertTrue(model.openDocumentFullCode(fixture.summary.id, target, 42))
                assertTrue(model.documentOverlay is ArtifactDocumentOverlay.FullCode)

                model.reconcileDocumentState(
                    artifactId = fixture.summary.id,
                    markdownRevision = doc.revision,
                    hasContent = true,
                    unavailable = false,
                )
                assertNotNull(model.documentOverlay)

                model.closeDocumentOverlay()
                assertNull(model.documentOverlay)
                val codeReturn = model.documentReturn
                assertNotNull(codeReturn?.codeVisit)
                assertEquals(42, codeReturn?.codeVisit?.previewOffsetPx)

                model.reconcileDocumentState(
                    artifactId = fixture.summary.id,
                    markdownRevision = doc.revision,
                    hasContent = true,
                    unavailable = false,
                )
                assertEquals(codeReturn, model.documentReturn)

                model.reconcileDocumentState(
                    artifactId = fixture.summary.id,
                    markdownRevision = "other-revision".encodeUtf8(),
                    hasContent = true,
                    unavailable = false,
                )
                assertNull(model.documentReturn)
            }
        }
    }

    @Test
    fun unavailableChatAndFocusReturnConsumeIndependentlyInEitherOrder() {
        withLoadedSummary { model, fixture ->
            compose.runOnIdle {
                val rev = "rev-1".encodeUtf8()
                assertFalse(model.reportDocumentChatUnavailable())

                assertTrue(model.openDocumentChat(fixture.summary.id, rev, "link:chat"))
                assertTrue(model.reportDocumentChatUnavailable())
                assertTrue(model.hasPendingDocumentReturn(fixture.summary.id, inOverlay = false))
                assertTrue(model.documentReturn?.chatUnavailable == true)

                // Consuming unavailable feedback first keeps focus return pending.
                model.consumeDocumentChatUnavailable(fixture.summary.id, inOverlay = false)
                assertFalse(model.documentReturn?.chatUnavailable == true)
                assertEquals("link:chat", model.documentReturn?.openingFocus)
                model.finishDocumentReturn(model.documentReturn)
                assertNull(model.documentReturn)

                // Finishing focus return first keeps unavailable feedback pending.
                assertTrue(model.openDocumentChat(fixture.summary.id, rev, "link:chat"))
                assertTrue(model.reportDocumentChatUnavailable())
                model.finishDocumentReturn(model.documentReturn)
                assertNull(model.documentReturn?.openingFocus)
                assertTrue(model.documentReturn?.chatUnavailable == true)
                model.consumeDocumentChatUnavailable(fixture.summary.id, inOverlay = false)
                assertNull(model.documentReturn)
            }
        }
    }

    @Test
    fun overlayChatReturnRespectsOverlayLifecycleAndDifferentArtifactSelect() {
        withLoadedSummary { model, fixture ->
            compose.runOnIdle {
                val rev = "rev-1".encodeUtf8()
                assertFalse(
                    model.openDocumentChat(
                        fixture.checklist.id,
                        rev,
                        "link:chat",
                        inOverlay = true,
                    ),
                )
                assertTrue(
                    model.openDocumentVisit(
                        fixture.summary.id,
                        "link:checklist",
                        documentVisit(fixture.checklist.id),
                    ),
                )
                assertTrue(
                    model.openDocumentChat(
                        fixture.checklist.id,
                        rev,
                        "link:chat",
                        inOverlay = true,
                    ),
                )
                assertTrue(model.reportDocumentChatUnavailable())
                assertTrue(model.hasPendingDocumentReturn(fixture.checklist.id, inOverlay = true))
                assertFalse(model.hasPendingDocumentReturn(fixture.checklist.id, inOverlay = false))

                // Selecting the same root keeps the overlay and return intact.
                model.select(fixture.summary.id)
                assertNotNull(model.documentOverlay)
                assertNotNull(model.documentReturn)

                // Selecting another root clears both overlay and overlay return.
                model.select(fixture.checklist.id)
                assertNull(model.documentOverlay)
                assertNull(model.documentReturn)
            }
        }
    }

    @Test
    fun clearOverlayReturnDropsOtherArtifactWithoutDisturbingRootReturn() {
        withLoadedSummary { model, fixture ->
            compose.runOnIdle {
                val rev = "rev-1".encodeUtf8()
                assertTrue(model.openDocumentChat(fixture.summary.id, rev, "link:root"))
                model.clearOverlayReturn()
                assertEquals("link:root", model.documentReturn?.openingFocus)

                assertTrue(
                    model.openDocumentVisit(
                        fixture.summary.id,
                        "link:checklist",
                        documentVisit(fixture.checklist.id),
                    ),
                )
                model.openDocumentSourceChat(fixture.checklist.id, inOverlay = true)
                model.clearOverlayReturn(otherThanArtifactId = fixture.checklist.id)
                assertNotNull(model.documentReturn)

                model.clearOverlayReturn(otherThanArtifactId = fixture.site.id)
                assertNull(model.documentReturn)
            }
        }
    }

    @Test
    fun overlayLeafReturnIsNotShadowedByPendingSourceReturnOnRootOwner() {
        withLoadedSummary { rootModel, fixture ->
            val checklistVisit = documentVisit(fixture.checklist.id)
            val overlayModel = compose.runOnIdle {
                assertTrue(
                    rootModel.openDocumentVisit(
                        fixture.summary.id,
                        "link:checklist",
                        checklistVisit,
                    ),
                )
                rootModel.documentOverlayModel(checklistVisit).apply {
                    setActive(true, showCatalog = false)
                    select(fixture.checklist.id)
                }
            }
            try {
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    (overlayModel.state.value.preview?.content as? ArtifactContent.Text)
                        ?.markdown != null
                }
                val checklistDoc =
                    checkNotNull(
                        (overlayModel.state.value.preview?.content as? ArtifactContent.Text)
                            ?.markdown,
                    )
                var captured: ArtifactDocumentActions? = null
                compose.setContent {
                    CompositionLocalProvider(LocalDestinationInteractive provides true) {
                        captured =
                            rememberDocumentActions(
                                model = overlayModel,
                                id = fixture.checklist.id,
                                revision = checklistDoc.revision,
                                expanded = false,
                                export =
                                    ArtifactExportControls(
                                        enabled = false,
                                        sharing = false,
                                        snackbar = SnackbarHostState(),
                                        result = null,
                                        save = {},
                                        share = null,
                                        onLinkCopyFeedback = {},
                                        onBrowserLaunchFailure = {},
                                        leavePreview = {},
                                    ),
                                threads = emptyList(),
                                onSource = null,
                                active = true,
                                returnOwner = rootModel,
                                inOverlay = true,
                            )
                    }
                }
                compose.runOnIdle {
                    rootModel.openDocumentSourceChat(fixture.checklist.id, inOverlay = true)
                    assertNotNull(rootModel.documentReturn)

                    // Opening a leaf viewer inside the overlay clears stale overlay source return.
                    checkNotNull(captured?.media?.openPreview)
                        .invoke(documentVisit("inline-image"), "image/document/0/0/image")
                    assertNull(rootModel.documentReturn)
                    assertTrue(overlayModel.documentOverlay is ArtifactDocumentOverlay.Visit)

                    // Closing the leaf viewer restores focus even if root owner has a source
                    // return.
                    rootModel.openDocumentSourceChat(fixture.checklist.id, inOverlay = true)
                    overlayModel.closeDocumentOverlay()
                }
                compose.runOnIdle {
                    assertEquals("image/document/0/0/image", captured?.media?.restoreKey)
                    captured?.media?.restored?.invoke()
                    assertNull(overlayModel.documentReturn)
                    assertNotNull(rootModel.documentReturn)
                }
            } finally {
                compose.runOnIdle { overlayModel.setActive(false) }
            }
        }
    }
}
