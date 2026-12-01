package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.OkouTheme
import ai.okou.android.state.rememberArtifactPageHolder
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
class ArtifactPreviewVisitTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun aShorterVisitStartsAtItsOwnPageAndTheOriginalResumesWhereItSettled() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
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
            val first =
                ArtifactItem(fixture.checklist.id, fixture.checklist.title, ArtifactKind.File, null)
            val second =
                ArtifactItem(fixture.summary.id, fixture.summary.title, ArtifactKind.File, null)
            val gallery =
                ArtifactPreviewVisit(
                    CHAT_PERSONAL,
                    listOf(first.previewEntry(), second.previewEntry()),
                    0,
                )
            val single = ArtifactPreviewVisit(CHAT_PERSONAL, listOf(first.previewEntry()), 0)
            fun show(visit: ArtifactPreviewVisit?) {
                compose.runOnIdle { model.showArtifactVisit(visit) }
                compose.waitForIdle()
            }
            compose.setContent {
                OkouTheme(dark = false) {
                    val holder = rememberArtifactPageHolder()
                    model.previewVisit?.let { visit ->
                        holder.SaveableStateProvider("chat-artifact-link") {
                            ChatArtifactSequence(
                                model,
                                visit,
                                wide = false,
                                onBack = { model.showArtifactVisit(null) },
                            )
                        }
                    }
                }
            }
            show(gallery)

            val paging =
                hasContentDescription(first.title) and
                    SemanticsMatcher("has a paging action") {
                        it.config.getOrNull(SemanticsActions.CustomActions)?.size == 1
                    }
            val next =
                compose
                    .onNode(paging)
                    .fetchSemanticsNode()
                    .config[SemanticsActions.CustomActions]
                    .single()
            compose.runOnIdle { assertTrue(next.action()) }
            assertPage(second)

            // Leaving this slot temporarily retains its saveable state, as on navigation away.
            show(null)
            show(single)
            assertPage(first)

            show(null)
            show(gallery)
            assertPage(second)
            show(null)
        }
    }

    private fun assertPage(item: ArtifactItem) {
        compose
            .onNode(hasTestTag("artifact_preview_title") and hasText(item.title))
            .assertIsDisplayed()
    }
}
