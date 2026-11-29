package ai.okou.android.chat

import ai.okou.android.ComposerApiFixture
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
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
internal class ChatDraftAttachmentLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun oversizedImageKeepsTheFullSizeLimitAtLargeFontScale() {
        ComposerApiFixture().use { fixture ->
            val journal = ComposerJournalStore(compose.activity, temporary.root)
            val viewModels = ViewModelStore()
            try {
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
                val oversized =
                    DraftChatAttachment(
                        "c2ce9b6b-aacd-47ac-b905-dcba972ddce2",
                        "cover.png",
                        "image/png",
                        failure = AttachmentFailure.TooLarge,
                    )
                compose.setContent {
                    val density = Density(LocalDensity.current.density, fontScale = 2f)
                    CompositionLocalProvider(LocalDensity provides density) {
                        OkouTheme {
                            ChatDraftAttachments(
                                model,
                                listOf(oversized),
                                emptyMap(),
                                reselect = {},
                                openUploaded = null,
                                remoteImages = null,
                                threadId = "",
                                openLocalImage = { _, _ -> },
                                restoreImage = null,
                                onImageFocusRestored = {},
                            )
                        }
                    }
                }

                val filename = compose.onNodeWithText("cover.png", useUnmergedTree = true)
                val status = compose.onNodeWithText("File exceeds 512 MiB", useUnmergedTree = true)
                val layouts = mutableListOf<TextLayoutResult>()
                status.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                assertFalse(layouts.single().hasVisualOverflow)
                assertTrue(
                    filename.getUnclippedBoundsInRoot().bottom <=
                        status.getUnclippedBoundsInRoot().top,
                )
            } finally {
                viewModels.clear()
                runBlocking { journal.close() }
            }
        }
    }
}
