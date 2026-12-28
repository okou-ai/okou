package ai.okou.android.artifacts

import org.junit.Assert.*
import org.junit.Test
import org.snakeyaml.engine.v2.api.*
import org.tomlj.*

class DocumentStructureTest {
    @Test
    fun jsonKeepsSiblingIdentityOrderedLiteralsAndQuotedPaths() {
        val raw = """{"a.b":[{"x":9007199254740993,"x":2.00e-10},true,[],{}],"s":"\u263a"}"""
        val json = checkNotNull(formatJsonForPreview(raw))
        val tree = checkNotNull(documentStructure("json", json))
        val items = tree.nodes
        val expectedList = listOf("a.b", "[0]", "x", "x", "[1]", "[2]", "[3]", "s")
        assertEquals(expectedList, items.map { it.label })
        assertEquals("""$["a.b"][0].x""", items[2].path)
        assertEquals("9007199254740993", items[2].copy())
        assertEquals("2.00e-10", items[3].copy())
        assertEquals(json.lastIndexOf("\"x\""), items[3].sourceOffset)
        assertEquals("\"\\u263a\"", items.last().copy())
        val expectedText = "{\n      \"x\": 9007199254740993,\n      \"x\": 2.00e-10\n    }"
        assertEquals(expectedText, items[1].copy())
        assertEquals(2, items[1].childCount)
        assertFalse(items[5].isBranch)
        assertEquals(listOf(items.first(), items.last()), tree.visible(emptySet()))
        assertEquals(items, tree.visible(setOf(items[0], items[1])))
        assertEquals(items[3], tree.at(tree.searchText.indexOf("e-10")))
    }

    @Test
    fun yamlMarksHandleSurrogatesAndAliasesAreReferences() {
        val raw = "base: &deploy 🚀\njobs:\n  - name: build\n    ref: *deploy\n  - name: ship\n"
        val tree = checkNotNull(documentStructure("yaml", raw))
        val job = tree.nodes.single { it.path == "$.jobs[0]" }
        val ship = tree.nodes.single { it.path == "$.jobs[1].name" }
        assertEquals("name: build\nref: *deploy", job.copy())
        assertEquals(raw.lastIndexOf("name:"), ship.sourceOffset)
        assertEquals("*deploy", tree.nodes.single { it.label == "ref" }.copy())
        assertEquals(2, tree.visible(emptySet()).size)
        assertEquals(6, tree.visible(setOf(checkNotNull(job.parent), job)).size)
        assertEquals(ship, tree.at(tree.searchText.indexOf("ship")))
    }

    @Test
    fun yamlFlowNodesPointToDisplayedTokensAcrossTabsAndLines() {
        val raw = "items: [\t🚀,\t\tred, blue,\t{next: [\tgreen, gold]}]\r\nlast: [\tone,\ttwo]\r\n"
        val code = checkNotNull(prepareCodeForPreview(raw, "yaml"))
        val tree = checkNotNull(code.structure)
        val tokens =
            listOf(
                "items:",
                "🚀",
                "red",
                "blue",
                "{next",
                "next:",
                "green",
                "gold",
                "last:",
                "one",
                "two",
            )
        assertEquals(
            tokens.map { code.displayText.indexOf(it) },
            tree.nodes.map { it.sourceOffset },
        )
        val match = tree.at(tree.searchText.indexOf("gold"))
        assertEquals("$.items[3].next[1]", match.path)
        assertEquals("gold", match.copy())
        assertEquals(raw, code.copyText)
    }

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
    fun tomlGroupsDottedKeysAndArrayTablesAndMapsDisplayPositions() {
        val raw =
            "[libs]\r\n\t\"a.b\" = { flags = [1, 2] }\r\n[[jobs]]\r\nname = 'build'\r\n[[jobs]]\r\nname = 'test'"
        val code = checkNotNull(prepareCodeForPreview(raw, "toml"))
        val tree = checkNotNull(code.structure)
        assertEquals(raw, code.copyText)
        val second = tree.nodes.single { it.path == "libs.\"a.b\".flags[1]" }
        assertEquals("2", second.copy())
        assertEquals(code.displayText.indexOf('2'), second.sourceOffset)
        assertEquals("[1, 2]", second.parent?.copy?.invoke())
        val test = tree.nodes.single { it.path == "jobs[1].name" }
        assertEquals("\"test\"", test.copy())
        assertEquals(code.displayText.lastIndexOf("name"), test.sourceOffset)
    }

