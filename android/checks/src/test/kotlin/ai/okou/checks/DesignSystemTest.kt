package ai.okou.checks

import java.io.File
import org.jetbrains.kotlin.CoreEnvironmentDeprecation
import org.jetbrains.kotlin.cli.create
import org.jetbrains.kotlin.cli.jvm.compiler.*
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.*
import org.junit.AfterClass
import org.junit.Assert.*
import org.junit.Test

/** Source-level contracts shared by screens using the Android design system. */
class DesignSystemTest {
    @Test
    fun everyDesignSystemComponentIsUsedByAScreen() {
        val unused = unusedComponents(mainSources())
        val message =
            "No screen uses these design-system components. Build the screen from them, or remove " +
                "them; the catalog does not count:\n" +
                unused.joinToString("\n")
        assertTrue(message, unused.isEmpty())
    }

    @Test
    fun codeIsSetInGeistMono() {
        val errors =
            mainSources().flatMap { (path, file) -> references(path, file, SYSTEM_MONOSPACE) }
        val message =
            "Use OkouMonoFontFamily, the face iOS sets code in:\n" + errors.joinToString("\n")
        assertTrue(message, errors.isEmpty())
    }

    /** An animated theme color trails a light/dark switch; animate a Float between two instead. */
    @Test
    fun themeColorsAreNotAnimated() {
        val errors =
            mainSources().flatMap { (path, file) -> references(path, file, COLOR_ANIMATION) }
        val message =
            "Animate a Float and lerp between the current theme colors:\n" +
                errors.joinToString("\n")
        assertTrue(message, errors.isEmpty())
    }

    @Test
    fun siblingSettingsBlocksRequireAColumn() {
        val sources = mainSources { _, text -> SETTINGS_ANCHORS.any { it in text } }
        val errors = sources.flatMap { (path, file) ->
            unscopedSettingsBlocks(file).map { fn ->
                val line = file.viewProvider.document.getLineNumber(fn.textOffset) + 1
                "$path:$line ${fn.name}"
            }
        }
        assertTrue(
            "Use a ColumnScope receiver or group the settings blocks in a Column:\n" +
                errors.joinToString("\n"),
            errors.isEmpty(),
        )
    }

    @Test
    fun settingsCheckDistinguishesSiblingsFromAlternativesAndNestedContent() {
        val source =
            """
            @Composable fun Accounts() {
                SettingsDetailStatus(note)
                when {
                    loading -> Placeholder()
                    else -> for (provider in providers) SettingsSection(provider) {}
                }
            }
            @Composable fun Balances() {
                SettingsDetailStatus(note)
                if (failed) SettingsReadError()
            }
            @Composable fun BoxScope.Options() { SettingsSection(a) {}; SettingsSection(b) {} }
            @Composable fun ColumnScope.Scoped() { SettingsSection(a) {}; SettingsSection(b) {} }
            @Composable fun Grouped() {
                Column { SettingsDetailStatus(note); SettingsSection(a) {} }
            }
            @Composable fun Alternative() {
                if (loaded) SettingsSection(a) {} else SettingsSection(b) {}
            }
            @Composable fun EarlyReturn() {
                if (loading) { SettingsPlaceholder(); return }
                SettingsSection(a) { SettingsGroup { Row() } }
            }
            @Composable fun Overlay() {
                Box { SettingsSection(a) { SettingsGroup { Row() } }; ContentReadProgress() }
            }
            """
        assertEquals(
            listOf("Accounts", "Balances", "Options"),
            unscopedSettingsBlocks(parse(source)).map { it.name },
        )
    }

