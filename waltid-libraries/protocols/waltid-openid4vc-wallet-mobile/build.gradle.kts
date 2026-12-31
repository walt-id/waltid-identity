@file:OptIn(
    ExperimentalAbiValidation::class,
    org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class,
)

import app.cash.sqldelight.gradle.SqlDelightTask
import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.KotlinMultiplatformAndroidComponentsExtension
import org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFramework
import org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFrameworkTask
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType
import org.jetbrains.kotlin.gradle.dsl.abi.BinariesSource
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

plugins {
    id("waltid.mobile.library")
    id("waltid.mobile.sdk.documentation")
    alias(identityLibs.plugins.skie)
    alias(identityLibs.plugins.sqldelight)
}

group = "id.walt.protocols"

// The native Swift adapter needs these Objective-C exports. They stay in the checked KLIB ABI.
dokka {
    dokkaSourceSets.configureEach {
        perPackageOption {
            matchingRegex.set("""id\.walt\.wallet2\.mobile\.swiftinterop(\..*)?""")
            suppress.set(true)
        }
    }
}

waltidMobile {
    androidNamespace.set("id.walt.wallet2.mobile")
}

skie {
    analytics {
        enabled.set(false)
    }

    build {
        produceDistributableFramework()
    }
}

// Physical classes, reader dependency, host components and APK identity are opt-in together.
val enableProximityPhysicalTests = providers.gradleProperty("enableProximityPhysicalTests").orNull == "true"
val enableWalletSdkPhysicalFixtures = providers.gradleProperty("enableWalletSdkPhysicalFixtures").orNull == "true"
if (enableProximityPhysicalTests) require(enableAndroidBuild) { "Physical test APK requires enableAndroidBuild=true" }
if (enableWalletSdkPhysicalFixtures) require(enableIosBuild) { "Physical fixture framework requires enableIosBuild=true" }
if (enableProximityPhysicalTests || enableWalletSdkPhysicalFixtures) {
    require(listOf("CI", "GITHUB_ACTIONS", "GITLAB_CI", "BUILD_BUILDID", "JENKINS_URL", "TEAMCITY_VERSION")
        .none { providers.environmentVariable(it).isPresent }) { "Physical tests cannot be enabled in CI" }
}

