plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "ai.okou.android.feature.artifacts"
    testFixtures { enable = true }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        animationsDisabled = true
    }
}

dependencies {
    api(project(":core:api"))
    api(project(":core:markdown"))
    api(project(":core:media"))
    api(project(":core:network"))
    api(project(":core:realtime"))
    api(project(":core:ui"))
    api(project(":core:workspace-cache"))
    api(libs.androidx.pdf.core)
    api(libs.lifecycle.viewmodel.ktx)
    implementation(project(":core:api-artifacts"))
    implementation(project(":core:chat"))
    implementation(libs.activity.compose)
    implementation(libs.androidx.pdf.compose)
    implementation(libs.androidx.pdf.document.service)
    implementation(libs.coroutines.android)
    implementation(libs.serialization.json)
    implementation(libs.snakeyaml.engine)
    implementation(libs.tomlj)
    debugImplementation(libs.compose.ui.test.manifest)
    testFixturesApi(libs.androidx.pdf.core)
    testFixturesApi(libs.mockwebserver)
    testFixturesImplementation(libs.core.ktx)
    testFixturesImplementation(testFixtures(project(":core:network")))
    testImplementation(testFixtures(project(":core:network")))
    testImplementation(testFixtures(project(":core:ui")))
    testImplementation(libs.activity.compose)
    testImplementation(libs.browser)
    testImplementation(libs.coil.network.okhttp)
    testImplementation(libs.coil.svg)
    testImplementation(libs.coil.video)
    testImplementation(libs.compose.ui.test)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.lifecycle.runtime.testing)
    testImplementation(libs.lifecycle.viewmodel.compose)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.robolectric)
    testImplementation(libs.sqlite.host)
    testImplementation(libs.test.core.ktx)
}
