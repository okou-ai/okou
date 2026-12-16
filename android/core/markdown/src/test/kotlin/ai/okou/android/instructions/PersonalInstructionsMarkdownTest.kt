package ai.okou.android.instructions

import androidx.compose.material3.Typography
import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.assertEquals
import org.junit.Test

class PersonalInstructionsMarkdownTest {
    @Test
    fun instructionsMarkdownSpansUseBoldMaterial3HeadingRoles() {
        val typography = Typography()
        val headings = (1..6).map { level -> "${"#".repeat(level)} Heading $level" }
        val source = headings.joinToString("\n\n")
        val instructions = styleInstructionsMarkdown(source)
        assertEquals(source, instructions.text)
        assertEquals(headings.size, instructions.spanStyles.size)
        for ((index, span) in instructions.spanStyles.withIndex()) {
            val expected = if (index == 0) typography.titleLarge else typography.titleMedium
            assertEquals(headings[index], source.substring(span.start, span.end))
            assertEquals(FontWeight.Bold, span.item.fontWeight)
            assertEquals(expected.fontSize, span.item.fontSize)
            assertEquals(expected.letterSpacing, span.item.letterSpacing)
        }
    }
}