    @Test
    fun aComponentCountsAsUsedOnlyThroughAScreen() {
        val components =
            """
            package ai.okou.android.designsystem.components.actions
            import androidx.compose.runtime.Composable
            @Composable fun Used() { UsedByUsed() }
            @Composable fun UsedByUsed() {}
            @Composable fun UsedThroughDefaults() {}
            object Defaults { @Composable fun Mark() { UsedThroughDefaults() } }
            @Composable fun Renamed() {}
            @Composable fun Alone() { UsedOnlyByAlone() }
            @Composable fun UsedOnlyByAlone() {}
            @Composable fun Shadowed() {}
            @Composable private fun Part() {}
            @Composable fun rememberThing() = 1
            fun NotComposable() {}
            """
        val screen =
            """
            package ai.okou.android.chat
            import ai.okou.android.designsystem.components.actions.Alone
            import ai.okou.android.designsystem.components.actions.Defaults
            import ai.okou.android.designsystem.components.actions.Renamed as Other
            import ai.okou.android.designsystem.components.actions.Used
            /** Like [Alone]. */
            @Composable fun Screen() { Used(); Defaults.Mark(); Other(); Shadowed(); "Alone()" }
            @Composable private fun Shadowed() {}
            """
        assertEquals(
            listOf("Alone", "Shadowed", "UsedOnlyByAlone"),
            unusedComponents(
                    listOf(
                        "designsystem/components/actions/Actions.kt" to parse(components),
                        "chat/Screen.kt" to parse(screen),
                    ),
                )
                .sorted(),
        )
    }

    @Test
    fun findsTheSystemMonospaceHoweverItIsNamed() {
        val source =
            """
            package ai.okou.android.chat
            import androidx.compose.ui.text.font.FontFamily.Companion.Monospace
            // FontFamily.Monospace
            val a = FontFamily.Monospace
            val b = Typeface.MONOSPACE
            val c = androidx.compose.ui.text.font.FontFamily.Monospace
            val d = OkouMonoFontFamily
            val e = "FontFamily.Monospace"
            """
        val expected = listOf("Example.kt:2", "Example.kt:4", "Example.kt:5", "Example.kt:6")
        assertEquals(expected, references("Example.kt", parse(source), SYSTEM_MONOSPACE))
    }

    private fun mainSources(
        include: (String, String) -> Boolean = { path, text ->
            isComponentPath(path) ||
                "ai.okou.android.designsystem" in text ||
                text.contains("monospace", ignoreCase = true) ||
                COLOR_ANIMATION.any { it in text }
        },
    ): List<Pair<String, KtFile>> {
        val files =
            System.getProperty("mainSourceRoots")
                .split(File.pathSeparator)
                .flatMap { root ->
                    File(root).walkTopDown().filter { it.extension == "kt" }.toList()
                }
                .sorted()
        check(files.isNotEmpty()) { "No Kotlin sources found" }
        return files
            .map { it.invariantSeparatorsPath to it.readText() }
            // Parsing is the slow part; skip a file that cannot break any rule.
            .filter { (path, text) -> include(path, text) }
            .map { (path, text) -> path to psi.createFile(text) }
    }

    private fun unscopedSettingsBlocks(file: KtFile): List<KtNamedFunction> =
        file.declarations.filterIsInstance<KtNamedFunction>().filter { fn ->
            if (
                fn.receiverTypeReference?.text?.substringAfterLast('.') == "ColumnScope" ||
                    fn.annotationEntries.none { it.shortName?.asString() == "Composable" }
            )
                return@filter false
            val statements = fn.bodyBlockExpression?.statements ?: return@filter false
            // Start at a direct note or section. Earlier branches can return before it is shown.
            val first = statements.indexOfFirst {
                it is KtCallExpression && it.calleeExpression?.text in SETTINGS_ANCHORS
            }
            first >= 0 && statements.drop(first + 1).any { it.emitsSettingsBlock() }
        }

    // Control flow shares its parent's layout. Count alternatives as one statement and stop at
    // calls, whose content may belong to a different layout (including an intentional overlay).
    private fun KtExpression?.emitsSettingsBlock(): Boolean =
        when (this) {
            is KtCallExpression -> calleeExpression?.text in SETTINGS_BLOCKS
            is KtBlockExpression -> statements.any { it.emitsSettingsBlock() }
            is KtIfExpression -> then.emitsSettingsBlock() || `else`.emitsSettingsBlock()
            is KtWhenExpression -> entries.any { it.expression.emitsSettingsBlock() }
            is KtForExpression -> body.emitsSettingsBlock()
            else -> false
        }

