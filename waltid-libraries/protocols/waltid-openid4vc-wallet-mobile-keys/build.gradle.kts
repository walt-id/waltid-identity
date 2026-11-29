plugins {
    id("waltid.mobile.library")
    id("waltid.publish.maven")
    id("waltid.mobile.sdk.documentation")
}

group = "id.walt.protocols"
waltidMobile { androidNamespace.set("id.walt.wallet2.mobile.keys") }

kotlin {
    explicitApi()
    sourceSets {
        commonMain.dependencies {
            api(project(":waltid-libraries:protocols:waltid-openid4vc-wallet"))
            api(project(":waltid-libraries:crypto:waltid-crypto2-signum"))
            implementation(identityLibs.kotlinx.coroutines.core)
            implementation(identityLibs.kotlinx.serialization.json)
        }
        commonTest.dependencies { implementation(kotlin("test")) }
        if (enableAndroidBuild) androidMain.dependencies {
            api(identityLibs.androidx.fragment)
            implementation(identityLibs.androidx.biometric)
            implementation(identityLibs.androidx.lifecycle.runtime)
        }
    }
}
