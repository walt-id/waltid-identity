import io.ktor.plugin.features.*
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.CertificateFactory

plugins {
    id("waltid.ktorbackend")
    id("waltid.ktordocker")
}

group = "id.walt"

dependencies {
    api(project(":waltid-services:waltid-service-commons"))

    /* -- KTOR -- */

    // Ktor server
    implementation(identityLibs.ktor.server.core)
    implementation(identityLibs.ktor.server.auth)
    implementation(identityLibs.ktor.server.sessions)
    implementation(identityLibs.ktor.server.authjwt)
    implementation(identityLibs.ktor.server.auto.head.response)
    implementation(identityLibs.ktor.server.double.receive)
    implementation(identityLibs.ktor.server.host.common)
    implementation(identityLibs.ktor.server.status.pages)
    implementation(identityLibs.ktor.server.compression)
    implementation(identityLibs.ktor.server.cors)
    implementation(identityLibs.ktor.server.forwarded.header)
    implementation(identityLibs.ktor.server.call.logging)
    implementation(identityLibs.ktor.server.call.id)
    implementation(identityLibs.ktor.server.content.negotiation)
    implementation(identityLibs.ktor.server.cio)
    implementation(identityLibs.ktor.server.sse)

    // Ktor client
    implementation(identityLibs.ktor.client.core)
    implementation(identityLibs.ktor.client.serialization)
    implementation(identityLibs.ktor.client.content.negotiation)
    implementation(identityLibs.ktor.client.json)
    implementation(identityLibs.ktor.client.java)
    implementation(identityLibs.ktor.client.cio)
    implementation(identityLibs.ktor.client.logging)


    /* -- Kotlin -- */

    // Kotlinx.serialization
    implementation(identityLibs.ktor.serialization.kotlinx.json)

    // Date
    implementation(identityLibs.kotlinx.datetime)

    // Coroutines
    implementation(identityLibs.kotlinx.coroutines.core)

    /* -- Misc --*/


    // Config
    implementation(identityLibs.hoplite.core)
    implementation(identityLibs.hoplite.hocon)

    // Logging
    implementation(identityLibs.oshai.kotlinlogging)
    implementation(identityLibs.slf4j.julbridge)
    implementation(identityLibs.klogging)
    implementation(identityLibs.slf4j.klogging)
    implementation(identityLibs.ktor.conformance.encoding)
    implementation(identityLibs.playwright) {
        exclude(group = "org.junit.jupiter")
        exclude(group = "org.junit.platform")
        exclude(group = "org.opentest4j")
        exclude(group = "org.slf4j", module = "slf4j-simple")
    }

    // Test

    implementation(identityLibs.nimbus.jose.jwt)

    implementation(identityLibs.kotlintest)
    testImplementation(identityLibs.kotlinx.coroutines.test)
    testImplementation(identityLibs.ktor.client.mock)
    testImplementation(identityLibs.bouncycastle.pkix)
    testImplementation(project(":waltid-libraries:credentials:waltid-status-list"))
    implementation(project(":waltid-libraries:protocols:waltid-openid4vp-wallet"))
    implementation(project(":waltid-libraries:credentials:waltid-holder-policies"))

    implementation(project(":waltid-services:waltid-service-commons-test"))
    implementation(project(":waltid-services:waltid-verifier-api2"))
    // Wallet2 is started in-process for the wallet conformance runs, like Verifier2 is
    implementation(project(":waltid-services:waltid-wallet-api2"))
    // Used directly to mint the credential provisioned into the wallet under test
    api(project(":waltid-libraries:sdjwt:waltid-sdjwt"))
    // Used directly to issue the mdoc provisioned into the wallet under test
    api(project(":waltid-libraries:credentials:waltid-mdoc-credentials2"))

    api(project(":waltid-libraries:credentials:waltid-dcql"))
    api(project(":waltid-libraries:credentials:waltid-digital-credentials"))
    api(project(":waltid-libraries:credentials:waltid-verification-policies2"))
    api(project(":waltid-libraries:protocols:waltid-openid4vp"))
    api(project(":waltid-libraries:protocols:waltid-openid4vp-verifier"))
    // Used directly to derive x509_hash client identifiers, so declared rather than relied on transitively
    api(project(":waltid-libraries:protocols:waltid-openid4vp-clientidprefix"))
    // Used directly to mint the test attester's certificate chain for HAIP client attestation
    api(project(":waltid-libraries:crypto:waltid-x509"))
    // Used directly for client attestation JWT claim and type constants
    api(project(":waltid-libraries:protocols:waltid-openid4vci"))
    api(project(":waltid-libraries:protocols:waltid-openid4vp-verifier-openapi"))
    implementation(project(":waltid-libraries:web:waltid-ktor-notifications"))
}