    @Test
    fun copyingTomlContainersDoesNotUpgradeInlineTableSyntax() {
        val module = "androidx.appcompat:appcompat-resources"
        val library = """{ module = "$module", version.ref = "appcompat" }"""
        val raw =
            "[catalog]\nappcompat = $library\nitems = [$library]\n" +
                "options = { ids = [1,\n# retained in the source\n\n2] }\n" +
                "[[jobs]]\nname = 'build #1' # first job\n[[jobs]]\nname = 'ship'"
        val code = checkNotNull(prepareCodeForPreview(raw, "toml"))
        val tree = checkNotNull(code.structure)
        val catalog = tree.nodes.first().copy()
        val items = tree.nodes.single { it.path == "catalog.items" }.copy()
        val jobs = tree.nodes.single { it.path == "jobs" }.copy()

        val pasted = Toml.parse("$catalog\nextra = $items\njobs = $jobs", TomlVersion.V1_0_0)
        assertFalse(pasted.errors().toString(), pasted.hasErrors())
        assertEquals(module, pasted.getString("appcompat.module"))
        assertEquals(module, pasted.getArray("extra")?.getTable(0)?.getString("module"))
        assertEquals(listOf(1L, 2L), pasted.getArray("options.ids")?.toList())
        assertEquals("build #1", pasted.getArray("jobs")?.getTable(0)?.getString("name"))
        assertEquals(raw, code.copyText)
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
    fun configurationValuesKeepEmptyCollectionsAndValidTomlLiterals() {
        val tomlOrNull =
            documentStructure(
                "toml",
                "empty = {}\nzero = 00:00:00\nnumbers = [+inf, -nan, 1_000]\nwhen = 1979-05-27T07:32:00Z # comment",
            )
        val toml = checkNotNull(tomlOrNull)
        val expected = listOf("{}", "00:00:00", "+inf", "-nan", "1_000", "1979-05-27T07:32:00Z")
        val leaves = toml.nodes.filterNot { it.isBranch }
        assertEquals(expected, leaves.map { it.copy() })
        assertEquals(expected, leaves.map { it.value })
        val yaml = checkNotNull(documentStructure("yaml", "items: []\noptions: {}\nname: \"\""))
        assertEquals(listOf("[]", "{}", "\"\""), yaml.nodes.map { it.value })
        assertEquals(yaml.nodes.map { it.value }, yaml.nodes.map { it.copy() })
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
    fun copyingYamlSubtreesKeepsMarkerLikeKeysAndLeavesSourceIntact() {
        val raw =
            "---\r\njob:\r\n  --- section: build # stage\r\n  ... rest: ship\r\nnext: done\r\n...\r\n"
        val code = checkNotNull(prepareCodeForPreview(raw, "yaml"))
        val tree = checkNotNull(code.structure)
        val job = tree.nodes.single { it.label == "job" }
        val pasted = checkNotNull(documentStructure("yaml", job.copy()))
        assertEquals(listOf("--- section", "... rest"), pasted.nodes.map { it.label })
        assertEquals(listOf("build", "ship"), pasted.nodes.map { it.value })
        val rest = tree.nodes.single { it.label == "... rest" }
        assertEquals(code.displayText.indexOf("... rest"), rest.sourceOffset)
        assertEquals(raw, code.copyText)
    }

    @Test
    fun copiedYamlBlockScalarsKeepExplicitIndentationInMappingsAndSequences() {
        val raw =
            "job:\n  notes: |2-\n    title\n      nested\n  commands: &steps\n    - >2\n      build\n      now\n"
        val values = checkNotNull(documentStructure("yaml", raw)).nodes.filterNot { it.isBranch }
        assertEquals(listOf("title\n  nested", "build now\n"), values.map { it.value })
        for (node in values) {
            val pasted = checkNotNull(documentStructure("yaml", "value: " + node.copy()))
            assertEquals(node.value, pasted.nodes.single().value)
        }
    }

    @Test
    fun copiedYamlSequenceAlignedWithItsKeyKeepsItemsAndBlockIndentation() {
        val raw = "job:\n  tags:\n  - alpha\n  - beta\n  - |2-\n    line\n      indented\n"
        val tree = checkNotNull(documentStructure("yaml", raw))
        val tags = tree.nodes.single { it.path == "$.job.tags" }
        val pasted = checkNotNull(documentStructure("yaml", tags.copy()))
        assertEquals(listOf("alpha", "beta", "line\n  indented"), pasted.nodes.map { it.value })
        val last = checkNotNull(documentStructure("yaml", "value: " + tree.nodes.last().copy()))
        assertEquals("line\n  indented", last.nodes.single().value)
    }

    @Test
    fun copiedYamlDistinguishesMissingValuesFromQuotedStrings() {
        val source = """items: [missing: , empty: "", text: "null"]"""
        val tree = checkNotNull(documentStructure("yaml", source))
        val reader = Load(LoadSettings.builder().build())
        val expected =
            listOf(mapOf("missing" to null), mapOf("empty" to ""), mapOf("text" to "null"))
        assertEquals(expected, reader.loadFromString(tree.nodes.first().copy()))
        val pairs = tree.nodes.filter { it.depth == 1 }
        assertEquals(expected, pairs.map { reader.loadFromString(it.copy()) })
        val leaves = tree.nodes.filter { it.depth == 2 }
        assertEquals(expected, leaves.map { reader.loadFromString("${it.label}: ${it.copy()}") })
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

    @Test
    fun truncatedCompleteLookingPrefixesNeverOfferStructure() {
        val json = """{"a": 1}"""
        val prepared =
            prepareArtifactDocumentText(ArtifactDocumentFormat.Json, json, byteTruncated = true)
        val formatted = prepared.structured as ArtifactStructuredText.FormattedJson
        assertTrue(formatted.truncated)
        assertNull(formatted.structure)
        val code = checkNotNull(prepareCodeForPreview("name: one", "yaml", byteTruncated = true))
        assertNull(code.structure)
        val truncated =
            parseArtifactStructuredText(ArtifactDocumentFormat.Json, """{"a": 1, "b": """, true)
        assertNull((truncated as ArtifactStructuredText.FormattedJson).structure)
    }
}
