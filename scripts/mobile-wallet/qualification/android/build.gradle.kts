buildscript {
    dependencies {
        classpath(libs.kotlin.gradle.plugin)
    }
}

plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "example.wallet"
    compileSdk = 37
    packaging.resources.merges += "META-INF/LICENSE.md"
    defaultConfig {
        applicationId = "example.wallet.alpha"
        minSdk = 30
        targetSdk = 37
    }
    buildTypes.named("release") {
        isMinifyEnabled = true
        isShrinkResources = true
        proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        signingConfig = signingConfigs.getByName("debug")
    }
}

dependencies {
    implementation("id.walt.protocols:waltid-openid4vc-wallet-mobile:${providers.gradleProperty("sdkVersion").get()}")
}
