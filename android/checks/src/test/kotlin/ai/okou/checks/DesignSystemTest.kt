package ai.okou.checks

import java.io.File
import org.jetbrains.kotlin.CoreEnvironmentDeprecation
import org.jetbrains.kotlin.cli.create
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtPsiFactory
import org.jetbrains.kotlin.psi.KtSimpleNameExpression
import org.jetbrains.kotlin.psi.KtTreeVisitorVoid
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The design system stays what the screens are built from: used components, and one code face. */
class DesignSystemTest {
    @Test
    fun everyDesignSystemComponentIsUsedByAScreen() {
        val unused = unusedComponents(mainSources())
        val missing = unused - UnusedComponents.keys
        val settled = UnusedComponents.keys - unused.toSet()
        assertTrue(
            "No screen uses these design-system components. Build the screen from them, or remove " +
                "them; the catalog does not count:\n" +
                missing.joinToString("\n"),
            missing.isEmpty(),
        )
        assertTrue(
            "These components are used now, or gone. Remove them from UnusedComponents:\n" +
                settled.joinToString("\n"),
            settled.isEmpty(),
        )
    }

    @Test
    fun codeIsSetInGeistMono() {
        val errors =
            mainSources().flatMap { (path, file) -> references(path, file, SYSTEM_MONOSPACE) }
        assertTrue(
            "Use OkouMonoFontFamily, the face iOS sets code in:\n" + errors.joinToString("\n"),
            errors.isEmpty(),
        )
    }

    /** An animated theme color trails a light/dark switch; animate a Float between two instead. */
    @Test
    fun themeColorsAreNotAnimated() {
        val errors =
            mainSources().flatMap { (path, file) -> references(path, file, COLOR_ANIMATION) }
        assertTrue(
            "Animate a Float and lerp between the current theme colors:\n" +
                errors.joinToString("\n"),
            errors.isEmpty(),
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
        assertEquals(
            listOf("Example.kt:2", "Example.kt:4", "Example.kt:5", "Example.kt:6"),
            references("Example.kt", parse(source), SYSTEM_MONOSPACE),
        )
    }

    private fun mainSources(): List<Pair<String, KtFile>> {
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
            .filter { (path, text) ->
                isComponentPath(path) ||
                    "ai.okou.android.designsystem" in text ||
                    text.contains("monospace", ignoreCase = true) ||
                    COLOR_ANIMATION.any { it in text }
            }
            .map { (path, text) -> path to psi.createFile(text) }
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
                    if (expression.getReferencedName() in names) {
                        lines += file.viewProvider.document.getLineNumber(expression.textOffset) + 1
                    }
                    super.visitSimpleNameExpression(expression)
                }
            },
        )
        return lines.sorted().map { "$path:$it" }
    }

    private fun parse(source: String): KtFile = psi.createFile(source.trimIndent())

    companion object {
        /**
         * Components no screen uses yet, each with the reason it stays. This list only shrinks: a
         * component that is used, renamed or removed must leave it.
         */
        private val UnusedComponents: Map<String, String> =
            mapOf(
                "OkouMediaThumbnail" to
                    "Recent photos in Add to chat, as on iOS; needs the photo permission, which " +
                        "the app does not request",
                "OkouSelectionMark" to "The picked state of OkouMediaThumbnail",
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
