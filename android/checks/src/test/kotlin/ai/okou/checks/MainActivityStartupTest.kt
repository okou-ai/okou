package ai.okou.checks

import java.io.File
import org.jetbrains.kotlin.CoreEnvironmentDeprecation
import org.jetbrains.kotlin.cli.create
import org.jetbrains.kotlin.cli.jvm.compiler.*
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.psi.KtPsiFactory
import org.junit.AfterClass
import org.junit.Assert.*
import org.junit.Test

class MainActivityStartupTest {
    @Test
    fun configureFixedSettingsBeforeTheActivityLaunches() {
        val sources =
            File("app/src/test")
                .walkTopDown()
                .filter { it.extension == "kt" }
                .sorted()
                .map { it.invariantSeparatorsPath to psi.createFile(it.readText()) }
                .toList()
        check(sources.isNotEmpty()) { "No app JVM tests found" }
        val baseline =
            checkNotNull(javaClass.getResourceAsStream("/main-activity-keyboard-startup.txt"))
                .bufferedReader()
                .useLines { it.toSet() }
        val errors = startupViolations(sources, baseline)
        assertTrue(errors.joinToString("\n"), errors.isEmpty())
    }

    @Test
    fun reportsKeyboardAndFixedScaleEntryPointsThroughInheritedFixtures() {
        val errors =
            checkSource(
                """
                    @Test fun defaultMode() = compose.withKeyboardInput { checkFocus() }
                    @Test fun explicit() { compose.withKeyboardInput(recreate = true) { checkFocus() } }
                    @Test fun positional() = withKeyboardMode(true) { checkFocus() }
                    @Test fun keyboard() = withHardwareKeyboard { checkFocus() }
                    @Test fun rule() = this.compose.withKeyboardInput { checkFocus() }
                    @Test fun large() = withLargeText { checkBounds() }
                    @Test fun fixture() = this.withLargeText { checkBounds() }
                    @Test fun zoom() { withFontScale(1.5f) { checkBounds() } }
                    @org.junit.Test fun fixed() =
                        withTestFontScale(2f, recreate = { compose.activityRule.scenario.recreate() }) { checkBounds() }
                    @Test fun local() = withTestFontScale(2f, { recreate() }) { checkBounds() }
                    @Test fun reference() = withTestFontScale(2f, recreate = ::recreate) { checkBounds() }
                    @Test fun bound() = withTestFontScale(2f, this::recreate) { checkBounds() }
                    @Test fun scenario() = withTestFontScale(2f, compose.activityRule.scenario::recreate) { checkBounds() }
                    @Test fun qualified() = withTestFontScale(2f, this.compose.activityRule.scenario::recreate) { checkBounds() }
                """,
            )
        assertEquals(
            listOf(3, 4, 5, 6, 7, 8, 9, 10, 12, 13, 14, 15, 16, 17),
            errors.map { it.substringAfter("Test.kt:").substringBefore(':').toInt() },
        )
        assertTrue(errors.take(5).all { "InputMode.Keyboard" in it })
        assertTrue(errors.drop(5).all { "@Config(fontScale" in it })
    }

    @Test
    fun allowsTransitionsOptOutsAndHelpersOutsideTheMainActivityFixture() {
        val errors =
            checkSource(
                """
                    @Test fun restore() { edit(); compose.activityRule.scenario.recreate(); checkDraft() }
                    @Test fun change() { openDetails(); withFontScale(2f) { checkScroll() } }
                    @Test fun switch() { openMenu(); compose.withKeyboardInput { checkFocus() } }
                    @Test fun combined() = withKeyboardMode(recreate = false) { withLargeText { checkFocus() } }
                    @Test fun optedOut() = compose.withKeyboardInput(false) { checkFocus() }
                    @Test fun dynamic() = withKeyboardMode(recreate = shouldRestart) { checkFocus() }
                    @Test fun variableScale() = withLargeText(scale) { checkBounds() }
                    @Test fun noRestart() = withTestFontScale(2f) { checkBounds() }
                    @Test fun otherScenario() = withTestFontScale(2f, other::recreate) { checkBounds() }
                    @Test fun otherCallback() = withTestFontScale(2f, ::refresh) { checkBounds() }
                    @Test fun resize() { openDetails(); withTestFontScale(2f, ::recreate) { checkScroll() } }
                    @Test fun other() = otherRule.withKeyboardInput { checkFocus() }
                    @Test fun otherMember() = this.otherRule.withKeyboardInput { checkFocus() }
                    @Test fun example() = show("withHardwareKeyboard {}") // withLargeText {}
                    fun helper() = withLargeText { checkBounds() }
                """,
            )
        assertTrue(errors.toString(), errors.isEmpty())
        val other =
            psi.createFile(
                """
                    class Other : ActivityComposeFixture() {
                        @Test fun another() = compose.withKeyboardInput { checkFocus() }
                    }
                """,
            )
        assertTrue(startupViolations(listOf("Other.kt" to other), emptySet()).isEmpty())
    }

    @Test
    fun keyboardExceptionsCannotMoveToAnotherCaseOrCoverAFontRestart() {
        val allowed = setOf("ai.okou.android.updates.Example.existing")
        val original = "@Test fun existing() = withKeyboardMode { checkFocus() }"
        assertTrue(checkSource(original, allowed).isEmpty())
        val resolved = checkSource("@Test fun existing() = checkFocus()", allowed)
        assertTrue("Example.existing" in resolved.single())
        val swap = checkSource(original.replace("existing", "replacement"), allowed)
        assertEquals(2, swap.size)
        assertTrue("Example.replacement" in swap.first())
        assertTrue("Example.existing" in swap.last())
        val changed = checkSource("@Test fun existing() = withLargeText { checkBounds() }", allowed)
        assertEquals(2, changed.size)
        assertTrue("@Config(fontScale" in changed.first())
        assertTrue("Example.existing" in changed.last())
    }

    private fun checkSource(body: String, baseline: Set<String> = emptySet()): List<String> {
        val test =
            psi.createFile(
                "package ai.okou.android.updates\nclass Example : Fixture() {\n${body.trimIndent()}\n}",
            )
        val fixture =
            psi.createFile(
                "package ai.okou.android.updates\nabstract class Fixture : MainActivityComposeFixture",
            )
        return startupViolations(listOf("Test.kt" to test, "Fixture.kt" to fixture), baseline)
    }

    companion object {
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
