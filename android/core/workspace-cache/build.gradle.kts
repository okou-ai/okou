plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "ai.okou.android.core.workspacecache"
    androidResources { enable = false }
    testOptions { unitTests.isIncludeAndroidResources = true }
}

dependencies {
    api(libs.coroutines.core)
    api(libs.serialization.json)
    implementation(project(":core:network"))
    testImplementation(testFixtures(project(":core:network")))
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
}
