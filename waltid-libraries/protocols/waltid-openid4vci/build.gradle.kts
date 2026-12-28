plugins {
    id("waltid.full.library")
    id("waltid.publish.maven")
    id("waltid.publish.npm")
}

group = "id.walt.openid4vci"


kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation(project(":waltid-libraries:waltid-json-canonicalization"))
            // Coroutines
            implementation(identityLibs.kotlinx.coroutines.core)

            // Shared client-facing error types (ClientRequestException is part of this library's public API)
            api(project(":waltid-libraries:waltid-library-commons"))

            // walt.id
            implementation(project(":waltid-libraries:credentials:waltid-status-list"))
            api(project(":waltid-libraries:web:waltid-web-data-fetching"))
            api(project(":waltid-libraries:credentials:waltid-trust-decision"))
            implementation(project(":waltid-libraries:crypto:waltid-crypto"))
            implementation(project(":waltid-libraries:crypto:waltid-crypto2"))
            implementation(project(":waltid-libraries:crypto:waltid-jose"))
            implementation(project(":waltid-libraries:credentials:waltid-registration-certificates"))
            implementation(project(":waltid-libraries:crypto:waltid-x509"))
            implementation(project(":waltid-libraries:credentials:waltid-mdoc-credentials"))
            api(project(":waltid-libraries:credentials:waltid-mdoc-credentials2"))
            implementation(project(":waltid-libraries:credentials:waltid-credential-key-resolver"))
            implementation(project(":waltid-libraries:waltid-did"))
            implementation(project(":waltid-libraries:credentials:waltid-w3c-credentials"))
            implementation(project(":waltid-libraries:credentials:waltid-digital-credentials"))
            implementation(project(":waltid-libraries:sdjwt:waltid-sdjwt"))

            // HTTP
            implementation(identityLibs.bundles.waltid.ktor.client)
            implementation(identityLibs.ktor.http)

            implementation(identityLibs.oshai.kotlinlogging)

            // JSON
            implementation(identityLibs.kotlinx.serialization.json)

            // -- Multiplatform --

            // Multiplatform / Date & time
            implementation(identityLibs.kotlinx.datetime)

            // Multiplatform / Hashes
            implementation(identityLibs.kotlincrypto.hash.sha2)

            // Multiplatform / Secure Random
            implementation(identityLibs.kotlincrypto.random)

            implementation(identityLibs.kotlinx.atomicfu)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(identityLibs.kotlinx.coroutines.test)
            implementation(identityLibs.ktor.client.mock)
        }
        jvmMain.dependencies {
            implementation(identityLibs.nimbus.jose.jwt)
            implementation(identityLibs.ktor.client.java)
        }
        jvmTest.dependencies {
            implementation(kotlin("test-junit5"))
            implementation(identityLibs.junit.jupiter.api)
        }
        jsMain.dependencies {
            implementation(npm("jose", identityLibs.versions.jose.npm.get()))
            implementation(identityLibs.ktor.client.js)
        }
        jsTest.dependencies {
        }
    }
}

mavenPublishing {
    pom {
        name.set("walt.id OpenID4VCI library")
        description.set("walt.id Kotlin/Java OpenID4VCI library")
    }
}
