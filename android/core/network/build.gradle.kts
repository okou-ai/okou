plugins {
    id("java-library")
    id("java-test-fixtures")
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

val versionFixtures = rootProject.file("../turbo/packages/api-contracts/src/validators/fixtures")

sourceSets["test"].resources.srcDir(versionFixtures)

dependencies {
    api(project(":core:api-common"))
    api(libs.retrofit)
    api(libs.okhttp)
    api(libs.serialization.json)
    api(libs.coroutines.core)
    implementation(libs.retrofit.serialization)
    testFixturesApi(libs.mockwebserver)
    testFixturesImplementation(libs.okhttp.tls)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.okhttp.tls)
}
