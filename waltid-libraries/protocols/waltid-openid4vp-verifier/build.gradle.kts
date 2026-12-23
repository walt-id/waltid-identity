plugins {
    id("waltid.multiplatform.library")
    id("waltid.publish.maven")
    id("waltid.publish.npm")
}

group = "id.walt.protocols"


kotlin {

    sourceSets {
        jvmTest.get().kotlin.srcDir("../../sdjwt/waltid-sdjwt/src/typeMetadataTestFixtures/kotlin")
        jvmTest.get().kotlin.srcDir("../../credentials/waltid-credential-status/src/jvmTestFixtures/kotlin")
        jvmTest.get().kotlin.srcDir("../../credentials/waltid-registration-certificates/src/commonTestFixtures/kotlin")
        jvmTest.get().kotlin.srcDir("src/jvmTestFixtures/kotlin")
        commonMain.dependencies {
            // Coroutines
            implementation(identityLibs.kotlinx.coroutines.core)

            // HTTP
            implementation(identityLibs.ktor.server.core)

            // Logging
            implementation(identityLibs.oshai.kotlinlogging)

            // Kotlinx
            implementation(identityLibs.kotlinx.datetime)

            // JSON
            implementation(identityLibs.kotlinx.serialization.json)

            implementation(identityLibs.optimumcode.jsonschemavalidator)
            implementation(identityLibs.jsonpathkt)

            // CBOR
            implementation(identityLibs.kotlinx.serialization.cbor)

            /*
             * walt.id:
             */
            implementation(project(":waltid-libraries:protocols:waltid-openid4vp"))
            // Shared client-facing error types (SelfIssuedIdTokenValidationException extends ClientRequestException)
            api(project(":waltid-libraries:waltid-library-commons"))
            implementation(project(":waltid-libraries:protocols:waltid-openid4vp-clientidprefix"))
            implementation(project(":waltid-libraries:credentials:waltid-dcql"))
            implementation(project(":waltid-libraries:credentials:waltid-registration-certificates"))
            api(project(":waltid-libraries:credentials:waltid-mdoc-proximity"))
            implementation(project(":waltid-libraries:credentials:waltid-verification-policies2"))
            implementation(project(":waltid-libraries:credentials:waltid-verification-policies2-vp"))
            implementation(project(":waltid-libraries:credentials:waltid-digital-credentials"))
            implementation(project(":waltid-libraries:web:waltid-ktor-notifications-core"))

            implementation(project(":waltid-libraries:protocols:waltid-18013-7-verifier"))
            implementation(project(":waltid-libraries:crypto:waltid-crypto2"))
            implementation(project(":waltid-libraries:crypto:waltid-jose"))
            implementation(project(":waltid-libraries:waltid-did"))
        }

        jvmMain.dependencies {
            implementation(project(":waltid-libraries:crypto:waltid-cose"))
            // For the shared Client Identifier Prefix vocabulary and the canonical x509_hash
            // derivation, so that producing a client_id here and verifying it wallet-side cannot
            // drift apart. See X509Hash.hashOfCertificate.
            implementation(project(":waltid-libraries:protocols:waltid-openid4vp-clientidprefix"))
        }

        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(identityLibs.kotlinx.coroutines.test)
        }

        jvmTest.dependencies {
            implementation(project(":waltid-libraries:credentials:waltid-status-list"))
            implementation(project(":waltid-libraries:credentials:waltid-vical"))
            implementation(project(":waltid-libraries:credentials:waltid-digital-credentials-examples"))
            implementation(identityLibs.ktor.client.mock)
            implementation(identityLibs.nimbus.jose.jwt)
            implementation(identityLibs.slf4j.simple)
            implementation(identityLibs.ktor.server.test.host)
            implementation(identityLibs.ktor.server.content.negotiation)
            implementation(identityLibs.ktor.serialization.kotlinx.json)
            implementation(project(":waltid-libraries:crypto:waltid-crypto2-migration-v1"))
            implementation(project(":waltid-libraries:protocols:waltid-openid4vp-clientidprefix"))
            implementation(project(":waltid-libraries:crypto:waltid-x509"))
        }
    }
}

mavenPublishing {
    pom {
        name.set("walt.id Verifier SDK - OpenID4VP version")
        description.set("walt.id Kotlin/Java Verifier for OpenID4VP")
    }
}
