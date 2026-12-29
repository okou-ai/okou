package ai.okou.android

import ai.okou.android.chat.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

internal class ChatListProjectOrganizationRootTest : ChatListRootTestFixture() {
    @Test
    fun longPressingNewChatOpensProjectCreationAndTappingStillStartsAChat() {
        startList()
        text("New Message").performTouchInput { longClick() }
        awaitDescription("Project name").assertIsFocused()
        confirmCreate().assertIsNotEnabled()
        text("Cancel").clickAndExpect { waitGone(hasContentDescription("Project name")) }
        chatRow().assertIsDisplayed()

        text("New Message").performTouchInput { click() }
        awaitTagNode("message_input").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun anUnconfirmedResponseRestoresEditingAndCreateChecksTheOriginalId() {
        val id = AtomicReference<String>()
        val writes = AtomicInteger()
        val committed = AtomicBoolean(false)
        val lookups = AtomicInteger()
        val releaseReceipt = CountDownLatch(1)
        chatApp.fixture.commandResponse = { request ->
            when {
                request.method == "POST" && request.path == "/api/projects" -> {
                    writes.incrementAndGet()
                    val project = request.jsonCommandBody().str("id")
                    id.set(project)
                    """{"id":"$project","name":"Field notes","createdAt":"invalid","updatedAt":"$CHAT_DATE"}"""
                        .toJsonResponse(201)
                }
                request.method == "GET" && request.path == "/api/projects/${id.get()}" -> {
                    lookups.incrementAndGet()
                    if (committed.get()) {
                        check(releaseReceipt.await(10, TimeUnit.SECONDS))
                        projectReceipt(id.get())
                    } else httpStatusResponse(404)
                }
                else -> null
            }
        }
        val _ = startList()
        assertDisplayed("Research")
        val field = openCreate()
        field.performTextReplacement("Field notes")
        confirmCreate().performClick()
        val failed = hasText("Couldn’t create the project. Your name is kept.")
        waitExists(failed)
        assertEachCount(1, writes.get(), lookups.get())
        unmergedNode(failed)
            .assertTextColor(
                resolvePalette(OkouColorPalette.DEFAULT, false).onSurfaceVariant,
            )
        field.assertTextContains("Field notes")
        confirmCreate().assertIsEnabled()
        field.replaceTextAndExpect("Another draft") { field.assertTextContains("Another draft") }
        text("Cancel").clickAndExpect { field.assertDoesNotExist() }
        openCreate().assertTextContains("Another draft")
        field.performTextReplacement("  Field notes  ")
        committed.set(true)
        releaseLatches(releaseReceipt) {
            confirmCreate().performClick()
            assertDisplayed("Checking whether the project was created.")
            text("Checking…").assertIsNotEnabled()
            text("Cancel").assertIsNotEnabled()
            node(failed).assertDoesNotExist()
        }
        waitExists(createdProject())
        field.assertDoesNotExist()
        node(createdProject()).assert(SemanticsMatcher.keyIsDefined(SemanticsActions.Collapse))
        assertEquals(1, writes.get())
        assertEquals(2, lookups.get())
    }

    private fun openCreate() =
        desc("Project name").also {
            openFilter("New project")
            waitExists(hasTestTag("name_dialog_field"))
            val bounds = it.bounds()
            assertTrue(bounds.bottom - bounds.top >= 56.dp)
        }

    private fun confirmCreate() = text("Create")

    private fun createdProject() =
        hasText("Field notes") and SemanticsMatcher.keyIsDefined(SemanticsActions.Collapse)

    private fun projectReceipt(id: String) =
        """{"id":"$id","name":"Field notes","sortOrder":"a1","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}"""
            .toJsonResponse()
}
