plugins {
    id("waltid.jvm.servicelib")
}

group = "id.walt"

// The retired suite exercised Issuer1, Verifier1 and Wallet1. Keep this entry point
// running the maintained service suites instead of retaining legacy service dependencies.
tasks.named("test") {
    dependsOn(
        ":waltid-services:waltid-issuer-api2:test",
        ":waltid-services:waltid-verifier-api2:test",
        ":waltid-services:waltid-wallet-api2:test",
    )
}
