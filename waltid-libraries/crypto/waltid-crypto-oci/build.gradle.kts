plugins {
    id("waltid.multiplatform.library.jvm")
    id("waltid.publish.maven")
}

group = "id.walt.crypto"

kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation(project(":waltid-libraries:waltid-library-commons"))
            // JSON
            implementation(identityLibs.kotlinx.serialization.json)

            // Coroutines
            implementation(identityLibs.kotlinx.coroutines.core)

            // Crypto

            implementation(identityLibs.kotlincrypto.hash.sha2)

            // Logging
            implementation(identityLibs.oshai.kotlinlogging)

            // walt.id
            api(project(":waltid-libraries:crypto:waltid-crypto"))
        }
        commonTest.dependencies {
            implementation(kotlin("test-common"))
            implementation(kotlin("test-annotations-common"))
            implementation(identityLibs.kotlinx.coroutines.test)
        }
        jvmMain.dependencies {
            // Coroutines
            implementation(identityLibs.kotlinx.coroutines.jdk8)

            // OCI
            implementation(identityLibs.oci.sdk)

            // JOSE
            implementation(identityLibs.nimbus.jose.jwt)

            // walt.id
            api(project(":waltid-libraries:crypto:waltid-crypto"))
        }
        jvmTest.dependencies {
            implementation(identityLibs.kotlinx.serialization.json)

            // Logging
            implementation(identityLibs.slf4j.simple)

            // Test
            implementation(kotlin("test"))
            implementation(identityLibs.junit.jupiter.api)
            implementation(identityLibs.junit.jupiter.params)
        }
    }
}

mavenPublishing {
    pom {
        name.set("walt.id crypto OCI library")
        description.set("walt.id Kotlin/Java crypto OCI library")
    }
}