kotlin {
    explicitApi()

    abiValidation {
        binariesSource.set(BinariesSource.MAIN_COMPILATION)
    }

    if (enableIosBuild) {
        swiftPMDependencies {
            iosMinimumDeploymentTarget.set("15.4")
            swiftPackage(
                url = url("https://github.com/sqlcipher/SQLCipher.swift.git"),
                version = exact(identityLibs.versions.sqlcipher.swift.get()),
                products = listOf(
                    product(
                        "SQLCipher",
                        platforms = setOf(iOS()),
                        importedClangModules = setOf("SQLCipher"),
                    ),
                ),
            )
        }

        val walletCoreXcFramework = XCFramework("WalletCore")

        targets.withType<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget>().configureEach {
            binaries.framework {
                baseName = "WalletCore"
                isStatic = true
                binaryOption("bundleId", "id.walt.wallet.core")
                if (buildType == NativeBuildType.RELEASE) {
                    binaryOption("smallBinary", "true")
                }
                walletCoreXcFramework.add(this)
            }

        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(identityLibs.ktor.serialization.kotlinx.json)
            implementation(identityLibs.ktor.client.content.negotiation)
            implementation(identityLibs.whyoleg.cryptography.random)
            implementation(identityLibs.cryptography.core)
            api(identityLibs.kotlinx.io.core)
            api(project(":waltid-libraries:protocols:waltid-openid4vc-wallet"))
            implementation(project(":waltid-libraries:crypto:waltid-crypto2-signum"))
            implementation(identityLibs.sqldelight.runtime)
            api(project(":waltid-libraries:waltid-did"))
            implementation(project(":waltid-libraries:credentials:waltid-mdoc-proximity"))
            api(project(":waltid-libraries:credentials:waltid-mdoc-reader-trust"))
            api(project(":waltid-libraries:credentials:waltid-mdoc-proximity-mobile"))
            implementation(project(":waltid-libraries:crypto:waltid-x509"))
            implementation(identityLibs.kotlinx.coroutines.core)
            implementation(identityLibs.kotlinx.serialization.json)
            implementation(identityLibs.kotlinx.datetime)
            implementation(identityLibs.kotlincrypto.hash.sha2)
            implementation(identityLibs.kotlincrypto.macs.hmac.sha2)
            implementation(identityLibs.ktor.client.core)
        }
        commonTest {
            kotlin.srcDir("src/testFixtures/kotlin")
            kotlin.srcDir("../../credentials/waltid-registration-certificates/src/commonTestFixtures/kotlin")
            kotlin.srcDir("src/scaTestFixtures/kotlin")
            kotlin.srcDir("src/issuanceTestFixtures/kotlin")
            kotlin.srcDir("../../sdjwt/waltid-sdjwt/src/typeMetadataTestFixtures/kotlin")
            kotlin.srcDir("../../credentials/waltid-mdoc-proximity/src/commonTestFixtures/kotlin")
            kotlin.srcDir("../../crypto/waltid-x509/src/commonTestFixtures/kotlin")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(project(":waltid-libraries:credentials:waltid-digital-credentials-examples"))
            implementation(project(":waltid-libraries:protocols:waltid-18013-7-verifier"))
            implementation(identityLibs.kotlinx.coroutines.test)
            implementation(identityLibs.ktor.client.core)
            implementation(identityLibs.ktor.client.mock)
            implementation(identityLibs.kotlinx.serialization.json)
        }
        if (enableAndroidBuild) {
            androidMain.dependencies {
                api(identityLibs.androidx.fragment)
                implementation(identityLibs.androidx.biometric)
                implementation(identityLibs.androidx.lifecycle.runtime)
                implementation(identityLibs.ktor.client.okhttp)
                implementation(identityLibs.sqldelight.android.driver)
                implementation(identityLibs.sqlcipher.android)
                implementation(identityLibs.androidx.credentials.registry.mdoc)
                implementation(identityLibs.androidx.credentials.registry.openid)
                implementation(identityLibs.androidx.credentials.registry.sdjwtvc)
                implementation(identityLibs.androidx.credentials.registry.provider)
                implementation(identityLibs.androidx.credentials.registry.provider.play.services)
                // The ISO 18013-7 Annex C matcher is a vendored WASM binary, not a dependency:
                // ANNEX-C-MATCHER.md records its origin and how to refresh it.
            }
            val androidHostTest = getByName("androidHostTest") {
                kotlin.srcDir("../../credentials/waltid-credential-status/src/jvmTestFixtures/kotlin")
                dependencies {
                    implementation(project(":waltid-libraries:credentials:waltid-status-list"))
                    implementation(kotlin("test"))
                    implementation(identityLibs.junit)
                    implementation(identityLibs.robolectric)
                    implementation(identityLibs.sqldelight.sqlite.driver)
                    // Independent reader oracle; never part of the published wallet runtime.
                    implementation(identityLibs.multipaz.jvm)
                    implementation(identityLibs.nimbus.jose.jwt)
                }
            }
        }
        if (enableIosBuild) {
            iosMain.dependencies {
                implementation(identityLibs.ktor.client.darwin)
                implementation(identityLibs.sqldelight.native.driver)
                implementation(identityLibs.signum.indispensable)
                implementation(identityLibs.signum.supreme)
            }
            iosTest {
                kotlin.srcDir("src/recoveryTest/kotlin")
                if (providers.gradleProperty("enableIosRecoveryTests").orNull == "true") {
                    kotlin.srcDir("src/iosRecoveryTest/kotlin")
                }
                dependencies {
                    implementation(project(":waltid-libraries:protocols:waltid-openid4vc-wallet-recovery-keychain"))
                }
            }
        }
        if (enableAndroidBuild) {
            val androidDeviceTest = getByName("androidDeviceTest") {
                kotlin.srcDir("src/testFixtures/kotlin")
                kotlin.srcDir("../../../waltid-services/waltid-openid4vp-conformance-runners/src/deviceShared/kotlin")
                kotlin.srcDir("src/scaTestFixtures/kotlin")
                if (enableProximityPhysicalTests) {
                    kotlin.srcDir("src/physicalDeviceTest/kotlin")
                    kotlin.srcDir("src/physicalTestFixtures/kotlin")
                    kotlin.srcDir("src/androidHostTest/kotlin/id/walt/wallet2/mobile/peer")
                    dependencies { implementation(identityLibs.multipaz.android) }
                }
                kotlin.srcDir("src/recoveryTest/kotlin")
                dependencies {
                    implementation(project(":waltid-libraries:protocols:waltid-openid4vc-wallet-recovery-blockstore"))
                    implementation(kotlin("test"))
                    implementation(project(":waltid-libraries:protocols:waltid-mobile-test-utils"))
                    implementation(identityLibs.kotlinx.coroutines.test)
                    implementation(identityLibs.androidx.test.runner)
                    implementation(identityLibs.androidx.test.ext.junit)
                    implementation(identityLibs.androidx.test.uiautomator)
                    implementation(identityLibs.ktor.client.android)
                    implementation(identityLibs.ktor.client.mock)
                    implementation(identityLibs.oshai.kotlinlogging)
                }
            }
        }
    }

    if (enableIosBuild && enableWalletSdkPhysicalFixtures) {
        val physicalFramework = XCFramework("WalletCorePhysicalFixtures")
        val iosProductionSources = sourceSets.getByName("iosMain")
        targets.withType<KotlinNativeTarget>().matching { it.name in setOf("iosArm64", "iosSimulatorArm64") }.configureEach {
            val fixtures = compilations.create("physicalFixtures") {
                defaultSourceSet {
                    dependsOn(iosProductionSources)
                    kotlin.srcDir("src/physicalTestFixtures/kotlin")
                    kotlin.srcDir("src/iosPhysicalFixtures/kotlin")
                    kotlin.srcDir("src/scaTestFixtures/kotlin")
                    dependencies { implementation(identityLibs.ktor.client.mock) }
                }
            }
            binaries.framework("physicalFixtures", listOf(NativeBuildType.RELEASE)) {
                compilation = fixtures
                baseName = "WalletCore"
                isStatic = true
                binaryOption("bundleId", "id.walt.wallet.core.physical-fixtures")
                physicalFramework.add(this)
            }
        }
        tasks.named<XCFrameworkTask>("assembleWalletCorePhysicalFixturesReleaseXCFramework") {
            baseName = providers.provider { "WalletCore" }
            outputDir = layout.buildDirectory.dir("physical-fixtures/XCFrameworks").get().asFile
        }
    }

    // A separate simulator binary compiles the unchanged SDK sources with native bridge fixtures.
    // It never replaces the publishable WalletCore framework or enters ordinary build/test tasks.
    if (enableIosBuild && providers.gradleProperty("enableWalletSdkBridgeFixtures").orNull == "true") {
        val bridgeFramework = XCFramework("WalletCoreBridgeFixtures")
        val iosProductionSources = sourceSets.getByName("iosMain")
        targets.named<KotlinNativeTarget>("iosSimulatorArm64") {
            val fixtures = compilations.create("bridgeFixtures") {
                defaultSourceSet {
                    dependsOn(iosProductionSources)
                    kotlin.srcDir("src/iosBridgeFixtures/kotlin")
                    kotlin.srcDir("src/scaTestFixtures/kotlin")
                    kotlin.srcDir("src/issuanceTestFixtures/kotlin")
                    dependencies { implementation(identityLibs.ktor.client.mock) }
                }
            }
            binaries.framework("bridgeFixtures", listOf(NativeBuildType.RELEASE)) {
                compilation = fixtures
                baseName = "WalletCore"
                isStatic = true
                binaryOption("bundleId", "id.walt.wallet.core.bridge-fixtures")
                bridgeFramework.add(this)
            }
        }
        tasks.named<XCFrameworkTask>("assembleWalletCoreBridgeFixturesReleaseXCFramework") {
            baseName = providers.provider { "WalletCore" }
            outputDir = layout.buildDirectory.dir("bridge-fixtures/XCFrameworks").get().asFile
        }
    }
}

