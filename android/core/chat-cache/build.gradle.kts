plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "ai.okou.android.core.chatcache"
    testFixtures { enable = true }
    testOptions { unitTests.isIncludeAndroidResources = true }
}

dependencies {
    api(project(":core:auth"))
    api(project(":core:chat"))
    api(project(":core:workspace-cache"))
    implementation(project(":core:database"))
    testFixturesApi(libs.sqlite.bundled)
    testFixturesImplementation(project(":core:database"))
    testFixturesImplementation(libs.test.core.ktx)
    testImplementation(testFixtures(project(":core:chat")))
    testImplementation(testFixtures(project(":core:network")))
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.sqlite.host)
    testImplementation(libs.test.core.ktx)
}
