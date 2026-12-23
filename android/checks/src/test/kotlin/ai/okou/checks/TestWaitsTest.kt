package ai.okou.checks

import java.io.File
import org.jetbrains.kotlin.CoreEnvironmentDeprecation
import org.jetbrains.kotlin.cli.create
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.psi.KtPsiFactory
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TestWaitsTest {
    @Test
    fun androidTestsUseSignalsOrControlledTime() {
        val files =
            System.getProperty("testSourceRoots")
                .split(File.pathSeparator)
                .flatMap {
                    File(it).walkTopDown().filter { file -> file.extension == "kt" }.toList()
                }
                .sorted()
        check(files.isNotEmpty()) { "No Kotlin tests found" }
        val errors = files.flatMap { file ->
            violations(file.invariantSeparatorsPath, file.readText())
        }
        assertTrue(errors.joinToString("\n"), errors.isEmpty())
    }

    @Test
    fun checksCallsInsideTemplatesAndQuotedTestNamesButIgnoresLiteralExamples() {
        checkLines(
            $$$"""
            @Test fun `doesn't block`() {
                // Thread.sleep(1)
                /* outer /* SystemClock.sleep(1) */ comment */
                val example = "Try ${if (slow) "Thread.sleep(20)" else "waitUntil"}"
                val log = "result ${run { android.os.SystemClock.sleep(1) }}"
                val text = $$"${Thread.sleep(1)} $${Thread.sleep(2)}"
                java.util.concurrent.TimeUnit.SECONDS.sleep(1)
                Thread.sleep(20)
            }
            """,
            5,
            6,
            7,
            8,
        )
    }

    @Test
    fun checksIdleBeforeTheSameRulesFirstExplicitMount() {
        checkLines(
            """
            fun example() {
                val model = ui.runOnIdle { newModel() }
                (ui).waitForIdle()
                ui.awaitIdle()
                other.waitForIdle()
                fun readLater() = ui.runOnIdle { model.value }
                val callback = { ui.waitForIdle() }
                afterMount { ui.awaitIdle() }
                ui.setContent { Render(model) }
                ui.waitForIdle()
                ui.runOnIdle { assertReady() }
            }
            fun mountedByHelper() {
                render()
                ui.waitForIdle()
            }
            fun shadowed() {
                ui.waitForIdle()
                val ui = anotherRule()
                ui.setContent { Render() }
            }
            """,
            2,
            3,
            4,
        )
    }

    @Test
    fun checksOnlyThePausedRulesImmediatePollingCondition() {
        checkLines(
            """
            fun example() {
                val scenario = ui.activityRule.scenario
                scenario.moveToState(State.CREATED)
                ui.waitUntil(5_000) { ui.runOnIdle { ready } }
                ui.waitUntil(condition = { ui.waitForIdle(); ready }, timeoutMillis = 5_000)
                ui.waitUntil("refresh", 5_000) {
                    other.waitForIdle()
                    afterResume { ui.waitForIdle() }
                    ui.runOnUiThread { ready }
                }
                afterResume { ui.waitUntil { ui.runOnIdle { ready } } }
                scenario.moveToState(State.RESUMED)
                ui.waitUntil { ui.runOnIdle { ready } }
            }
            """,
            4,
            5,
        )
    }

    @Test
    fun reportsLegacyUiAutomatorImportsOnceEvenWithAliases() {
        checkLines(
            """
            import androidx.test.uiautomator.UiSelector
            import androidx.test.uiautomator.UiObject as LegacyObject

            fun find(): LegacyObject = device.findObject(UiSelector().text("Save"))
            fun save() = find().click()
            """,
            1,
            2,
        )
    }

    @Test
    fun checksQualifiedUiAutomatorTypesAndConstructors() {
        checkLines(
            """
            fun find(): androidx.test.uiautomator.UiObject {
                val selector = androidx.test.uiautomator.UiSelector().text("Save")
                return device.findObject(selector)
            }
            """,
            1,
            2,
        )
    }

    @Test
    fun checksLegacyTypesAndCallsFromWildcardImports() {
        checkLines(
            """
            import androidx.test.uiautomator.*

            fun find(): UiObject {
                return device.findObject(UiSelector().text("Save"))
            }
            """,
            3,
            4,
        )
    }

    @Test
    fun allowsModernUiAutomatorAndIgnoresUnrelatedNamesAndExamples() {
        checkLines(
            """
            import androidx.test.uiautomator.*
            import example.UiSelector
            import example.Control as UiObject

            // import androidx.test.uiautomator.UiObject
            val hint = "androidx.test.uiautomator.UiSelector()"
            fun scroll(list: UiObject2, target: BySelector) {
                list.scroll(Direction.DOWN, 0.5f)
                list.scrollUntil(Direction.DOWN, Until.hasObject(target))
                device.findObject(By.text("Save")).click()
            }
            fun other(): UiObject = UiSelector().find()
            fun unrelated() = example.UiObject()
            """,
        )
    }

    @Test
    fun requiresBoundedRequestReads() {
        checkLines(
            """
            fun example(server: MockWebServer) {
                val requests = List(2) { server.takeRequest() }
                fixture.server.takeRequest().path
                server?.takeRequest()
                with(server) { takeRequest() }
                checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                val example = "server.takeRequest()"
            }
            """,
            2,
            3,
            4,
            5,
        )
    }

    @Test
    fun followsTypedAliasesAndOnlyTheLastMoveInAChain() {
        checkLines(
            """
            fun example() {
                val scenario: ActivityScenario<MainActivity> = ui.activityRule.scenario
                val paused = scenario.moveToState(Lifecycle.State.STARTED)
                ui.mainClock.advanceTimeByFrame()
                val player = ui.runOnIdle { players.current }
                paused.moveToState(Lifecycle.State.CREATED)
                    .moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                ui.waitForIdle()
                scenario.moveToState(
                    Lifecycle.State.CREATED,
                )
                ui.waitForIdle()
                ui.awaitIdle()
            }
            """,
            5,
            12,
            13,
        )
    }

    @Test
    fun restoringAnUnknownStateEndsTheKnownPause() {
        checkLines(
            """
            fun example() {
                val original = ui.activityRule.scenario.state
                ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
                ui.activityRule.scenario.moveToState(original)
                ui.waitForIdle()
                ui.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                    .moveToState(nextState())
                ui.runOnIdle { check(loaded) }
            }
            """,
        )
    }

    @Test
    fun checksIdleBeforeTheCallbackCanResumeTheActivity() {
        checkLines(
            """
            fun example() {
                ui.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                ui.runOnIdle { ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED) }
                if (ready) ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
                ui.waitForIdle()
            }
            """,
            3,
        )
    }

    @Test
    fun functionAndLambdaDeclarationsDoNotRunTheirBodies() {
        checkLines(
            """
            fun example() {
                val scenario = ui.activityRule.scenario
                scenario.moveToState(State.STARTED)
                fun read() = ui.runOnIdle { players.current }
                fun resume() { scenario.moveToState(State.RESUMED) }
                ui.waitForIdle()
                val restore = { scenario.moveToState(State.RESUMED) }
                ui.awaitIdle()
                scenario.moveToState(State.RESUMED)
                read()
                fun pauseAgain() {
                    scenario.moveToState(State.CREATED)
                    ui.waitForIdle()
                }
            }
            """,
            6,
            8,
            13,
        )
    }

    @Test
    fun shadowedNamesReferToDifferentScenariosAndRules() {
        checkLines(
            """
            fun example() {
                val scenario = ui.activityRule.scenario
                fun pauseOther(scenario: ActivityScenario<OtherActivity>) {
                    scenario.moveToState(State.CREATED)
                    ui.waitForIdle()
                }
                val checkOther = { ui: ComposeTestRule ->
                    scenario.moveToState(State.STARTED)
                    ui.runOnIdle { check(loaded) }
                }
                for (scenario in others) {
                    scenario.moveToState(State.CREATED)
                    ui.waitForIdle()
                }
                scenario.moveToState(State.STARTED)
                pairs.forEach { (_, scenario) -> scenario.moveToState(State.RESUMED) }
                ui.waitForIdle()
                scenario.moveToState(State.RESUMED)
                class Other(val scenario: ActivityScenario<OtherActivity>)
                fun pauseCaptured() {
                    scenario.moveToState(State.STARTED)
                    ui.waitForIdle()
                }
            }
            """,
            17,
            22,
        )
    }

    @Test
    fun parenthesesPreserveTheScenarioAndState() {
        checkLines(
            """
            fun example() {
                val scenario = (ui.activityRule.scenario)
                val paused = ((scenario).moveToState((State.STARTED)))
                ui.waitForIdle()
                (paused).moveToState(State.RESUMED)
                ui.waitForIdle()
            }
            """,
            4,
        )
    }

    @Test
    fun limitsIdleChecksToThePausedRuleAndBlock() {
        checkLines(
            """
            fun example() {
                val scenario = ui.activityRule.scenario
                scenario.moveToState(Lifecycle.State.STARTED)
                ui.runOnUiThread { fixture.release() }
                other.waitForIdle()
                afterResume { ui.waitForIdle() }
                ui.awaitIdle()
                if (ready) { scenario.moveToState(Lifecycle.State.RESUMED) }
                ui.waitForIdle()
                scenario.moveToState(Lifecycle.State.DESTROYED)
            }
            fun independent() {
                val scenario = ActivityScenario.launch(OtherActivity::class.java)
                scenario.moveToState(Lifecycle.State.CREATED)
                ui.waitForIdle()
                ui.waitUntil(5_000) { request.isCompleted }
                mainLooper.idleFor(3, TimeUnit.SECONDS)
                advanceTimeBy(100)
            }
            """,
            7,
        )
    }

    private fun checkLines(source: String, vararg lines: Int) {
        val errors = violations("Example.kt", source.trimIndent())
        assertEquals(lines.map { "Example.kt:$it" }, errors.map { it.substringBefore(": ") })
    }

    private fun violations(path: String, source: String): List<String> {
        if (
            "sleep" !in source &&
                "moveToState" !in source &&
                "setContent" !in source &&
                "takeRequest" !in source &&
                "uiautomator" !in source
        )
            return emptyList()
        val file = psi.createFile(source)
        val findings = mutableListOf<String>()
        file.accept(
            TestWaitVisitor { expression, advice ->
                val line = file.viewProvider.document.getLineNumber(expression.textOffset) + 1
                findings += "$path:$line: $advice"
            },
        )
        return findings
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
