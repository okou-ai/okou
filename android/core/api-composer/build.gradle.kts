plugins {
    id("java-library")
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":core:api-common"))
    api(libs.retrofit)
    api(libs.serialization.json)
    testImplementation(libs.junit)
}
