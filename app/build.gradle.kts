import java.util.Properties

plugins {
    id("com.android.application")
}

val localProps = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}
val ovrSdkDir: String = localProps.getProperty("ovr.sdk.dir")
    ?: "${System.getProperty("user.home")}/SDKs/ovr_sdk_mobile_1.26.0"

android {
    namespace = "com.vuya"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.vuya"
        // Gear VR phones run Android 7.0 - 9.0.
        minSdk = 24
        targetSdk = 28
        versionCode = 1
        versionName = "1.0"

        ndk {
            // FFmpeg is built per ABI by scripts/build-ffmpeg.sh; every Gear VR phone on Android 7+ is arm64.
            abiFilters += "arm64-v8a"
        }
        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DOVR_SDK_DIR=$ovrSdkDir",
                    "-DFFMPEG_DIR=${rootProject.file("third_party/ffmpeg").absolutePath}",
                )
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += listOf("META-INF/versions/**", "META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
    }

    lint {
        // Gear VR devices top out at Android 9, so the app intentionally targets API 28.
        disable += "ExpiredTargetSdkVersion"
    }
}

dependencies {
    implementation("eu.agno3.jcifs:jcifs-ng:2.1.10")
    // NFSv3 client (Apache 2.0); brings Netty 3, commons-lang3 and slf4j.
    implementation("com.emc.ecs:nfs-client:1.1.0")
}
