import io.ktor.plugin.features.*

plugins {
    id("waltid.ktorbackend")
    id("waltid.ktordocker")
}

group = "id.walt"

kotlin.sourceSets.named("test") {
    kotlin.srcDir("../../waltid-applications/mobile-e2e-fixtures/kotlin")
}

dependencies {
    implementation(project(":waltid-libraries:web:waltid-web-data-fetching"))
    api(project(":waltid-services:waltid-service-commons"))

    implementation(identityLibs.ktor.server.core)
    implementation(identityLibs.ktor.server.auth)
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

    implementation(identityLibs.ktor.client.core)
    implementation(identityLibs.ktor.client.content.negotiation)
    implementation(identityLibs.ktor.client.java)
    implementation(identityLibs.ktor.client.logging)

    implementation(identityLibs.ktor.serialization.kotlinx.json)
    implementation(identityLibs.kotlinx.coroutines.core)
    implementation(identityLibs.kotlinx.datetime)

    implementation(identityLibs.swagger.models)
    implementation(identityLibs.optimumcode.jsonschemavalidator)

    implementation(identityLibs.hoplite.core)
    implementation(identityLibs.hoplite.hocon)
    implementation(identityLibs.typesafe.config)

    implementation(identityLibs.oshai.kotlinlogging)
    implementation(identityLibs.slf4j.julbridge)
    implementation(identityLibs.klogging)
    implementation(identityLibs.slf4j.klogging)

    api(project(":waltid-libraries:protocols:waltid-openid4vci"))
    api(project(":waltid-libraries:crypto:waltid-crypto"))
    implementation(project(":waltid-libraries:crypto:waltid-crypto2"))
    implementation(project(":waltid-libraries:crypto:waltid-crypto2-migration-v1"))
    // The Vault Transit provider for a pinned `tse` token key.
    implementation(project(":waltid-libraries:crypto:waltid-crypto2-kms"))
    implementation(project(":waltid-libraries:crypto:waltid-jose"))
    implementation(project(":waltid-libraries:crypto:waltid-crypto-aws"))
    implementation(project(":waltid-libraries:crypto:waltid-crypto-azure"))
    implementation(project(":waltid-libraries:crypto:waltid-x509"))
    implementation(project(":waltid-libraries:credentials:waltid-mdoc-credentials"))
    implementation(project(":waltid-libraries:credentials:waltid-mdoc-credentials2"))
    implementation(project(":waltid-libraries:credentials:waltid-w3c-credentials"))
    implementation(project(":waltid-libraries:credentials:waltid-digital-credentials"))
    implementation(project(":waltid-libraries:sdjwt:waltid-sdjwt"))
    implementation(project(":waltid-libraries:web:waltid-ktor-notifications"))
    api(project(":waltid-libraries:waltid-did"))

    testImplementation(project(":waltid-services:waltid-service-commons-test"))
    testImplementation(identityLibs.ktor.client.cio)
    testImplementation(kotlin("test"))
    testImplementation(identityLibs.bouncycastle.pkix)
    testImplementation(project(":waltid-libraries:credentials:waltid-status-list"))
    testImplementation(identityLibs.kotlinx.coroutines.test)
    testImplementation(identityLibs.bundles.waltid.ktortesting)
    testImplementation(identityLibs.bundles.smiley4.schema.kenerator)
    testImplementation(project(":waltid-libraries:protocols:waltid-openid4vci-wallet"))
    testImplementation(project(":waltid-libraries:protocols:waltid-openid4vc-wallet"))
    testImplementation(project(":waltid-services:waltid-verifier-api2"))
    testImplementation(project(":waltid-libraries:credentials:waltid-mdoc-credentials2"))
    testImplementation(identityLibs.junit.jupiter.api)
    testImplementation(identityLibs.testcontainers.junit)
    testImplementation(identityLibs.playwright) {
        exclude(group = "org.junit.jupiter")
        exclude(group = "org.junit.platform")
        exclude(group = "org.opentest4j")
        exclude(group = "org.slf4j", module = "slf4j-simple")
    }
    testRuntimeOnly(identityLibs.junit.jupiter.engine)
    testRuntimeOnly(identityLibs.junit.platform.launcher)
}

application {
    mainClass.set("id.walt.issuer2.MainKt")
}

buildConfig {
    packageName("id.walt.issuer2")
}

ktor {
    docker {
        portMappings.set(listOf(DockerPortMapping(7002, 7002, DockerPortMappingProtocol.TCP)))
    }
}

fun selectedPlaywrightBrowser(): String = when (System.getenv("PLAYWRIGHT_BROWSER")?.trim()?.lowercase()) {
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
    null, "", "false", "0", "no", "off" -> false
    "true", "1", "yes", "on" -> true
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

val installPlaywrightBrowsers = tasks.register<JavaExec>("installPlaywrightBrowsers") {
    group = "verification"
    description = "Install the Playwright browser used by issuer2 Keycloak browser tests."
    classpath = configurations.testRuntimeClasspath.get()
    mainClass.set("com.microsoft.playwright.CLI")
    args(playwrightInstallArgs())
}

tasks.withType<Test>().configureEach {
    inputs.property("playwrightBrowser", selectedPlaywrightBrowser())
}

tasks.test {
    inputs.file(layout.projectDirectory.file("config/issuer2-profiles.conf"))
        .withPropertyName("issuer2ServiceProfiles")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(layout.projectDirectory.file("../../docker-compose/issuer-api2/config/issuer2-profiles.conf"))
        .withPropertyName("issuer2ComposeProfiles")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    dependsOn(installPlaywrightBrowsers)
    useJUnitPlatform {
        excludeTags("redis", "live-payment")
    }
}

tasks.register<JavaExec>("verifyPlaywrightBrowser") {
    group = "verification"
    description = "Install and launch the Playwright browser used by issuer2 Keycloak browser tests."
    dependsOn("testClasses", installPlaywrightBrowsers)
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("id.walt.issuer2.testsupport.browser.PlaywrightBrowserCheck")
}

tasks.register<Test>("browserTest") {
    description = "Runs issuer2 browser-backed integration tests. Requires the default Keycloak demo configuration."
    group = "verification"

    dependsOn("testClasses", installPlaywrightBrowsers)
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath

    useJUnitPlatform {
        includeTags("browser")
    }
    shouldRunAfter(tasks.test)
}

// ConfiguredPersistence selects its backend once per JVM.
val redisTest = tasks.register<Test>("redisTest") {
    description = "Runs issuer2 Redis-backed repository tests with Testcontainers. Requires Docker."
    group = "verification"

    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath

    useJUnitPlatform {
        includeTags("redis")
    }
    shouldRunAfter(tasks.test)

    val runningInCi = providers.environmentVariable("CI").orNull.toBoolean()
    outputs.upToDateWhen { !runningInCi }
}

if (!providers.gradleProperty("skipIssuer2RedisTests").orNull.toBoolean()) {
    tasks.check {
        dependsOn(redisTest)
    }
}

// Public-service acceptance is explicit and must never reuse a cached successful run.
tasks.register<Test>("paymentDemoTest") {
    description = "Verifies deployed SD-JWT payment issuance, wallet presentation and verifier acceptance."
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("live-payment") }
    for (name in listOf("payment.issuerUrl", "payment.verifierUrl")) {
        providers.gradleProperty(name).orNull?.let { systemProperty(name, it) }
    }
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
}
