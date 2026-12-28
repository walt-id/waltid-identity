plugins {
    id("waltid.full.library")
    id("waltid.publish.maven")
}

group = "id.walt.crypto"

kotlin {
    js {
        outputModuleName = "crypto"
    }

    sourceSets {
        commonMain.dependencies {
            implementation(project(":waltid-libraries:waltid-json-canonicalization"))
            // Kotlinx.serialization
            implementation(identityLibs.kotlinx.serialization.json)
            implementation(identityLibs.kotlinx.serialization.cbor)

            // Kotlinx
            implementation(identityLibs.kotlinx.datetime)
            implementation(identityLibs.kotlinx.coroutines.core)

            // Logging
            implementation(identityLibs.oshai.kotlinlogging)

            // Ktor client
            implementation(identityLibs.bundles.waltid.ktor.client)

            // Guarded HTTP client for caller-supplied URLs (JWKS)
            implementation(project(":waltid-libraries:web:waltid-web-data-fetching"))

            // Cache
            implementation(identityLibs.cache4k)

            //

            // Hashes
            implementation(identityLibs.kotlincrypto.hash.sha1)
            implementation(identityLibs.kotlincrypto.hash.sha2)
            implementation(identityLibs.kotlincrypto.macs.hmac.sha2)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(identityLibs.kotlinx.coroutines.test)
        }
        val jvmAndroidMain = getByName("jvmAndroidMain") {
            dependencies {
                implementation(identityLibs.tink)
                implementation(identityLibs.bouncycastle.prov)
                implementation(identityLibs.bouncycastle.pkix)
                implementation(identityLibs.nimbus.jose.jwt)
                implementation(identityLibs.kotlinx.serialization.cbor)
                implementation(identityLibs.kotlinx.coroutines.jdk8)
            }
        }
        if (enableAndroidBuild || enableIosBuild) {
            val mobileMain = create("mobileMain") {
                dependsOn(commonMain.get())
                dependencies {
                    implementation(identityLibs.signum.indispensable)
                    implementation(identityLibs.signum.indispensable.josef)
                    implementation(identityLibs.signum.supreme)
                    implementation(identityLibs.cryptography.core)
                }
            }

            if (enableAndroidBuild) {
                named("androidMain") {
                    dependsOn(mobileMain)
                    dependencies {
                        implementation(identityLibs.kotlinx.coroutines.android)
                        implementation(identityLibs.cryptography.provider.jdk)
                    }
                }
                named("androidDeviceTest") {
                    dependencies {
                        implementation(kotlin("test"))
                        implementation(identityLibs.kotlinx.coroutines.test)
                        implementation(identityLibs.androidx.test.ext.junit)
                        implementation(identityLibs.androidx.test.runner)
                        implementation(identityLibs.androidx.test.rules)
                    }
                }
            }

            if (enableIosBuild) {
                iosMain.get().dependsOn(mobileMain)
                iosMain.dependencies {
                    implementation(identityLibs.cryptography.provider.optimal)
                    implementation(identityLibs.cryptography.provider.openssl3.prebuilt)
                }
                iosTest.dependencies {
                    implementation(kotlin("test"))
                    implementation(identityLibs.signum.indispensable)
                    implementation(identityLibs.signum.indispensable.josef)
                    implementation(identityLibs.signum.supreme)
                    implementation(identityLibs.kotlinx.coroutines.test)
                }
            }
        }
        jvmTest.dependencies {
            implementation(kotlin("test"))
            implementation(identityLibs.slf4j.simple)
            implementation(identityLibs.ktor.client.java)
            implementation(identityLibs.junit.jupiter.api)
            implementation(identityLibs.kotlinx.serialization.json)
            implementation(identityLibs.junit.jupiter.params)
        }
        jsMain.dependencies {
            // JOSE
            implementation(npm("jose", identityLibs.versions.jose.npm.get()))
        }
        jsTest.dependencies {
            implementation(kotlin("test-js"))
        }
    }
}

mavenPublishing {
    pom {
        name.set("walt.id crypto")
        description.set("walt.id crypto library")
    }
}
