import org.gradle.api.artifacts.component.ProjectComponentIdentifier

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "ai.okou.android.feature.updates"
    testFixtures { enable = true }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        animationsDisabled = true
    }
}

androidComponents.onVariants { variant ->
    for (component in variant.components) {
        for (classpath in listOf(component.compileConfiguration, component.runtimeConfiguration)) {
            classpath.incoming.afterResolve {
                check(
                    resolutionResult.allComponents.none {
                        (it.id as? ProjectComponentIdentifier)?.projectPath == ":core:api"
                    },
                ) {
                    "APK updates must not depend on :core:api on $path"
                }
            }
        }
    }
}

dependencies {
    api(project(":core:network"))
    api(project(":core:ui"))
    implementation(project(":core:api-updates"))
    implementation(libs.core.ktx)
    implementation(libs.coroutines.android)
    implementation(libs.retrofit.serialization)
    implementation(libs.serialization.json)
    testImplementation(testFixtures(project(":core:network")))
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.robolectric)
    testImplementation(libs.test.core.ktx)
}
