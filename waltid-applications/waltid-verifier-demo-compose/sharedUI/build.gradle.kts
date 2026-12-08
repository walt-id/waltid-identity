import com.android.build.api.variant.KotlinMultiplatformAndroidComponentsExtension
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    id("waltid.mobile.library")
    alias(identityLibs.plugins.compose.multiplatform)
    kotlin("plugin.compose")
}

waltidMobile {
    androidNamespace.set("id.walt.verifierdemo.compose")
}

kotlin {
    targets.withType<KotlinNativeTarget>().configureEach {
        binaries.framework {
            baseName = "VerifierDemoUI"
            isStatic = true
        }
    }
    sourceSets {
        commonMain.dependencies {
            implementation(project(":waltid-libraries:protocols:waltid-verifier-mobile"))
            implementation(identityLibs.compose.runtime)
            implementation(identityLibs.compose.foundation)
            implementation(identityLibs.compose.ui)
            implementation(identityLibs.compose.material3)
            implementation(identityLibs.compose.material.icons.core)
            implementation(identityLibs.compose.resources)
            implementation(identityLibs.coil.compose)
            implementation(identityLibs.easyqrscan)
            implementation(identityLibs.kotlinx.coroutines.core)
        }
        commonTest.dependencies { implementation(kotlin("test")) }
        if (enableAndroidBuild) {
            androidMain.dependencies { implementation(identityLibs.androidx.activity.compose) }
            getByName("androidHostTest").dependencies {
                implementation(identityLibs.junit)
                implementation(identityLibs.robolectric)
                implementation(identityLibs.compose.ui.test)
            }
        }
    }
}

compose.resources {
    packageOfResClass = "id.walt.verifierdemo.resources"
}

// Package Compose vector drawables in the Android KMP library's assets.
if (enableAndroidBuild) {
    extensions.configure<KotlinMultiplatformAndroidComponentsExtension>("androidComponents") {
        finalizeDsl { android -> android.androidResources.enable = true }
    }
}

// Robolectric installs the Android runtime through its JUnit 4 runner.
tasks.withType<Test>().configureEach {
    if (name == "testAndroidHostTest") useJUnit()
}
