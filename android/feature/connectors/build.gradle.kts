plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "ai.okou.android.feature.connectors"
    testFixtures { enable = true }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        animationsDisabled = true
    }
}

dependencies {
    api(project(":core:action-cards"))
    api(project(":core:api"))
    api(project(":core:network"))
    api(project(":core:realtime"))
    api(project(":core:ui"))
    api(project(":core:workspace-cache"))
    api(libs.lifecycle.viewmodel.ktx)
    implementation(project(":core:api-connectors"))
    implementation(project(":core:chat"))
    implementation(libs.activity.compose)
    implementation(libs.coil.compose)
    implementation(libs.coil.svg)
    implementation(libs.commonmark)
    implementation(libs.core.ktx)
    implementation(libs.coroutines.android)
    implementation(libs.coroutines.play.services)
    implementation(libs.exifinterface)
    implementation(libs.play.services.auth)
    implementation(libs.play.services.base)
    debugImplementation(libs.compose.ui.test.manifest)
    testFixturesApi(libs.mockwebserver)
    testFixturesImplementation(testFixtures(project(":core:network")))
    testImplementation(libs.compose.ui.test)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.robolectric)
    testImplementation(libs.test.core.ktx)
    testImplementation(testFixtures(project(":core:network")))
    testImplementation(testFixtures(project(":core:ui")))
}
