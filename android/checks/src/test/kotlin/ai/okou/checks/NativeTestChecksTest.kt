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

class NativeTestChecksTest {
    @Test
    fun androidDeviceTestsAvoidInefficientWaitsScreenshotsAndResizeLoops() {
        val files =
            System.getProperty("testSourceRoots")
                .split(File.pathSeparator)
                .map(::File)
                .filter { it.invariantSeparatorsPath.endsWith("/src/androidTest") }
                .flatMap { root ->
                    root.walkTopDown().filter { file -> file.extension == "kt" }.toList()
                }
                .sorted()
        check(files.isNotEmpty()) { "No androidTest Kotlin files found" }
        val errors = files.flatMap { file ->
            violations(file.invariantSeparatorsPath, file.readText())
        }
        assertTrue(errors.joinToString("\n"), errors.isEmpty())
    }

    @Test
    fun rejectsDeviceIdleAndWindowUpdateWaits() =
        checkLines(
            """
            @Test
            fun slowWaits() {
                // device.waitForIdle()
                val hint = "device.waitForWindowUpdate(pkg, 1000)"
                device.waitForIdle()
                device.waitForWindowUpdate(app.packageName, 1_000)
                device.waitForStableInActiveWindow(stableTimeoutMs = 1_000)
                device.waitObject(By.text("Ready"))
            }
            """,
            5,
            6,
            7,
        )

    @Test
    fun allowsStableWindowWaitInsideScreenCapture() =
        checkLines(
            """
            object ScreenCapture {
                fun record() {
                    device.waitForStableInActiveWindow(stableTimeoutMs = 1_000)
                }
            }
            """,
            path = "android/app/src/androidTest/kotlin/ai/okou/android/ScreenCapture.kt",
        )

    @Test
    fun rejectsSuccessPathScreenshotsAndScreenCaptureCalls() =
        checkLines(
            """
            import ai.okou.android.ScreenCapture.takeScreenshot as captureStill
            import androidx.test.core.graphics.writeToTestStorage as savePng

            class NativeExampleTest {
                @Test
                fun savesUnconsumedScreenshots() {
                    val frame = takeScreenshot()
                    frame.writeToTestStorage("passing-step")
                    frame.savePng("aliased-step")
                    ScreenCapture.takeScreenshot("still.png")
                    ScreenCapture.recordVideo("clip.mp4") {}
                    captureStill("alias.png")
                }
            }
            """,
            1,
            8,
            9,
            10,
            11,
        )

    @Test
    fun allowsWriteToTestStorageOnlyInsideNativeCaseScopeCaptureFailure() =
        checkLines(
            """
            class NativeCaseScope {
                internal fun captureFailure(error: Throwable, name: String) {
                    runDiagnostic { takeScreenshot().writeToTestStorage(name) }
                }

                internal fun otherHelper(name: String) {
                    takeScreenshot().writeToTestStorage(name)
                }
            }

            class NativeShellTest {
                fun captureFailure(name: String) {
                    takeScreenshot().writeToTestStorage(name)
                }
            }
            """,
            7,
            13,
        )

    @Test
    fun rejectsRawDisplayOverrideShellCommandsOutsideWithDisplayOverrides() =
        checkLines(
            """
            class NativeCaseScope {
                fun withDisplayOverrides(size: String) {
                    fun restore(cmd: String) = device.executeShellCommand(cmd)
                    device.executeShellCommand("wm size ${'$'}size")
                    device.executeShellCommand("wm density 160")
                    restore("settings put system font_scale 2.0")
                }
            }

            class NativeOtherTest {
                @Test
                fun rawResize() {
                    // wm size 320x800
                    device.executeShellCommand("am start -W foo")
                    device.executeShellCommand("settings put global animator_duration_scale 0")
                    device.executeShellCommand("wm size 320x800")
                    device.executeShellCommand("wm density 160")
                    val scale = "settings put system font_scale 2.0"
                    device.executeShellCommand(scale)
                }
            }
            """,
            16,
            17,
            18,
        )

    @Test
    fun allowsAtMostOneWithDisplayOverridesBlockPerTestOrHelper() =
        checkLines(
            """
            class NativeAdaptiveTest {
                @Test
                fun oneResizeIsAllowed() {
                    withDisplayOverrides(size = "1000x1000", density = 160) {
                        assertTrue(true)
                    }
                }

                @Test
                fun secondResizeIsRejected() {
                    withDisplayOverrides(size = "1000x1000", density = 160) {}
                    run {
                        withDisplayOverrides(size = "320x800", fontScale = "2.0") {}
                    }
                    fun nestedResize() {
                        withDisplayOverrides(fontScale = "1.5") {}
                    }
                }

                private fun helperWithTwoResizes() {
                    withDisplayOverrides(size = "1000x1000", density = 160) {}
                    withDisplayOverrides(fontScale = "2.0") {}
                }
            }
            """,
            13,
            16,
            22,
        )

    private fun checkLines(source: String, vararg lines: Int, path: String = "NativeExample.kt") {
        val errors = violations(path, source.trimIndent())
        assertEquals(lines.map { "$path:$it" }, errors.map { it.substringBefore(": ") })
    }

    private fun violations(path: String, source: String): List<String> {
        val file = psi.createFile(source)
        val findings = mutableListOf<String>()
        val isScreenCaptureFile = path.endsWith("/ScreenCapture.kt") || path == "ScreenCapture.kt"
        file.accept(
            NativeTestEfficiencyVisitor(isScreenCaptureFile) { expression, advice ->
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
