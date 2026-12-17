import org.gradle.api.tasks.testing.logging.TestExceptionFormat

plugins { alias(libs.plugins.kotlin.jvm) }

dependencies {
    testImplementation(libs.junit)
    testImplementation(kotlin("compiler-embeddable", libs.versions.kotlin.get()))
}

val testRoots =
    rootProject.subprojects
        .filter { it != project }
        .flatMap { module ->
            listOf("test", "sharedTest", "androidTest", "testFixtures").map {
                module.file("src/$it")
            }
        }

tasks.test {
    workingDir(rootDir)
    systemProperty(
        "testSourceRoots",
        testRoots.joinToString(File.pathSeparator) { it.relativeTo(rootDir).path },
    )
    inputs
        .files(testRoots.map { fileTree(it) { include("**/*.kt") } })
        .withPathSensitivity(PathSensitivity.RELATIVE)
    testLogging.exceptionFormat = TestExceptionFormat.FULL
}
