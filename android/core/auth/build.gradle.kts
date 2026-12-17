plugins { alias(libs.plugins.android.library) }

android {
    namespace = "ai.okou.android.core.auth"
    compileSdk = 37
    compileSdkMinor = 2
    buildToolsVersion = "37.0.0"
    defaultConfig { minSdk = 28 }
    androidResources { enable = false }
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
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    api(libs.coroutines.core)
    api(libs.lifecycle.viewmodel.ktx)
    implementation(project(":core:network"))
    implementation(libs.clerk.api)
    implementation(libs.coroutines.android)
    implementation(libs.okhttp)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.serialization.json)
}
