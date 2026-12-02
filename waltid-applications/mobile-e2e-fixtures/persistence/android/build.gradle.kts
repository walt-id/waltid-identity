buildscript {
    repositories { google(); mavenCentral() }
    dependencies { classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.20") }
}
plugins { id("com.android.application") version "9.3.3" }

val backend = providers.gradleProperty("backend").get()
require(backend in setOf("host", "builtin"))
android {
    namespace = "id.walt.persistence.consumer"
    compileSdk = 37
    defaultConfig {
        applicationId = "id.walt.persistence.consumer"
        minSdk = 30
        targetSdk = 37
        versionCode = 1
        versionName = "1"
    }
    sourceSets["main"].kotlin.directories.add("src/$backend/kotlin")
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    packaging.resources.excludes += setOf("META-INF/DEPENDENCIES", "META-INF/AL2.0", "META-INF/LGPL2.1")
    packaging.resources.merges += setOf("META-INF/LICENSE.md", "META-INF/versions/9/OSGI-INF/MANIFEST.MF")
}
dependencies {
    val module = if (backend == "builtin") "waltid-openid4vc-wallet-mobile" else "waltid-openid4vc-wallet-mobile-core"
    implementation("id.walt.protocols:$module:${providers.gradleProperty("walletVersion").get()}")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
}
