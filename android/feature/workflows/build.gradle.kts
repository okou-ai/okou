plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "ai.okou.android.feature.workflows"
    testOptions {
        unitTests.isIncludeAndroidResources = true
        animationsDisabled = true
    }
}

dependencies {
    api(project(":core:network"))
    api(project(":core:ui"))
    api(libs.lifecycle.viewmodel.ktx)
    implementation(project(":core:action-cards"))
    implementation(project(":core:api-workflows"))
    implementation(libs.activity.compose)
    implementation(libs.coroutines.android)
    implementation(libs.uuid.creator)
    debugImplementation(libs.compose.ui.test.manifest)
    testImplementation(testFixtures(project(":core:network")))
    testImplementation(testFixtures(project(":core:ui")))
    testImplementation(libs.compose.ui.test)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.robolectric)
    testImplementation(libs.serialization.json)
}
