plugins {
    id("waltid.multiplatform.library")
    id("waltid.publish.maven")
}

group = "id.walt.protocols"

kotlin {
    js {
        outputModuleName = "waltid-scim"
    }

    sourceSets {
        commonMain.dependencies {
            // Coroutines (concurrency control in the engine, suspend SPI)
            implementation(identityLibs.kotlinx.coroutines.core)

            // JSON: resources are schema-described JSON documents
            api(identityLibs.kotlinx.serialization.json)

            // Logging
            implementation(identityLibs.oshai.kotlinlogging)

            /*
             * walt.id:
             */
            api(project(":waltid-libraries:waltid-library-commons"))
        }
        commonTest.dependencies {
            implementation(identityLibs.bundles.waltid.kotlintesting)
            // The store contract kit, run against the in-memory store.
            implementation(project(":waltid-libraries:protocols:waltid-scim-testkit"))
        }
        jvmTest.dependencies {
            implementation(identityLibs.slf4j.simple)
        }
    }
}

mavenPublishing {
    pom {
        name.set("walt.id SCIM 2.0 library")
        description.set("walt.id SCIM 2.0 (RFC 7643 / RFC 7644) protocol library for Kotlin/Java")
    }
}
