plugins {
    id("waltid.multiplatform.library")
    id("waltid.publish.maven")
    id("waltid.publish.npm")
}

group = "id.walt.protocols"

kotlin {
    sourceSets {
        commonMain.dependencies {
            // Coroutines
            implementation(identityLibs.kotlinx.coroutines.core)

            // HTTP
            implementation(identityLibs.bundles.waltid.ktor.client)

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
            api(project(":waltid-libraries:protocols:waltid-openid4vp-clientidprefix"))
            // HttpStatusError is a supertype of the public SignedAuthorizationRequestValidationException.
            api(project(":waltid-libraries:waltid-library-commons"))
            implementation(project(":waltid-libraries:credentials:waltid-dcql"))
            implementation(project(":waltid-libraries:credentials:waltid-registration-certificates"))
            implementation(project(":waltid-libraries:credentials:waltid-credential-status"))
            implementation(project(":waltid-libraries:crypto:waltid-x509"))
            implementation(project(":waltid-libraries:credentials:waltid-verification-policies2"))
            implementation(project(":waltid-libraries:credentials:waltid-digital-credentials"))
            implementation(project(":waltid-libraries:sdjwt:waltid-sdjwt"))
            implementation(project(":waltid-libraries:web:waltid-ktor-notifications-core"))
            implementation(project(":waltid-libraries:credentials:waltid-holder-policies"))
            implementation(project(":waltid-libraries:crypto:waltid-crypto"))
            implementation(project(":waltid-libraries:crypto:waltid-crypto2"))
            implementation(project(":waltid-libraries:crypto:waltid-jose"))
        }
        commonTest.dependencies {
            implementation(project(":waltid-libraries:credentials:waltid-status-list"))
            implementation(identityLibs.bundles.waltid.ktortesting)
            implementation(project(":waltid-libraries:crypto:waltid-crypto2-migration-v1"))
        }
        commonTest { kotlin.srcDir("../../credentials/waltid-registration-certificates/src/commonTestFixtures/kotlin") }
        jvmTest.dependencies {
            implementation(project(":waltid-libraries:credentials:waltid-trust-registry"))
            implementation(identityLibs.nimbus.jose.jwt)
        }
    }
}

mavenPublishing {
    pom {
        name.set("walt.id Wallet SDK - OpenID4VP version")
        description.set("walt.id Kotlin/Java Verifier for OpenID4VP")
    }
}
