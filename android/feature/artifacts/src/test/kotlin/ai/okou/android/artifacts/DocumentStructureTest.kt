package ai.okou.android.artifacts

import org.junit.Assert.*
import org.junit.Test
import org.snakeyaml.engine.v2.api.*
import org.tomlj.*

class DocumentStructureTest {
    @Test
    fun tomlDottedKeysCanRevisitAnEarlierTabbedLine() {
        val raw = "a.first = [\t42,\t43]\r\n\tb = 'outside'\r\n\ta.last = 'inside'"
        val code = checkNotNull(prepareCodeForPreview(raw, "toml"))
        val tree = checkNotNull(code.structure)
        val tokens = listOf("a.first", "a.first", "42", "43", "a.last", "b =")
        assertEquals(
            tokens.map { code.displayText.indexOf(it) },
            tree.nodes.map { it.sourceOffset },
        )
    }

    @Test
    fun invalidOrUnsupportedDocumentsRetainTheExistingSourcePreview() {
        for ((language, source) in
            listOf(
                "yaml" to "items: [one,",
                "yaml" to "a: *missing",
                "yaml" to "one: 1\n---\ntwo: 2",
                "yaml" to "plain value",
                "toml" to "a = 2\na = 3",
                "jsonc" to """{"items": []}""",
                "yaml" to "[".repeat(68) + "1" + "]".repeat(68),
                "toml" to "a = " + "[".repeat(68) + "1" + "]".repeat(68),
                "yaml" to (1..4001).joinToString("\n") { "- $it" },
            )) {
            val code = checkNotNull(prepareCodeForPreview(source, language))
            assertNull(code.structure)
            assertEquals(source, code.copyText)
        }
        for (scalar in listOf("{}", "[]", "null", "true", "\"hello\"")) {
            assertNull(documentStructure("json", scalar))
        }
    }

    @Test
    fun yamlBlockScalarLineBreaksSurviveParentCopyAndTomlValuesRemainSearchable() {
        val raw = "a:\n  notes: |+\n    First\n    Last\n\nb: OK"
        val yaml = checkNotNull(documentStructure("yaml", raw))
        val copied = checkNotNull(documentStructure("yaml", yaml.nodes.first().copy()))
        assertEquals("First\nLast\n\n", copied.nodes.single().value)
        val list = checkNotNull(documentStructure("yaml", "jobs: [a, {b: c}]"))
        assertEquals("[a, {b: c}]", list.nodes.first().copy())
        val toml = checkNotNull(documentStructure("toml", "name = '预览 🚀'"))
        assertTrue(toml.searchText.contains("预览 🚀"))
        assertEquals("\"预览 🚀\"", toml.nodes.single().copy())
    }

    @Test
    fun shortMatchesKeepTheirKeyAndLongPreviewsRespectUnicodeBoundaries() {
        val short = "deploymentEnvironment: staging"
        assertEquals(short.indices, structurePreviewRange(short, short.indexOf("staging")))
        val long = "x" + "🚀".repeat(300)
        for (offset in listOf(0, 257, 599)) {
            val range = structurePreviewRange(long, offset)
            assertTrue(offset in range)
            assertFalse(long[range.first].isLowSurrogate())
            assertFalse(long[range.last].isHighSurrogate())
        }
    }

    @Test
    fun emptyYamlItemsLocateTheDashEvenAtEndOfFile() {
        val raw = "items:\n  -  # no value\n  -\n"
        val code = checkNotNull(prepareCodeForPreview(raw, "yaml"))
        val items = checkNotNull(code.structure).nodes.drop(1)
        assertEquals(listOf("null", "null"), items.map { it.copy() })
        assertEquals(listOf(raw.indexOf('-'), raw.lastIndexOf('-')), items.map { it.sourceOffset })
        assertEquals('-', code.displayText[items.last().sourceOffset])
    }

    @Test
    fun copiedYamlPairsInFlowSequencesExcludeTheOuterSeparator() {
        val tree = checkNotNull(documentStructure("yaml", """pairs: [x: 1, "y":[2, 3], z: 4]"""))
        val pairs = tree.nodes.filter { it.depth == 1 }
        val copies = pairs.map { checkNotNull(documentStructure("yaml", it.copy())) }
        assertEquals(listOf("x", "y", "z"), copies.map { it.nodes.first().label })
        val expectedList = listOf("1", "2", "3", "4")
        assertEquals(expectedList, copies.flatMap { it.nodes }.mapNotNull { it.value })
    }
}
