plugins {
    id("java-library")
    id("java-test-fixtures")
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":core:api"))
    api(project(":core:network"))
    api(libs.coroutines.core)
    testImplementation(testFixtures(project(":core:network")))
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
}