// Reuse the verifier's ephemeral mDL issuer and loopback status-list fixtures.
sourceSets.test {
    kotlin.srcDir("../../waltid-libraries/credentials/waltid-credential-status/src/jvmTestFixtures/kotlin")
}

application {
    mainClass.set("id.walt.openid4vp.conformance.MainKt")
}

ktor {
    docker {
        portMappings.set(
            listOf(
                DockerPortMapping(7003, 7003, DockerPortMappingProtocol.TCP)
            )
        )
    }
}

val conformanceTruststorePath = providers.environmentVariable("CONFORMANCE_TRUSTSTORE_PATH")
    .orElse(file("conformance-truststore.jks").absolutePath)
val conformanceTruststorePassword = providers.environmentVariable("CONFORMANCE_TRUSTSTORE_PASSWORD")
    .orElse("changeit")

val skipLiveConformance = (
    (providers.gradleProperty("skipLiveConformance").orNull) ?: System.getenv("SKIP_LIVE_CONFORMANCE")
).equals("true", ignoreCase = true)

// The committed truststore matches the docker-compose flow, where
// run-issuer-conformance-local.sh generates its own nginx certificate and imports it.
// A devenv-based suite instead terminates TLS with an mkcert certificate, whose root CA lives at
// <conformance-suite>/.devenv/state/mkcert/rootCA.pem. Point CONFORMANCE_EXTRA_CA_PEM at that file
// (or any other PEM) to have it trusted in addition to the committed anchors.
val conformanceExtraCaPem = providers.environmentVariable("CONFORMANCE_EXTRA_CA_PEM")
    // A devenv-run suite keeps its mkcert root CA inside its own checkout, so look there when the
    // variable is not set. Saves passing CONFORMANCE_EXTRA_CA_PEM on every single run.
    .orElse(
        providers.provider {
            sequenceOf("conformance-suite", "../conformance-suite")
                .map { rootDir.resolve("$it/.devenv/state/mkcert/rootCA.pem") }
                .firstOrNull { it.isFile }
                ?.absolutePath
        }
    )
val derivedConformanceTruststore = layout.buildDirectory.file("conformance/conformance-truststore.jks")

val prepareConformanceTruststore = tasks.register("prepareConformanceTruststore") {
    group = "verification"
    description = "Derive a test truststore that additionally trusts CONFORMANCE_EXTRA_CA_PEM."

    // Captured as locals so the task actions stay configuration-cache compatible
    // (referencing build-script members such as file(..) or logger would capture the script).
    val basePath = conformanceTruststorePath
    val extraCaPath = conformanceExtraCaPem
    val password = conformanceTruststorePassword
    val output = derivedConformanceTruststore

    onlyIf { extraCaPath.isPresent }

    inputs.files(basePath, extraCaPath).withPropertyName("trustSources")
    inputs.property("truststorePassword", password)
    outputs.file(output)

    doLast {
        val extraCa = File(extraCaPath.get())
        require(extraCa.isFile) { "CONFORMANCE_EXTRA_CA_PEM does not point at a file: $extraCa" }

        val secret = password.get().toCharArray()
        val store = KeyStore.getInstance("JKS").apply {
            File(basePath.get()).inputStream().use { load(it, secret) }
        }
        // A PEM may carry a whole chain, so import every certificate it contains.
        extraCa.inputStream().buffered().use { pem ->
            CertificateFactory.getInstance("X.509").generateCertificates(pem)
        }.forEachIndexed { index, certificate ->
            store.setCertificateEntry("conformance-extra-ca-$index", certificate)
        }

        val target = output.get().asFile
        target.parentFile.mkdirs()
        target.outputStream().use { store.store(it, secret) }
        println("Conformance truststore (base + $extraCa) written to $target")
    }
}

