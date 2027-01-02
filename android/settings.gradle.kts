import java.net.URI
import org.gradle.caching.http.HttpBuildCache

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

val mavenCentralMirrorUrl = providers.environmentVariable("OKOU_MAVEN_CENTRAL_MIRROR_URL").orNull

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        if (!mavenCentralMirrorUrl.isNullOrBlank()) {
            val mirrorUri = URI(mavenCentralMirrorUrl)
            maven {
                url = mirrorUri
                isAllowInsecureProtocol = mirrorUri.host == "127.0.0.1"
            }
        } else {
            mavenCentral()
        }
        exclusiveContent {
            forRepository {
                maven(
                    "https://raw.githubusercontent.com/rustls/rustls-platform-verifier/1aa691352a5e0c215210dfc9a3c2f2078639dc91/android-release-support/maven/",
                )
            }
            filter { includeModule("org.rustls", "rustls-platform-verifier") }
        }
        exclusiveContent {
            forRepository { maven("https://maven.artifacts.botiverse.dev") }
            filter { includeGroup("build.raft.mermaid") }
        }
    }
}

val remoteBuildCacheUrl = providers.environmentVariable("OKOU_GRADLE_REMOTE_CACHE_URL").orNull
val remoteBuildCachePush =
    providers.environmentVariable("OKOU_GRADLE_REMOTE_CACHE_PUSH").orNull == "true"

if (!remoteBuildCacheUrl.isNullOrBlank()) {
    val remoteUri = URI(remoteBuildCacheUrl)
    buildCache {
        remote<HttpBuildCache> {
            url = remoteUri
            isPush = remoteBuildCachePush
            isAllowInsecureProtocol = remoteUri.host == "127.0.0.1"
        }
    }
}

rootProject.name = "OkouAndroid"

include(":app")

include(":checks")

include(":core:database")

include(":core:action-cards")

include(":core:api")

include(":core:api-artifacts")

include(":core:api-browser")

include(":core:api-common")

include(":core:api-composer")

include(":core:api-connectors")

include(":core:api-mail")

include(":core:api-push")

include(":core:api-remote-devices")

include(":core:api-settings")

include(":core:api-updates")

include(":core:api-workflows")

include(":core:auth")

include(":core:chat")

include(":core:chat-cache")

include(":core:markdown")

include(":core:media")

include(":core:network")

include(":core:push")

include(":core:realtime")

include(":core:ui")

include(":core:workspace-cache")

include(":feature:account")

include(":feature:artifacts")

include(":feature:authenticated-web")

include(":feature:browser")

include(":feature:chat-list")

include(":feature:composer")

include(":feature:connectors")

include(":feature:conversation")

include(":feature:for-you")

include(":feature:home-screen")

include(":feature:mail")

include(":feature:play-updates")

include(":feature:remote-devices")

include(":feature:settings")

include(":feature:updates")

include(":feature:workflows")

include(":feature:workspace-selection")
