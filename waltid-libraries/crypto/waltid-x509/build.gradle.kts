import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget

plugins {
    id("waltid.full.library")
    id("waltid.publish.maven")
    id("waltid.publish.npm")
}

group = "id.walt.crypto"

kotlin {
    targets.withType<KotlinMultiplatformAndroidLibraryTarget>().configureEach {
        optimization.consumerKeepRules.file("consumer-rules.pro")
        optimization.consumerKeepRules.publish = true
    }

    js {
        outputModuleName = "x509"
        nodejs {
            testTask {
                enabled = true
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(project(":waltid-libraries:waltid-library-commons"))
            api(project(":waltid-libraries:crypto:waltid-crypto2"))
            api(project(":waltid-libraries:crypto:waltid-crypto"))
            api(identityLibs.kotlinx.io.bytestring)
            implementation(identityLibs.kuri)
            implementation(identityLibs.kotlinx.coroutines.core)
            implementation(identityLibs.kotlinx.io.core)
            implementation(identityLibs.kotlinx.serialization.json)
            implementation(identityLibs.whyoleg.cryptography.random)

            implementation(identityLibs.signum.indispensable) //TODO: get rid of it here
            implementation(identityLibs.signum.indispensable.josef) //TODO: get rid of it here
        }
        commonTest { kotlin.srcDir("src/commonTestFixtures/kotlin") }
        commonTest.dependencies {
            implementation(identityLibs.kotlin.test)
            implementation(identityLibs.kotlinx.coroutines.test)
            implementation(identityLibs.kotlinx.serialization.json)
        }

        val jvmBouncyMain = create("jvmBouncyMain") {
            dependsOn(commonMain.get())
            dependencies {
                implementation(project(":waltid-libraries:crypto:waltid-crypto2"))
                implementation(project(":waltid-libraries:crypto:waltid-crypto"))
                compileOnly(identityLibs.bouncycastle.prov)
                compileOnly(identityLibs.bouncycastle.pkix)
            }
        }

        val jvmBouncyTest = create("jvmBouncyTest") {
            dependsOn(commonTest.get())
        }


        val signumMain = create("signumMain") {
            dependsOn(commonMain.get())
            dependencies {
                implementation(project(":waltid-libraries:crypto:waltid-crypto2"))
                implementation(project(":waltid-libraries:crypto:waltid-crypto"))
                implementation(identityLibs.signum.indispensable)
            }
        }

        val signumTest = create("signumTest") {
            dependsOn(commonTest.get())
        }

        val jvmCommon = create("jvmCommon") {
            dependsOn(commonMain.get())
        }

        val jvmIosMain = create("jvmIosMain") {
            dependsOn(signumMain)
            dependencies {
                implementation(identityLibs.signum.supreme)
            }
        }

        jvmMain {
            dependsOn(jvmCommon)
            dependsOn(jvmBouncyMain)
            dependsOn(jvmIosMain)
            dependencies {
                implementation(identityLibs.nimbus.jose.jwt)
                implementation(identityLibs.kotlinx.coroutines.core)
            }
        }

        jvmTest {
            dependsOn(signumTest)
            dependsOn(jvmBouncyTest)
            dependencies {
                // Logging
                implementation(identityLibs.slf4j.simple)

                // Ktor client
                implementation(identityLibs.ktor.client.java)

                // Test
                implementation(kotlin("test"))
                implementation(identityLibs.junit.jupiter.api)
                implementation(identityLibs.junit.jupiter.engine)
                implementation(identityLibs.junit.jupiter.params)
            }
        }

        jsMain {
            dependsOn(signumMain)
        }

        jsTest {
            dependsOn(signumTest)
        }

        if (enableAndroidBuild) {
            named("androidMain") {
                dependsOn(jvmCommon)
                dependsOn(jvmBouncyMain)
                dependencies {
                    implementation(identityLibs.kotlinx.coroutines.android)
                    implementation(identityLibs.cryptography.provider.jdk)
                }
            }
        }

        if (enableIosBuild) {
            iosMain {
                dependsOn(jvmIosMain)
            }
            iosTest {
                dependsOn(signumTest)
            }
        }
    }
}

mavenPublishing {
    pom {
        name.set("walt.id X.509")
        description.set("walt.id Kotlin/Java library X.509")
    }
}