tasks.withType<Test>().configureEach {
    val browser = selectedPlaywrightBrowser()
    inputs.property("playwrightBrowser", browser)
    systemProperty("playwright.browser", browser)
    dependsOn(prepareConformanceTruststore)
    systemProperty(
        "javax.net.ssl.trustStore",
        conformanceExtraCaPem
            .map { derivedConformanceTruststore.get().asFile.absolutePath }
            .orElse(conformanceTruststorePath)
            .get()
    )
    systemProperty("javax.net.ssl.trustStorePassword", conformanceTruststorePassword.get())
    // Gradle's test JVM is a separate process, so the selector has to be forwarded explicitly.
    // See VpWalletConformanceTests.selectedVariants.
    ((providers.gradleProperty("conformance.wallet.variants").orNull)
        ?: System.getProperty("conformance.wallet.variants"))
        ?.let { systemProperty("conformance.wallet.variants", it) }
    if (skipLiveConformance) {
        filter {
            isFailOnNoMatchingTests = false
            excludeTestsMatching("id.walt.openid4vp.conformance.ConformanceTests*")
            excludeTestsMatching("id.walt.openid4vp.conformance.IssuerConformanceTests*")
            excludeTestsMatching("id.walt.openid4vp.conformance.VerifierConformanceTests*")
            excludeTestsMatching("id.walt.openid4vp.conformance.VciWalletConformanceTests*")
            excludeTestsMatching("id.walt.openid4vp.conformance.VpWalletConformanceTests*")
            excludeTestsMatching("id.walt.openid4vp.conformance.WalletPresentConformanceTests*")
            excludeTestsMatching("id.walt.openid4vp.conformance.IsolatedWalletConformanceTest*")
        }
    }
}

fun selectedPlaywrightBrowser(): String = when (
    ((providers.gradleProperty("playwright.browser").orNull) ?: System.getProperty("playwright.browser")
    ?: System.getenv("PLAYWRIGHT_BROWSER"))
        ?.trim()
        ?.lowercase()
) {
    null, "" -> "chromium"
    "chromium", "chrome" -> "chromium"
    "firefox" -> "firefox"
    "webkit", "safari" -> "webkit"
    else -> error("Unsupported PLAYWRIGHT_BROWSER value. Expected one of: chromium, firefox, webkit")
}

fun playwrightInstallWithDeps(): Boolean = when (
    ((providers.gradleProperty("playwright.installWithDeps").orNull) ?: System.getenv("PLAYWRIGHT_INSTALL_WITH_DEPS"))
        ?.trim()
        ?.lowercase()
) {
    null, "", "true", "1", "yes", "on" -> true
    "false", "0", "no", "off" -> false
    else -> error(
        "Unsupported PLAYWRIGHT_INSTALL_WITH_DEPS/playwright.installWithDeps value. Expected true or false"
    )
}

fun playwrightInstallArgs(): List<String> = buildList {
    add("install")
    if (playwrightInstallWithDeps()) {
        add("--with-deps")
    }
    add(selectedPlaywrightBrowser())
}

tasks.register<JavaExec>("installPlaywrightBrowsers") {
    group = "verification"
    description = "Install the Playwright browser used by issuer conformance authorization-code tests."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.microsoft.playwright.CLI")
    args(playwrightInstallArgs())
}

// Separate task keeps the immediate run's JUnit XML and HTML reports intact.
tasks.register<Test>("issuerDeferredConformanceTest") {
    group = "verification"
    description = "Run OSS issuer deferred VCI happy-flow and batch coverage for the selected proof mode."
    testClassesDirs = tasks.test.get().testClassesDirs
    classpath = tasks.test.get().classpath
    useJUnitPlatform()
    filter { includeTestsMatching("id.walt.openid4vp.conformance.IssuerConformanceTests") }
    environment("OPENID4VCI_CONFORMANCE_ISSUANCE_MODE", "deferred")
    environment("OPENID4VCI_CONFORMANCE_REPORT_DIR",
        providers.environmentVariable("OPENID4VCI_CONFORMANCE_DEFERRED_REPORT_DIR")
            .getOrElse(layout.buildDirectory.dir("reports/issuer-ci/deferred").get().asFile.absolutePath))
    // Suite logs contain credential requests and fixture keys; export outcomes/evidence separately.
    reports.junitXml.includeSystemOutLog.set(false)
    reports.junitXml.includeSystemErrLog.set(false)
    outputs.upToDateWhen { false }
}

fun registerWalletProfileTestTask(taskName: String, testFilter: String, descriptionText: String) {
    tasks.register<Test>(taskName) {
        group = "verification"
        description = descriptionText

        testClassesDirs = tasks.test.get().testClassesDirs
        classpath = tasks.test.get().classpath

        useJUnitPlatform()
        filter {
            includeTestsMatching(testFilter)
        }
    }
}

registerWalletProfileTestTask(
    taskName = "vciWalletSdJwtVcDpopAuthorizationCode",
    testFilter = "id.walt.openid4vp.conformance.VciWalletConformanceTests.vciWalletSdJwtVcDpopAuthorizationCode",
    descriptionText = "Run the SD-JWT VC + DPoP + authorization_code VCI wallet conformance profile."
)

