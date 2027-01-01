plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "ai.okou.android.feature.homescreen"
    androidResources { enable = false }
    testFixtures { enable = true }
}

dependencies {
    api(project(":core:auth"))
    api(project(":core:chat"))
    api(project(":core:push"))
    api(libs.coroutines.core)
    implementation(project(":core:network"))
    implementation(libs.datastore.preferences.core)
    implementation(libs.serialization.json)
    testFixturesApi(project(":core:auth"))
    testFixturesApi(project(":core:chat"))
    testFixturesApi(project(":core:push"))
    testFixturesApi(libs.coroutines.test)
    testFixturesApi(libs.datastore.preferences.core)
    testFixturesImplementation(testFixtures(project(":core:chat")))
    testImplementation(testFixtures(project(":core:chat")))
    testImplementation(testFixtures(project(":core:network")))
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
}