    /**
     * The public components of `designsystem/components` and `designsystem/patterns` that no screen
     * reaches: neither one of its own imports, nor through another component it uses.
     */
    private fun unusedComponents(sources: List<Pair<String, KtFile>>): List<String> {
        val (system, screens) = sources.partition { (path) -> isComponentPath(path) }
        val declarations =
            system
                .flatMap { (_, file) -> file.declarations }
                .filterIsInstance<KtNamedDeclaration>()
                .groupBy { it.name }
        val reached = mutableSetOf<String>()
        val pending = screens.flatMapTo(ArrayDeque()) { (_, file) -> importedComponents(file) }
        while (pending.isNotEmpty()) {
            val name = pending.removeFirst()
            if (reached.add(name)) declarations[name]?.forEach { pending += references(it) }
        }
        return declarations.values
            .flatten()
            .filter { it.isPublicComponent() }
            .mapNotNull { it.name }
            .distinct()
            .filter { it !in reached }
    }

    /** What a screen both imports from the design system and uses. */
    private fun importedComponents(file: KtFile): List<String> {
        val used = references(*file.declarations.toTypedArray())
        return file.importDirectives.mapNotNull { directive ->
            val path = directive.importedFqName?.asString() ?: return@mapNotNull null
            val name = path.substringAfterLast('.')
            name.takeIf {
                COMPONENT_PACKAGES.any(path::startsWith) && (directive.aliasName ?: name) in used
            }
        }
    }

    private fun references(vararg declarations: KtDeclaration): Set<String> {
        val names = mutableSetOf<String>()
        val visitor =
            object : KtTreeVisitorVoid() {
                override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
                    names += expression.getReferencedName()
                    super.visitSimpleNameExpression(expression)
                }
            }
        declarations.forEach { it.accept(visitor) }
        return names
    }

    private fun KtNamedDeclaration.isPublicComponent(): Boolean =
        this is KtNamedFunction &&
            name?.firstOrNull()?.isUpperCase() == true &&
            !hasModifier(KtTokens.PRIVATE_KEYWORD) &&
            !hasModifier(KtTokens.INTERNAL_KEYWORD) &&
            annotationEntries.any { it.shortName?.asString() == "Composable" }

    /** Every line of [file] that names one of [names] in code, not in a comment or a string. */
    private fun references(path: String, file: KtFile, names: Set<String>): List<String> {
        val lines = mutableSetOf<Int>()
        file.accept(
            object : KtTreeVisitorVoid() {
                override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
                    if (expression.getReferencedName() in names)
                        lines += file.viewProvider.document.getLineNumber(expression.textOffset) + 1
                    super.visitSimpleNameExpression(expression)
                }
            },
        )
        return lines.sorted().map { "$path:$it" }
    }

    private fun parse(source: String): KtFile = psi.createFile(source.trimIndent())

    companion object {
        private val SETTINGS_ANCHORS = setOf("SettingsDetailStatus", "SettingsSection")
        private val SETTINGS_BLOCKS =
            SETTINGS_ANCHORS +
                setOf(
                    "SettingsGroup",
                    "SettingsPlaceholder",
                    "SettingsReadError",
                    "WorkspaceFilterRow",
                )
        private val COMPONENT_PACKAGES =
            listOf(
                "ai.okou.android.designsystem.components.",
                "ai.okou.android.designsystem.patterns.",
            )
        private val SYSTEM_MONOSPACE = setOf("Monospace", "MONOSPACE")
        private val COLOR_ANIMATION = setOf("animateColorAsState", "animateColor")

        private fun isComponentPath(path: String): Boolean =
            "designsystem/components/" in path || "designsystem/patterns/" in path

        private val disposable = Disposer.newDisposable()
        @OptIn(CoreEnvironmentDeprecation::class)
        private val psi =
            KtPsiFactory(
                KotlinCoreEnvironment.createForProduction(
                        disposable,
                        CompilerConfiguration.create(),
                        EnvironmentConfigFiles.JVM_CONFIG_FILES,
                    )
                    .project,
            )

        @AfterClass @JvmStatic fun dispose() = Disposer.dispose(disposable)
    }
}
