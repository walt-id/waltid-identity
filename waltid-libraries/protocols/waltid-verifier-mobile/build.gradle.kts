@file:OptIn(ExperimentalAbiValidation::class)

import org.jetbrains.kotlin.gradle.dsl.abi.BinariesSource
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType
import org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFramework

plugins {
    id("waltid.mobile.library")
    id("waltid.mobile.sdk.documentation")
    alias(identityLibs.plugins.skie)
}

group = "id.walt.protocols"

waltidMobile {
    androidNamespace.set("id.walt.verifier.mobile")
}

skie {
    analytics { enabled.set(false) }
    build { produceDistributableFramework() }
}

kotlin {
    explicitApi()
    abiValidation { binariesSource.set(BinariesSource.MAIN_COMPILATION) }

    if (enableIosBuild) {
        val framework = XCFramework("VerifierCore")
        targets.withType<KotlinNativeTarget>().configureEach {
            binaries.framework {
                baseName = "VerifierCore"
                isStatic = true
                binaryOption("bundleId", "id.walt.verifier.core")
                if (buildType == NativeBuildType.RELEASE) binaryOption("smallBinary", "true")
                framework.add(this)
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            api(identityLibs.kotlinx.coroutines.core)
            implementation(identityLibs.kotlinx.serialization.cbor)
            implementation(project(":waltid-libraries:crypto:waltid-cose"))
            implementation(project(":waltid-libraries:credentials:waltid-mdoc-proximity"))
            implementation(project(":waltid-libraries:credentials:waltid-mdoc-proximity-mobile"))
            implementation(project(":waltid-libraries:credentials:waltid-credential-status"))
            implementation(project(":waltid-libraries:crypto:waltid-x509"))
            implementation(project(":waltid-libraries:web:waltid-web-data-fetching"))
            implementation(identityLibs.bundles.waltid.ktor.client)
        }
        if (enableAndroidBuild) {
            androidMain.dependencies {
                implementation(project(":waltid-libraries:crypto:waltid-crypto2"))
            }
        }
        commonTest { kotlin.srcDir("../../credentials/waltid-mdoc-proximity/src/commonTestFixtures/kotlin") }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(identityLibs.kotlinx.coroutines.test)
            implementation(identityLibs.kotlinx.serialization.json)
            implementation(identityLibs.ktor.client.mock)
            implementation(project(":waltid-libraries:credentials:waltid-status-list"))
        }
    }
}