sqldelight {
    linkSqlite.set(false)

    databases {
        create("WalletPersistenceDatabase") {
            packageName.set("id.walt.wallet2.persistence.db")
        }
    }
}

// SQLDelight 2.4 emits public declarations even for a private schema. Kotlin/Native
// consumers can import transitive implementation dependencies, so narrow the
// generated top-level types in the producing task before caching its output.
tasks.withType<SqlDelightTask>().configureEach {
    doLast {
        val files = outputs.files.asFileTree.matching { include("**/*.kt") }
        val required = setOf("WalletPersistenceDatabase", "WalletPersistenceDatabaseImpl", "WalletPersistenceQueries")
        check(files.map { it.nameWithoutExtension }.containsAll(required)) { "Missing generated wallet database files" }
        for (file in files) {
            val name = file.nameWithoutExtension
            val source = file.readText()
            val narrowed = if (name == "WalletPersistenceDatabaseImpl") {
                check("private class $name(" in source) { "Expected a private SQLDelight implementation in $file" }
                source
            } else {
                val type = listOf("class $name(", "data class $name(", "interface $name : ")
                    .singleOrNull { "\npublic $it" in source }
                    ?: error("Unexpected SQLDelight declaration in $file")
                source.replaceFirst("\npublic $type", "\ninternal $type")
            }
            check(narrowed.lineSequence().none { it.startsWith("public ") }) { "Public SQLDelight declaration in $file" }
            if (narrowed != source) file.writeText(narrowed)
        }
    }
}

