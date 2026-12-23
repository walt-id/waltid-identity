plugins {
    id("waltid.mobile.base")
}

kotlin {
    if (enableIosBuild) {
        iosArm64()
        iosSimulatorArm64()
    }
}

if (enableAndroidBuild) {
    pluginManager.apply("waltid.mobile.android")
}
