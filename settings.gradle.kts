pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)

    repositories {
        google()
        mavenCentral()

        maven {
            url = uri("https://jitpack.io")
            content {
                includeGroup ("com.github.chrisbanes")
            }
        }

        // The SDK must carry an-tunnel (LinphoneTunnel); the linphone.org build has none, so org.linphone
        // never resolves from there. A local SDK build (-PLinphoneSdkBuildDir, its version set in
        // gradle/libs.versions.toml) comes first; otherwise sdk-maven/, filled by tools/import-sdk.sh.
        val localSdk = File("${providers.gradleProperty("LinphoneSdkBuildDir").get()}/maven_repository/org/linphone/linphone-sdk-android/maven-metadata.xml")
        if (localSdk.exists()) {
            val localSdkPath = providers.gradleProperty("LinphoneSdkBuildDir").get()
            println("Using locally built SDK from maven repository at ${localSdkPath}/maven_repository/")
            maven {
                name = "local linphone-sdk maven repository"
                url = uri(
                    "file://${localSdkPath}/maven_repository/"
                )
                content {
                    includeGroup("org.linphone")
                }
            }
        }
        maven {
            println("Using the an-tunnel SDK from sdk-maven/")
            name = "an-tunnel linphone-sdk"
            url = uri("file://${rootDir}/sdk-maven/")
            content {
                includeGroup("org.linphone")
            }
        }
    }
}

rootProject.name = "Linphone"
include(":app")
