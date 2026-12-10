plugins {
    kotlin("multiplatform") version "2.4.20"
    id("com.android.kotlin.multiplatform.library") version "9.3.3"
}

val sdk = "id.walt.protocols:waltid-openid4vc-wallet"
val sdkVersion = providers.gradleProperty("sdkVersion").get()

kotlin {
    android {
        namespace = "example.wallet.shared"
        compileSdk = 37
        minSdk = 30
    }
    listOf(iosArm64(), iosSimulatorArm64()).forEach {
        it.binaries.framework {
            baseName = "Consumer"
            isStatic = true
        }
    }

    sourceSets.commonMain.dependencies {
        implementation("$sdk-mobile:$sdkVersion")
        implementation("$sdk-custody-enterprise:$sdkVersion")
    }
    sourceSets.androidMain.dependencies { implementation("$sdk-recovery-blockstore:$sdkVersion") }
    sourceSets.iosMain.dependencies { implementation("$sdk-recovery-keychain:$sdkVersion") }
}
