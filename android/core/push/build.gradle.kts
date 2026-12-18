plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "ai.okou.android.core.push"
    compileSdk = 37
    compileSdkMinor = 2
    buildToolsVersion = "37.0.0"
    defaultConfig { minSdk = 28 }
    buildFeatures {
        buildConfig = false
        resValues = false
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint {
        warningsAsErrors = true
        // Upstream releases can change version suggestions without a source change.
        informational += "NewerVersionAvailable"
        informational += "GradleDependency"
        informational += "AndroidGradlePluginVersion"
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        animationsDisabled = true
    }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    api(project(":core:auth"))
    api(project(":core:network"))
    api(libs.coroutines.core)
    implementation(project(":core:api-push"))
    implementation(libs.core.ktx)
    implementation(libs.coroutines.android)
    implementation(libs.coroutines.play.services)
    implementation(libs.datastore.preferences.core)
    implementation(libs.firebase.messaging)
    implementation(libs.okhttp)
    implementation(libs.play.services.base)
    implementation(libs.serialization.json)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.robolectric)
    testImplementation(libs.test.core.ktx)
}
