plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "ai.okou.android.feature.account"
    testOptions {
        unitTests.isIncludeAndroidResources = true
        animationsDisabled = true
    }
}

dependencies {
    api(project(":core:auth"))
    implementation(project(":core:ui"))
    implementation(libs.clerk.api)
    implementation(libs.clerk.ui)
    implementation(libs.coroutines.android)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.viewmodel.ktx)
    debugImplementation(libs.compose.ui.test.manifest)
    testImplementation(testFixtures(project(":core:ui")))
    testImplementation(libs.activity.compose)
    testImplementation(libs.compose.ui.test)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.test.core.ktx)
}
