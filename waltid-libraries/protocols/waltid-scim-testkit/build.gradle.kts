plugins {
    id("waltid.multiplatform.library")
    id("waltid.publish.maven")
}

group = "id.walt.protocols"

kotlin {
    js {
        outputModuleName = "waltid-scim-testkit"
    }

    sourceSets {
        commonMain.dependencies {
            // The library under test. Adapters add this module as a test dependency only.
            api(project(":waltid-libraries:protocols:waltid-scim"))
            implementation(identityLibs.kotlinx.coroutines.core)
            implementation(identityLibs.kotlinx.serialization.json)
        }
    }
}

mavenPublishing {
    pom {
        name.set("walt.id SCIM 2.0 store contract kit")
        description.set("Contract scenarios every walt.id SCIM store adapter must pass: isolation, correlation, membership and concurrency")
    }
}
