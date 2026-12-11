plugins {
    id("waltid.multiplatform.library")
    id("waltid.publish.maven")
}

group = "id.walt.library-commons"

kotlin {
    compilerOptions {
        allWarningsAsErrors.set(true)
    }

    js {
        outputModuleName = "library-commons"
    }

    sourceSets {
        commonMain.dependencies {
            api(identityLibs.kotlinx.serialization.json)
            api(identityLibs.kotlinx.serialization.cbor)
            implementation(identityLibs.kotlincrypto.hash.sha1)
            implementation(identityLibs.kotlincrypto.hash.sha2)
            // Needed by the suspend-transform compiler plugin of the multiplatform convention
            implementation(identityLibs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(identityLibs.kotlinx.coroutines.test)
        }
        jvmMain.dependencies {

        }
        jvmTest.dependencies {

        }
        jsMain.dependencies {

        }
        jsTest.dependencies {
            implementation(kotlin("test-js"))
        }
    }
}

mavenPublishing {
    pom {
        name.set("walt.id library commons")
        description.set("walt.id library commons")
    }
}
