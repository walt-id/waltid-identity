@file:OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)

plugins {
    id("waltid.mobile.base")
    id("waltid.mobile.sdk.documentation")
}

group = "id.walt.protocols"

kotlin {
    iosArm64()
    iosSimulatorArm64()

    explicitApi()
    abiValidation { binariesSource.set(org.jetbrains.kotlin.gradle.dsl.abi.BinariesSource.MAIN_COMPILATION) }
    sourceSets {
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(identityLibs.kotlinx.coroutines.test)
        }
        commonMain.dependencies {
            api(project(":waltid-libraries:protocols:waltid-openid4vc-wallet-mobile"))
            implementation(identityLibs.kotlinx.coroutines.core)
        }
    }
}