registerWalletProfileTestTask(
    taskName = "vciWalletIsoMdocDpopAuthorizationCode",
    testFilter = "id.walt.openid4vp.conformance.VciWalletConformanceTests.vciWalletIsoMdocDpopAuthorizationCode",
    descriptionText = "Run the ISO mdoc + DPoP + authorization_code VCI wallet conformance profile."
)

registerWalletProfileTestTask(
    taskName = "vciWalletSdJwtVcAuthorizationCodeHaipFullTarget",
    testFilter = "id.walt.openid4vp.conformance.VciWalletConformanceTests.vciWalletSdJwtVcAuthorizationCodeHaipFullTarget",
    descriptionText = "Run the HAIP full-target VCI wallet conformance profile."
)

registerWalletProfileTestTask(
    taskName = "vciWalletSdJwtHaipFapiHappyPath",
    testFilter = "id.walt.openid4vp.conformance.VciWalletConformanceTests.vciWalletSdJwtHaipFapiHappyPath",
    descriptionText = "Run the live HAIP SDK FAPI happy path before the complete wallet plan."
)

tasks.named<Test>("vciWalletSdJwtHaipFapiHappyPath") {
    environment("CONFORMANCE_FAPI_DRIVER_CHECK", "true")
}

// ITB profile checks are intentionally separate from the ordinary regression suite:
// unresolved external product dependencies must remain failing assertions, not expected failures.
val itbTestSourceSet = sourceSets.create("itbTest") {
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += output + compileClasspath
}
configurations[itbTestSourceSet.implementationConfigurationName].extendsFrom(
    configurations.implementation.get(), configurations.testImplementation.get(),
)
configurations[itbTestSourceSet.runtimeOnlyConfigurationName].extendsFrom(
    configurations.runtimeOnly.get(), configurations.testRuntimeOnly.get(),
)
dependencies {
    add(itbTestSourceSet.implementationConfigurationName, identityLibs.bouncycastle.pkix)
}
tasks.register<Test>("itbTest") {
    group = "verification"
    description = "Check the initial WeBuild wallet protocol requirements (not hosted ITB sign-off)."
    testClassesDirs = itbTestSourceSet.output.classesDirs
    classpath = itbTestSourceSet.runtimeClasspath
    useJUnitPlatform()
    ignoreFailures = providers.gradleProperty("itbAllowFailures").map {
        require(it == "true" || it == "false") { "itbAllowFailures must be true or false" }
        it.toBoolean()
    }.getOrElse(false)
    // Fresh per-run cryptographic material and result reports, even if inputs are unchanged.
    outputs.upToDateWhen { false }
}

tasks.register<JavaExec>("itbWallet") {
    group = "verification"
    description = "Run the selected deployed ITB wallet cases through the production wallet and portal interaction bridge."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("id.walt.itb.ItbMainKt")
}

// Offline browser contracts are explicit so ordinary JVM tests need no installed browser.
tasks.test {
    useJUnitPlatform { excludeTags("itb-portal") }
}
registerWalletProfileTestTask(
    taskName = "itbPortalTest",
    testFilter = "id.walt.itb.ItbPortalBridgeBrowserTest",
    descriptionText = "Check ITB portal orchestration against an isolated local DOM fixture."
)

// The opt-in Android fixture compiles the same wallet driver, without the JVM software-key factory.
kotlin.sourceSets.named("main") { kotlin.srcDir("src/deviceShared/kotlin") }

val fixture = layout.projectDirectory.dir("../../waltid-applications/waltid-wallet-demo-test-fixtures/key-attestation")
extra["demoKeyAttestationFixture"] = fixture
apply(from = fixture.file("sources.gradle.kts"))
val demoKeyAttestationSources = extra["demoKeyAttestationSources"]
kotlin.sourceSets.named("main") { kotlin.srcDirs(demoKeyAttestationSources) }

// Share only this invocation's directory and source revisions with the finalizer. A build
// service is fresh even when Gradle reuses the configuration cache.
abstract class FullPlanRun : BuildService<BuildServiceParameters.None> {
    var manifestArgs: List<String> = emptyList()
}

