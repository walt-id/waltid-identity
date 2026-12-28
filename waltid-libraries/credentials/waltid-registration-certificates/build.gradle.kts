plugins {
    id("waltid.multiplatform.library")
    id("waltid.publish.maven")
    id("waltid.publish.npm")
}

group = "id.walt.credentials"

kotlin {
    js { outputModuleName = "registration-certificates" }
    sourceSets {
        commonMain.dependencies {
            api(identityLibs.kotlinx.serialization.json)
            implementation(identityLibs.kotlinx.coroutines.core)
            implementation(identityLibs.kotlinx.datetime)
            api(project(":waltid-libraries:crypto:waltid-crypto"))
            implementation(project(":waltid-libraries:crypto:waltid-jose"))
            api(project(":waltid-libraries:crypto:waltid-x509"))
            api(project(":waltid-libraries:credentials:waltid-dcql"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(identityLibs.kotlinx.coroutines.test)
        }
        commonTest { kotlin.srcDir("src/commonTestFixtures/kotlin") }
        jvmMain.dependencies {
            implementation(identityLibs.ktor.client.cio)
        }
        jvmTest.dependencies {
            implementation(identityLibs.junit.jupiter.api)
        }
    }
}

mavenPublishing {
    pom {
        name.set("walt.id Registration Certificates")
        description.set("Shared relying-party registration JWT generation, validation and request authorization")
    }
}

val jvmMainCompilation = kotlin.targets.getByName("jvm").compilations.getByName("main")
tasks.register<JavaExec>("registrationTool") {
    group = "application"
    description = "Generate or validate a relying-party registration JWT from local files"
    dependsOn(jvmMainCompilation.compileTaskProvider)
    classpath(jvmMainCompilation.output.allOutputs, jvmMainCompilation.runtimeDependencyFiles)
    mainClass.set("id.walt.registration.RegistrationCertificateToolKt")
    workingDir(rootProject.projectDir)
}
