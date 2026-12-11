package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class ComposerMentionMatchingTest {
    private val chat = ComposerMentionTarget.Chat(CHAT_PERSONAL, "Personal chat")
    private val project = ComposerMentionTarget.Project(CHAT_PROJECT, "Research")

    @Test
    fun queryEndsAtCaretAndTheReplacementIncludesItsSuffix() {
        val value = TextFieldValue("Read @research next", TextRange(9))
        assertEquals(MentionToken(TextRange(5, 14), "res"), value.activeMentionToken(emptyList()))
        assertEquals(
            MentionToken(TextRange(0, 1), ""),
            TextFieldValue("@", TextRange(1)).activeMentionToken(emptyList()),
        )
    }

    @Test
    fun embeddedAtSignsFullWidthAtSignsAndSelectedTextDoNotTrigger() {
        for (text in listOf("person@example.org", "Talk ＠name", "text@name", "x @name ")) {
            assertNull(TextFieldValue(text, TextRange(text.length)).activeMentionToken(emptyList()))
        }
        assertNull(TextFieldValue("@chat", TextRange(1, 5)).activeMentionToken(emptyList()))
    }

    @Test
    fun scanDoesNotCrossAnExistingMention() {
        val text = "@a @b"
        val span = ComposerInlineMention(3, 5, ComposerMentionTarget.Chat(CHAT_PERSONAL, "b"))
        assertEquals(
            MentionToken(TextRange(0, 2), "a"),
            TextFieldValue(text, TextRange(2)).activeMentionToken(listOf(span)),
        )
        assertNull(TextFieldValue(text, TextRange(4)).activeMentionToken(listOf(span)))
        assertNull(TextFieldValue(text, TextRange(5)).activeMentionToken(listOf(span)))
    }

    @Test
    fun prefixMatchesRankAcrossBothSourcesAndTiesKeepSourceOrder() {
        val source =
            ComposerMentionSource(
                projects =
                    listOf("A Research", "RESEARCH notes", "Research archive", "Fourth research")
                        .map { project.copy(nameSnapshot = it) },
                chats =
                    listOf(
                            "Prior research",
                            "Research chat",
                            "research notes",
                            "Research follow-up",
                            "Research 4",
                        )
                        .map { chat.copy(titleSnapshot = it) },
            )
        val matches = source.candidates("research")
        assertEquals(
            listOf(
                "RESEARCH notes",
                "Research archive",
                "Research chat",
                "research notes",
                "Research follow-up",
                "A Research",
            ),
            matches.map { it.target.title },
        )
        assertEquals(2..9, matches.last().match)
        assertEquals(0..7, matches.first().match)
    }

    @Test
    fun chatMatchesFillAllSixSlotsWhenProjectsDoNotMatch() {
        val source =
            ComposerMentionSource(
                projects = listOf(project.copy(nameSnapshot = "Planning")),
                chats =
                    (1..7).map { chat.copy(titleSnapshot = "Prior research $it") } +
                        chat.copy(titleSnapshot = "Research summary"),
            )

        assertEquals(
            listOf("Research summary") + (1..5).map { "Prior research $it" },
            source.candidates("research").map { it.target.title },
        )
    }

    @Test
    fun emptyQuerySharesSixSlotsAndFillsAnyUnusedSlotsInEitherDirection() {
        val projects = (1..7).map { project.copy(nameSnapshot = "Project $it") }
        val chats = (1..7).map { chat.copy(titleSnapshot = "Chat $it") }

        for (fewerMatches in 0..3) {
            val sparseProjects = ComposerMentionSource(projects.take(fewerMatches), chats)
            assertEquals(
                "$fewerMatches available Projects",
                projects.take(fewerMatches) + chats.take(6 - fewerMatches),
                sparseProjects.candidates("").map { it.target },
            )
            val sparseChats = ComposerMentionSource(projects, chats.take(fewerMatches))
            assertEquals(
                "$fewerMatches available Chats",
                projects.take(6 - fewerMatches) + chats.take(fewerMatches),
                sparseChats.candidates("").map { it.target },
            )
        }
    }

    @Test
    fun emptyQueryListsLoadedProjectsAndVisibleTitledChats() {
        val confirmed =
            ConfirmedChat(
                id = CHAT_PERSONAL,
                title = chat.title,
                sortAt = CHAT_DATE,
                createdAt = CHAT_DATE,
                updatedAt = CHAT_DATE,
                pinnedAt = null,
                archived = false,
                renamedAt = null,
            )
        val source =
            composerMentionSource(
                listOf(ConfirmedProject(CHAT_PROJECT, project.title, CHAT_DATE, CHAT_DATE)),
                listOf(
                    confirmed.copy(id = CHAT_IN_PROJECT, hidden = true),
                    confirmed.copy(title = null),
                    confirmed.copy(title = ""),
                    confirmed,
                ),
            )
        assertEquals(listOf(project, chat), source.candidates("").map { it.target })
    }

    @Test
    fun insertionKeepsTextAndStepsPastAnExistingSpace() {
        val value = TextFieldValue("Read @resXX next", TextRange(9))
        val result =
            insertMention(
                value,
                emptyList(),
                checkNotNull(value.activeMentionToken(emptyList())),
                project,
            )
        assertEquals("Read @Research next", result.value.text)
        assertEquals(TextRange(15), result.value.selection)
        assertEquals(listOf(ComposerInlineMention(5, 14, project)), result.mentions)
    }

    @Test
    fun insertionPreservesNewlineAndShiftsLaterMention() {
        val value = TextFieldValue("@re\n@Personal chat", TextRange(3))
        val original = listOf(ComposerInlineMention(4, value.text.length, chat))
        val result =
            insertMention(
                value,
                original,
                checkNotNull(value.activeMentionToken(original)),
                project,
            )
        assertEquals("@Research\n@Personal chat", result.value.text)
        assertEquals(TextRange(9), result.value.selection)
        assertEquals(
            listOf(ComposerInlineMention(0, 9, project), original.single().shiftedBy(6)),
            result.mentions,
        )
    }
}
