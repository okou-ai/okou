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
        val errors = startupViolations(sources)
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
    fun allowsConfiguredLaunchesAndActualTransitions() {
        val errors =
            checkSource(
                """
                    @Test fun restore() { edit(); compose.activityRule.scenario.recreate(); checkDraft() }
                    @Test fun change() { openDetails(); withFontScale(2f) { checkScroll() } }
                    @Test fun switch() { openMenu(); compose.withKeyboardInput { checkFocus() } }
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
                    @Test @KeyboardInput fun configured() { openMenu(); recreate(); checkFocus() }
                    @Test fun changeMode() { openMenu(); withTouchMode(false) { recreate() } }
                    @Test fun otherActivity() = withTouchMode(false) { other.recreate() }
                """,
            )
        assertTrue(errors.toString(), errors.isEmpty())
    }

    @Test
    fun reportsStartupWrappersInHelpersAndComponentActivityTests() {
        val file =
            psi.createFile(
                """
                fun launch(block: () -> Unit) = withTouchMode(false) {
                    compose.activityRule.scenario.recreate()
                    block()
                }
                class Example : ActivityComposeFixture() {
                    @Test fun direct() = compose.withKeyboardInput { checkFocus() }
                    private fun indirect() = withKeyboardMode { checkFocus() }
                    @Test fun nested() = withTestFontScale(2f) { withHardwareKeyboard { checkFocus() } }
                    @Test fun combined() = withKeyboardMode(recreate = false) { withLargeText { checkFocus() } }
                    @Test fun font() = withTouchMode(false) { withTestFontScale(2f, ::recreate) { checkSize() } }
                    @Test fun optedOut() = compose.withKeyboardInput(false) { checkFocus() }
                }
                """
                    .trimIndent(),
            )
        val errors = startupViolations(listOf("Component.kt" to file))
        assertEquals(
            listOf(
                "launch",
                "Example.direct",
                "Example.indirect",
                "Example.nested",
                "Example.combined",
                "Example.font",
            ),
            errors.map { it.substringAfter(": ").substringBefore(" recreates") },
        )
        assertTrue(errors.last().contains("@Config(fontScale"))
    }

    @Test
    fun reportsStartupInsideAHelperThatReleasesLatchesAndRestoresDisplaySettings() {
        val errors =
            checkSource(
                """
                private fun setup(touchMode: Boolean, scale: Float?, block: () -> Unit) =
                    releaseLatches(gate) {
                        val original = RuntimeEnvironment.getFontScale()
                        withTouchMode(touchMode) {
                            try {
                                if (scale != null) RuntimeEnvironment.setFontScale(scale)
                                recreate()
                                block()
                            } finally {
                                RuntimeEnvironment.setFontScale(original)
                            }
                        }
                    }
            """,
            )
        assertTrue(errors.toString(), "Example.setup recreates" in errors.single())
    }

    @Test
    fun requiresTheKeyboardAnnotationOnTheTestThatJUnitLaunches() {
        val errors =
            checkSource(
                """
                    @KeyboardInput @Before fun prepare() = setup()
                    @KeyboardInput private fun helper() = checkFocus()
                    @org.junit.Test @KeyboardInput fun keyboard() = helper()
                    @Test fun touch() = helper()
                """,
            )
        assertEquals(2, errors.size)
        assertTrue(errors[0], "Example.prepare" in errors[0] && "@Test" in errors[0])
        assertTrue(errors[1], "Example.helper" in errors[1] && "@Test" in errors[1])
    }

    @Test
    fun checksTheFirstRestartInsideTheModeOrScaleWrapper() {
        val errors =
            checkSource(
                """
                    @Test fun keyboard() = withTouchMode(false) {
                        releaseLatches(gate) { compose.activityRule.scenario.recreate(); checkFocus() }
                    }
                    @Test fun font() = withTestFontScale(2f) {
                        try { recreate(); checkSize() } finally { release() }
                    }
                    @Test fun local() = withTouchMode(false) {
                        val scenario = compose.activityRule.scenario
                        scenario.recreate()
                        checkFocus()
                    }
                    @Test fun unrelated() = withTouchMode(false) {
                        val scenario = other.activityRule.scenario
                        scenario.recreate()
                    }
                    @Test fun restore() = withTouchMode(false) {
                        releaseLatches(gate) { edit(); recreate(); checkDraft() }
                    }
                    @Test fun resize() = withTestFontScale(2f) { edit(); recreate(); checkDraft() }
                """,
            )
        assertEquals(3, errors.size)
        assertTrue(errors[0], "Example.keyboard" in errors[0] && "@KeyboardInput" in errors[0])
        assertTrue(errors[1], "Example.font" in errors[1] && "@Config" in errors[1])
        assertTrue(errors[2], "Example.local" in errors[2] && "@KeyboardInput" in errors[2])
    }

    @Test
    fun detectsAnInitialRestartThroughLocalHelpersAndFixtureConfiguration() {
        val errors =
            checkSource(
                """
                private fun environment(nonTouch: Boolean, scale: Float?, recreate: Boolean = true, block: () -> Unit) {
                    fun launch() = releaseLatches(gate) {
                        if (recreate) recreate()
                        block()
                    }
                    fun scaled() = if (scale != null) withTestFontScale(scale) { launch() } else launch()
                    if (nonTouch) withTouchMode(false) { scaled() } else scaled()
                }
                @Test fun mention() = withTouchMode(false) {
                    val title = "Chat"
                    val app = compose.activity.application as ExampleApplication
                    app.fixture.listEvent = { rename(title) }
                    recreate()
                    checkMention()
                }
                @Test fun restored() = withTouchMode(false) {
                    val input = openEditor()
                    recreate()
                    checkRestored(input)
                }
                private fun optional(recreate: Boolean = false) {
                    fun launch() = releaseLatches(gate) { if (recreate) recreate() }
                    withTouchMode(false) { launch() }
                }
                @Test fun edited() = withTouchMode(false) {
                    fixture.listEvent = { rename("Updated") }
                    edit()
                    recreate()
                    checkDraft()
                }
                """,
            )
        assertEquals(
            listOf("environment", "mention"),
            errors.map {
                it.substringAfter("Example.").substringBefore(" recreates")
            },
        )
    }

    @Test
    fun rejectsKeyboardAnnotationWithoutTheLaunchRule() {
        val other =
            psi.createFile("class Other { @Test @KeyboardInput fun ignored() = checkFocus() }")
        val error = startupViolations(listOf("Other.kt" to other)).single()
        assertTrue(error, "Other.ignored needs an ActivityLaunchFixture" in error)
    }

    private fun checkSource(body: String): List<String> {
        val test =
            psi.createFile(
                "package ai.okou.android.updates\nclass Example : Fixture() {\n${body.trimIndent()}\n}",
            )
        val fixture =
            psi.createFile(
                "package ai.okou.android.updates\nabstract class Fixture : ActivityLaunchFixture<MainActivity>()",
            )
        return startupViolations(listOf("Test.kt" to test, "Fixture.kt" to fixture))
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