// The simulated holder is only available to this task. Never mix its partial reports
// with full-plan evidence, or target the hosted suite used by the ordinary CI job.
val simulatedHolderTest = "id.walt.openid4vp.conformance.VpWalletSimulatedHolderTest"
tasks.test { filter { excludeTestsMatching(simulatedHolderTest) } }
tasks.register<Test>("haipVpWalletSimulatedHolderTest") {
    group = "verification"
    description = "Run 24 HAIP wallet refusals with a simulated holder against the local suite."
    testClassesDirs = tasks.test.get().testClassesDirs
    classpath = tasks.test.get().classpath
    useJUnitPlatform()
    filter { includeTestsMatching(simulatedHolderTest) }
    environment("CONFORMANCE_EXECUTION_MODE", "full-plan")
    environment("CONFORMANCE_REQUIRED", "true")
    environment("CONFORMANCE_HOST", "localhost")
    environment("CONFORMANCE_PORT", "8443")
    environment("CONFORMANCE_ADAPTER_HOST", "127.0.0.1")
    outputs.upToDateWhen { false }
    outputs.doNotCacheIf("Live wallet simulation") { true }
    val reportBase = layout.buildDirectory.dir("reports/simulated-holder")
    doFirst {
        check(!skipLiveConformance) { "The simulated holder needs a live local suite" }
        val base = Files.createDirectories(reportBase.get().asFile.toPath())
        val directory = Files.createTempDirectory(base, "run-")
        systemProperty("conformance.fullPlan.reportRoot", directory.toString())
        logger.lifecycle("Simulated holder regression results: $directory")
    }
}

fun registerHaipFullPlanTask(taskName: String, testFilter: String, role: String) {
    val isolated = role in setOf("verifier", "VP wallet", "VCI wallet")
    val run = gradle.sharedServices.registerIfAbsent("fullPlanRun-$taskName", FullPlanRun::class) {}
    val manifest = if (isolated) tasks.register<JavaExec>("${taskName}Manifest") {
        usesService(run)
        classpath = sourceSets.test.get().runtimeClasspath
        mainClass.set("id.walt.openid4vp.conformance.report.FullPlanRunManifestKt")
        onlyIf { run.get().manifestArgs.isNotEmpty() }
        doFirst { args(run.get().manifestArgs) }
    } else null

    tasks.register<Test>(taskName) {
        group = "verification"
        description = "Run the complete OSS HAIP $role plans against the pinned local suite."
        testClassesDirs = tasks.test.get().testClassesDirs
        classpath = tasks.test.get().classpath
        useJUnitPlatform()
        filter { includeTestsMatching(testFilter) }
        environment("CONFORMANCE_EXECUTION_MODE", "full-plan")
        environment("CONFORMANCE_REQUIRED", "true")
        val roleDirectory = when (role) {
            "verifier" -> "vp-verifier"
            "VP wallet" -> "vp-wallet"
            "VCI wallet" -> "vci-wallet"
            else -> error("Unknown full-plan role: $role")
        }
        if (manifest != null) {
            val reportBase = layout.buildDirectory.dir("reports/openid-conformance-full-plan")
            val sources = listOf(projectDir, rootDir).map { checkout ->
                val revision = providers.exec {
                    workingDir(checkout)
                    commandLine("git", "rev-parse", "HEAD")
                }.standardOutput.asText
                val changes = providers.exec {
                    workingDir(checkout)
                    commandLine("git", "--no-optional-locks", "status", "--porcelain=v1", "--untracked-files=normal")
                }.standardOutput.asText
                revision.zip(changes) { sha, status ->
                    val lines = status.lines().filter { it.isNotBlank() }
                    val tracked = lines.any { !it.startsWith("?? ") }
                    val untracked = lines.any { it.startsWith("?? ") }
                    listOf(sha.trim(), tracked.toString(), untracked.toString())
                }
            }
            usesService(run)
            finalizedBy(manifest)
            outputs.doNotCacheIf("Live HAIP evidence belongs to a single invocation") { true }
            doFirst {
                val base = Files.createDirectories(reportBase.get().asFile.toPath())
                val directory = Files.createTempDirectory(base, "run-$roleDirectory-")
                run.get().manifestArgs = listOf(directory.toString(), taskName, roleDirectory) + sources.flatMap { it.get() }
                systemProperty("conformance.fullPlan.reportRoot", directory.toString())
                logger.lifecycle("HAIP evidence: $directory")
            }
        }
        onlyIf("full-plan runs require live conformance") {
            check(!skipLiveConformance) { "Full-plan tasks cannot use skipLiveConformance=true" }
            true
        }
        reports.junitXml.includeSystemOutLog.set(false)
        reports.junitXml.includeSystemErrLog.set(false)
        outputs.upToDateWhen { false }
    }
}

registerHaipFullPlanTask("haipFullPlanVerifierTest", "id.walt.openid4vp.conformance.ConformanceTests", "verifier")
registerHaipFullPlanTask("haipFullPlanVpWalletTest", "id.walt.openid4vp.conformance.VpWalletConformanceTests", "VP wallet")
registerHaipFullPlanTask(
    "haipFullPlanVciWalletTest",
    "id.walt.openid4vp.conformance.VciWalletConformanceTests.*AuthorizationCodeHaipFullTarget",
    "VCI wallet",
)