tasks.withType<Test>().configureEach {
    if (name == "testAndroidHostTest") {
        useJUnit()
    }
}

// Android KMP device tests package the primary test manifest without static overlays.
// Attach the two disposable components only to the opted-in instrumentation APK.
abstract class AddPhysicalTestComponents : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE)
    abstract val merged: RegularFileProperty

    @get:InputFile @get:PathSensitive(PathSensitivity.NONE)
    abstract val physical: RegularFileProperty

    @get:OutputFile
    abstract val output: RegularFileProperty

    @TaskAction
    fun appendComponents() {
        val parser = DocumentBuilderFactory.newNSInstance().newDocumentBuilder()
        val target = parser.parse(merged.get().asFile)
        val application = target.getElementsByTagName("application").item(0)
        val additions = parser.parse(physical.get().asFile).getElementsByTagName("application").item(0).childNodes
        for (index in 0 until additions.length) {
            application.appendChild(target.importNode(additions.item(index), true))
        }
        TransformerFactory.newInstance().newTransformer().transform(DOMSource(target), StreamResult(output.get().asFile))
    }
}

// Configured through the typed extension rather than the `android`/`androidComponents` script
// accessors, because those are generated only when the Android plugin is applied, and this module is
// also built with `enableAndroidBuild=false` for iOS.
if (enableAndroidBuild) extensions.configure<KotlinMultiplatformAndroidComponentsExtension>("androidComponents") {
    // Asset and resource processing is off by default for Android KMP libraries, and required for
    // `androidMain/assets` to be packaged into the AAR at all. See the matcher provenance docs.
    finalizeDsl { android ->
        android.androidResources.enable = true
    }

    // The host tests read the matcher through the asset API, which still passes when the published AAR
    // carries no assets at all, so assert on the artifact itself.
    onVariants { variant ->
        if (enableProximityPhysicalTests) variant.deviceTests.values.forEach { physical ->
            physical.applicationId.set("id.walt.proximity.physical")
            val components = tasks.register<AddPhysicalTestComponents>("addPhysicalTestComponents") {
                this.physical.set(layout.projectDirectory.file("src/physicalDeviceTest/AndroidManifest.xml"))
            }
            physical.artifacts.use(components)
                .wiredWithFiles(AddPhysicalTestComponents::merged, AddPhysicalTestComponents::output)
                .toTransform(SingleArtifact.MERGED_MANIFEST)
            physical.sources.res?.addStaticSourceDirectory("src/physicalDeviceTest/res")
        }
        val aar = variant.artifacts.get(SingleArtifact.AAR)
        val matcherPath = "assets/id/walt/wallet2/mobile"
        val assets = layout.projectDirectory.dir("src/androidMain/$matcherPath")
        val verifyMatcherPackaging = tasks.register("verifyMatcherPackaging") {
            description = "Checks that the AAR carries each vendored matcher and notice unchanged."
            inputs.file(aar).withPropertyName("aar")
            inputs.dir(assets).withPropertyName("matchers")
            doLast {
                ZipFile(aar.get().asFile).use { zip ->
                    val files = listOf("identitycredentialmatcher", "issuance", "openid4vpmatcher")
                        .flatMap { listOf("$it.wasm", "NOTICE-$it.txt") }
                    for (file in files) {
                        val path = "$matcherPath/$file"
                        val entry = requireNotNull(zip.getEntry(path)) { "AAR is missing $path" }
                        val packaged = zip.getInputStream(entry).use { it.readBytes() }
                        require(packaged.contentEquals(assets.file(file).asFile.readBytes())) { "AAR changed $path" }
                    }
                }
            }
        }
        tasks.named("check") { dependsOn(verifyMatcherPackaging) }
    }
}

if (enableAndroidBuild) {
    val fixture = layout.projectDirectory.dir("../../../waltid-applications/waltid-wallet-demo-test-fixtures/key-attestation")
    extra["demoKeyAttestationFixture"] = fixture
    apply(from = fixture.file("sources.gradle.kts"))
    val demoKeyAttestationSources = extra["demoKeyAttestationSources"]
    kotlin.sourceSets.named("androidDeviceTest") { kotlin.srcDirs(demoKeyAttestationSources) }

    extra["demoApplications"] = fixture.dir("../..")
    apply(from = fixture.file("../transaction-data/sources.gradle.kts"))
    val transactionSources = extra["demoTransactionSources"]
    kotlin.sourceSets.named("androidDeviceTest") { kotlin.srcDirs(transactionSources) }
}
