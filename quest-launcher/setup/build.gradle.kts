plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "cz.orbit.setup"
    compileSdk = 35

    val releaseSigningConfigured = listOf(
        System.getenv("ORBIT_KEYSTORE"),
        System.getenv("ORBIT_KEYSTORE_PASSWORD"),
        System.getenv("ORBIT_KEY_PASSWORD"),
    ).all { !it.isNullOrBlank() }

    defaultConfig {
        applicationId = "cz.orbit.setup"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }
    signingConfigs {
        if (releaseSigningConfigured) {
            create("release") {
                storeFile = file(System.getenv("ORBIT_KEYSTORE"))
                storePassword = System.getenv("ORBIT_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ORBIT_KEY_ALIAS") ?: "orbit-agent"
                keyPassword = System.getenv("ORBIT_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            if (releaseSigningConfigured) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
    lint {
        checkReleaseBuilds = false
    }
}

kotlin {
    jvmToolchain(17)
}