plugins {
    id("waltid.full.library")
    id("waltid.publish.maven")
}

group = "id.walt.web"

kotlin {
    compilerOptions {
        allWarningsAsErrors.set(true)
    }

    js {
        browser {
            testTask {
                enabled = true
                useKarma { useChromeHeadless() }
            }
        }
        nodejs {
            testTask { filter.excludeTestsMatching("*.BrowserRedirectPolicyTest*") }
        }
    }

    sourceSets {
        commonMain.dependencies {
            // Coroutines
            implementation(identityLibs.kotlinx.coroutines.core)

            // HTTP
            implementation(identityLibs.bundles.waltid.ktor.client)

            // Logging
            implementation(identityLibs.oshai.kotlinlogging)

            // JSON
            implementation(identityLibs.kotlinx.serialization.json)

            // Cache hashes
            implementation(identityLibs.kotlincrypto.hash.blake2)

            implementation(identityLibs.cache4k)
            // For in-memory cache
            //implementation("com.mayakapps.kache:kache:2.1.1")
            // For persistent cache
            //implementation("com.mayakapps.kache:file-kache:<version>")
        }
        commonTest.dependencies {
            implementation(identityLibs.bundles.waltid.kotlintesting)
            implementation(identityLibs.ktor.client.mock)
        }
        jvmTest.dependencies {
            implementation(identityLibs.slf4j.simple)
            implementation(identityLibs.ktor.client.mock)
        }

        jvmMain.dependencies {
            implementation(identityLibs.ktor.client.cio)
            implementation(identityLibs.ktor.client.java)
            implementation(identityLibs.ktor.client.apache5)
            implementation(identityLibs.ktor.client.okhttp)
            //implementation(identityLibs.ktor.client.jetty)
        }

        if (enableAndroidBuild) {
            androidMain.dependencies {
                implementation(identityLibs.ktor.client.android)
                implementation(identityLibs.ktor.client.okhttp)
            }
        }

        macosMain.dependencies {
            implementation(identityLibs.ktor.client.cio)
            implementation(identityLibs.ktor.client.darwin)
        }

        linuxMain.dependencies {
            implementation(identityLibs.ktor.client.cio)
            implementation(identityLibs.ktor.client.curl)
        }

        mingwMain.dependencies {
            implementation(identityLibs.ktor.client.cio)
            implementation(identityLibs.ktor.client.winhttp)
        }

        jsMain.dependencies {
            implementation(identityLibs.ktor.client.js)
        }

        if (enableIosBuild) {
            iosMain.dependencies {
                implementation(identityLibs.ktor.client.darwin)
            }
        }
    }
}

mavenPublishing {
    pom {
        name.set("walt.id Web Data Fetching")
        description.set("walt.id Kotlin/Java Web Data Fetching Library")
    }
}
